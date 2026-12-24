import Foundation
import Network
import WebKit

enum BypassMode: String, CaseIterable {
    case off
    case dpi
    case autoProxy
    case manualProxy
}

enum ManualProxyType: String, CaseIterable {
    case socks5
    case http
}

/// Plain-value copy of the proxy settings StreamResourceLoader needs.
/// BypassManager itself is @MainActor, but the resource loader builds
/// its URLSession synchronously off the main actor, so it reads this
/// snapshot through an NSLock instead of touching isolated state.
private struct ProxySnapshot: Sendable {
    var mode: BypassMode = .off
    var dpiPort: UInt16 = 0
    var autoHost = ""
    var autoPort = 0
    var manualType: ManualProxyType = .socks5
    var manualHost = ""
    var manualPort = 0
    var manualUsername = ""
    var manualPassword = ""
}

private final class ProxySnapshotStore: @unchecked Sendable {
    private let lock = NSLock()
    private var value = ProxySnapshot()
    func update(_ snapshot: ProxySnapshot) {
        lock.lock(); value = snapshot; lock.unlock()
    }
    func read() -> ProxySnapshot {
        lock.lock(); defer { lock.unlock() }
        return value
    }
}

/// Anti-blocking settings + application to the web view data store.
/// Proxy configurations on WKWebsiteDataStore require iOS 17; on older
/// systems the mode is stored but applying is a no-op (Settings shows a
/// note). The local DPI proxy itself only uses Network framework.
@MainActor
final class BypassManager {
    static let shared = BypassManager()

    private let defaults = UserDefaults.standard
    private let dpiProxy = LocalDPIProxy()
    private nonisolated let proxySnapshotStore = ProxySnapshotStore()

    private init() { refreshProxySnapshot() }

    var mode: BypassMode {
        get { BypassMode(rawValue: defaults.string(forKey: "pref_bypass_mode") ?? "") ?? .off }
        set { defaults.set(newValue.rawValue, forKey: "pref_bypass_mode"); refreshProxySnapshot() }
    }

    var autoFallbackToProxy: Bool {
        get { defaults.bool(forKey: "pref_bypass_auto_fallback") }
        set { defaults.set(newValue, forKey: "pref_bypass_auto_fallback") }
    }

    var activeAutoProxyHost: String {
        get { defaults.string(forKey: "pref_bypass_auto_host") ?? "" }
        set { defaults.set(newValue, forKey: "pref_bypass_auto_host"); refreshProxySnapshot() }
    }

    var activeAutoProxyPort: Int {
        get { defaults.integer(forKey: "pref_bypass_auto_port") }
        set { defaults.set(newValue, forKey: "pref_bypass_auto_port"); refreshProxySnapshot() }
    }

    var manualProxyType: ManualProxyType {
        get { ManualProxyType(rawValue: defaults.string(forKey: "pref_bypass_manual_type") ?? "") ?? .socks5 }
        set { defaults.set(newValue.rawValue, forKey: "pref_bypass_manual_type"); refreshProxySnapshot() }
    }

    var manualProxyHost: String {
        get { defaults.string(forKey: "pref_bypass_manual_host") ?? "" }
        set { defaults.set(newValue, forKey: "pref_bypass_manual_host"); refreshProxySnapshot() }
    }

    var manualProxyPort: Int {
        get { defaults.integer(forKey: "pref_bypass_manual_port") }
        set { defaults.set(newValue, forKey: "pref_bypass_manual_port"); refreshProxySnapshot() }
    }

    var manualProxyUsername: String {
        get { defaults.string(forKey: "pref_bypass_manual_user") ?? "" }
        set { defaults.set(newValue, forKey: "pref_bypass_manual_user"); refreshProxySnapshot() }
    }

    var manualProxyPassword: String {
        get { defaults.string(forKey: "pref_bypass_manual_pass") ?? "" }
        set { defaults.set(newValue, forKey: "pref_bypass_manual_pass"); refreshProxySnapshot() }
    }

    var isDPIListenerRunning: Bool { dpiProxy.isRunning }

    // MARK: - Per-host bypass profiles
    private let hostModesKey = "pref_bypass_host_modes"
    var hostModes: [String: String] {
        get { defaults.dictionary(forKey: hostModesKey) as? [String: String] ?? [:] }
        set { defaults.set(newValue, forKey: hostModesKey) }
    }
    func profileMode(host: String?) -> BypassMode? {
        guard let host = host?.lowercased() else { return nil }
        for (saved, raw) in hostModes
        where host == saved || host.hasSuffix("." + saved) {
            return BypassMode(rawValue: raw)
        }
        return nil
    }
    func setProfile(_ profile: BypassMode?, host: String) {
        var map = hostModes
        if let profile { map[host.lowercased()] = profile.rawValue }
        else { map.removeValue(forKey: host.lowercased()) }
        hostModes = map
    }

    /// Applies the current mode to the data store. Returns false when
    /// the mode could not be applied (iOS < 17, missing host/port, or
    /// the local DPI listener failed to start).
    @discardableResult
    func apply(to dataStore: WKWebsiteDataStore) async -> Bool {
        defer { refreshProxySnapshot() }
        guard #available(iOS 17.0, *) else { return mode == .off }
        switch mode {
        case .off:
            dpiProxy.stop()
            dataStore.proxyConfigurations = []
            return true
        case .dpi:
            guard let port = await dpiProxy.start() else { return false }
            dataStore.proxyConfigurations = [
                ProxyConfiguration(httpCONNECTProxy: .hostPort(host: "127.0.0.1", port: NWEndpoint.Port(rawValue: port)!))
            ]
            return true
        case .autoProxy:
            dpiProxy.stop()
            guard !activeAutoProxyHost.isEmpty,
                  let port = NWEndpoint.Port(rawValue: UInt16(clamping: activeAutoProxyPort)),
                  activeAutoProxyPort > 0 else { return false }
            dataStore.proxyConfigurations = [
                ProxyConfiguration(httpCONNECTProxy: .hostPort(
                    host: NWEndpoint.Host(activeAutoProxyHost), port: port
                ))
            ]
            return true
        case .manualProxy:
            dpiProxy.stop()
            guard !manualProxyHost.isEmpty,
                  let port = NWEndpoint.Port(rawValue: UInt16(clamping: manualProxyPort)),
                  manualProxyPort > 0 else { return false }
            let endpoint = NWEndpoint.hostPort(
                host: NWEndpoint.Host(manualProxyHost), port: port
            )
            let configuration: ProxyConfiguration
            switch manualProxyType {
            case .socks5:
                configuration = ProxyConfiguration(socksv5Proxy: endpoint)
            case .http:
                configuration = ProxyConfiguration(httpCONNECTProxy: endpoint)
            }
            if !manualProxyUsername.isEmpty {
                configuration.applyCredential(
                    username: manualProxyUsername,
                    password: manualProxyPassword
                )
            }
            dataStore.proxyConfigurations = [configuration]
            return true
        }
    }

    /// Copies the current settings into the thread-safe snapshot.
    /// Called on every mode/host/port/credential change and at the
    /// end of apply(to:) (after the DPI listener has its port).
    private func refreshProxySnapshot() {
        proxySnapshotStore.update(ProxySnapshot(
            mode: mode,
            dpiPort: dpiProxy.isRunning ? dpiProxy.port : 0,
            autoHost: activeAutoProxyHost,
            autoPort: activeAutoProxyPort,
            manualType: manualProxyType,
            manualHost: manualProxyHost,
            manualPort: manualProxyPort,
            manualUsername: manualProxyUsername,
            manualPassword: manualProxyPassword
        ))
    }

    /// Same proxy the web view uses, for URLSession traffic
    /// (StreamResourceLoader) so AVPlayer can load through the
    /// bypass tunnel instead of being locked out. Empty when the
    /// mode is off, iOS < 17, or the endpoint is incomplete / the
    /// DPI listener is not running yet (caller then tries direct
    /// and the failure path offers turning bypass off).
    /// Nonisolated: reads only the NSLock-protected snapshot, so the
    /// loader can call it synchronously from any queue.
    @available(iOS 17.0, *)
    nonisolated func currentProxyConfigurations() -> [ProxyConfiguration] {
        let snapshot = proxySnapshotStore.read()
        switch snapshot.mode {
        case .off:
            return []
        case .dpi:
            guard snapshot.dpiPort != 0,
                  let port = NWEndpoint.Port(rawValue: snapshot.dpiPort)
            else { return [] }
            return [ProxyConfiguration(httpCONNECTProxy:
                .hostPort(host: "127.0.0.1", port: port))]
        case .autoProxy:
            guard !snapshot.autoHost.isEmpty, snapshot.autoPort > 0,
                  let port = NWEndpoint.Port(
                    rawValue: UInt16(clamping: snapshot.autoPort))
            else { return [] }
            return [ProxyConfiguration(httpCONNECTProxy: .hostPort(
                host: NWEndpoint.Host(snapshot.autoHost), port: port))]
        case .manualProxy:
            guard !snapshot.manualHost.isEmpty, snapshot.manualPort > 0,
                  let port = NWEndpoint.Port(
                    rawValue: UInt16(clamping: snapshot.manualPort))
            else { return [] }
            let endpoint = NWEndpoint.hostPort(
                host: NWEndpoint.Host(snapshot.manualHost), port: port)
            let configuration: ProxyConfiguration
            switch snapshot.manualType {
            case .socks5:
                configuration = ProxyConfiguration(socksv5Proxy: endpoint)
            case .http:
                configuration = ProxyConfiguration(httpCONNECTProxy: endpoint)
            }
            if !snapshot.manualUsername.isEmpty {
                configuration.applyCredential(
                    username: snapshot.manualUsername,
                    password: snapshot.manualPassword)
            }
            return [configuration]
        }
    }

    /// Foreground hook: a DPI listener killed in background is revived
    /// and re-applied so browsing does not silently lose the bypass.
    func restartDPIOnForeground(dataStore: WKWebsiteDataStore) {
        guard mode == .dpi, !dpiProxy.isRunning else { return }
        Task { await apply(to: dataStore) }
    }
}

// MARK: - Free proxy hunter

enum FreeProxyHunter {
    private static let listURL = URL(
        string: "https://raw.githubusercontent.com/TheSpeedX/SOCKS-List/master/http.txt"
    )!

    /// Downloads a public HTTP proxy list, races 20 random entries and
    /// returns the first that accepts a TCP connection within 2s.
    static func findFastestProxy() async -> (host: String, port: Int)? {
        guard let (data, _) = try? await URLSession.shared.data(from: listURL),
              let text = String(data: data, encoding: .utf8) else { return nil }
        var candidates: [(String, Int)] = []
        for line in text.split(separator: "\n") {
            let parts = line.trimmingCharacters(in: .whitespaces).split(separator: ":")
            guard parts.count == 2, let port = Int(parts[1]),
                  (1...65535).contains(port),
                  isValidIPv4(String(parts[0])) else { continue }
            candidates.append((String(parts[0]), port))
        }
        let sample = Array(candidates.shuffled().prefix(20))
        guard !sample.isEmpty else { return nil }
        return await withTaskGroup(of: (String, Int, Bool).self) { group in
            for (host, port) in sample {
                group.addTask {
                    (host, port, await probe(host: host, port: port))
                }
            }
            for await (host, port, ok) in group {
                if ok {
                    group.cancelAll()
                    return (host, port)
                }
            }
            return nil
        }
    }

    private static func isValidIPv4(_ value: String) -> Bool {
        let octets = value.split(separator: ".")
        return octets.count == 4 && octets.allSatisfy { part in
            Int(part).map { (0...255).contains($0) } ?? false
        }
    }

    private static func probe(host: String, port: Int) async -> Bool {
        guard let nwPort = NWEndpoint.Port(rawValue: UInt16(port)) else { return false }
        let connection = NWConnection(
            host: NWEndpoint.Host(host), port: nwPort, using: .tcp
        )
        return await withCheckedContinuation { continuation in
            let lock = NSLock()
            var resumed = false
            func finish(_ ok: Bool) {
                lock.lock()
                if resumed { lock.unlock(); return }
                resumed = true
                lock.unlock()
                connection.cancel()
                continuation.resume(returning: ok)
            }
            connection.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    finish(true)
                case .failed, .cancelled:
                    finish(false)
                default:
                    break
                }
            }
            connection.start(queue: .global(qos: .utility))
            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 2) {
                finish(false)
            }
        }
    }
}

// MARK: - Local DPI proxy (HTTP CONNECT + DoH + TLS ClientHello split)

/// Minimal local HTTP CONNECT proxy bound to 127.0.0.1 on an ephemeral
/// port. Hostnames are resolved over Cloudflare DoH so poisoned local
/// DNS answers are bypassed, and the TLS ClientHello is split after
/// the first 2 bytes so naive SNI filters miss the handshake.
final class LocalDPIProxy: @unchecked Sendable {
    private let queue = DispatchQueue(label: "kinoxx.dpi.proxy")
    private var listener: NWListener?
    private var connections: [ObjectIdentifier: DPIConnection] = [:]
    private(set) var port: UInt16 = 0

    var isRunning: Bool { listener != nil && port != 0 }

    func start() async -> UInt16? {
        if isRunning { return port }
        return await withCheckedContinuation { continuation in
            queue.async {
                let parameters = NWParameters.tcp
                parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
                parameters.allowLocalEndpointReuse = true
                guard let listener = try? NWListener(using: parameters) else {
                    continuation.resume(returning: nil)
                    return
                }
                self.listener = listener
                var resumed = false
                listener.stateUpdateHandler = { [weak self] state in
                    guard let self else { return }
                    switch state {
                    case .ready:
                        self.port = listener.port?.rawValue ?? 0
                        if !resumed {
                            resumed = true
                            continuation.resume(returning: self.port == 0 ? nil : self.port)
                        }
                    case .failed, .cancelled:
                        self.listener = nil
                        self.port = 0
                        if !resumed {
                            resumed = true
                            continuation.resume(returning: nil)
                        }
                    default:
                        break
                    }
                }
                listener.newConnectionHandler = { [weak self] client in
                    guard let self else { client.cancel(); return }
                    let connection = DPIConnection(client: client, queue: self.queue) { [weak self] finished in
                        self?.connections.removeValue(forKey: ObjectIdentifier(finished))
                    }
                    self.connections[ObjectIdentifier(connection)] = connection
                    connection.start()
                }
                listener.start(queue: self.queue)
            }
        }
    }

    func stop() {
        queue.async {
            self.listener?.cancel()
            self.listener = nil
            self.port = 0
            let all = Array(self.connections.values)
            self.connections.removeAll()
            all.forEach { $0.cancel() }
        }
    }
}

private final class DPIConnection: @unchecked Sendable {
    private let client: NWConnection
    private let queue: DispatchQueue
    private let onFinish: (DPIConnection) -> Void
    private var remote: NWConnection?
    private var buffer = Data()
    private var finished = false

    init(client: NWConnection, queue: DispatchQueue, onFinish: @escaping (DPIConnection) -> Void) {
        self.client = client
        self.queue = queue
        self.onFinish = onFinish
    }

    func start() {
        client.start(queue: queue)
        readRequest()
    }

    func cancel() {
        queue.async { self.finish() }
    }

    private func finish() {
        guard !finished else { return }
        finished = true
        client.cancel()
        remote?.cancel()
        onFinish(self)
    }

    private func readRequest() {
        client.receive(minimumIncompleteLength: 1, maximumLength: 16384) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty { self.buffer.append(data) }
            if let range = self.buffer.range(of: Data("\r\n\r\n".utf8)) {
                let header = self.buffer.subdata(in: 0..<range.lowerBound)
                let leftover = self.buffer.subdata(in: range.upperBound..<self.buffer.count)
                self.buffer = Data()
                self.handleConnect(header: header, leftover: leftover)
                return
            }
            if error != nil || isComplete || self.buffer.count > 65536 {
                self.finish()
                return
            }
            self.readRequest()
        }
    }

    private func handleConnect(header: Data, leftover: Data) {
        guard let text = String(data: header, encoding: .utf8),
              let firstLine = text.split(separator: "\r\n").first else {
            finish()
            return
        }
        let parts = firstLine.split(separator: " ")
        guard parts.count >= 2, parts[0].uppercased() == "CONNECT" else {
            // Only CONNECT tunnels are supported; anything else is closed.
            finish()
            return
        }
        let authority = String(parts[1])
        let hostPort = authority.split(separator: ":")
        guard hostPort.count == 2, let portValue = UInt16(hostPort[1]),
              let port = NWEndpoint.Port(rawValue: portValue) else {
            finish()
            return
        }
        let host = String(hostPort[0])
        resolve(host: host) { [weak self] resolved in
            guard let self else { return }
            let target = resolved ?? host
            let remote = NWConnection(
                host: NWEndpoint.Host(target), port: port, using: .tcp
            )
            self.remote = remote
            remote.stateUpdateHandler = { [weak self] state in
                guard let self else { return }
                switch state {
                case .ready:
                    let ok = Data("HTTP/1.1 200 Connection Established\r\n\r\n".utf8)
                    self.client.send(content: ok, completion: .contentProcessed { [weak self] error in
                        guard let self, error == nil else { self?.finish(); return }
                        self.relayRemoteToClient()
                        if leftover.isEmpty {
                            self.relayClientToRemote(firstChunk: nil)
                        } else {
                            self.sendClientHelloSplit(leftover) { [weak self] in
                                self?.relayClientToRemote(firstChunk: nil)
                            }
                        }
                    })
                case .failed, .cancelled:
                    self.finish()
                default:
                    break
                }
            }
            remote.start(queue: self.queue)
        }
    }

    /// Cloudflare DoH A-record lookup; nil means "use the original host".
    private func resolve(host: String, completion: @escaping (String?) -> Void) {
        if host.split(separator: ".").count == 4,
           host.split(separator: ".").allSatisfy({ Int($0) != nil }) {
            completion(host)
            return
        }
        var components = URLComponents(string: "https://1.1.1.1/dns-query")
        components?.queryItems = [
            URLQueryItem(name: "name", value: host),
            URLQueryItem(name: "type", value: "A")
        ]
        guard let url = components?.url else { completion(nil); return }
        var request = URLRequest(url: url, timeoutInterval: 4)
        request.setValue("application/dns-json", forHTTPHeaderField: "Accept")
        URLSession.shared.dataTask(with: request) { [weak self] data, _, _ in
            var answer: String?
            if let data,
               let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
               let answers = json["Answer"] as? [[String: Any]] {
                for entry in answers where (entry["type"] as? Int) == 1 {
                    if let value = entry["data"] as? String {
                        answer = value
                        break
                    }
                }
            }
            self?.queue.async { completion(answer) }
        }.resume()
    }

    /// Splits a TLS ClientHello after 2 bytes with a 5ms gap so SNI
    /// inspection on a single packet fails. Non-TLS data goes as-is.
    private func sendClientHelloSplit(_ data: Data, completion: @escaping () -> Void) {
        guard let remote else { finish(); return }
        guard data.count > 5, data.first == 0x16 else {
            remote.send(content: data, completion: .contentProcessed { [weak self] error in
                if error != nil { self?.finish(); return }
                completion()
            })
            return
        }
        let head = data.prefix(2)
        let rest = data.dropFirst(2)
        remote.send(content: Data(head), completion: .contentProcessed { [weak self] error in
            guard let self, error == nil else { self?.finish(); return }
            self.queue.asyncAfter(deadline: .now() + 0.005) {
                remote.send(content: Data(rest), completion: .contentProcessed { [weak self] error in
                    if error != nil { self?.finish(); return }
                    completion()
                })
            }
        })
    }

    private func relayClientToRemote(firstChunk: Data?) {
        if let firstChunk, !firstChunk.isEmpty {
            sendClientHelloSplit(firstChunk) { [weak self] in
                self?.relayClientToRemote(firstChunk: nil)
            }
            return
        }
        client.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty {
                // First application bytes after CONNECT are normally the
                // TLS ClientHello: split it the same way.
                if self.remote != nil, data.first == 0x16, data.count > 5,
                   !self.didSplitClientHello {
                    self.didSplitClientHello = true
                    self.sendClientHelloSplit(data) { [weak self] in
                        self?.relayClientToRemote(firstChunk: nil)
                    }
                    return
                }
                self.remote?.send(content: data, completion: .contentProcessed { [weak self] sendError in
                    guard let self, sendError == nil else { self?.finish(); return }
                    self.relayClientToRemote(firstChunk: nil)
                })
                return
            }
            if error != nil || isComplete {
                self.finish()
                return
            }
            self.relayClientToRemote(firstChunk: nil)
        }
    }

    private var didSplitClientHello = false

    private func relayRemoteToClient() {
        remote?.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty {
                self.client.send(content: data, completion: .contentProcessed { [weak self] sendError in
                    guard let self, sendError == nil else { self?.finish(); return }
                    self.relayRemoteToClient()
                })
                return
            }
            if error != nil || isComplete {
                self.finish()
                return
            }
            self.relayRemoteToClient()
        }
    }
}
