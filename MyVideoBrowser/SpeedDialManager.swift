import Foundation

struct SpeedDialItem: Codable, Equatable {
    let id: UUID
    var title: String
    var url: String
}

/// Speed-dial shortcuts persisted as JSON in UserDefaults.
final class SpeedDialManager {

    static let shared = SpeedDialManager()

    private let defaults = UserDefaults.standard
    private let storageKey = "pref_speed_dial_items"
    private(set) var items: [SpeedDialItem] = []

    private init() {
        load()
    }

    func add(title: String, url: String) {
        items.append(SpeedDialItem(id: UUID(), title: title, url: url))
        persist()
    }

    func update(_ item: SpeedDialItem) {
        guard let index = items.firstIndex(where: { $0.id == item.id }) else { return }
        items[index] = item
        persist()
    }

    func delete(id: UUID) {
        items.removeAll { $0.id == id }
        persist()
    }

    private func load() {
        if let data = defaults.data(forKey: storageKey),
           let decoded = try? JSONDecoder().decode([SpeedDialItem].self, from: data) {
            items = decoded
            return
        }
        items = [
            SpeedDialItem(id: UUID(), title: "YouTube", url: "https://m.youtube.com"),
            SpeedDialItem(id: UUID(), title: "Google", url: "https://www.google.com"),
            SpeedDialItem(id: UUID(), title: "Facebook", url: "https://m.facebook.com")
        ]
        persist()
    }

    private func persist() {
        if let data = try? JSONEncoder().encode(items) {
            defaults.set(data, forKey: storageKey)
        }
    }
}
