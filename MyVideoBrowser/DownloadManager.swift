import AVFoundation
import Foundation

/// One offline download. Persisted as JSON in UserDefaults; live progress
/// is NOT stored here — it lives in `DownloadManager.progress` at runtime.
///
/// - Plain files (mp4/mov/...): moved into `Documents/KinoXDownloads/`
///   and `localPath` is the file name relative to that folder.
/// - HLS (`.m3u8`): downloaded with `AVAssetDownloadURLSession`. The
///   system owns the downloaded `.movpkg` location — it must NOT be
///   moved — so `bookmarkData` is the durable reference and `localPath`
///   only holds a Documents-relative path when the location happens to
///   live under Documents (usually it does not, hence the bookmark).
struct DownloadItem: Codable, Identifiable, Equatable {
    let id: UUID
    var title: String
    let urlString: String
    var localPath: String?
    let isHLS: Bool
    var date: Date
    var sizeBytes: Int64
    var bookmarkData: Data?

    var url: URL? { URL(string: urlString) }

    /// True once the download finished and a local file was recorded.
    var isCompleted: Bool { localPath != nil || bookmarkData != nil }
}

/// Offline downloads: HLS via `AVAssetDownloadURLSession`, plain files
/// via a background `URLSessionDownloadTask`. Both sessions are
/// background sessions, so downloads continue while the app is
/// backgrounded and reconnect after a relaunch (tasks are matched back
/// to items through `taskDescription` = item UUID).
///
/// For full background-relaunch delivery, `AppDelegate` should forward
/// `application(_:handleEventsForBackgroundURLSession:completionHandler:)`
/// to `handleBackgroundEvents(identifier:completionHandler:)`, and touch
/// `DownloadManager.shared` early at launch so the sessions reconnect.
/// Without that, downloads still run while the app is alive/backgrounded
/// and their results are picked up on the next launch.
///
/// All public API is `@MainActor`; delegate callbacks hop to the main
/// actor before mutating state (the one synchronous exception is moving
/// a finished plain file out of its temporary location, which must
/// happen before the delegate method returns).
@MainActor
final class DownloadManager: NSObject {

    static let shared = DownloadManager()

    static let fileSessionIdentifier = "com.phuc.myvideobrowser.file-downloads"
    static let hlsSessionIdentifier = "com.phuc.myvideobrowser.hls-downloads"

    private let defaults = UserDefaults.standard
    private let storageKey = "kinox_downloads"

    /// Newest first.
    private(set) var items: [DownloadItem] = []

    /// Live progress 0...1 by item id. Presence means "downloading";
    /// a completed item has `localPath`/`bookmarkData` and no entry
    /// here, and an item with neither is failed/interrupted (retry by
    /// calling `start` again with the same URL).
    private(set) var progress: [UUID: Double] = [:]

    /// Called on the main actor after any items/progress change.
    /// Single slot: the last subscriber wins.
    var onChange: (() -> Void)?

    private var tasks: [UUID: URLSessionTask] = [:]
    private var backgroundCompletionHandlers: [String: () -> Void] = [:]

    private var fileSession: URLSession!
    private var hlsSession: AVAssetDownloadURLSession!

    private override init() {
        super.init()
        Self.ensureDownloadsDirectory()
        load()
        pruneMissingFiles()

        let fileConfig = URLSessionConfiguration.background(
            withIdentifier: Self.fileSessionIdentifier
        )
        fileConfig.sessionSendsLaunchEvents = true
        fileConfig.isDiscretionary = false
        fileSession = URLSession(
            configuration: fileConfig, delegate: self, delegateQueue: nil
        )

        let hlsConfig = URLSessionConfiguration.background(
            withIdentifier: Self.hlsSessionIdentifier
        )
        hlsConfig.sessionSendsLaunchEvents = true
        hlsConfig.isDiscretionary = false
        hlsSession = AVAssetDownloadURLSession(
            configuration: hlsConfig,
            assetDownloadDelegate: self,
            delegateQueue: nil
        )

        restoreActiveTasks()
    }

    // MARK: - Paths

    nonisolated static var downloadsDirectory: URL {
        let documents = FileManager.default.urls(
            for: .documentDirectory, in: .userDomainMask
        )[0]
        return documents.appendingPathComponent(
            "KinoXDownloads", isDirectory: true
        )
    }

    nonisolated static func ensureDownloadsDirectory() {
        try? FileManager.default.createDirectory(
            at: downloadsDirectory, withIntermediateDirectories: true
        )
    }

    // MARK: - Public API

    /// Starts (or resumes tracking) a download. `headers` should carry
    /// the same `Referer` / `User-Agent` / `Cookie` / `Origin` set the
    /// player used, or most CDNs answer 403.
    ///
    /// Starting the same URL again while it is downloading or already
    /// downloaded returns the existing item instead of duplicating it;
    /// starting it again after a failure retries that same item.
    @discardableResult
    func start(
        title: String?,
        url: URL,
        headers: [String: String] = [:]
    ) -> DownloadItem {
        let cleanTitle = (title?.isEmpty == false) ? title! : "Phim KinoX"
        let isHLS = Self.isHLS(url)

        var item: DownloadItem
        if let existingIndex = items.firstIndex(where: {
            $0.urlString == url.absoluteString
        }) {
            let existing = items[existingIndex]
            if existing.isCompleted || progress[existing.id] != nil {
                return existing
            }
            // Failed/interrupted: reset and retry the same item.
            item = existing
            item.title = cleanTitle
            item.date = Date()
            item.localPath = nil
            item.bookmarkData = nil
            item.sizeBytes = 0
            items.remove(at: existingIndex)
            items.insert(item, at: 0)
        } else {
            item = DownloadItem(
                id: UUID(),
                title: cleanTitle,
                urlString: url.absoluteString,
                localPath: nil,
                isHLS: isHLS,
                date: Date(),
                sizeBytes: 0,
                bookmarkData: nil
            )
            items.insert(item, at: 0)
        }

        let cleanHeaders = headers.filter { !$0.value.isEmpty }
        let task: URLSessionTask?
        if isHLS {
            var options: [String: Any] = [:]
            if !cleanHeaders.isEmpty {
                options["AVURLAssetHTTPHeaderFieldsKey"] = cleanHeaders
            }
            let asset = AVURLAsset(url: url, options: options)
            task = hlsSession.makeAssetDownloadTask(
                asset: asset,
                assetTitle: cleanTitle,
                assetArtworkData: nil,
                options: nil
            )
        } else {
            var request = URLRequest(url: url)
            for (field, value) in cleanHeaders {
                request.setValue(value, forHTTPHeaderField: field)
            }
            if cleanHeaders.keys.contains(where: {
                $0.caseInsensitiveCompare("Cookie") == .orderedSame
            }) {
                // Keep the caller's Cookie header authoritative.
                request.httpShouldHandleCookies = false
            }
            task = fileSession.downloadTask(with: request)
        }

        guard let task else {
            // Could not even create the task: leave the item as failed.
            persist()
            onChange?()
            return item
        }

        task.taskDescription = item.id.uuidString
        tasks[item.id] = task
        progress[item.id] = 0
        persist()
        onChange?()
        task.resume()
        return item
    }

    /// Cancels the in-flight task, if any. The item stays in the list
    /// as failed/interrupted and can be retried via `start`.
    func cancel(_ item: DownloadItem) {
        tasks[item.id]?.cancel()
        tasks[item.id] = nil
        progress[item.id] = nil
        onChange?()
    }

    /// Cancels any in-flight task, deletes the local file (including a
    /// bookmark-resolved HLS package) and removes the item.
    func delete(_ item: DownloadItem) {
        tasks[item.id]?.cancel()
        tasks[item.id] = nil
        progress[item.id] = nil

        if let localURL = localURL(for: item) {
            try? FileManager.default.removeItem(at: localURL)
        }
        if let localPath = item.localPath {
            let path = Self.downloadsDirectory
                .appendingPathComponent(localPath)
            try? FileManager.default.removeItem(at: path)
        }

        items.removeAll { $0.id == item.id }
        persist()
        onChange?()
    }

    func isDownloading(_ item: DownloadItem) -> Bool {
        progress[item.id] != nil
    }

    /// Playable local file for a completed item, or `nil` while it is
    /// still downloading / failed / the file has gone missing.
    /// HLS items resolve through their bookmark (refreshing it if the
    /// system reports it stale); plain files resolve under
    /// `Documents/KinoXDownloads/`.
    func localURL(for item: DownloadItem) -> URL? {
        if item.isHLS, let bookmarkData = item.bookmarkData {
            var isStale = false
            if let resolved = try? URL(
                resolvingBookmarkData: bookmarkData,
                options: [],
                relativeTo: nil,
                bookmarkDataIsStale: &isStale
            ), FileManager.default.fileExists(atPath: resolved.path) {
                if isStale,
                   let fresh = try? resolved.bookmarkData(),
                   let index = items.firstIndex(where: { $0.id == item.id }) {
                    items[index].bookmarkData = fresh
                    persist()
                }
                return resolved
            }
        }
        guard let localPath = item.localPath else { return nil }
        // Plain files store a name relative to KinoXDownloads; an HLS
        // location under Documents stores a Documents-relative path.
        let inDownloads = Self.downloadsDirectory
            .appendingPathComponent(localPath)
        if FileManager.default.fileExists(atPath: inDownloads.path) {
            return inDownloads
        }
        let documents = FileManager.default.urls(
            for: .documentDirectory, in: .userDomainMask
        )[0]
        let inDocuments = documents.appendingPathComponent(localPath)
        return FileManager.default.fileExists(atPath: inDocuments.path)
            ? inDocuments
            : nil
    }

    /// Convenience spelling of `localURL(for:)`.
    func localURL(_ item: DownloadItem) -> URL? {
        localURL(for: item)
    }

    /// Forward from
    /// `application(_:handleEventsForBackgroundURLSession:completionHandler:)`.
    /// The handler is called once the matching session has delivered
    /// all of its pending delegate events.
    func handleBackgroundEvents(
        identifier: String,
        completionHandler: @escaping () -> Void
    ) {
        backgroundCompletionHandlers[identifier] = completionHandler
        // Sessions already exist from init; touching them here makes
        // the reconnect explicit if shared was just created for this.
        _ = fileSession
        _ = hlsSession
    }

    // MARK: - Persistence

    private func load() {
        guard let data = defaults.data(forKey: storageKey),
              let decoded = try? JSONDecoder().decode(
                [DownloadItem].self, from: data
              )
        else { return }
        items = decoded
    }

    private func persist() {
        if let data = try? JSONEncoder().encode(items) {
            defaults.set(data, forKey: storageKey)
        }
    }

    /// A plain-file item whose file vanished (e.g. user cleared the
    /// container) becomes retryable instead of a dead "completed" row.
    /// HLS bookmarks are left alone; `localURL(for:)` validates them.
    private func pruneMissingFiles() {
        var changed = false
        for index in items.indices where !items[index].isHLS {
            guard let localPath = items[index].localPath else { continue }
            let url = Self.downloadsDirectory
                .appendingPathComponent(localPath)
            if !FileManager.default.fileExists(atPath: url.path) {
                items[index].localPath = nil
                items[index].sizeBytes = 0
                changed = true
            }
        }
        if changed { persist() }
    }

    // MARK: - Reconnecting background tasks after relaunch

    private func restoreActiveTasks() {
        for session in [fileSession as URLSession, hlsSession as URLSession] {
            session.getAllTasks { [weak self] sessionTasks in
                let active: [(UUID, Double)] = sessionTasks.compactMap { task in
                    guard let description = task.taskDescription,
                          let id = UUID(uuidString: description),
                          task.state == .running || task.state == .suspended
                    else { return nil }
                    return (id, task.progress.fractionCompleted)
                }
                guard !active.isEmpty else { return }
                Task { @MainActor in
                    guard let self else { return }
                    var changed = false
                    for (id, fraction) in active
                    where self.items.contains(where: {
                        $0.id == id && !$0.isCompleted
                    }) {
                        self.progress[id] = min(max(fraction, 0), 1)
                        changed = true
                    }
                    if changed { self.onChange?() }
                }
            }
        }
    }

    // MARK: - Delegate state updates (main actor)

    private func updateProgress(id: UUID, fraction: Double) {
        guard items.contains(where: { $0.id == id && !$0.isCompleted })
        else { return }
        let clamped = min(max(fraction, 0), 1)
        if let existing = progress[id],
           abs(existing - clamped) < 0.01, clamped < 1 {
            return
        }
        progress[id] = clamped
        onChange?()
    }

    private func finishFileDownload(
        id: UUID, localPath: String, sizeBytes: Int64
    ) {
        guard let index = items.firstIndex(where: { $0.id == id }) else {
            // Item was deleted while downloading: drop the file too.
            let url = Self.downloadsDirectory
                .appendingPathComponent(localPath)
            try? FileManager.default.removeItem(at: url)
            return
        }
        items[index].localPath = localPath
        items[index].sizeBytes = sizeBytes
        progress[id] = 1
        persist()
        onChange?()
    }

    private func finishHLSDownload(
        id: UUID,
        location: URL,
        localPath: String?,
        bookmarkData: Data?,
        sizeBytes: Int64
    ) {
        guard let index = items.firstIndex(where: { $0.id == id }) else {
            try? FileManager.default.removeItem(at: location)
            return
        }
        items[index].localPath = localPath
        items[index].bookmarkData = bookmarkData
        items[index].sizeBytes = sizeBytes
        progress[id] = 1
        persist()
        onChange?()
    }

    private func taskCompleted(id: UUID) {
        tasks[id] = nil
        progress[id] = nil
        onChange?()
    }

    private func backgroundEventsFinished(identifier: String) {
        backgroundCompletionHandlers.removeValue(forKey: identifier)?()
    }

    // MARK: - Helpers (nonisolated: used from delegate queues)

    nonisolated static func isHLS(_ url: URL) -> Bool {
        url.path.lowercased().contains(".m3u8")
    }

    nonisolated static func fileExtension(for url: URL?) -> String {
        let allowed: Set<String> = ["mp4", "mov", "m4v", "mkv", "webm"]
        let ext = url?.pathExtension.lowercased() ?? ""
        return allowed.contains(ext) ? ext : "mp4"
    }

    nonisolated static func itemID(from task: URLSessionTask) -> UUID? {
        guard let description = task.taskDescription else { return nil }
        return UUID(uuidString: description)
    }

    nonisolated static func fileSize(at url: URL) -> Int64 {
        let attributes = try? FileManager.default.attributesOfItem(
            atPath: url.path
        )
        return (attributes?[.size] as? NSNumber)?.int64Value ?? 0
    }

    /// Recursive size for an HLS `.movpkg` package directory.
    nonisolated static func directorySize(at url: URL) -> Int64 {
        guard let enumerator = FileManager.default.enumerator(
            at: url,
            includingPropertiesForKeys: [.totalFileAllocatedSizeKey],
            options: []
        ) else {
            return fileSize(at: url)
        }
        var total: Int64 = 0
        for case let fileURL as URL in enumerator {
            let values = try? fileURL.resourceValues(
                forKeys: [.totalFileAllocatedSizeKey]
            )
            total += Int64(values?.totalFileAllocatedSize ?? 0)
        }
        return total
    }
}

// MARK: - Download delegates
//
// One extension declares both conformances: URLSessionDownloadDelegate
// and AVAssetDownloadDelegate both refine URLSessionTaskDelegate, so
// declaring the parent protocols in separate extensions would be a
// redundant-conformance error. The inherited task/session delegate
// methods live at the bottom of this same extension.

extension DownloadManager: URLSessionDownloadDelegate, AVAssetDownloadDelegate {

    // MARK: Plain-file downloads

    nonisolated func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didFinishDownloadingTo location: URL
    ) {
        guard let id = Self.itemID(from: downloadTask) else { return }
        // The temporary file is deleted when this method returns, so
        // the move happens synchronously here on the delegate queue.
        let ext = Self.fileExtension(
            for: downloadTask.originalRequest?.url
        )
        let fileName = "\(id.uuidString).\(ext)"
        let destination = Self.downloadsDirectory
            .appendingPathComponent(fileName)
        Self.ensureDownloadsDirectory()
        try? FileManager.default.removeItem(at: destination)
        do {
            try FileManager.default.moveItem(at: location, to: destination)
        } catch {
            Task { @MainActor in self.taskCompleted(id: id) }
            return
        }
        let size = Self.fileSize(at: destination)
        Task { @MainActor in
            self.finishFileDownload(
                id: id, localPath: fileName, sizeBytes: size
            )
        }
    }

    nonisolated func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        guard totalBytesExpectedToWrite > 0,
              let id = Self.itemID(from: downloadTask)
        else { return }
        let fraction = Double(totalBytesWritten)
            / Double(totalBytesExpectedToWrite)
        Task { @MainActor in
            self.updateProgress(id: id, fraction: fraction)
        }
    }

    // MARK: HLS downloads

    nonisolated func urlSession(
        _ session: URLSession,
        assetDownloadTask: AVAssetDownloadTask,
        didLoad timeRange: CMTimeRange,
        totalTimeRangesLoaded loadedTimeRanges: [NSValue],
        timeRangeExpectedToLoad: CMTimeRange
    ) {
        guard let id = Self.itemID(from: assetDownloadTask) else { return }
        let expected = CMTimeGetSeconds(timeRangeExpectedToLoad.duration)
        guard expected.isFinite, expected > 0 else { return }
        let loaded = loadedTimeRanges.reduce(0.0) { sum, value in
            let seconds = CMTimeGetSeconds(value.cmTimeRangeValue.duration)
            return sum + (seconds.isFinite ? max(0, seconds) : 0)
        }
        let fraction = loaded / expected
        Task { @MainActor in
            self.updateProgress(id: id, fraction: fraction)
        }
    }

    nonisolated func urlSession(
        _ session: URLSession,
        assetDownloadTask: AVAssetDownloadTask,
        didFinishDownloadingTo location: URL
    ) {
        guard let id = Self.itemID(from: assetDownloadTask) else { return }
        // Do NOT move the asset: AVFoundation manages this location.
        // The bookmark is the durable reference across relaunches.
        let bookmark = try? location.bookmarkData(
            options: [], includingResourceValuesForKeys: nil, relativeTo: nil
        )
        let documents = FileManager.default.urls(
            for: .documentDirectory, in: .userDomainMask
        )[0]
        var relativePath: String?
        if location.path.hasPrefix(documents.path + "/") {
            relativePath = String(
                location.path.dropFirst(documents.path.count + 1)
            )
        }
        let size = Self.directorySize(at: location)
        Task { @MainActor in
            self.finishHLSDownload(
                id: id,
                location: location,
                localPath: relativePath,
                bookmarkData: bookmark,
                sizeBytes: size
            )
        }
    }

    // MARK: Task completion / background events

    nonisolated func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didCompleteWithError error: Error?
    ) {
        // Success was already recorded by the didFinish callbacks;
        // an error (including cancellation) leaves the item retryable.
        guard let id = Self.itemID(from: task) else { return }
        Task { @MainActor in self.taskCompleted(id: id) }
    }

    nonisolated func urlSessionDidFinishEvents(
        forBackgroundURLSession session: URLSession
    ) {
        let identifier = session.configuration.identifier ?? ""
        Task { @MainActor in
            self.backgroundEventsFinished(identifier: identifier)
        }
    }
}
