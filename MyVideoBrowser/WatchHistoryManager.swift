import Foundation

struct WatchHistoryItem: Codable {
    var url: String
    var title: String
    var currentTime: Double
    var duration: Double
    var updatedAt: Date
}

/// JSON watch history in Documents, newest first, capped at 100.
/// Keyed by the film page URL (fragment stripped), never the stream URL.
final class WatchHistoryManager {
    static let shared = WatchHistoryManager()
    private let maxItems = 100
    private var items: [WatchHistoryItem] = []

    private var fileURL: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("watch_history.json")
    }

    private init() {
        load()
    }

    static func normalized(_ urlString: String) -> String {
        guard var components = URLComponents(string: urlString) else { return urlString }
        components.fragment = nil
        // Canonicalize to the mobile host so one video never keeps two
        // history rows (www/m YouTube, www/web/m Facebook).
        switch components.host?.lowercased() {
        case "www.youtube.com":
            components.host = "m.youtube.com"
        case "www.facebook.com", "web.facebook.com":
            components.host = "m.facebook.com"
        default:
            break
        }
        return components.string ?? urlString
    }

    func save(url: String, title: String?, currentTime: Double, duration: Double) {
        guard duration > 30, currentTime >= 5,
              currentTime.isFinite, duration.isFinite else { return }
        let key = Self.normalized(url)
        guard !key.isEmpty else { return }
        // Near the end: store 0 so the next open starts over.
        let storedTime = currentTime >= duration * 0.95 ? 0 : currentTime
        let cleanTitle = title?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let item = WatchHistoryItem(
            url: key,
            title: cleanTitle.isEmpty ? (URL(string: key)?.host ?? key) : cleanTitle,
            currentTime: storedTime,
            duration: duration,
            updatedAt: Date()
        )
        items.removeAll { $0.url == key }
        items.insert(item, at: 0)
        if items.count > maxItems {
            items = Array(items.prefix(maxItems))
        }
        persist()
    }

    func item(for url: String) -> WatchHistoryItem? {
        let key = Self.normalized(url)
        return items.first { $0.url == key }
    }

    func allItems() -> [WatchHistoryItem] {
        items
    }

    func delete(url: String) {
        let key = Self.normalized(url)
        items.removeAll { $0.url == key }
        persist()
    }

    func clearAll() {
        items = []
        persist()
    }

    /// Removes entries updated at/after `date` (privacy range clear).
    func clear(since date: Date) {
        items.removeAll { $0.updatedAt >= date }
        persist()
    }

    private func load() {
        guard let data = try? Data(contentsOf: fileURL),
              let decoded = try? JSONDecoder().decode([WatchHistoryItem].self, from: data)
        else { return }
        // Merge duplicates already on disk (e.g. m./www. YouTube rows
        // saved before normalization): keep the newest row per key.
        var seen = Set<String>()
        items = decoded
            .map { item -> WatchHistoryItem in
                var copy = item
                copy.url = Self.normalized(item.url)
                return copy
            }
            .sorted { $0.updatedAt > $1.updatedAt }
            .filter { seen.insert($0.url).inserted }
    }

    private func persist() {
        guard let data = try? JSONEncoder().encode(items) else { return }
        try? data.write(to: fileURL, options: .atomic)
    }
}
