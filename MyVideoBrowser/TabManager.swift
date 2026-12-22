import UIKit
import WebKit

/// Last valid stream captured on a tab. Survives pause; cleared only
/// when the tab navigates to a different host/path.
enum StreamKind: String {
    case directMP4, hlsPlaylist, blobMSE, unknown
    static func classify(_ url: URL) -> StreamKind {
        let s = url.absoluteString.lowercased()
        if s.hasPrefix("blob:") { return .blobMSE }
        if url.path.lowercased().hasSuffix(".m3u8") { return .hlsPlaylist }
        if url.path.lowercased().hasSuffix(".mp4") { return .directMP4 }
        return .unknown
    }
}

struct CachedStream {
    let url: URL
    let headers: [String: String]
    var lastKnownTime: Double
    let capturedAt: Date
    var kind: StreamKind = .unknown
    var pageURL: String? = nil
    var frameHost: String? = nil
    /// False = candidate from sniffer; true only after reachability
    /// validation with the exact auth headers succeeded.
    var isValidated: Bool = false
}

/// One browser tab. Pure model: the `WKWebView` is created and owned by
/// `BrowserViewController` (configuration, delegates, loading) and handed
/// in here; this type never creates a web view.
@MainActor
final class BrowserTab: Identifiable, Equatable, Hashable {

    let id = UUID()
    let webView: WKWebView
    var isIncognito: Bool

    /// Snapshot taken by the browser when switching away from this tab.
    var thumbnail: UIImage?
    var lastValidStream: CachedStream?
    var suspendedURL: URL?
    var suspendedTitle: String = ""
    var isSuspended: Bool { suspendedURL != nil }
    var currentPageBaseURL: String = ""

    init(webView: WKWebView, isIncognito: Bool, thumbnail: UIImage? = nil) {
        self.webView = webView
        self.isIncognito = isIncognito
        self.thumbnail = thumbnail
    }

    /// Live page title (empty until the page provides one).
    var title: String {
        isSuspended ? suspendedTitle : (webView.title ?? "")
    }

    /// Live page URL (`nil` for a fresh tab that has not loaded yet).
    var url: URL? { suspendedURL ?? webView.url }

    nonisolated static func == (lhs: BrowserTab, rhs: BrowserTab) -> Bool {
        lhs.id == rhs.id
    }

    nonisolated func hash(into hasher: inout Hasher) {
        hasher.combine(id)
    }
}

/// Holds the tab list and the active tab. Model only: no web-view
/// creation, no loading, no view hierarchy work — `BrowserViewController`
/// attaches/detaches `tab.webView` itself.
///
/// `tabs` / `activeTab` are plain settable vars because the browser
/// already manipulates them directly (`tabs.append`, `tabs = [tab]`,
/// `activeTab = tab`, ...). The `add` / `remove` / `select` helpers are
/// the tidy path and keep `activeTab` pointing at a surviving tab.
/// Either way the callbacks fire via `didSet`.
@MainActor
final class TabManager {

    static let shared = TabManager()

    var tabs: [BrowserTab] = [] {
        didSet { onTabsChanged?() }
    }

    var activeTab: BrowserTab? {
        didSet {
            if oldValue?.id != activeTab?.id {
                onActiveTabChanged?(activeTab)
            }
        }
    }

    var onTabsChanged: (() -> Void)?
    var onActiveTabChanged: ((BrowserTab?) -> Void)?

    private init() {}

    var activeIndex: Int? {
        guard let activeTab else { return nil }
        return tabs.firstIndex { $0.id == activeTab.id }
    }

    func tab(id: UUID) -> BrowserTab? {
        tabs.first { $0.id == id }
    }

    // MARK: - Mutations

    /// Appends `tab` (no-op if already present) and optionally selects it.
    @discardableResult
    func add(_ tab: BrowserTab, select: Bool = true) -> BrowserTab {
        if !tabs.contains(where: { $0.id == tab.id }) {
            tabs.append(tab)
        }
        if select {
            activeTab = tab
        }
        return tab
    }

    /// Removes `tab`. If it was active, the neighbour that slides into
    /// its index becomes active (or the last tab, or `nil` when empty).
    /// The caller still owns stopping/detaching `tab.webView`.
    func remove(_ tab: BrowserTab) {
        remove(id: tab.id)
    }

    func remove(id: UUID) {
        guard let index = tabs.firstIndex(where: { $0.id == id }) else { return }
        let wasActive = activeTab?.id == id
        tabs.remove(at: index)
        if wasActive {
            activeTab = tabs.isEmpty
                ? nil
                : tabs[min(index, tabs.count - 1)]
        }
    }

    /// Removes every tab, or only incognito ones. If the active tab is
    /// removed, the last surviving tab becomes active.
    func removeAll(incognitoOnly: Bool = false) {
        let activeRemoved = activeTab.map {
            !incognitoOnly || $0.isIncognito
        } ?? false
        tabs.removeAll { !incognitoOnly || $0.isIncognito }
        if activeRemoved {
            activeTab = tabs.last
        }
    }

    /// Selects `tab` if it is in `tabs`; returns whether it selected.
    @discardableResult
    func select(_ tab: BrowserTab) -> Bool {
        select(id: tab.id)
    }

    @discardableResult
    func select(id: UUID) -> Bool {
        guard let tab = tab(id: id) else { return false }
        activeTab = tab
        return true
    }
}
