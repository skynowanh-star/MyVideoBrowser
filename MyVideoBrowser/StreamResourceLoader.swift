import AVFoundation
import Foundation
import UniformTypeIdentifiers

/// AVAssetResourceLoaderDelegate that fetches direct MP4 / HLS through
/// URLSession with the exact iframe auth headers (Referer/Origin/UA/
/// Cookie). AVURLAsset header fields are not reliably applied to every
/// redirect/segment; the custom scheme forces every byte AVPlayer asks
/// for through here. HLS playlists are buffered and absolute segment /
/// key URLs rewritten to the custom scheme so segments keep headers.
final class StreamResourceLoader: NSObject, AVAssetResourceLoaderDelegate {

    static let httpsScheme = "kinoxhttps"
    static let httpScheme = "kinoxhttp"

    private let headers: [String: String]
    private let sessionId: UInt64
    private let onHTTPError: (Int, String) -> Void
    private var invalidated = false
    private let lock = NSLock()
    private var contexts: [ObjectIdentifier: Context] = [:]
    private lazy var session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 20
        config.timeoutIntervalForResource = 3600
        config.httpShouldSetCookies = false
        config.httpCookieAcceptPolicy = .never
        config.httpMaximumConnectionsPerHost = 6
        config.waitsForConnectivity = true
        // Route manifest/segment fetches through the same bypass
        // proxy as WKWebView (DPI local proxy / auto / manual), so
        // Trình phát works while Vượt chặn is on. No proxy when
        // bypass is off or unavailable (iOS < 17): direct fetch,
        // and a real failure surfaces the one-tap alert upstream.
        if #available(iOS 17.0, *) {
            config.proxyConfigurations =
                BypassManager.shared.currentProxyConfigurations()
        }
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = 1
        return URLSession(configuration: config, delegate: self,
                          delegateQueue: queue)
    }()

    private final class Context {
        let loadingRequest: AVAssetResourceLoadingRequest
        var task: URLSessionDataTask?
        var isPlaylist = false
        var playlistData = Data()
        var response: HTTPURLResponse?
        var finished = false
        init(_ request: AVAssetResourceLoadingRequest) {
            loadingRequest = request
        }
    }

    init(headers: [String: String], sessionId: UInt64,
         onHTTPError: @escaping (Int, String) -> Void) {
        self.headers = headers
        self.sessionId = sessionId
        self.onHTTPError = onHTTPError
        super.init()
    }

    func invalidate() {
        lock.lock()
        invalidated = true
        let all = Array(contexts.values)
        contexts.removeAll()
        lock.unlock()
        for context in all {
            context.task?.cancel()
            if !context.finished {
                context.finished = true
                context.loadingRequest.finishLoading(
                    with: NSError(domain: NSURLErrorDomain,
                                  code: NSURLErrorCancelled))
            }
        }
        session.invalidateAndCancel()
    }

    static func customURL(for url: URL) -> URL? {
        guard var components = URLComponents(url: url,
                                             resolvingAgainstBaseURL: false)
        else { return nil }
        switch url.scheme?.lowercased() {
        case "https": components.scheme = httpsScheme
        case "http": components.scheme = httpScheme
        default: return nil
        }
        return components.url
    }

    private static func originalURL(for url: URL) -> URL? {
        guard var components = URLComponents(url: url,
                                             resolvingAgainstBaseURL: false)
        else { return nil }
        switch url.scheme?.lowercased() {
        case httpsScheme: components.scheme = "https"
        case httpScheme: components.scheme = "http"
        default: return nil
        }
        return components.url
    }

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource loadingRequest: AVAssetResourceLoadingRequest
    ) -> Bool {
        lock.lock()
        let isInvalidated = invalidated
        lock.unlock()
        guard !isInvalidated,
              let customURL = loadingRequest.request.url,
              let url = Self.originalURL(for: customURL) else {
            return false
        }
        var request = URLRequest(url: url, timeoutInterval: 20)
        for (key, value) in headers where !value.isEmpty {
            request.setValue(value, forHTTPHeaderField: key)
        }
        if let dataRequest = loadingRequest.dataRequest {
            let offset = dataRequest.requestedOffset
            if offset > 0 || !dataRequest.requestsAllDataToEndOfResource {
                if dataRequest.requestsAllDataToEndOfResource {
                    request.setValue("bytes=\(offset)-",
                                     forHTTPHeaderField: "Range")
                } else {
                    let end = offset + Int64(dataRequest.requestedLength) - 1
                    request.setValue("bytes=\(offset)-\(max(offset, end))",
                                     forHTTPHeaderField: "Range")
                }
            }
        }
        let context = Context(loadingRequest)
        context.isPlaylist = url.path.lowercased().hasSuffix(".m3u8")
        lock.lock()
        contexts[ObjectIdentifier(loadingRequest)] = context
        lock.unlock()
        let task = session.dataTask(with: request)
        context.task = task
        task.resume()
        return true
    }

    func resourceLoader(
        _ resourceLoader: AVAssetResourceLoader,
        didCancel loadingRequest: AVAssetResourceLoadingRequest
    ) {
        let key = ObjectIdentifier(loadingRequest)
        lock.lock()
        let context = contexts.removeValue(forKey: key)
        lock.unlock()
        context?.task?.cancel()
        context?.finished = true
    }

    private func context(for task: URLSessionTask) -> Context? {
        lock.lock()
        defer { lock.unlock() }
        return contexts.values.first { $0.task === task }
    }

    private func fail(_ context: Context, error: Error) {
        lock.lock()
        guard !context.finished else {
            lock.unlock()
            return
        }
        context.finished = true
        contexts.removeValue(
            forKey: ObjectIdentifier(context.loadingRequest))
        lock.unlock()
        context.loadingRequest.finishLoading(with: error)
    }

    private func fillContentInformation(_ context: Context,
                                        response: HTTPURLResponse,
                                        playlistLength: Int64? = nil) {
        guard let info = context.loadingRequest.contentInformationRequest
        else { return }
        let mime = response.mimeType?.lowercased() ?? ""
        if context.isPlaylist || mime.contains("mpegurl") {
            info.contentType = "public.m3u-playlist"
        } else if let uti = UTType(mimeType: mime)?.identifier {
            info.contentType = uti
        } else if response.url?.path.lowercased().hasSuffix(".mp4") == true {
            info.contentType = UTType.mpeg4Movie.identifier
        } else {
            info.contentType = UTType.data.identifier
        }
        if let playlistLength {
            info.contentLength = playlistLength
        } else if let range = response.value(
            forHTTPHeaderField: "Content-Range"),
           let total = range.split(separator: "/").last,
           let length = Int64(total) {
            info.contentLength = length
        } else if response.expectedContentLength > 0 {
            let offset = context.loadingRequest.dataRequest?
                .requestedOffset ?? 0
            info.contentLength = response.statusCode == 206
                ? offset + response.expectedContentLength
                : response.expectedContentLength
        }
        info.isByteRangeAccessSupported =
            response.statusCode == 206
            || response.value(forHTTPHeaderField: "Accept-Ranges")?
                .lowercased().contains("bytes") == true
    }

    private static func rewrittenPlaylist(_ data: Data) -> Data {
        guard let text = String(data: data, encoding: .utf8) else {
            return data
        }
        let rewritten = text
            .replacingOccurrences(of: "https://", with: "\(httpsScheme)://")
            .replacingOccurrences(of: "http://", with: "\(httpScheme)://")
        return Data(rewritten.utf8)
    }
}

extension StreamResourceLoader: URLSessionDataDelegate {
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask,
                    didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let context = context(for: dataTask),
              let http = response as? HTTPURLResponse else {
            completionHandler(.cancel)
            return
        }
        context.response = http
        if !(200...299).contains(http.statusCode) {
            let path = http.url?.path ?? ""
            NSLog("KinoX session=%llu stream HTTP %ld %@",
                  sessionId, http.statusCode, path)
            onHTTPError(http.statusCode, path)
            completionHandler(.cancel)
            fail(context, error: NSError(
                domain: "KinoXStream", code: http.statusCode,
                userInfo: [NSLocalizedDescriptionKey:
                    "HTTP \(http.statusCode)"]))
            return
        }
        if !context.isPlaylist {
            fillContentInformation(context, response: http)
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask,
                    didReceive data: Data) {
        guard let context = context(for: dataTask), !context.finished
        else { return }
        if context.isPlaylist {
            context.playlistData.append(data)
        } else {
            context.loadingRequest.dataRequest?.respond(with: data)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    didCompleteWithError error: Error?) {
        guard let context = context(for: task), !context.finished
        else { return }
        if let error {
            if (error as NSError).code != NSURLErrorCancelled {
                NSLog("KinoX session=%llu stream load error %ld %@",
                      sessionId, (error as NSError).code,
                      task.currentRequest?.url?.path ?? "")
            }
            fail(context, error: error)
            return
        }
        if context.isPlaylist, let response = context.response {
            let data = Self.rewrittenPlaylist(context.playlistData)
            fillContentInformation(context, response: response,
                                   playlistLength: Int64(data.count))
            context.loadingRequest.dataRequest?.respond(with: data)
        }
        lock.lock()
        context.finished = true
        contexts.removeValue(
            forKey: ObjectIdentifier(context.loadingRequest))
        lock.unlock()
        context.loadingRequest.finishLoading()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        var redirected = request
        for (key, value) in headers where !value.isEmpty {
            redirected.setValue(value, forHTTPHeaderField: key)
        }
        if let range = task.originalRequest?
            .value(forHTTPHeaderField: "Range") {
            redirected.setValue(range, forHTTPHeaderField: "Range")
        }
        completionHandler(redirected)
    }
}
