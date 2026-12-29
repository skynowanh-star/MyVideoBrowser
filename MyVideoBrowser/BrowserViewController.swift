import AVFoundation
import UIKit
import WebKit

/// Forwards script messages without retaining the view controller.
private final class WeakScriptMessageHandler: NSObject, WKScriptMessageHandler {
    weak var delegate: WKScriptMessageHandler?

    init(delegate: WKScriptMessageHandler) {
        self.delegate = delegate
    }

    func userContentController(
        _ userContentController: WKUserContentController,
        didReceive message: WKScriptMessage
    ) {
        delegate?.userContentController(userContentController, didReceive: message)
    }
}

final class BrowserViewController: UIViewController {

    private static let homeURL = URL(string: "https://www.google.com")!

    /// Address bar container (transparent; holds the floating pill).
    private let addressContainer = UIView()
    /// Bottom floating navigation capsule. This outer container owns
    /// the shadow and does not clip; GlassBackdropView is only its
    /// backdrop and foreground controls sit above the glass.
    private let navToolbar = UIView()
    private let navGlassBackdrop = GlassBackdropView()
    private let urlGlassBackdrop = GlassBackdropView()
    private let urlPill = UIView()
    private let searchIcon = UIImageView()
    private let pinButton = UIButton(type: .system)
    private let reloadButton = UIButton(type: .system)
    private let suggestionPanel = UIVisualEffectView(
        effect: UIBlurEffect(style: .systemUltraThinMaterial)
    )
    private let suggestionStack = UIStackView()
    private var suggestionURLs: [String] = []
    private let navigationStack = UIStackView()
    private let backButton = UIButton(type: .system)
    private let forwardButton = UIButton(type: .system)
    private let homeButton = UIButton(type: .system)
    private let tabsButton = UIButton(type: .system)
    private let tabCountView = UIView()
    private let tabCountLabel = UILabel()
    private let menuButton = UIButton(type: .system)
    private var utilityMenuItems: [BrowserUtilityMenuItem] = []
    private var glassUtilityMenu: BrowserGlassMenuView?
    private var autoHideBeforeMenu = false
    private let bypassDot = UIView()
    private var pinWidthConstraint: NSLayoutConstraint?
    private var reloadWidthConstraint: NSLayoutConstraint?
    private let webContainer = UIView()
    private var nextEpisodeURL: URL?
    private let urlTextField = UITextField()
    private let progressView = UIProgressView(progressViewStyle: .bar)
    private let floatingPlayerButton = UIButton(type: .system)
    private let overlayView = VideoOverlayView()
    private let speedDialView = SpeedDialView()

    private var webView: WKWebView!
    private var progressObservation: NSKeyValueObservation?
    private var topModeConstraints: [NSLayoutConstraint] = []
    private var bottomModeConstraints: [NSLayoutConstraint] = []
    private var theaterConstraints: [NSLayoutConstraint] = []
    private var toastHideTask: DispatchWorkItem?
    private var lastAutoFallbackURL: String?
    private let blockedBanner = UIVisualEffectView(
        effect: UIBlurEffect(style: .systemUltraThinMaterial)
    )
    private let blockedBannerLabel = UILabel()
    private let blockedBannerButton = UIButton(type: .system)
    private var blockedBannerHideTask: DispatchWorkItem?

    // MARK: Video state reported by the injected script

    /// Frame that owns the active `<video>`. On film sites this is a
    /// cross-origin player iframe, NOT the main frame — every control
    /// command must be evaluated in this frame or it silently does nothing.
    private var activeVideoFrame: WKFrameInfo?

    /// One sniffed source on the current tab. Several can coexist on
    /// multi-video pages; selection is by score, never DOM order.
    struct DetectedVideo {
        var url: URL
        var title: String
        var duration: Double
        var isHLS: Bool
        var headers: [String: String]
        var timestamp: Date
        var score: Double
        var isLastPlayed: Bool
        var isPlaying: Bool
        var priority: Int
        var frame: WKFrameInfo?
    }
    private var detectedVideos: [DetectedVideo] = []
    private var manualSelectedVideoURL: URL?
    private var suppressFloatingTapUntil: Date?
    private var detectedStreamURL: URL?
    /// Priority of detectedStreamURL: 1 currentSrc, 2 XHR/fetch,
    /// 3 performance entries. Lower number wins; overwrite only when
    /// the new priority is <= the current one.
    private var detectedStreamPriority = Int.max
    /// document.referrer of the video frame (usually the parent film page).
    private var streamReferrer: String?
    /// window.location.href of the frame that owns the video (the player
    /// iframe URL). Preferred as the primary Referer for the CDN.
    private var streamFrameURL: String?
    /// window.location.origin of the video frame, sent as Origin header.
    private var streamFrameOrigin: String?
    private var streamUserAgent: String?
    private var lastCurrentTime: Double = 0
    private var lastDuration: Double = 0
    private var lastRate: Double = 1
    private var hasDetectedVideo = false
    private var isVideoPlaying = false {
        didSet { barsController?.setVideoPlayingMode(isVideoPlaying) }
    }
    private var barsController: FloatingBrowserBarsController?
    private var isTheaterActive = false
    private var isNativePlayerPresented = false {
        didSet {
            barsController?.setVideoPlayingMode(
                isNativePlayerPresented || isVideoPlaying
            )
        }
    }
    private var lastAutoOpenAt: Date?
    /// "Phát mồi": user tapped Trình phát/PiP before any source was
    /// captured. We prime web playback (KINOX_PRIME_PLAY) and open
    /// the player as soon as a valid stream/video reports back,
    /// instead of forcing a manual Play tap on the web page first.
    private var pendingPrimeOpen = false
    private var didRetryAfterDisablingBypass = false
    private var pendingPrimePiP = false
    private var primeTimeoutTask: DispatchWorkItem?
    /// Stream hosts whose native playback already failed (e.g. -12642).
    /// Reopening one only toasts instead of flashing a black player or
    /// automatically deforming the page into Theater.
    private var failedNativeHosts: Set<String> = []
    /// Monotonic playback session. Incremented on every open attempt,
    /// navigation and player close; async callbacks (cookie/UA/
    /// validation/KVO via NativePlayer) from an older session are
    /// dropped instead of acting on the new one.
    private var playbackSessionId: UInt64 = 0
    private var streamValidationTask: URLSessionDataTask?
    @discardableResult
    private func nextPlaybackSession() -> UInt64 {
        playbackSessionId &+= 1
        streamValidationTask?.cancel()
        streamValidationTask = nil
        return playbackSessionId
    }
    private var lastHistorySaveTime: CFTimeInterval = 0
    private var didResumeCurrentSession = false
    /// One-tap history reopen: after loading a history URL, the first
    /// real video detection auto-opens the player and resumes.
    private var shouldAutoPlayFromHistory = false
    private var autoPlayTimeoutTask: DispatchWorkItem?
    private var antiAdblockTask: DispatchWorkItem?
    private var antiAdblockPromptedHosts: Set<String> = []
    private var lastBypassProfileHost: String?
    private var autoPlayOpenTask: DispatchWorkItem?
    private let historyToast = UIVisualEffectView(
        effect: UIBlurEffect(style: .systemUltraThinMaterial)
    )
    private let historyToastLabel = UILabel()

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
        OrientationManager.lockMask
    }

    override var shouldAutorotate: Bool { true }

    override var prefersStatusBarHidden: Bool { isTheaterActive }

    override var preferredStatusBarStyle: UIStatusBarStyle {
        traitCollection.userInterfaceStyle == .dark ? .lightContent : .darkContent
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor(red: 0.04, green: 0.05, blue: 0.08, alpha: 1)
        configureAudioSession()
        setupWebView()
        setupGlassBrowserUI()
        setupHistoryToast()
        setupFloatingButton()
        setupSpeedDial()
        setupOverlay()
        layoutViews()
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(appWillResignActive),
            name: UIApplication.willResignActiveNotification,
            object: nil
        )
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(appWillEnterForeground),
            name: UIApplication.willEnterForegroundNotification,
            object: nil
        )
        updateShieldButton()
        if BypassManager.shared.mode != .off {
            Task { await BypassManager.shared.apply(to: webView.configuration.websiteDataStore) }
        }
        // Home screen is the speed dial, not a web page. A restored
        // session tab loads its page instead.
        if webView.url == nil { showSpeedDial() } else { hideSpeedDial() }
    }

    override func traitCollectionDidChange(_ previousTraitCollection: UITraitCollection?) {
        super.traitCollectionDidChange(previousTraitCollection)
        urlPill.layer.borderColor = UIColor.clear.cgColor
        suggestionPanel.layer.borderColor = ThemeManager.cardBorder.cgColor
        blockedBanner.layer.borderColor = ThemeManager.cardBorder.cgColor
        historyToast.layer.borderColor = ThemeManager.cardBorder.cgColor
        updateTabsButton()
        setNeedsStatusBarAppearanceUpdate()
    }

    deinit {
        progressObservation?.invalidate()
        NotificationCenter.default.removeObserver(self)
    }

    @objc private func appWillResignActive() {
        dismissGlassUtilityMenu()
        saveHistoryNow()
        TabManager.shared.saveSession(
            activeScrollY: Double(webView.scrollView.contentOffset.y))
    }

    @objc private func appWillEnterForeground() {
        BypassManager.shared.restartDPIOnForeground(
            dataStore: webView.configuration.websiteDataStore
        )
    }

    // MARK: - Watch history

    /// Saves the current web-video position under the film page URL.
    private var isIncognito: Bool { TabManager.shared.activeTab?.isIncognito == true }

    private func saveHistoryNow() {
        // While the native player is up it owns history saving; the web
        // video is paused at a stale position and must not overwrite it.
        guard !isNativePlayerPresented, !isIncognito,
              let pageURL = webView?.url?.absoluteString else { return }
        lastHistorySaveTime = CACurrentMediaTime()
        WatchHistoryManager.shared.save(
            url: pageURL,
            title: webView.title,
            currentTime: lastCurrentTime,
            duration: lastDuration
        )
    }

    private func saveHistoryThrottled() {
        let now = CACurrentMediaTime()
        guard now - lastHistorySaveTime >= 5 else { return }
        saveHistoryNow()
    }

    /// Saved resume position for the current page, or nil. Only resumes
    /// forward: if the web video is already at/past the saved spot the
    /// user is not pulled backwards.
    private func resumePosition() -> Double? {
        guard !didResumeCurrentSession,
              let pageURL = webView.url?.absoluteString,
              let item = WatchHistoryManager.shared.item(for: pageURL)
        else { return nil }
        let duration = lastDuration > 30 ? lastDuration : item.duration
        guard item.currentTime >= 10,
              item.currentTime < duration - 15,
              item.currentTime > lastCurrentTime + 5
        else { return nil }
        return item.currentTime
    }

    // MARK: - Setup

    private func configureAudioSession() {
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .moviePlayback, options: [])
            try session.setActive(true)
        } catch {
            NSLog("MyVideoBrowser: AVAudioSession setup failed: %@", error.localizedDescription)
        }
    }

    private func makeWebView(incognito: Bool) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.allowsInlineMediaPlayback = true
        configuration.allowsPictureInPictureMediaPlayback = true
        configuration.mediaTypesRequiringUserActionForPlayback = []
        configuration.allowsAirPlayForMediaPlayback = true
        configuration.preferences.isElementFullscreenEnabled = true
        configuration.defaultWebpagePreferences.allowsContentJavaScript = true
        configuration.upgradeKnownHostsToHTTPS = true
        configuration.websiteDataStore = incognito
            ? .nonPersistent() : .default()
        let userContentController = WKUserContentController()
        let userScript = WKUserScript(
            source: VideoBridgeScript.source,
            injectionTime: .atDocumentStart,
            forMainFrameOnly: false
        )
        userContentController.addUserScript(userScript)
        userContentController.addUserScript(WKUserScript(
            source: VideoBridgeScript.frameKickerSource,
            injectionTime: .atDocumentEnd,
            forMainFrameOnly: false
        ))
        userContentController.addUserScript(WKUserScript(
            source: VideoBridgeScript.stickyPlayerSource,
            injectionTime: .atDocumentEnd,
            forMainFrameOnly: true
        ))
        userContentController.add(WeakScriptMessageHandler(delegate: self), name: "videoBridge")
        userContentController.add(
            WeakScriptMessageHandler(delegate: self), name: "kinoxPlayerAction"
        )
        configuration.userContentController = userContentController
        AdBlockManager.shared.apply(to: userContentController)
        let webView = WKWebView(frame: .zero, configuration: configuration)
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = true
        webView.translatesAutoresizingMaskIntoConstraints = false
        if UserDefaults.standard.bool(forKey: "pref_desktop_site") {
            webView.customUserAgent = Self.desktopUserAgent
        }
        return webView
    }

    static let desktopUserAgent =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15"

    private func setupWebView() {
        webContainer.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(webContainer)
        let session = TabManager.shared.loadSession()
        guard !session.tabs.isEmpty else {
            let tab = BrowserTab(
                webView: makeWebView(incognito: false), isIncognito: false)
            TabManager.shared.tabs = [tab]
            TabManager.shared.activeTab = tab
            attachWebView(tab.webView)
            return
        }
        // Restore saved tabs suspended; only the active one loads.
        // Sniffer state starts reset (nextPlaybackSession on load),
        // so no stale callback from the previous run can fire.
        var restored: [BrowserTab] = []
        for saved in session.tabs.prefix(12) {
            let tab = BrowserTab(
                webView: makeWebView(incognito: false), isIncognito: false)
            tab.suspendedURL = URL(string: saved.url)
            tab.suspendedTitle = saved.title
            tab.savedScrollY = saved.scrollY
            restored.append(tab)
        }
        let active = restored.first {
            $0.suspendedURL?.absoluteString == session.activeURL
        } ?? restored[0]
        TabManager.shared.tabs = restored
        TabManager.shared.activeTab = active
        attachWebView(active.webView)
        if let url = active.suspendedURL {
            active.suspendedURL = nil
            active.webView.load(URLRequest(url: url))
        }
    }

    private func attachWebView(_ newWebView: WKWebView) {
        progressObservation?.invalidate()
        webView = newWebView
        webContainer.addSubview(newWebView)
        NSLayoutConstraint.activate([
            newWebView.topAnchor.constraint(equalTo: webContainer.topAnchor),
            newWebView.leadingAnchor.constraint(equalTo: webContainer.leadingAnchor),
            newWebView.trailingAnchor.constraint(equalTo: webContainer.trailingAnchor),
            newWebView.bottomAnchor.constraint(equalTo: webContainer.bottomAnchor)
        ])
        barsController?.attach(webView: newWebView)
        progressObservation = newWebView.observe(\.estimatedProgress, options: [.new]) { [weak self] webView, _ in
            DispatchQueue.main.async {
                guard let self, webView === self.webView else { return }
                let progress = Float(webView.estimatedProgress)
                self.progressView.setProgress(progress, animated: true)
                self.progressView.isHidden = progress >= 1.0 || progress <= 0.0
            }
        }
    }

    private func snapshotTab(_ tab: BrowserTab) {
        let config = WKSnapshotConfiguration()
        config.snapshotWidth = 320
        tab.webView.takeSnapshot(with: config) { image, _ in
            tab.thumbnail = image
        }
    }

    /// Keep at most 6 live web views. Older background tabs keep
    /// URL/title/thumbnail only and reload when selected again.
    private func suspendExcessTabs() {
        let live = TabManager.shared.tabs.filter { !$0.isSuspended }
        guard live.count > 6 else { return }
        for tab in live.dropLast(6)
        where tab.id != TabManager.shared.activeTab?.id {
            tab.suspendedURL = tab.webView.url
            tab.suspendedTitle = tab.webView.title ?? ""
            tab.webView.stopLoading()
            tab.webView.loadHTMLString("", baseURL: nil)
        }
    }

    private func switchToTab(_ tab: BrowserTab) {
        if isTheaterActive { exitTheaterFallback() }
        saveHistoryNow()
        if let current = TabManager.shared.activeTab, current.id != tab.id {
            current.savedScrollY = Double(current.webView.scrollView.contentOffset.y)
            snapshotTab(current)
            current.webView.removeFromSuperview()
        }
        TabManager.shared.activeTab = tab
        resetVideoState()
        nextEpisodeURL = nil
        attachWebView(tab.webView)
        if let suspended = tab.suspendedURL {
            tab.suspendedURL = nil
            tab.webView.load(URLRequest(url: suspended))
        }
        suspendExcessTabs()
        TabManager.shared.saveSession()
        updateTabsButton()
        updateIncognitoAppearance()
        updateNavigationButtons()
        if tab.url == nil {
            showSpeedDial()
        } else {
            hideSpeedDial()
            urlTextField.text = tab.url?.absoluteString ?? ""
        }
        if BypassManager.shared.mode != .off {
            Task { await BypassManager.shared.apply(to: tab.webView.configuration.websiteDataStore) }
        }
        applyForceDark()
    }

    private func newTab(incognito: Bool) {
        guard TabManager.shared.tabs.count < 12 else {
            showToast("Tối đa 12 tab", seconds: 1.5)
            return
        }
        let tab = BrowserTab(webView: makeWebView(incognito: incognito), isIncognito: incognito)
        TabManager.shared.tabs.append(tab)
        switchToTab(tab)
        showSpeedDial()
    }

    private func closeTab(_ tab: BrowserTab) {
        let wasActive = TabManager.shared.activeTab?.id == tab.id
        TabManager.shared.tabs.removeAll { $0.id == tab.id }
        tab.webView.stopLoading()
        tab.webView.removeFromSuperview()
        if TabManager.shared.tabs.isEmpty {
            let fresh = BrowserTab(webView: makeWebView(incognito: false), isIncognito: false)
            TabManager.shared.tabs = [fresh]
            switchToTab(fresh)
        } else if wasActive, let next = TabManager.shared.tabs.last {
            switchToTab(next)
        }
        updateTabsButton()
    }

    private func updateTabsButton() {
        tabCountLabel.text = "\(TabManager.shared.tabs.count)"
        tabCountView.layer.borderColor = UIColor.white.withAlphaComponent(0.92).cgColor
        tabCountLabel.textColor = .white
    }

    private func updateIncognitoAppearance() {
        if isIncognito {
            urlPill.layer.borderColor = UIColor(
                red: 168 / 255, green: 85 / 255, blue: 247 / 255, alpha: 1
            ).cgColor
            urlPill.layer.borderWidth = 1.2
            searchIcon.image = UIImage(systemName: "eye.slash.fill")
            searchIcon.tintColor = UIColor(
                red: 168 / 255, green: 85 / 255, blue: 247 / 255, alpha: 1
            )
        } else {
            urlPill.layer.borderColor = UIColor.clear.cgColor
            urlPill.layer.borderWidth = 0
            searchIcon.image = UIImage(systemName: "magnifyingglass")
            searchIcon.tintColor = UIColor.white.withAlphaComponent(0.72)
        }
    }

    @objc private func tabsTapped() {
        if let current = TabManager.shared.activeTab {
            snapshotTab(current)
        }
        let grid = TabGridViewController()
        grid.onSelectTab = { [weak self] tab in self?.switchToTab(tab) }
        grid.onCloseTab = { [weak self] tab in self?.closeTab(tab) }
        grid.onNewTab = { [weak self] incognito in self?.newTab(incognito: incognito) }
        let navigation = UINavigationController(rootViewController: grid)
        navigation.modalPresentationStyle = .pageSheet
        present(navigation, animated: true)
    }

    @objc private func downloadsTapped() {
        let downloads = DownloadsViewController()
        downloads.onPlay = { [weak self] item, localURL in
            guard let self else { return }
            let player = NativePlayerViewController(
                streamURL: localURL, referer: nil, origin: nil,
                userAgent: nil, cookieHeader: "",
                startTime: 0, rate: 1, title: item.title, pageURL: nil
            )
            self.isNativePlayerPresented = true
            player.onClose = { [weak self] _ in
                self?.isNativePlayerPresented = false
            }
            self.present(player, animated: true)
        }
        let navigation = UINavigationController(rootViewController: downloads)
        navigation.modalPresentationStyle = .pageSheet
        present(navigation, animated: true)
    }

    private func applyForceDark() {
        let enabled = UserDefaults.standard.bool(forKey: "pref_force_dark_web")
            && !isTheaterActive
        let script = enabled
            ? """
            (function(){var s=document.getElementById('kinox-force-dark');
            if(!s){s=document.createElement('style');s.id='kinox-force-dark';
            s.textContent='html{filter:invert(90%) hue-rotate(180deg)!important;background:#111!important}img,video,picture,iframe,canvas{filter:invert(100%) hue-rotate(180deg)!important}';
            document.documentElement.appendChild(s);}})();
            """
            : "var s=document.getElementById('kinox-force-dark');if(s)s.remove();"
        webView?.evaluateJavaScript(script, completionHandler: nil)
    }

    private func applyDesktopSite(_ enabled: Bool) {
        for tab in TabManager.shared.tabs {
            tab.webView.customUserAgent = enabled ? Self.desktopUserAgent : nil
        }
        if speedDialView.isHidden { webView.reload() }
    }

    private func scanNextEpisode() {
        let script = """
        (function(){
          var links=Array.from(document.querySelectorAll('a[href]'));
          var keys=['tập tiếp','tập sau','next','tiếp theo'];
          for(var i=0;i<links.length;i++){
            var t=(links[i].textContent||'').trim().toLowerCase();
            if(keys.some(function(k){return t.indexOf(k)>=0;})&&links[i].href.indexOf('http')===0)
              return links[i].href;
          }
          var active=document.querySelector('.active a[href],a.active[href],.current a[href],a.current[href]');
          if(active){
            var all=links.filter(function(a){return a.href.indexOf('http')===0;});
            var idx=all.indexOf(active);
            if(idx>=0&&idx+1<all.length)return all[idx+1].href;
          }
          return '';
        })()
        """
        webView.evaluateJavaScript(script) { [weak self] result, _ in
            guard let self else { return }
            if let href = result as? String, !href.isEmpty,
               let url = URL(string: href), url != self.webView.url {
                self.nextEpisodeURL = url
            } else {
                self.nextEpisodeURL = nil
            }
            self.overlayView.setNextEpisodeVisible(self.nextEpisodeURL != nil)
        }
    }

    private func openNextEpisode() {
        guard let url = nextEpisodeURL else { return }
        if isTheaterActive { exitTheaterFallback() }
        hideSpeedDial()
        resetVideoState()
        didResumeCurrentSession = false
        shouldAutoPlayFromHistory = true
        autoPlayTimeoutTask?.cancel()
        let timeout = DispatchWorkItem { [weak self] in
            self?.cancelAutoPlayFromHistory()
        }
        autoPlayTimeoutTask = timeout
        DispatchQueue.main.asyncAfter(deadline: .now() + 10, execute: timeout)
        showHistoryToast()
        webView.load(URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData))
    }

    private func setupGlassBrowserUI() {
        // Safari-style: transparent address container with one floating
        // glass pill; toolbar is edge-to-edge blur with a hairline.
        addressContainer.backgroundColor = .clear
        addressContainer.clipsToBounds = false
        addressContainer.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(addressContainer)

        navToolbar.backgroundColor = .clear
        navToolbar.clipsToBounds = false
        navToolbar.layer.shadowColor = UIColor.black.cgColor
        navToolbar.layer.shadowOpacity = 0.28
        if #available(iOS 26.0, *) { navToolbar.layer.shadowOpacity = 0 }
        navToolbar.layer.shadowRadius = 14
        navToolbar.layer.shadowOffset = CGSize(width: 0, height: 6)
        navToolbar.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(navToolbar)
        navGlassBackdrop.translatesAutoresizingMaskIntoConstraints = false
        navToolbar.insertSubview(navGlassBackdrop, at: 0)

        // Outer URL container owns shadow/no clipping; backdrop is
        // pinned behind the foreground search field and buttons.
        urlPill.backgroundColor = .clear
        urlPill.clipsToBounds = false
        urlPill.layer.cornerRadius = 22
        urlPill.layer.shadowColor = UIColor.black.cgColor
        urlPill.layer.shadowOpacity = 0.24
        if #available(iOS 26.0, *) { urlPill.layer.shadowOpacity = 0 }
        urlPill.layer.shadowRadius = 12
        urlPill.layer.shadowOffset = CGSize(width: 0, height: 5)
        urlPill.translatesAutoresizingMaskIntoConstraints = false
        addressContainer.addSubview(urlPill)
        urlGlassBackdrop.translatesAutoresizingMaskIntoConstraints = false
        urlPill.insertSubview(urlGlassBackdrop, at: 0)
        let controller = FloatingBrowserBarsController(
            hostView: view,
            addressContainer: addressContainer,
            bottomBar: navToolbar,
            backdrops: [urlGlassBackdrop, navGlassBackdrop]
        )
        controller.actions = .init(
            back: { [weak self] in self?.backTapped() },
            forward: { [weak self] in self?.forwardTapped() },
            home: { [weak self] in self?.homeTapped() },
            tabs: { [weak self] in self?.tabsTapped() },
            more: { [weak self] in self?.refreshUtilityMenu() },
            pin: { [weak self] in self?.pinTapped() },
            reload: { [weak self] in self?.reloadTapped() }
        )
        controller.onGlassModeChanged = { [weak self] mode in
            self?.glassUtilityMenu?.setMode(mode)
        }
        barsController = controller
        controller.setVideoPlayingMode(isVideoPlaying)

        searchIcon.image = UIImage(
            systemName: "magnifyingglass",
            withConfiguration: UIImage.SymbolConfiguration(pointSize: 14, weight: .medium)
        )
        searchIcon.tintColor = UIColor.white.withAlphaComponent(0.72)
        searchIcon.contentMode = .scaleAspectFit
        searchIcon.translatesAutoresizingMaskIntoConstraints = false
        urlPill.addSubview(searchIcon)
        bypassDot.layer.cornerRadius = 3
        bypassDot.isHidden = true
        bypassDot.translatesAutoresizingMaskIntoConstraints = false
        urlPill.addSubview(bypassDot)

        urlTextField.borderStyle = .none
        urlTextField.textColor = .white
        urlTextField.tintColor = ThemeManager.accent
        urlTextField.font = .systemFont(ofSize: 15)
        urlTextField.attributedPlaceholder = NSAttributedString(
            string: "Tìm kiếm hoặc nhập URL",
            attributes: [.foregroundColor: UIColor.white.withAlphaComponent(0.62)]
        )
        urlTextField.keyboardType = .URL
        urlTextField.autocapitalizationType = .none
        urlTextField.autocorrectionType = .no
        urlTextField.clearButtonMode = .never
        urlTextField.returnKeyType = .go
        urlTextField.delegate = self
        urlTextField.addTarget(
            self, action: #selector(urlTextChanged), for: .editingChanged
        )
        urlTextField.translatesAutoresizingMaskIntoConstraints = false
        urlPill.addSubview(urlTextField)

        pinButton.tintColor = UIColor.white.withAlphaComponent(0.82)
        pinButton.translatesAutoresizingMaskIntoConstraints = false
        pinButton.addTarget(self, action: #selector(pinTapped), for: .touchUpInside)
        urlPill.addSubview(pinButton)

        reloadButton.tintColor = UIColor.white.withAlphaComponent(0.82)
        reloadButton.translatesAutoresizingMaskIntoConstraints = false
        reloadButton.addTarget(self, action: #selector(reloadTapped), for: .touchUpInside)
        urlPill.addSubview(reloadButton)
        updatePillButtons()

        progressView.progressTintColor = ThemeManager.accent
        progressView.trackTintColor = .clear
        progressView.isHidden = true
        progressView.translatesAutoresizingMaskIntoConstraints = false
        urlPill.addSubview(progressView)

        configureBarButton(backButton, symbol: "chevron.left", action: #selector(backTapped))
        configureBarButton(forwardButton, symbol: "chevron.right", action: #selector(forwardTapped))
        configureBarButton(homeButton, symbol: "house", action: #selector(homeTapped))
        tabsButton.addTarget(self, action: #selector(tabsTapped), for: .touchUpInside)
        tabCountView.layer.cornerRadius = 6
        tabCountView.layer.borderWidth = 1.5
        tabCountView.layer.borderColor = UIColor.white.withAlphaComponent(0.92).cgColor
        tabCountView.isUserInteractionEnabled = false
        tabCountView.translatesAutoresizingMaskIntoConstraints = false
        tabsButton.addSubview(tabCountView)
        tabCountLabel.font = .systemFont(ofSize: 12, weight: .bold)
        tabCountLabel.textColor = .white
        tabCountLabel.textAlignment = .center
        tabCountLabel.isUserInteractionEnabled = false
        tabCountLabel.translatesAutoresizingMaskIntoConstraints = false
        tabCountView.addSubview(tabCountLabel)
        NSLayoutConstraint.activate([
            tabCountView.centerXAnchor.constraint(equalTo: tabsButton.centerXAnchor),
            tabCountView.centerYAnchor.constraint(equalTo: tabsButton.centerYAnchor),
            tabCountView.widthAnchor.constraint(equalToConstant: 22),
            tabCountView.heightAnchor.constraint(equalToConstant: 22),
            tabCountLabel.centerXAnchor.constraint(equalTo: tabCountView.centerXAnchor),
            tabCountLabel.centerYAnchor.constraint(equalTo: tabCountView.centerYAnchor)
        ])
        menuButton.setImage(
            UIImage(
                systemName: "ellipsis",
                withConfiguration: UIImage.SymbolConfiguration(pointSize: 18, weight: .medium)
            ),
            for: .normal
        )
        menuButton.tintColor = .white
        if #available(iOS 26.0, *) {
            menuButton.addTarget(self, action: #selector(showGlassUtilityMenu), for: .touchUpInside)
        } else {
            menuButton.showsMenuAsPrimaryAction = true
        }
        updateTabsButton()
        refreshUtilityMenu()

        navigationStack.axis = .horizontal
        navigationStack.distribution = .fillEqually
        // Give all five toolbar controls the full 54-point bar height.
        navigationStack.alignment = .fill
        navigationStack.translatesAutoresizingMaskIntoConstraints = false
        navigationStack.addArrangedSubview(backButton)
        navigationStack.addArrangedSubview(forwardButton)
        navigationStack.addArrangedSubview(homeButton)
        navigationStack.addArrangedSubview(tabsButton)
        navigationStack.addArrangedSubview(menuButton)
        navToolbar.addSubview(navigationStack)
        barsController?.wireActions(
            back: backButton, forward: forwardButton, home: homeButton,
            tabs: tabsButton, more: menuButton,
            pin: pinButton, reload: reloadButton
        )
        setupBlockedBanner()
        setupSuggestionPanel()
    }

    private func setupSuggestionPanel() {
        suggestionPanel.layer.cornerRadius = 16
        suggestionPanel.clipsToBounds = true
        suggestionPanel.layer.borderWidth = 0.5
        suggestionPanel.layer.borderColor = ThemeManager.cardBorder.cgColor
        suggestionPanel.isHidden = true
        suggestionPanel.translatesAutoresizingMaskIntoConstraints = false
        suggestionStack.axis = .vertical
        suggestionStack.translatesAutoresizingMaskIntoConstraints = false
        suggestionPanel.contentView.addSubview(suggestionStack)
        NSLayoutConstraint.activate([
            suggestionStack.topAnchor.constraint(
                equalTo: suggestionPanel.contentView.topAnchor
            ),
            suggestionStack.leadingAnchor.constraint(
                equalTo: suggestionPanel.contentView.leadingAnchor
            ),
            suggestionStack.trailingAnchor.constraint(
                equalTo: suggestionPanel.contentView.trailingAnchor
            ),
            suggestionStack.bottomAnchor.constraint(
                equalTo: suggestionPanel.contentView.bottomAnchor
            )
        ])
        view.addSubview(suggestionPanel)
    }

    /// Pin / reload / clear buttons inside the URL pill.
    private func updatePillButtons() {
        let editing = urlTextField.isFirstResponder
        let config = UIImage.SymbolConfiguration(pointSize: 15, weight: .medium)
        reloadButton.setImage(
            UIImage(
                systemName: editing ? "xmark.circle.fill" : "arrow.clockwise",
                withConfiguration: config
            ),
            for: .normal
        )
        let onHome = !speedDialView.isHidden
        pinButton.isHidden = editing || onHome
        reloadButton.isHidden = onHome && !editing
        pinWidthConstraint?.constant = pinButton.isHidden ? 0 : 34
        reloadWidthConstraint?.constant = reloadButton.isHidden ? 0 : 34
        let pinned = currentPageIsPinned()
        pinButton.setImage(
            UIImage(
                systemName: pinned ? "pin.fill" : "pin",
                withConfiguration: config
            ),
            for: .normal
        )
        pinButton.tintColor = pinned ? ThemeManager.accent : UIColor.white.withAlphaComponent(0.82)
    }

    private func currentPageIsPinned() -> Bool {
        guard let url = webView?.url?.absoluteString else { return false }
        let normalized = WatchHistoryManager.normalized(url)
        return SpeedDialManager.shared.items.contains {
            WatchHistoryManager.normalized(
                Self.normalizedURL(from: $0.url).absoluteString
            ) == normalized
        }
    }

    @objc private func pinTapped() {
        guard let url = webView.url?.absoluteString, !url.isEmpty else { return }
        let normalized = WatchHistoryManager.normalized(url)
        if let existing = SpeedDialManager.shared.items.first(where: {
            WatchHistoryManager.normalized(
                Self.normalizedURL(from: $0.url).absoluteString
            ) == normalized
        }) {
            SpeedDialManager.shared.delete(id: existing.id)
            showToast("Đã bỏ ghim khỏi Home", seconds: 1.5)
        } else {
            let title = (webView.title?.isEmpty == false)
                ? webView.title!
                : (webView.url?.host ?? url)
            SpeedDialManager.shared.add(title: title, url: url)
            showToast("Đã ghim ra Home", seconds: 1.5)
        }
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        updatePillButtons()
        if !speedDialView.isHidden { speedDialView.refresh() }
    }

    @objc private func reloadTapped() {
        if urlTextField.isFirstResponder {
            urlTextField.text = ""
            updateSuggestions()
        } else {
            webView.reload()
        }
    }

    @objc private func urlTextChanged() {
        updateSuggestions()
    }

    /// "Gợi ý & lịch sử" panel while typing: matches from watch
    /// history + pinned shortcuts, tap to open.
    private func updateSuggestions() {
        let query = (urlTextField.text ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
        suggestionStack.arrangedSubviews.forEach { $0.removeFromSuperview() }
        suggestionURLs = []
        guard urlTextField.isFirstResponder, !query.isEmpty else {
            suggestionPanel.isHidden = true
            return
        }
        var matches: [(title: String, url: String, icon: String)] = []
        for item in WatchHistoryManager.shared.allItems()
        where item.title.lowercased().contains(query)
            || item.url.lowercased().contains(query) {
            matches.append((item.title, item.url, "clock"))
        }
        for item in SpeedDialManager.shared.items
        where item.title.lowercased().contains(query)
            || item.url.lowercased().contains(query) {
            if !matches.contains(where: { $0.url == item.url }) {
                matches.append((item.title, item.url, "bookmark"))
            }
        }
        matches = Array(matches.prefix(5))
        guard !matches.isEmpty else {
            suggestionPanel.isHidden = true
            return
        }
        let header = UILabel()
        header.text = "GỢI Ý & LỊCH SỬ"
        header.textColor = ThemeManager.secondaryText
        header.font = .systemFont(ofSize: 11, weight: .semibold)
        header.translatesAutoresizingMaskIntoConstraints = false
        let headerRow = UIView()
        headerRow.addSubview(header)
        NSLayoutConstraint.activate([
            header.topAnchor.constraint(equalTo: headerRow.topAnchor, constant: 10),
            header.leadingAnchor.constraint(equalTo: headerRow.leadingAnchor, constant: 14),
            header.bottomAnchor.constraint(equalTo: headerRow.bottomAnchor, constant: -6)
        ])
        suggestionStack.addArrangedSubview(headerRow)
        for (index, match) in matches.enumerated() {
            suggestionURLs.append(match.url)
            let row = UIControl()
            row.tag = index
            row.addTarget(
                self, action: #selector(suggestionTapped(_:)), for: .touchUpInside
            )
            let icon = UIImageView(image: UIImage(systemName: match.icon))
            icon.tintColor = ThemeManager.secondaryText
            icon.contentMode = .scaleAspectFit
            icon.translatesAutoresizingMaskIntoConstraints = false
            let title = UILabel()
            title.text = match.title
            title.textColor = ThemeManager.primaryText
            title.font = .systemFont(ofSize: 15, weight: .medium)
            title.lineBreakMode = .byTruncatingTail
            title.translatesAutoresizingMaskIntoConstraints = false
            let subtitle = UILabel()
            subtitle.text = match.url
            subtitle.textColor = ThemeManager.secondaryText
            subtitle.font = .systemFont(ofSize: 12)
            subtitle.lineBreakMode = .byTruncatingTail
            subtitle.translatesAutoresizingMaskIntoConstraints = false
            row.addSubview(icon)
            row.addSubview(title)
            row.addSubview(subtitle)
            NSLayoutConstraint.activate([
                row.heightAnchor.constraint(equalToConstant: 48),
                icon.leadingAnchor.constraint(equalTo: row.leadingAnchor, constant: 14),
                icon.centerYAnchor.constraint(equalTo: row.centerYAnchor),
                icon.widthAnchor.constraint(equalToConstant: 18),
                icon.heightAnchor.constraint(equalToConstant: 18),
                title.topAnchor.constraint(equalTo: row.topAnchor, constant: 7),
                title.leadingAnchor.constraint(equalTo: icon.trailingAnchor, constant: 12),
                title.trailingAnchor.constraint(equalTo: row.trailingAnchor, constant: -14),
                subtitle.topAnchor.constraint(equalTo: title.bottomAnchor, constant: 1),
                subtitle.leadingAnchor.constraint(equalTo: title.leadingAnchor),
                subtitle.trailingAnchor.constraint(equalTo: title.trailingAnchor)
            ])
            suggestionStack.addArrangedSubview(row)
        }
        suggestionPanel.isHidden = false
        view.bringSubviewToFront(suggestionPanel)
        view.bringSubviewToFront(addressContainer)
    }

    @objc private func suggestionTapped(_ sender: UIControl) {
        guard suggestionURLs.indices.contains(sender.tag) else { return }
        let url = suggestionURLs[sender.tag]
        urlTextField.resignFirstResponder()
        suggestionPanel.isHidden = true
        if WatchHistoryManager.shared.item(for: url) != nil {
            openHistoryURL(url)
        } else {
            hideSpeedDial()
            cancelAutoPlayFromHistory()
            webView.load(URLRequest(url: Self.normalizedURL(from: url)))
        }
    }

    private func setupBlockedBanner() {
        blockedBanner.layer.cornerRadius = 16
        blockedBanner.clipsToBounds = true
        blockedBanner.layer.borderWidth = 0.8
        blockedBanner.layer.borderColor = ThemeManager.cardBorder.cgColor
        blockedBanner.alpha = 0
        blockedBanner.isHidden = true
        blockedBanner.translatesAutoresizingMaskIntoConstraints = false
        blockedBannerLabel.text = "Trang bị chặn sâu?"
        blockedBannerLabel.textColor = ThemeManager.primaryText
        blockedBannerLabel.font = .systemFont(ofSize: 14, weight: .semibold)
        blockedBannerLabel.translatesAutoresizingMaskIntoConstraints = false
        blockedBannerButton.setTitle("Săn Proxy Free", for: .normal)
        blockedBannerButton.setTitleColor(ThemeManager.accent, for: .normal)
        blockedBannerButton.titleLabel?.font = .systemFont(ofSize: 14, weight: .bold)
        blockedBannerButton.translatesAutoresizingMaskIntoConstraints = false
        blockedBannerButton.addTarget(self, action: #selector(blockedBannerTapped), for: .touchUpInside)
        blockedBanner.contentView.addSubview(blockedBannerLabel)
        blockedBanner.contentView.addSubview(blockedBannerButton)
        NSLayoutConstraint.activate([
            blockedBannerLabel.leadingAnchor.constraint(
                equalTo: blockedBanner.contentView.leadingAnchor, constant: 14
            ),
            blockedBannerLabel.centerYAnchor.constraint(
                equalTo: blockedBanner.contentView.centerYAnchor
            ),
            blockedBannerButton.leadingAnchor.constraint(
                equalTo: blockedBannerLabel.trailingAnchor, constant: 12
            ),
            blockedBannerButton.trailingAnchor.constraint(
                equalTo: blockedBanner.contentView.trailingAnchor, constant: -14
            ),
            blockedBannerButton.centerYAnchor.constraint(
                equalTo: blockedBanner.contentView.centerYAnchor
            ),
            blockedBanner.heightAnchor.constraint(equalToConstant: 44)
        ])
        view.addSubview(blockedBanner)
    }

    private func configureBarButton(_ button: UIButton, symbol: String, action: Selector) {
        button.setImage(
            UIImage(
                systemName: symbol,
                withConfiguration: UIImage.SymbolConfiguration(
                    pointSize: 18, weight: .medium
                )
            ),
            for: .normal
        )
        button.tintColor = .white
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
    }

    private func setupHistoryToast() {
        historyToast.layer.cornerRadius = 18
        historyToast.clipsToBounds = true
        historyToast.layer.borderWidth = 0.8
        historyToast.layer.borderColor = ThemeManager.cardBorder.cgColor
        historyToast.alpha = 0
        historyToast.isHidden = true
        historyToast.isUserInteractionEnabled = false
        historyToast.translatesAutoresizingMaskIntoConstraints = false
        historyToastLabel.text = "Đang mở lại video..."
        historyToastLabel.textColor = ThemeManager.primaryText
        historyToastLabel.font = .systemFont(ofSize: 14, weight: .semibold)
        historyToastLabel.translatesAutoresizingMaskIntoConstraints = false
        historyToast.contentView.addSubview(historyToastLabel)
        NSLayoutConstraint.activate([
            historyToastLabel.topAnchor.constraint(
                equalTo: historyToast.contentView.topAnchor, constant: 9
            ),
            historyToastLabel.bottomAnchor.constraint(
                equalTo: historyToast.contentView.bottomAnchor, constant: -9
            ),
            historyToastLabel.leadingAnchor.constraint(
                equalTo: historyToast.contentView.leadingAnchor, constant: 16
            ),
            historyToastLabel.trailingAnchor.constraint(
                equalTo: historyToast.contentView.trailingAnchor, constant: -16
            )
        ])
        view.addSubview(historyToast)
    }

    private func showHistoryToast() {
        historyToast.isHidden = false
        UIView.animate(withDuration: 0.2) { self.historyToast.alpha = 1 }
    }

    private func hideHistoryToast() {
        UIView.animate(withDuration: 0.2, animations: {
            self.historyToast.alpha = 0
        }, completion: { _ in
            self.historyToast.isHidden = true
        })
    }

    /// Cancels a pending history auto-open (timeout, manual navigation,
    /// or after it already fired).
    private func cancelAutoPlayFromHistory() {
        shouldAutoPlayFromHistory = false
        autoPlayTimeoutTask?.cancel()
        autoPlayTimeoutTask = nil
        autoPlayOpenTask?.cancel()
        autoPlayOpenTask = nil
        hideHistoryToast()
    }

    /// A real video was detected while reopening from history: open the
    /// player exactly like tapping the floating button. A short delay
    /// lets the stream sniffer report a clean .m3u8/.mp4 first so the
    /// native player opens only with a clean source.
    private func scheduleAutoOpenFromHistory(event: String, duration: Double) {
        guard shouldAutoPlayFromHistory,
              !isTheaterActive, !isNativePlayerPresented else { return }
        let triggerEvents: Set<String> = [
            "videoDetected", "streamDetected", "loadedmetadata", "play"
        ]
        guard triggerEvents.contains(event) else { return }
        // Known-short media is an ad/preview: keep waiting for the film.
        if duration > 0, duration <= 30 { return }
        guard autoPlayOpenTask == nil else { return }
        let task = DispatchWorkItem { [weak self] in
            guard let self, self.shouldAutoPlayFromHistory,
                  !self.isTheaterActive, !self.isNativePlayerPresented
            else { return }
            self.cancelAutoPlayFromHistory()
            self.openPlayer(autoPlay: true)
        }
        autoPlayOpenTask = task
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.2, execute: task)
    }

    private func setupFloatingButton() {
        var configuration = UIButton.Configuration.plain()
        configuration.title = "▶ Trình phát"
        configuration.baseForegroundColor = .white
        configuration.contentInsets = NSDirectionalEdgeInsets(
            top: 10, leading: 16, bottom: 10, trailing: 16
        )
        floatingPlayerButton.configuration = configuration
        floatingPlayerButton.titleLabel?.font = .systemFont(ofSize: 14, weight: .semibold)
        floatingPlayerButton.layer.shadowColor = UIColor.black.cgColor
        floatingPlayerButton.layer.shadowOpacity = 0.35
        floatingPlayerButton.layer.shadowRadius = 8
        floatingPlayerButton.layer.shadowOffset = CGSize(width: 0, height: 4)
        floatingPlayerButton.isHidden = true
        floatingPlayerButton.translatesAutoresizingMaskIntoConstraints = false
        floatingPlayerButton.addTarget(self, action: #selector(floatingPlayerTapped), for: .touchUpInside)
        let longPress = UILongPressGestureRecognizer(
            target: self, action: #selector(floatingPlayerLongPressed(_:))
        )
        longPress.minimumPressDuration = 0.45
        floatingPlayerButton.addGestureRecognizer(longPress)

        let pillBlur = UIVisualEffectView(effect: UIBlurEffect(style: .systemUltraThinMaterialDark))
        pillBlur.isUserInteractionEnabled = false
        pillBlur.layer.cornerRadius = 20
        pillBlur.clipsToBounds = true
        pillBlur.layer.borderWidth = 1.2
        pillBlur.layer.borderColor = UIColor(red: 56 / 255, green: 189 / 255, blue: 248 / 255, alpha: 0.85).cgColor
        pillBlur.translatesAutoresizingMaskIntoConstraints = false
        floatingPlayerButton.insertSubview(pillBlur, at: 0)
        NSLayoutConstraint.activate([
            pillBlur.topAnchor.constraint(equalTo: floatingPlayerButton.topAnchor),
            pillBlur.leadingAnchor.constraint(equalTo: floatingPlayerButton.leadingAnchor),
            pillBlur.trailingAnchor.constraint(equalTo: floatingPlayerButton.trailingAnchor),
            pillBlur.bottomAnchor.constraint(equalTo: floatingPlayerButton.bottomAnchor)
        ])
        view.addSubview(floatingPlayerButton)
    }

    private func setupOverlay() {
        overlayView.delegate = self
        overlayView.isHidden = true
        overlayView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(overlayView)
    }

    private func setupSpeedDial() {
        speedDialView.translatesAutoresizingMaskIntoConstraints = false
        speedDialView.isHidden = true
        speedDialView.onSelectItem = { [weak self] item in
            guard let self else { return }
            self.hideSpeedDial()
            self.cancelAutoPlayFromHistory()
            self.webView.load(URLRequest(url: Self.normalizedURL(from: item.url)))
        }
        speedDialView.onSelectHistory = { [weak self] item in
            self?.openHistoryURL(item.url)
        }
        speedDialView.onSelectLastVisited = { [weak self] url in
            guard let self else { return }
            self.hideSpeedDial()
            self.cancelAutoPlayFromHistory()
            self.webView.load(URLRequest(url: Self.normalizedURL(from: url)))
        }
        speedDialView.onTapSearch = { [weak self] in
            guard let self else { return }
            self.addressContainer.isHidden = false
            self.updatePillButtons()
            self.urlTextField.becomeFirstResponder()
        }
        // Above the web view, below floating button / overlay / bars.
        view.insertSubview(speedDialView, aboveSubview: webContainer)
    }

    private func showSpeedDial() {
        barsController?.isAutoHideEnabled = false
        addressContainer.isHidden = true
        speedDialView.setSearchActive(false)
        speedDialView.refresh()
        speedDialView.isHidden = false
        urlTextField.text = ""
        updatePillButtons()
        updateFloatingButtonVisibility()
    }

    private func hideSpeedDial() {
        barsController?.isAutoHideEnabled = !isTheaterActive
        speedDialView.isHidden = true
        if !isTheaterActive {
            addressContainer.isHidden = false
        }
        updatePillButtons()
        updateFloatingButtonVisibility()
    }

    private func layoutViews() {
        // Static internal layout of both glass bars.
        NSLayoutConstraint.activate([
            webContainer.topAnchor.constraint(equalTo: view.topAnchor),
            webContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            webContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            webContainer.bottomAnchor.constraint(equalTo: view.bottomAnchor),

            addressContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            addressContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            navToolbar.leadingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 16
            ),
            navToolbar.trailingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16
            ),
            navToolbar.bottomAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -8
            ),
            navToolbar.heightAnchor.constraint(equalToConstant: 54),
            navGlassBackdrop.topAnchor.constraint(equalTo: navToolbar.topAnchor),
            navGlassBackdrop.leadingAnchor.constraint(equalTo: navToolbar.leadingAnchor),
            navGlassBackdrop.trailingAnchor.constraint(equalTo: navToolbar.trailingAnchor),
            navGlassBackdrop.bottomAnchor.constraint(equalTo: navToolbar.bottomAnchor),
            urlGlassBackdrop.topAnchor.constraint(equalTo: urlPill.topAnchor),
            urlGlassBackdrop.leadingAnchor.constraint(equalTo: urlPill.leadingAnchor),
            urlGlassBackdrop.trailingAnchor.constraint(equalTo: urlPill.trailingAnchor),
            urlGlassBackdrop.bottomAnchor.constraint(equalTo: urlPill.bottomAnchor),

            urlPill.topAnchor.constraint(
                equalTo: addressContainer.topAnchor, constant: 8
            ),
            urlPill.leadingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 16
            ),
            urlPill.trailingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16
            ),
            urlPill.heightAnchor.constraint(equalToConstant: 44),
            urlPill.bottomAnchor.constraint(
                equalTo: addressContainer.bottomAnchor, constant: -8
            ),

            searchIcon.leadingAnchor.constraint(equalTo: urlPill.leadingAnchor, constant: 14),
            searchIcon.centerYAnchor.constraint(equalTo: urlPill.centerYAnchor),
            searchIcon.widthAnchor.constraint(equalToConstant: 16),
            searchIcon.heightAnchor.constraint(equalToConstant: 16),
            urlTextField.topAnchor.constraint(equalTo: urlPill.topAnchor),
            urlTextField.bottomAnchor.constraint(equalTo: urlPill.bottomAnchor),
            urlTextField.leadingAnchor.constraint(equalTo: searchIcon.trailingAnchor, constant: 8),
            urlTextField.trailingAnchor.constraint(equalTo: pinButton.leadingAnchor, constant: -4),
            pinButton.centerYAnchor.constraint(equalTo: urlPill.centerYAnchor),
            // width set via pinWidthConstraint below
            pinButton.heightAnchor.constraint(equalToConstant: 34),
            pinButton.trailingAnchor.constraint(equalTo: reloadButton.leadingAnchor),
            reloadButton.centerYAnchor.constraint(equalTo: urlPill.centerYAnchor),
            // width set via reloadWidthConstraint below
            reloadButton.heightAnchor.constraint(equalToConstant: 34),
            reloadButton.trailingAnchor.constraint(equalTo: urlPill.trailingAnchor, constant: -6),

            suggestionPanel.leadingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12
            ),
            suggestionPanel.trailingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12
            ),

            progressView.bottomAnchor.constraint(equalTo: urlPill.bottomAnchor),
            progressView.leadingAnchor.constraint(
                equalTo: urlPill.leadingAnchor, constant: 18
            ),
            progressView.trailingAnchor.constraint(
                equalTo: urlPill.trailingAnchor, constant: -18
            ),
            progressView.heightAnchor.constraint(equalToConstant: 2),

            navigationStack.topAnchor.constraint(equalTo: navToolbar.topAnchor),
            navigationStack.leadingAnchor.constraint(
                equalTo: navToolbar.leadingAnchor, constant: 8
            ),
            navigationStack.trailingAnchor.constraint(
                equalTo: navToolbar.trailingAnchor, constant: -8
            ),
            navigationStack.bottomAnchor.constraint(equalTo: navToolbar.bottomAnchor),

            historyToast.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            blockedBanner.centerXAnchor.constraint(equalTo: view.centerXAnchor),

            floatingPlayerButton.trailingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -14
            ),
            floatingPlayerButton.heightAnchor.constraint(equalToConstant: 40),

            // Start Page is edge-to-edge (bars float above it), so
            // no white strip can show at the status bar or bottom.
            speedDialView.topAnchor.constraint(equalTo: view.topAnchor),
            speedDialView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            speedDialView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            speedDialView.bottomAnchor.constraint(equalTo: view.bottomAnchor),

            overlayView.topAnchor.constraint(equalTo: view.topAnchor),
            overlayView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            overlayView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            overlayView.bottomAnchor.constraint(equalTo: view.bottomAnchor)
        ])

        pinWidthConstraint = pinButton.widthAnchor.constraint(equalToConstant: 34)
        reloadWidthConstraint = reloadButton.widthAnchor.constraint(equalToConstant: 34)
        NSLayoutConstraint.activate([
            pinWidthConstraint!, reloadWidthConstraint!,
            bypassDot.leadingAnchor.constraint(equalTo: urlPill.leadingAnchor, constant: 7),
            bypassDot.topAnchor.constraint(equalTo: urlPill.topAnchor, constant: 7),
            bypassDot.widthAnchor.constraint(equalToConstant: 6),
            bypassDot.heightAnchor.constraint(equalToConstant: 6)
        ])
        updatePillButtons()
        // Top mode: address docked under the safe area, web view between
        // address bar and nav toolbar; floating UI sits above the toolbar.
        topModeConstraints = [
            addressContainer.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            historyToast.bottomAnchor.constraint(equalTo: navToolbar.topAnchor, constant: -14),
            blockedBanner.bottomAnchor.constraint(equalTo: navToolbar.topAnchor, constant: -14),
            floatingPlayerButton.bottomAnchor.constraint(equalTo: navToolbar.topAnchor, constant: -14),
            suggestionPanel.topAnchor.constraint(
                equalTo: addressContainer.bottomAnchor, constant: 8
            )
        ]
        // Bottom mode: address above the nav toolbar normally, but the
        // keyboard layout guide wins while typing (Safari behavior).
        let keyboardConstraint = addressContainer.bottomAnchor.constraint(
            lessThanOrEqualTo: view.keyboardLayoutGuide.topAnchor, constant: -8
        )
        keyboardConstraint.priority = .required
        let dockConstraint = addressContainer.bottomAnchor.constraint(
            equalTo: navToolbar.topAnchor, constant: -8
        )
        dockConstraint.priority = .defaultHigh
        bottomModeConstraints = [
            keyboardConstraint,
            dockConstraint,
            historyToast.bottomAnchor.constraint(equalTo: addressContainer.topAnchor, constant: -14),
            blockedBanner.bottomAnchor.constraint(equalTo: addressContainer.topAnchor, constant: -14),
            floatingPlayerButton.bottomAnchor.constraint(equalTo: addressContainer.topAnchor, constant: -14),
            suggestionPanel.bottomAnchor.constraint(
                equalTo: addressContainer.topAnchor, constant: -8
            )
        ]
        theaterConstraints = []
        if let webView { barsController?.attach(webView: webView) }
        applyAddressBarPosition(AddressBarPosition.current, animated: false)
    }

    override func viewSafeAreaInsetsDidChange() {
        super.viewSafeAreaInsetsDidChange()
        barsController?.updateContentInsets()
    }

    private func applyAddressBarPosition(_ position: AddressBarPosition, animated: Bool) {
        barsController?.urlAtBottom = position == .bottom
        barsController?.setBarsHidden(false, animated: false)
        NSLayoutConstraint.deactivate(topModeConstraints + bottomModeConstraints)
        switch position {
        case .top:
            NSLayoutConstraint.activate(topModeConstraints)
        case .bottom:
            NSLayoutConstraint.activate(bottomModeConstraints)
        }
        if animated {
            UIView.animate(withDuration: 0.25) {
                self.view.layoutIfNeeded()
            }
        } else {
            view.layoutIfNeeded()
        }
        barsController?.updateContentInsets()
    }

    // MARK: - Navigation

    private func loadAddress(_ rawText: String) {
        hideSpeedDial()
        cancelAutoPlayFromHistory()
        let text = rawText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        let url = Self.normalizedURL(from: text)
        webView.load(URLRequest(url: url))
    }

    /// Turns typed text into a URL, falling back to a Google search.
    static func normalizedURL(from text: String) -> URL {
        let lowered = text.lowercased()
        if lowered.hasPrefix("http://") || lowered.hasPrefix("https://") {
            if let url = URL(string: text) { return url }
        }
        let looksLikeDomain = !text.contains(" ")
            && text.contains(".")
            && !text.hasPrefix(".")
            && !text.hasSuffix(".")
        if looksLikeDomain, let url = URL(string: "https://\(text)") {
            return url
        }
        var components = URLComponents()
        components.scheme = "https"
        components.host = "www.google.com"
        components.path = "/search"
        components.queryItems = [URLQueryItem(name: "q", value: text)]
        return components.url ?? Self.homeURL
    }

    private func updateNavigationButtons() {
        backButton.isEnabled = webView.canGoBack
        forwardButton.isEnabled = webView.canGoForward
        backButton.alpha = backButton.isEnabled ? 1 : 0.35
        forwardButton.alpha = forwardButton.isEnabled ? 1 : 0.35
        if !urlTextField.isFirstResponder, let url = webView.url {
            urlTextField.text = url.absoluteString
        }
    }

    @objc private func backTapped() {
        hideSpeedDial()
        cancelAutoPlayFromHistory()
        if webView.canGoBack { webView.goBack() }
    }

    @objc private func forwardTapped() {
        hideSpeedDial()
        cancelAutoPlayFromHistory()
        if webView.canGoForward { webView.goForward() }
    }

    @objc private func homeTapped() {
        cancelAutoPlayFromHistory()
        showSpeedDial()
    }

    private func toggleBypassQuick() {
        BypassManager.shared.mode = BypassManager.shared.mode == .off ? .dpi : .off
        applyBypassAndReload()
    }

    private func applyBypassAndReload() {
        Task {
            let ok = await BypassManager.shared.apply(
                to: webView.configuration.websiteDataStore
            )
            updateShieldButton()
            if BypassManager.shared.mode == .autoProxy,
               BypassManager.shared.activeAutoProxyHost.isEmpty {
                huntFreeProxy(reloadAfter: true)
            } else if ok {
                if speedDialView.isHidden { webView.reload() }
            } else {
                showToast("Chưa áp dụng được vượt chặn (cần iOS 17+ / đủ host-port)", seconds: 3)
            }
        }
    }

    private func refreshUtilityMenu() {
        let bypassSubtitle: String
        switch BypassManager.shared.mode {
        case .off: bypassSubtitle = "Tắt"
        case .dpi: bypassSubtitle = "DPI"
        case .autoProxy, .manualProxy: bypassSubtitle = "Proxy"
        }
        let desktopOn = UserDefaults.standard.bool(forKey: "pref_desktop_site")
        let lowPowerGlassOn = UserDefaults.standard.bool(
            forKey: "pref_low_power_glass"
        )
        let forceDarkOn = UserDefaults.standard.bool(forKey: "pref_force_dark_web")
        utilityMenuItems = [
            BrowserUtilityMenuItem(title: "Lịch sử xem", image: UIImage(systemName: "clock")) { [weak self] in
                self?.historyTapped()
            },
            BrowserUtilityMenuItem(title: "Phim đã tải", image: UIImage(systemName: "arrow.down.circle")) { [weak self] in
                self?.downloadsTapped()
            },
            BrowserUtilityMenuItem(
                title: "Vượt chặn mạng", subtitle: bypassSubtitle,
                image: UIImage(systemName: "shield.lefthalf.filled")
            ) { [weak self] in self?.toggleBypassQuick() },
            BrowserUtilityMenuItem(
                title: "Chế độ Máy tính",
                image: UIImage(systemName: "desktopcomputer"),
                state: desktopOn ? .on : .off
            ) { [weak self] in
                guard let self else { return }
                let enabled = !UserDefaults.standard.bool(forKey: "pref_desktop_site")
                UserDefaults.standard.set(enabled, forKey: "pref_desktop_site")
                applyDesktopSite(enabled)
                refreshUtilityMenu()
            },
            BrowserUtilityMenuItem(
                title: "Ép nền tối web",
                image: UIImage(systemName: "moon.stars"),
                state: forceDarkOn ? .on : .off
            ) { [weak self] in
                guard let self else { return }
                let enabled = !UserDefaults.standard.bool(forKey: "pref_force_dark_web")
                UserDefaults.standard.set(enabled, forKey: "pref_force_dark_web")
                applyForceDark()
                refreshUtilityMenu()
            },
            BrowserUtilityMenuItem(
                title: "Chặn QC trang này",
                subtitle: AdBlockManager.shared.effectiveLevel(
                    host: webView?.url?.host).label,
                image: UIImage(systemName: "shield.slash"),
                children: AdBlockLevel.allCases.map { level in
                    BrowserUtilityMenuItem(
                        title: level.label,
                        state: AdBlockManager.shared.effectiveLevel(
                            host: webView?.url?.host) == level ? .on : .off
                    ) { [weak self] in
                        guard let self, let host = webView?.url?.host
                        else { return }
                        AdBlockManager.shared.setHostLevel(level, host: host)
                        showToast(
                            "Chặn QC \(level.label) cho \(host)", seconds: 2)
                        refreshUtilityMenu()
                        webView.reload()
                    }
                } + [BrowserUtilityMenuItem(title: "Theo cài đặt chung") { [weak self] in
                    guard let self, let host = webView?.url?.host else { return }
                    AdBlockManager.shared.setHostLevel(nil, host: host)
                    refreshUtilityMenu()
                    webView.reload()
                }]
            ),
            BrowserUtilityMenuItem(
                title: "Lưu vượt chặn cho trang này",
                subtitle: BypassManager.shared.profileMode(
                    host: webView?.url?.host) == nil ? "Chưa lưu" : "Đã lưu",
                image: UIImage(systemName: "bookmark"),
                state: BypassManager.shared.profileMode(
                    host: webView?.url?.host) == nil ? .off : .on
            ) { [weak self] in
                guard let self, let host = webView?.url?.host else { return }
                if BypassManager.shared.profileMode(host: host) == nil {
                    BypassManager.shared.setProfile(
                        BypassManager.shared.mode, host: host)
                    showToast("Đã lưu vượt chặn cho \(host)", seconds: 2)
                } else {
                    BypassManager.shared.setProfile(nil, host: host)
                    showToast("Đã xóa hồ sơ vượt chặn \(host)", seconds: 2)
                }
                refreshUtilityMenu()
            },
            BrowserUtilityMenuItem(
                title: "Chế độ máy yếu",
                subtitle: "Tắt blur kính nổi",
                image: UIImage(systemName: "leaf"),
                state: lowPowerGlassOn ? .on : .off
            ) { [weak self] in
                guard let self else { return }
                let enabled = !UserDefaults.standard.bool(
                    forKey: "pref_low_power_glass"
                )
                UserDefaults.standard.set(enabled, forKey: "pref_low_power_glass")
                barsController?.forcedLowPowerMode = enabled
                showToast(
                    enabled ? "Đã bật chế độ máy yếu" : "Đã tắt chế độ máy yếu",
                    seconds: 1.5
                )
                refreshUtilityMenu()
            },
            BrowserUtilityMenuItem(title: "Cài đặt", image: UIImage(systemName: "gearshape")) { [weak self] in
                self?.settingsTapped()
            }
        ]
        if #available(iOS 26.0, *) {
            // Keep the currently open overlay’s power mode current.
            glassUtilityMenu?.setMode(navGlassBackdrop.mode)
        } else {
            menuButton.menu = UIMenu(children: utilityMenuItems.map { $0.systemElement() })
        }
    }

    @objc private func showGlassUtilityMenu() {
        guard !isTheaterActive, glassUtilityMenu == nil else { return }
        view.endEditing(true)
        refreshUtilityMenu()
        autoHideBeforeMenu = barsController?.isAutoHideEnabled ?? false
        barsController?.isAutoHideEnabled = false
        barsController?.setBarsHidden(false, animated: false)
        view.layoutIfNeeded()

        let menu = BrowserGlassMenuView(items: utilityMenuItems, mode: navGlassBackdrop.mode)
        menu.onDismiss = { [weak self] in self?.dismissGlassUtilityMenu() }
        menu.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(menu)
        NSLayoutConstraint.activate([
            menu.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            menu.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            menu.topAnchor.constraint(equalTo: view.topAnchor),
            menu.bottomAnchor.constraint(equalTo: view.bottomAnchor)
        ])
        menu.anchor(above: navToolbar)
        glassUtilityMenu = menu
    }

    private func dismissGlassUtilityMenu() {
        guard let menu = glassUtilityMenu else { return }
        menu.removeFromSuperview()
        glassUtilityMenu = nil
        barsController?.isAutoHideEnabled = autoHideBeforeMenu && !isTheaterActive
        UIAccessibility.post(notification: .screenChanged, argument: menuButton)
    }

    @objc private func settingsTapped() {
        let settings = BrowserSettingsViewController()
        settings.onAddressPositionChange = { [weak self] position in
            self?.applyAddressBarPosition(position, animated: true)
        }
        settings.onApplyBypass = { [weak self] in
            self?.applyBypassAndReload()
        }
        settings.onHuntFreeProxy = { [weak self] in
            self?.huntFreeProxy(reloadAfter: true)
        }
        settings.onAdBlockChange = { [weak self] enabled in
            guard let self else { return }
            if AdBlockManager.shared.setEnabled(enabled), self.speedDialView.isHidden {
                self.webView.reload()
            }
        }
        settings.onAdBlockLevelChange = { [weak self] in
            guard let self else { return }
            refreshUtilityMenu()
            if speedDialView.isHidden { webView.reload() }
        }
        settings.onForceDarkChange = { [weak self] _ in
            self?.applyForceDark()
            self?.refreshUtilityMenu()
        }
        settings.onDesktopChange = { [weak self] enabled in
            self?.applyDesktopSite(enabled)
            self?.refreshUtilityMenu()
        }
        settings.onClearData = { [weak self] label, since in
            self?.clearWebData(label: label, since: since)
        }
        let navigation = UINavigationController(rootViewController: settings)
        navigation.modalPresentationStyle = .pageSheet
        navigation.navigationBar.backgroundColor = ThemeManager.background
        present(navigation, animated: true)
    }

    private func updateShieldButton() {
        switch BypassManager.shared.mode {
        case .off:
            bypassDot.isHidden = true
        case .dpi:
            bypassDot.isHidden = false
            bypassDot.backgroundColor = UIColor(
                red: 56 / 255, green: 189 / 255, blue: 248 / 255, alpha: 1
            )
        case .autoProxy, .manualProxy:
            bypassDot.isHidden = false
            bypassDot.backgroundColor = UIColor(
                red: 245 / 255, green: 158 / 255, blue: 11 / 255, alpha: 1
            )
        }
        refreshUtilityMenu()
    }

    /// Applies a saved per-host bypass profile on navigation.
    /// Guarded per host so applying never reload-loops.
    private func applyBypassProfileIfNeeded(host: String?) {
        guard let host = host?.lowercased(),
              lastBypassProfileHost != host,
              let profile = BypassManager.shared.profileMode(host: host),
              profile != BypassManager.shared.mode else { return }
        lastBypassProfileHost = host
        BypassManager.shared.mode = profile
        Task {
            _ = await BypassManager.shared.apply(
                to: webView.configuration.websiteDataStore)
            updateShieldButton()
        }
    }

    /// Anti-adblock trap detection: a film page (server/player
    /// signs) with no video/iframe/stream after ~6s while filtering
    /// is on gets a one-tap lower/disable suggestion, once per host.
    private func scheduleAntiAdblockCheck() {
        antiAdblockTask?.cancel()
        guard AdBlockManager.shared.isEnabled,
              let host = webView.url?.host?.lowercased(),
              AdBlockManager.shared.effectiveLevel(host: host) != .off,
              !antiAdblockPromptedHosts.contains(host),
              speedDialView.isHidden else { return }
        let task = DispatchWorkItem { [weak self] in
            guard let self, !hasDetectedVideo,
                  webView.url?.host?.lowercased() == host,
                  presentedViewController == nil else { return }
            let probe = """
            (function(){var t=(document.body?document.body.innerText:'')||'';
            var signs=/server\\s*#?\\s*\\d|tập\\s*\\d|episode/i.test(t)||
              !!document.querySelector('[class*="player"],[id*="player"]');
            var media=document.querySelectorAll('video,iframe').length;
            return signs && media===0;})()
            """
            webView.evaluateJavaScript(probe) { [weak self] result, _ in
                guard let self, (result as? Bool) == true,
                      !hasDetectedVideo else { return }
                antiAdblockPromptedHosts.insert(host)
                let level = AdBlockManager.shared.effectiveLevel(host: host)
                let alert = UIAlertController(
                    title: "Trang có thể kẹt anti-adblock",
                    message: "Chưa thấy trình phát trên \(host). Hạ mức lọc riêng trang này?",
                    preferredStyle: .alert)
                if level != .off {
                    alert.addAction(UIAlertAction(
                        title: "Hạ nấc lọc trang này", style: .default
                    ) { [weak self] _ in
                        AdBlockManager.shared.setHostLevel(
                            level.lowered, host: host)
                        self?.refreshUtilityMenu()
                        self?.webView.reload()
                    })
                }
                alert.addAction(UIAlertAction(
                    title: "Tắt lọc domain này", style: .destructive
                ) { [weak self] _ in
                    AdBlockManager.shared.setHostLevel(.off, host: host)
                    self?.refreshUtilityMenu()
                    self?.webView.reload()
                })
                alert.addAction(UIAlertAction(title: "Bỏ qua", style: .cancel))
                present(alert, animated: true)
            }
        }
        antiAdblockTask = task
        DispatchQueue.main.asyncAfter(deadline: .now() + 6, execute: task)
    }

    /// Generic glass toast reusing the history toast pill.
    private func showToast(_ text: String, seconds: Double) {
        historyToastLabel.text = text
        view.bringSubviewToFront(historyToast)
        toastHideTask?.cancel()
        showHistoryToast()
        let task = DispatchWorkItem { [weak self] in
            self?.hideHistoryToast()
            self?.historyToastLabel.text = "Đang mở lại video..."
        }
        toastHideTask = task
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds, execute: task)
    }

    private func huntFreeProxy(reloadAfter: Bool) {
        showToast("Đang săn Proxy Free...", seconds: 12)
        Task {
            guard let found = await FreeProxyHunter.findFastestProxy() else {
                showToast("Không tìm được Proxy Free khả dụng", seconds: 3)
                return
            }
            let manager = BypassManager.shared
            manager.activeAutoProxyHost = found.host
            manager.activeAutoProxyPort = found.port
            manager.mode = .autoProxy
            let ok = await manager.apply(to: webView.configuration.websiteDataStore)
            updateShieldButton()
            showToast("Đã qua Proxy Free \(found.host):\(found.port)", seconds: 3)
            if ok, reloadAfter {
                webView.reload()
            }
        }
    }

    @objc private func blockedBannerTapped() {
        hideBlockedBanner()
        huntFreeProxy(reloadAfter: true)
    }

    private func showBlockedBanner() {
        blockedBannerHideTask?.cancel()
        blockedBanner.isHidden = false
        UIView.animate(withDuration: 0.2) { self.blockedBanner.alpha = 1 }
        let task = DispatchWorkItem { [weak self] in
            self?.hideBlockedBanner()
        }
        blockedBannerHideTask = task
        DispatchQueue.main.asyncAfter(deadline: .now() + 8, execute: task)
    }

    private func hideBlockedBanner() {
        blockedBannerHideTask?.cancel()
        blockedBannerHideTask = nil
        UIView.animate(withDuration: 0.2, animations: {
            self.blockedBanner.alpha = 0
        }, completion: { _ in
            self.blockedBanner.isHidden = true
        })
    }

    private func clearWebData(label: String, since: Date?) {
        if let since {
            WatchHistoryManager.shared.clear(since: since)
        } else {
            WatchHistoryManager.shared.clearAll()
            URLCache.shared.removeAllCachedResponses()
            UserDefaults.standard.removeObject(forKey: "last_visited_url")
            UserDefaults.standard.removeObject(forKey: "last_visited_title")
            speedDialView.refresh()
        }
        let store = webView.configuration.websiteDataStore
        store.removeData(
            ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(),
            modifiedSince: since ?? .distantPast
        ) { [weak self] in
            guard let self else { return }
            UINotificationFeedbackGenerator().notificationOccurred(.success)
            self.showToast("Đã xóa dữ liệu (\(label))", seconds: 2)
        }
    }

    /// One-tap history reopen shared by the history sheet and the
    /// speed-dial "Đang xem dở" cards.
    private func openHistoryURL(_ urlString: String) {
            hideSpeedDial()
            let encoded = urlString.addingPercentEncoding(
                withAllowedCharacters: .urlFragmentAllowed
            ) ?? urlString
            guard let url = URL(string: urlString) ?? URL(string: encoded)
            else { return }
            self.urlTextField.text = url.absoluteString
            // Clear stale video/stream state so the next player open
            // re-detects the stream and resumes from WatchHistory.
            self.resetVideoState()
            self.didResumeCurrentSession = false
            // One tap: when the page reports a real video, auto-open
            // the player and resume. Timeout guards against a broken
            // page or the user wandering off to another page.
            self.shouldAutoPlayFromHistory = true
            self.autoPlayTimeoutTask?.cancel()
            let timeout = DispatchWorkItem { [weak self] in
                self?.cancelAutoPlayFromHistory()
            }
            self.autoPlayTimeoutTask = timeout
            DispatchQueue.main.asyncAfter(deadline: .now() + 10, execute: timeout)
            self.showHistoryToast()
            self.webView.stopLoading()
            // Force a fresh load even when the URL matches the page
            // already open (tapping the current episode in history).
            webView.load(URLRequest(
                url: url,
                cachePolicy: .reloadIgnoringLocalCacheData
            ))
    }

    @objc private func historyTapped() {
        let history = WatchHistoryViewController()
        history.onSelectURL = { [weak self] urlString in
            self?.openHistoryURL(urlString)
        }
        let navigation = UINavigationController(rootViewController: history)
        navigation.modalPresentationStyle = .pageSheet
        navigation.navigationBar.backgroundColor = ThemeManager.background
        present(navigation, animated: true)
    }

    private func resetVideoState() {
        primeTimeoutTask?.cancel()
        primeTimeoutTask = nil
        pendingPrimeOpen = false
        pendingPrimePiP = false
        activeVideoFrame = nil
        detectedVideos = []
        manualSelectedVideoURL = nil
        detectedStreamURL = nil
        detectedStreamPriority = Int.max
        streamReferrer = nil
        streamFrameURL = nil
        streamFrameOrigin = nil
        streamUserAgent = nil
        lastCurrentTime = 0
        lastDuration = 0
        lastRate = 1
        hasDetectedVideo = false
        isVideoPlaying = false
        didResumeCurrentSession = false
        updateFloatingButtonVisibility()
    }

    private func updateFloatingButtonVisibility() {
        // While browsing normally the ONLY video UI is this small pill.
        // The seek bar / lock / exit live exclusively inside the theater
        // overlay or the native player, never floating over the web page.
        // v4.0.1: only the Cốc Cốc glass pill below the video frame;
        // no Play icon on the address bar.
        floatingPlayerButton.isHidden = true
    }

    // MARK: - JavaScript evaluation (frame-correct)

    /// Sends a control command to the frame that owns the `<video>`.
    /// This is the ONLY path used for play/pause/seek/rate/theater-in-frame.
    private func evaluateInVideoFrame(_ script: String) {
        guard let frame = activeVideoFrame else {
            // No frame reported yet: the video (if any) can only be in the
            // main frame, so the default evaluation is the correct target.
            webView.evaluateJavaScript(script) { _, error in
                if let error {
                    NSLog("MyVideoBrowser: player script failed: %@", error.localizedDescription)
                }
            }
            return
        }
        // The in-frame variant's completion handler receives a Result,
        // unlike the main-frame variant's (Any?, Error?) pair.
        webView.evaluateJavaScript(script, in: frame, in: .page) { result in
            if case .failure(let error) = result {
                NSLog("MyVideoBrowser: player script failed: %@", error.localizedDescription)
            }
        }
    }

    /// Runs script in the main frame on purpose — used solely by the blob
    /// theater fallback to stretch the player `<iframe>` element itself.
    private func evaluateInMainFrame(_ script: String) {
        webView.evaluateJavaScript(script) { _, error in
            if let error {
                NSLog("MyVideoBrowser: main-frame script failed: %@", error.localizedDescription)
            }
        }
    }

    /// Broadcast to top frame; frame-kicker relays into every iframe.
    private func broadcastToFrames(_ type: String) {
        evaluateInMainFrame(
            "window.postMessage({type:'\(type)'},'*');"
            + "document.querySelectorAll('iframe').forEach(function(f){"
            + "try{f.contentWindow.postMessage({type:'\(type)'},'*');}catch(e){}});"
        )
        if activeVideoFrame != nil {
            evaluateInVideoFrame("window.postMessage({type:'\(type)'},'*');")
        }
    }

    /// JSON-encodes a string into a safe JavaScript string literal.
    static func javaScriptStringLiteral(_ value: String) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: [value]),
              let json = String(data: data, encoding: .utf8),
              json.count >= 2 else {
            return "\"\""
        }
        return String(json.dropFirst().dropLast())
    }

    // MARK: - Detected video selection

    private static func isAdStreamURL(_ url: URL) -> Bool {
        let lowered = url.absoluteString.lowercased()
        let keywords = [
            "banner", "ads", "advert", "promo", "sponsor", "popup",
            "doubleclick", "exoclick", "gif", "preview", "short_ad",
            "vast", "vpaid"
        ]
        if keywords.contains(where: { lowered.contains($0) }) {
            return true
        }
        let words = lowered.split {
            !$0.isLetter && !$0.isNumber
        }.map(String.init)
        return words.contains("bet") || words.contains("88")
            || words.contains("club")
    }

    private func mergeDetectedVideo(_ incoming: DetectedVideo) {
        guard !Self.isAdStreamURL(incoming.url) else { return }
        // Known-short network streams are banners/previews unless the
        // DOM scorer already validated the exact element as the sole
        // large audible clip the user played (score carries that).
        if incoming.duration > 0, incoming.duration < 30,
           !incoming.isLastPlayed {
            return
        }
        if let index = detectedVideos.firstIndex(where: {
            $0.url == incoming.url
        }) {
            var existing = detectedVideos[index]
            existing.title = incoming.title.isEmpty
                ? existing.title : incoming.title
            if incoming.duration > 0 { existing.duration = incoming.duration }
            existing.headers.merge(incoming.headers) { _, new in new }
            existing.timestamp = max(existing.timestamp, incoming.timestamp)
            existing.score = max(existing.score, incoming.score)
            existing.isLastPlayed = incoming.isLastPlayed
            existing.isPlaying = incoming.isPlaying
            existing.priority = min(existing.priority, incoming.priority)
            if incoming.frame != nil { existing.frame = incoming.frame }
            detectedVideos[index] = existing
        } else {
            detectedVideos.append(incoming)
        }
        // Keep the list bounded; drop lowest-scored stale sources.
        if detectedVideos.count > 16 {
            detectedVideos.sort {
                selectionScore($0) > selectionScore($1)
            }
            detectedVideos = Array(detectedVideos.prefix(16))
        }
        syncDetectedSelection()
        onValidStreamCaptured(url: incoming.url, headers: incoming.headers)
    }

    /// Sniffer hook: store a *candidate* only. It becomes
    /// lastValidStream(validated) after reachability validation in
    /// openNativePlayer; a validated source is never overwritten by a
    /// different candidate on the same page (ad/trailer churn).
    private func onValidStreamCaptured(url: URL, headers: [String: String]) {
        guard Self.isCleanStreamURL(url) else { return }
        let kind = StreamKind.classify(url)
        guard kind == .directMP4 || kind == .hlsPlaylist else { return }
        let page = webView?.url?.absoluteString
        let frameHost = headers["Referer"].flatMap { URL(string: $0)?.host?.lowercased() }
        if let existing = TabManager.shared.activeTab?.lastValidStream,
           existing.isValidated, existing.url != url,
           existing.pageURL == page {
            return
        }
        var merged = headers
        if let existing = TabManager.shared.activeTab?.lastValidStream,
           existing.url == url {
            merged = existing.headers.merging(headers) { _, new in new }
        }
        TabManager.shared.activeTab?.lastValidStream = CachedStream(
            url: url, headers: merged,
            lastKnownTime: max(lastCurrentTime,
                TabManager.shared.activeTab?.lastValidStream?.lastKnownTime ?? 0),
            capturedAt: Date(), kind: kind, pageURL: page,
            frameHost: frameHost, isValidated: false)
    }

    private func buildDefaultHeaders(for pageURL: URL?) -> [String: String] {
        var headers: [String: String] = [:]
        if let referer = streamFrameURL ?? pageURL?.absoluteString {
            headers["Referer"] = referer
        }
        if let origin = streamFrameOrigin
            ?? Self.originString(from: headers["Referer"]) {
            headers["Origin"] = origin
        }
        if let userAgent = streamUserAgent {
            headers["User-Agent"] = userAgent
        }
        return headers
    }

    /// Sticky-pill launch request. Direct clean src wins; blob:/empty
    /// (typical while paused) reuses the tab cache; with no captured
    /// source yet we prime web playback ("phát mồi") and open as soon
    /// as a valid source reports back — never an empty/black player.
    private var isSocialFeed: Bool {
        let host = (webView?.url?.host ?? "").lowercased()
        return ["facebook.com", "tiktok.com", "instagram.com",
                "x.com", "youtube.com"].contains { host.hasSuffix($0) }
    }

    private func handleLaunchPlayerRequest(src: String, currentTime: Double, pip: Bool = false) {
        guard !isNativePlayerPresented, !isTheaterActive else { return }
        if currentTime > 0 { lastCurrentTime = currentTime }
        let isDirectValid = !src.isEmpty
            && !src.lowercased().hasPrefix("blob:")
        if isDirectValid, let directURL = URL(string: src),
           Self.isCleanStreamURL(directURL) {
            let stream = CachedStream(
                url: directURL,
                headers: buildDefaultHeaders(for: webView.url),
                lastKnownTime: currentTime, capturedAt: Date()
            )
            // Candidate only; validated inside openNativePlayer.
            launchNativePlayer(with: stream, pip: pip)
            return
        }
        if var cached = TabManager.shared.activeTab?.lastValidStream {
            // Social feeds churn blob: sources per clip: a stale
            // cache would play the previous video. Only a cache
            // captured within 5s is trusted; otherwise toast.
            if isSocialFeed,
               Date().timeIntervalSince(cached.capturedAt) > 5 {
                showToast("Chạm Play trên web 1 lần để nạp nguồn", seconds: 2.5)
                return
            }
            if currentTime > 0 { cached.lastKnownTime = currentTime }
            launchNativePlayer(with: cached, pip: pip)
            return
        }
        if hasDetectedVideo {
            openPlayer(autoPlay: false, pip: pip)
            return
        }
        primeAndOpenPlayer(pip: pip)
    }

    /// No direct URL, no cached stream, no detected video yet:
    /// ask every frame to start loading its source (play() the
    /// <video> or click the web player's big-play button), then
    /// open the KinoX player from userContentController as soon
    /// as a clean stream / valid video reports back. Times out
    /// after 4s back to the manual-Play toast.
    private func primeAndOpenPlayer(pip: Bool) {
        primeTimeoutTask?.cancel()
        pendingPrimeOpen = true
        pendingPrimePiP = pip
        showToast("Đang nạp nguồn phim...", seconds: 4)
        broadcastToFrames("KINOX_PRIME_PLAY")
        let task = DispatchWorkItem { [weak self] in
            guard let self, self.pendingPrimeOpen else { return }
            self.pendingPrimeOpen = false
            self.pendingPrimePiP = false
            self.primeTimeoutTask = nil
            self.showToast(
                "Chạm Play trên web 1 lần để nạp nguồn", seconds: 2.5
            )
        }
        primeTimeoutTask = task
        DispatchQueue.main.asyncAfter(
            deadline: .now() + 4, execute: task
        )
    }

    private func launchNativePlayer(with stream: CachedStream, pip: Bool = false) {
        // Vượt chặn no longer locks Trình phát: StreamResourceLoader
        // fetches through the same bypass proxy as the web view.
        // Only a real load failure offers the one-tap alert below.
        // Do not pause web or commit candidate before validation:
        // a 403 must leave web playback untouched. onReadyToPlay
        // (first frame) pauses web.
        if stream.lastKnownTime > 0 {
            lastCurrentTime = stream.lastKnownTime
        }
        openNativePlayer(streamURL: stream.url, autoStartPiP: pip)
    }

    private func selectionScore(_ video: DetectedVideo) -> Double {
        var score = video.score
        if video.isHLS { score += 60 }
        if video.duration >= 120 { score += 40 }
        else if video.duration >= 30 { score += 20 }
        if video.isLastPlayed { score += 150 }
        if video.isPlaying { score += 80 }
        score += Double(max(0, 3 - video.priority)) * 10
        // Mild recency tie-break for multi-episode pages.
        let age = Date().timeIntervalSince(video.timestamp)
        score += max(0, 20 - age / 30)
        return score
    }

    private func bestDetectedVideo() -> DetectedVideo? {
        if let manualSelectedVideoURL,
           let manual = detectedVideos.first(where: {
               $0.url == manualSelectedVideoURL
           }) {
            return manual
        }
        return detectedVideos.max {
            selectionScore($0) < selectionScore($1)
        }
    }

    /// Legacy single-stream state mirrors the scored winner, so a
    /// short/stray .mp4 never overwrites the main .m3u8.
    private func syncDetectedSelection() {
        guard let best = bestDetectedVideo() else {
            detectedStreamURL = nil
            detectedStreamPriority = Int.max
            return
        }
        detectedStreamURL = best.url
        detectedStreamPriority = best.priority
        if let referer = best.headers["Referer"], !referer.isEmpty {
            streamFrameURL = referer
        }
        if let origin = best.headers["Origin"], !origin.isEmpty {
            streamFrameOrigin = origin
        }
        if let userAgent = best.headers["User-Agent"], !userAgent.isEmpty {
            streamUserAgent = userAgent
        }
        if best.duration > 0 { lastDuration = best.duration }
        hasDetectedVideo = true
    }

    private static func formatDuration(_ seconds: Double) -> String {
        guard seconds > 0, seconds.isFinite else { return "--:--" }
        let total = Int(seconds.rounded())
        if total >= 3600 {
            return String(
                format: "%d:%02d:%02d",
                total / 3600, (total % 3600) / 60, total % 60
            )
        }
        return String(format: "%d:%02d", total / 60, total % 60)
    }

    @objc private func floatingPlayerLongPressed(
        _ gesture: UILongPressGestureRecognizer
    ) {
        guard gesture.state == .began else { return }
        suppressFloatingTapUntil = Date().addingTimeInterval(1)
        let sorted = detectedVideos.sorted {
            selectionScore($0) > selectionScore($1)
        }
        guard sorted.count >= 2 else {
            showToast("Trang này chỉ có 1 video hợp lệ", seconds: 1.5)
            return
        }
        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        let sheet = UIAlertController(
            title: "Chọn video", message: nil, preferredStyle: .actionSheet
        )
        for (index, video) in sorted.enumerated() {
            var label = video.title.isEmpty
                ? "Video \(index + 1)" : video.title
            label += " · \(Self.formatDuration(video.duration))"
            if video.isHLS { label += " · HLS" }
            if let host = video.url.host { label += " · \(host)" }
            if video.isLastPlayed || video.isPlaying {
                label += " (Đang xem)"
            }
            sheet.addAction(UIAlertAction(title: label, style: .default) {
                [weak self] _ in
                guard let self else { return }
                self.manualSelectedVideoURL = video.url
                if let frame = video.frame {
                    self.activeVideoFrame = frame
                }
                self.syncDetectedSelection()
                self.openPlayer(autoPlay: false)
            })
        }
        sheet.addAction(UIAlertAction(title: "Hủy", style: .cancel))
        if let popover = sheet.popoverPresentationController {
            popover.sourceView = view
            popover.sourceRect = CGRect(x: view.bounds.midX, y: view.bounds.midY, width: 1, height: 1)
        }
        present(sheet, animated: true)
    }

    // MARK: - Opening the dedicated player (hybrid)

    @objc private func floatingPlayerTapped() {
        if let suppressFloatingTapUntil,
           Date() < suppressFloatingTapUntil {
            return
        }
        manualSelectedVideoURL = nil
        syncDetectedSelection()
        openPlayer(autoPlay: false)
    }

    private func openPlayer(autoPlay: Bool, pip: Bool = false) {
        _ = autoPlay
        // Bypass on: native loads via the bypass proxy in
        // StreamResourceLoader; blob/web-only sources still fall
        // through to Theater exactly as before.
        syncDetectedSelection()
        if let best = bestDetectedVideo() {
            if let frame = best.frame { activeVideoFrame = frame }
            let literal = Self.javaScriptStringLiteral(best.url.absoluteString)
            evaluateInVideoFrame(
                "window.__playerControl && window.__playerControl.selectVideo(\(literal));"
            )
        }
        if let streamURL = detectedStreamURL,
           Self.isCleanStreamURL(streamURL) {
            openNativePlayer(streamURL: streamURL, autoStartPiP: pip)
        } else if hasDetectedVideo {
            enterTheaterFallback(message: "Nguồn này chỉ phát được trên web")
        } else {
            showToast("Chạm Play trên web 1 lần để nạp nguồn", seconds: 2.5)
        }
    }

    /// Case A: clean `.m3u8` / `.mp4` -> validate auth/reachability
    /// first, only then present native AVPlayer fullscreen. A failed
    /// validation never presents a black player and never pauses web.
    private func openNativePlayer(streamURL: URL, autoStartPiP: Bool = false) {
        let kind = StreamKind.classify(streamURL)
        guard kind == .directMP4 || kind == .hlsPlaylist,
              Self.isCleanStreamURL(streamURL) else {
            // blob:/MSE/DASH/unknown: never force AVPlayer.
            enterTheaterFallback(message: "Nguồn này chỉ phát được trên web")
            return
        }
        let session = nextPlaybackSession()
        let selected = bestDetectedVideo()
        let primaryReferer = selected?.headers["Referer"]
            ?? streamFrameURL
            ?? activeVideoFrame?.request.url?.absoluteString
        var fallbackReferer = streamReferrer
        if fallbackReferer == nil || fallbackReferer?.isEmpty == true {
            fallbackReferer = webView.url?.absoluteString
        }
        if fallbackReferer == primaryReferer {
            fallbackReferer = webView.url?.absoluteString
            if fallbackReferer == primaryReferer { fallbackReferer = nil }
        }
        let sniffedUserAgent = selected?.headers["User-Agent"] ?? streamUserAgent
        let primaryOrigin = selected?.headers["Origin"]
            ?? streamFrameOrigin ?? Self.originString(from: primaryReferer)
        let fallbackOrigin = Self.originString(from: fallbackReferer)
        let resume = resumePosition()
        let startTime = resume ?? lastCurrentTime
        if resume != nil { didResumeCurrentSession = true }
        let rate = lastRate
        let parentURL = webView.url?.absoluteString
        let pageHost = webView.url?.host?.lowercased()
        let pagePath = webView.url?.path

        webView.configuration.websiteDataStore.httpCookieStore.getAllCookies { [weak self] cookies in
            guard let self, self.playbackSessionId == session,
                  self.webView.url?.host?.lowercased() == pageHost,
                  self.webView.url?.path == pagePath else { return }
            var cookieHeader = Self.cookieHeader(
                from: cookies, streamURL: streamURL,
                referrers: [primaryReferer, fallbackReferer, parentURL])
            if cookieHeader.isEmpty,
               let selectedCookie = selected?.headers["Cookie"] {
                cookieHeader = selectedCookie
            }
            let validateAndPresent: (String?) -> Void = { [weak self] userAgent in
                guard let self, self.playbackSessionId == session else { return }
                // No hard probe: CDN may block the probe yet serve
                // AVPlayer via the resource loader. Present and let
                // first-frame/failure decide; failure -> Theater.
                self.presentNativePlayer(session: session,
                    streamURL: streamURL, kind: kind,
                    referer: primaryReferer, origin: primaryOrigin,
                    userAgent: userAgent, cookie: cookieHeader,
                    fallbackReferer: fallbackReferer,
                    fallbackOrigin: fallbackOrigin,
                    startTime: startTime, rate: rate,
                    parentURL: parentURL, resume: resume,
                    autoStartPiP: autoStartPiP)
            }
            if let customUserAgent = self.webView.customUserAgent,
               !customUserAgent.isEmpty {
                validateAndPresent(customUserAgent)
            } else if let sniffedUserAgent, !sniffedUserAgent.isEmpty {
                validateAndPresent(sniffedUserAgent)
            } else {
                self.webView.evaluateJavaScript("navigator.userAgent") { [weak self] value, _ in
                    guard let self, self.playbackSessionId == session else { return }
                    validateAndPresent(value as? String)
                }
            }
        }
    }

    private func presentNativePlayer(session: UInt64, streamURL: URL,
        kind: StreamKind, referer: String?, origin: String?,
        userAgent: String?, cookie: String, fallbackReferer: String?,
        fallbackOrigin: String?, startTime: Double, rate: Double,
        parentURL: String?, resume: Double?, autoStartPiP: Bool) {
        guard playbackSessionId == session, !isNativePlayerPresented else { return }
        var headers: [String: String] = [:]
        if let referer { headers["Referer"] = referer }
        if let origin { headers["Origin"] = origin }
        if let userAgent { headers["User-Agent"] = userAgent }
        TabManager.shared.activeTab?.lastValidStream = CachedStream(
            url: streamURL, headers: headers,
            lastKnownTime: startTime, capturedAt: Date(), kind: kind,
            pageURL: parentURL,
            frameHost: referer.flatMap { URL(string: $0)?.host?.lowercased() },
            isValidated: true)
        let player = NativePlayerViewController(
            streamURL: streamURL, referer: referer, origin: origin,
            userAgent: userAgent, cookieHeader: cookie,
            fallbackReferer: fallbackReferer, fallbackOrigin: fallbackOrigin,
            startTime: startTime, rate: rate, title: webView.title,
            pageURL: parentURL, resumeBannerSeconds: resume ?? 0,
            nextEpisodeURL: nextEpisodeURL, autoStartPiP: autoStartPiP,
            sessionId: session)
        player.onNextEpisode = { [weak self] in
            guard let self, self.playbackSessionId == session else { return }
            self.isNativePlayerPresented = false
            self.nextPlaybackSession()
            self.openNextEpisode()
        }
        player.onClose = { [weak self] position in
            guard let self, self.playbackSessionId == session else { return }
            self.isNativePlayerPresented = false
            self.didResumeCurrentSession = false
            if position > 0 {
                TabManager.shared.activeTab?.lastValidStream?.lastKnownTime = position
                self.lastCurrentTime = position
            }
            self.nextPlaybackSession()
            self.restorePageInsetsAfterPlayer()
        }
        player.onReadyToPlay = { [weak self] in
            guard let self, self.playbackSessionId == session else { return }
            self.broadcastToFrames("KINOX_PAUSE_ALL")
        }
        player.onFailureFallback = { [weak self] position, code, message in
            guard let self, self.playbackSessionId == session else { return }
            self.isNativePlayerPresented = false
            if position > 0 {
                TabManager.shared.activeTab?.lastValidStream?.lastKnownTime = position
                self.lastCurrentTime = position
            }
            NSLog("KinoX session=%llu native fallback code=%ld",
                  session, code ?? 0)
            self.nextPlaybackSession()
            // Restore page insets first; Theater entry then zeroes
            // them again on purpose for full-screen video.
            self.restorePageInsetsAfterPlayer()
            // Real load failure (after the player's own retries)
            // while Vượt chặn is on: the stream may only be
            // reachable direct, or the proxy could not carry it.
            // Offer one tap to turn bypass off and reopen Trình
            // phát with the same captured stream; Hủy keeps the
            // normal Theater fallback.
            if BypassManager.shared.mode != .off,
               !self.didRetryAfterDisablingBypass {
                self.offerDisableBypassAndReopen(
                    streamURL: streamURL, autoStartPiP: autoStartPiP,
                    fallbackMessage: message)
            } else {
                self.enterTheaterFallback(
                    message: message ?? "Nguồn này chỉ phát được trên web")
            }
        }
        player.modalPresentationStyle = .fullScreen
        player.view.backgroundColor = .black
        isNativePlayerPresented = true
        present(player, animated: true)
    }

    /// Builds a `Cookie` header from cookies matching only the stream
    /// host, the player iframe host and the parent page host (never the
    /// whole webview cookie jar), formatted `name=value; name2=value2`.
    static func cookieHeader(from cookies: [HTTPCookie], streamURL: URL, referrers: [String?]) -> String {
        var hosts: [String] = []
        if let host = streamURL.host { hosts.append(host.lowercased()) }
        for referrer in referrers {
            if let referrer, let host = URL(string: referrer)?.host {
                hosts.append(host.lowercased())
            }
        }
        let matching = cookies.filter { cookie in
            let domain = cookie.domain.lowercased()
            let bareDomain = domain.hasPrefix(".") ? String(domain.dropFirst()) : domain
            return hosts.contains { host in
                host == bareDomain || host.hasSuffix("." + bareDomain)
            }
        }
        return matching
            .map { "\($0.name)=\($0.value)" }
            .joined(separator: "; ")
    }

    /// `scheme://host[:port]` of a URL string, for the Origin header.
    static func originString(from urlString: String?) -> String? {
        guard let urlString, let url = URL(string: urlString),
              let scheme = url.scheme, let host = url.host else { return nil }
        if let port = url.port {
            return "\(scheme)://\(host):\(port)"
        }
        return "\(scheme)://\(host)"
    }

    /// One-tap recovery when Trình phát truly failed to load
    /// while Vượt chặn was on: turn bypass off, re-apply to the
    /// data store, then reopen the same stream. No manual steps.
    private func offerDisableBypassAndReopen(
        streamURL: URL, autoStartPiP: Bool, fallbackMessage: String?
    ) {
        let pageHost = webView.url?.host?.lowercased()
        // Let the failed player finish dismissing before presenting.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { [weak self] in
            guard let self, !self.isNativePlayerPresented,
                  !self.isTheaterActive,
                  self.presentedViewController == nil,
                  self.webView.url?.host?.lowercased() == pageHost
            else { return }
            let alert = UIAlertController(
                title: "Không tải được nguồn phim",
                message: "Trình phát không tải được khi đang bật "
                    + "Vượt chặn. Tắt Vượt chặn và mở lại Trình phát?",
                preferredStyle: .alert)
            alert.addAction(UIAlertAction(
                title: "Tắt Vượt chặn & Mở Trình phát",
                style: .default) { [weak self] _ in
                guard let self else { return }
                self.didRetryAfterDisablingBypass = true
                BypassManager.shared.mode = .off
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    _ = await BypassManager.shared.apply(
                        to: self.webView.configuration.websiteDataStore)
                    self.updateShieldButton()
                    guard !self.isNativePlayerPresented,
                          self.webView.url?.host?.lowercased() == pageHost
                    else { return }
                    // Same captured stream, fresh session inside
                    // openNativePlayer; no page reload needed since
                    // the stream URL/headers are already captured.
                    self.openNativePlayer(
                        streamURL: streamURL,
                        autoStartPiP: autoStartPiP)
                }
            })
            alert.addAction(UIAlertAction(
                title: "Hủy", style: .cancel) { [weak self] _ in
                self?.enterTheaterFallback(
                    message: fallbackMessage
                        ?? "Nguồn này chỉ phát được trên web")
            })
            present(alert, animated: true)
        }
    }

    /// Native failed / blob source: play on the web video itself,
    /// full-screen black, KinoX controls, no URL bar. Exit restores.
    private func enterTheaterFallback(message: String?) {
        guard !isTheaterActive else {
            if let message { showToast(message, seconds: 2.5) }
            return
        }
        dismissGlassUtilityMenu()
        isTheaterActive = true
        // Floating-bar insets must not push the video down and cut
        // subtitles in landscape Theater.
        webView.scrollView.contentInset = .zero
        webView.scrollView.verticalScrollIndicatorInsets = .zero
        webView.scrollView.contentOffset = .zero
        barsController?.isAutoHideEnabled = false
        barsController?.setVideoPlayingMode(true)
        view.backgroundColor = .black
        addressContainer.isHidden = true
        navToolbar.isHidden = true
        floatingPlayerButton.isHidden = true
        speedDialView.isHidden = true
        NSLayoutConstraint.deactivate(topModeConstraints + bottomModeConstraints)
        NSLayoutConstraint.activate(theaterConstraints)
        overlayView.setTitle(webView.title)
        overlayView.setNextEpisodeVisible(nextEpisodeURL != nil)
        overlayView.show()
        view.bringSubviewToFront(overlayView)
        setNeedsStatusBarAppearanceUpdate()
        view.layoutIfNeeded()
        let expected = streamFrameURL
            ?? activeVideoFrame?.request.url?.absoluteString
        if let expected {
            let literal = Self.javaScriptStringLiteral(expected)
            evaluateInMainFrame(
                "window.__playerControl && window.__playerControl.enterIframeTheater(true, \(literal));")
        } else {
            evaluateInMainFrame(
                "window.__playerControl && window.__playerControl.enterIframeTheater(true);")
        }
        evaluateInVideoFrame(
            "window.__playerControl && window.__playerControl.enterTheaterMode(true);"
            + "window.top && window.top.postMessage({type:'__MYBROWSER_FIND_VIDEO_IFRAME'},'*');"
            + "window.__playerControl && window.__playerControl.play();")
        if let message { showToast(message, seconds: 2.5) }
    }

    /// Exit Theater and restore browser chrome/page exactly.
    private func exitTheaterFallback() {
        saveHistoryNow()
        didResumeCurrentSession = false
        isTheaterActive = false
        barsController?.isAutoHideEnabled = speedDialView.isHidden
        barsController?.setVideoPlayingMode(isVideoPlaying)
        view.backgroundColor = UIColor(red: 0.04, green: 0.05, blue: 0.08, alpha: 1)
        OrientationManager.force(.portrait, on: self)
        evaluateInVideoFrame("window.__playerControl && window.__playerControl.enterTheaterMode(false);")
        evaluateInMainFrame("window.__playerControl && window.__playerControl.enterIframeTheater(false);")
        overlayView.hide()
        NowPlayingManager.shared.clear()
        addressContainer.isHidden = false
        navToolbar.isHidden = false
        NSLayoutConstraint.deactivate(theaterConstraints)
        applyAddressBarPosition(AddressBarPosition.current, animated: false)
        restorePageInsetsAfterPlayer()
        setNeedsStatusBarAppearanceUpdate()
        updateFloatingButtonVisibility()
        applyForceDark()
    }

    /// After leaving the player, re-apply the floating-bar content
    /// insets and, if the page was near the top, snap it back under
    /// the URL pill instead of leaving the web header tucked under
    /// the status bar (Theater zeroed the insets/offset on entry).
    private func restorePageInsetsAfterPlayer() {
        view.layoutIfNeeded()
        barsController?.updateContentInsets()
        if webView.scrollView.contentOffset.y < 20 {
            webView.scrollView.contentOffset.y =
                -webView.scrollView.contentInset.top
        }
    }
}

// MARK: - UITextFieldDelegate

extension BrowserViewController: UITextFieldDelegate {
    func textFieldDidBeginEditing(_ textField: UITextField) {
        barsController?.isAutoHideEnabled = false
        if !speedDialView.isHidden {
            speedDialView.setSearchActive(true)
        }
        updatePillButtons()
        updateSuggestions()
        if AddressBarPosition.current == .bottom {
            if #available(iOS 26.0, *) {
                // Do not animate the ancestor alpha of native glass.
                navToolbar.isHidden = true
            } else {
                UIView.animate(withDuration: 0.2) { self.navToolbar.alpha = 0 }
            }
        }
    }

    func textFieldDidEndEditing(_ textField: UITextField) {
        barsController?.isAutoHideEnabled =
            speedDialView.isHidden && !isTheaterActive
        if !speedDialView.isHidden {
            speedDialView.setSearchActive(false)
            addressContainer.isHidden = true
        }
        suggestionPanel.isHidden = true
        updatePillButtons()
        if #available(iOS 26.0, *) {
            navToolbar.isHidden = isTheaterActive
        } else {
            UIView.animate(withDuration: 0.2) { self.navToolbar.alpha = 1 }
        }
    }

    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        loadAddress(textField.text ?? "")
        textField.resignFirstResponder()
        return true
    }
}

// MARK: - WKNavigationDelegate

extension BrowserViewController: WKNavigationDelegate {
    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
    ) {
        guard AdBlockManager.shared.isEnabled,
              navigationAction.targetFrame?.isMainFrame == true,
              let url = navigationAction.request.url,
              let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let currentHost = webView.url?.host?.lowercased(),
              let targetHost = url.host?.lowercased(),
              Self.mainDomain(of: currentHost)
                != Self.mainDomain(of: targetHost),
              AdBlockManager.isBlockedRedirect(url)
        else {
            decisionHandler(.allow)
            return
        }
        showToast("Đã chặn 1 trang quảng cáo", seconds: 1.5)
        decisionHandler(.cancel)
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        guard webView === self.webView else { return }
        progressView.isHidden = false
        nextPlaybackSession()
        // Cache survives pause / same-page reloads; only a real page
        // change (different host or path) invalidates it.
        if let tab = TabManager.shared.activeTab,
           let newURL = webView.url {
            let oldURL = URL(string: tab.currentPageBaseURL)
            if oldURL?.host != newURL.host || oldURL?.path != newURL.path {
                tab.lastValidStream = nil
            }
            tab.currentPageBaseURL = newURL.absoluteString
        }
        // Navigating away cancels any pending prime-open so a late
        // report from the old page cannot open the player here.
        // (resetVideoState below also clears it; explicit per spec.)
        primeTimeoutTask?.cancel()
        primeTimeoutTask = nil
        pendingPrimeOpen = false
        pendingPrimePiP = false
        didRetryAfterDisablingBypass = false
        antiAdblockTask?.cancel()
        AdBlockManager.shared.applyForHost(webView.url?.host)
        applyBypassProfileIfNeeded(host: webView.url?.host)
        resetVideoState()
        updateNavigationButtons()
        updatePillButtons()
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard webView === self.webView else { return }
        progressView.isHidden = true
        updateNavigationButtons()
        updatePillButtons()
        if !isIncognito, let url = webView.url?.absoluteString, url.hasPrefix("http") {
            UserDefaults.standard.set(url, forKey: "last_visited_url")
            UserDefaults.standard.set(webView.title ?? "", forKey: "last_visited_title")
        }
        applyForceDark()
        if let tab = TabManager.shared.activeTab, tab.savedScrollY > 0 {
            let y = tab.savedScrollY
            tab.savedScrollY = 0
            webView.scrollView.setContentOffset(
                CGPoint(x: 0, y: y), animated: false)
        }
        TabManager.shared.saveSession(
            activeScrollY: Double(webView.scrollView.contentOffset.y))
        scheduleAntiAdblockCheck()
        scanNextEpisode()
        if hasDetectedVideo {
            scheduleAutoOpenFromHistory(event: "videoDetected", duration: lastDuration)
        }
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        progressView.isHidden = true
        updateNavigationButtons()
    }

    func webView(
        _ webView: WKWebView,
        didFailProvisionalNavigation navigation: WKNavigation!,
        withError error: Error
    ) {
        progressView.isHidden = true
        updateNavigationButtons()
        let nsError = error as NSError
        // -999 is a cancelled load (redirect / stopLoading), not a block.
        guard nsError.code != NSURLErrorCancelled,
              BypassManager.shared.mode == .dpi else { return }
        let blockCodes: Set<Int> = [
            NSURLErrorTimedOut,
            NSURLErrorCannotConnectToHost,
            NSURLErrorNetworkConnectionLost,
            NSURLErrorSecureConnectionFailed
        ]
        guard blockCodes.contains(nsError.code) else { return }
        let failedURL = (nsError.userInfo[NSURLErrorFailingURLStringErrorKey] as? String)
            ?? webView.url?.absoluteString ?? ""
        guard !failedURL.isEmpty, lastAutoFallbackURL != failedURL else { return }
        lastAutoFallbackURL = failedURL
        if BypassManager.shared.autoFallbackToProxy {
            showToast("DPI không qua, đang săn Proxy Free...", seconds: 12)
            huntFreeProxy(reloadAfter: true)
        } else {
            showBlockedBanner()
        }
    }
}

// MARK: - WKUIDelegate

extension BrowserViewController: WKUIDelegate {
    func webView(
        _ webView: WKWebView,
        createWebViewWith configuration: WKWebViewConfiguration,
        for navigationAction: WKNavigationAction,
        windowFeatures: WKWindowFeatures
    ) -> WKWebView? {
        // target="_blank" / window.open: never spawn a real second
        // web view. Same main domain loads in place; with ad-block on,
        // a cross-domain pop-up is treated as a popunder and blocked.
        guard navigationAction.targetFrame == nil,
              let url = navigationAction.request.url else { return nil }
        let requestDomain = Self.mainDomain(of: url.host)
        let currentDomain = Self.mainDomain(of: webView.url?.host)
        let authHosts = ["google.com", "facebook.com", "apple.com",
            "github.com", "discord.com", "telegram.org", "t.me"]
        let isAuth = authHosts.contains {
            (url.host?.lowercased() ?? "").hasSuffix($0)
        }
        let sameSite = requestDomain != nil && requestDomain == currentDomain
        if AdBlockManager.shared.isEnabled,
           !AdBlockManager.shared.isWhitelisted(host: webView.url?.host),
           !sameSite, !isAuth {
            // Ad / stranger cross-domain pop-ups blocked;
            // same-site, subdomains and OAuth load in this tab.
            showToast("Đã chặn 1 trang quảng cáo", seconds: 1.5)
            return nil
        }
        if AdBlockManager.isBlockedRedirect(url), !isAuth {
            showToast("Đã chặn 1 trang quảng cáo", seconds: 1.5)
            return nil
        }
        hideSpeedDial()
        webView.load(navigationAction.request)
        return nil
    }

    /// Registrable-ish main domain: last two labels, so m./www.
    /// subdomains of the same site compare equal.
    static func mainDomain(of host: String?) -> String? {
        guard let host = host?.lowercased(), !host.isEmpty else { return nil }
        let labels = host.split(separator: ".")
        guard labels.count > 2 else { return host }
        return labels.suffix(2).joined(separator: ".")
    }
}

// MARK: - WKScriptMessageHandler

extension BrowserViewController: WKScriptMessageHandler {
    func userContentController(
        _ userContentController: WKUserContentController,
        didReceive message: WKScriptMessage
    ) {
        guard message.webView === webView,
              let body = message.body as? [String: Any] else { return }
        if message.name == "kinoxPlayerAction" {
            let action = body["action"] as? String
            guard action == "launch" || action == "pip" else { return }
            if message.frameInfo.isMainFrame == false {
                activeVideoFrame = message.frameInfo
            }
            handleLaunchPlayerRequest(
                src: body["src"] as? String ?? "",
                currentTime: (body["currentTime"] as? NSNumber)?
                    .doubleValue ?? 0,
                pip: action == "pip"
            )
            return
        }
        guard message.name == "videoBridge" else { return }

        let event = body["event"] as? String ?? ""
        let currentTime = (body["currentTime"] as? NSNumber)?.doubleValue ?? 0
        let duration = (body["duration"] as? NSNumber)?.doubleValue ?? 0
        let paused = (body["paused"] as? NSNumber)?.boolValue ?? true
        let rate = (body["rate"] as? NSNumber)?.doubleValue ?? 1

        // Remember WHICH frame owns the video. Film sites embed the player
        // in a cross-origin iframe; without this, control commands land in
        // the main frame (which has no <video>) and do nothing.
        let isValidVideo = (body["isValidVideo"] as? NSNumber)?.boolValue ?? false

        // Server switch on the same page: a valid video now reports
        // from a different frame than the one that owns the cached
        // stream. Drop the old server's stream/candidates before
        // anything below merges into them, and adopt the new frame
        // immediately so Theater fallback targets the visible
        // player instead of the stale (often hidden) old iframe.
        // Identity is scheme/host/path only: query strings differ
        // between the iframe request URL and location.href and must
        // not reset on every event from the same frame.
        if (event == "videoDetected" || event == "play"), isValidVideo,
           let frameURL = message.frameInfo.request.url,
           let currentFrameURL = streamFrameURL, !currentFrameURL.isEmpty,
           Self.frameIdentity(frameURL.absoluteString)
               != Self.frameIdentity(currentFrameURL) {
            TabManager.shared.activeTab?.lastValidStream = nil
            detectedVideos = []
            manualSelectedVideoURL = nil
            detectedStreamURL = nil
            detectedStreamPriority = Int.max
            activeVideoFrame = message.frameInfo
            streamFrameURL = frameURL.absoluteString
        }

        let videoEvents: Set<String> = [
            "videoDetected", "play", "pause", "timeupdate",
            "loadedmetadata", "seeked", "ratechange", "ended",
            "theaterOn", "theaterOff"
        ]
        if videoEvents.contains(event), isValidVideo {
            activeVideoFrame = message.frameInfo
            hasDetectedVideo = true
        }

        var headers: [String: String] = [:]
        // Exact keys of the frame that sniffed the stream:
        // referer = iframe location.href, origin = iframe origin.
        if let referer = body["referer"] as? String, !referer.isEmpty {
            headers["Referer"] = referer
            streamFrameURL = referer
        } else if let frameURL = body["frameURL"] as? String, !frameURL.isEmpty {
            headers["Referer"] = frameURL
            streamFrameURL = frameURL
        } else if let pageURL = body["pageURL"] as? String, !pageURL.isEmpty {
            headers["Referer"] = pageURL
            streamFrameURL = pageURL
        }
        if let origin = body["origin"] as? String, !origin.isEmpty {
            headers["Origin"] = origin
            streamFrameOrigin = origin
        } else if let frameOrigin = body["frameOrigin"] as? String, !frameOrigin.isEmpty {
            headers["Origin"] = frameOrigin
            streamFrameOrigin = frameOrigin
        }
        if let referrer = body["referrer"] as? String, !referrer.isEmpty {
            streamReferrer = referrer
        }
        if let userAgent = body["userAgent"] as? String, !userAgent.isEmpty {
            headers["User-Agent"] = userAgent
            streamUserAgent = userAgent
        }
        let pageTitle = body["title"] as? String ?? webView.title ?? ""

        // DOM candidates from the scorer (multi-video pages).
        if let rawCandidates = body["candidates"] as? [Any] {
            let candidates = rawCandidates.compactMap {
                $0 as? [String: Any]
            }
            for candidate in candidates {
                guard let raw = candidate["url"] as? String,
                      let url = URL(string: raw),
                      Self.isCleanStreamURL(url)
                else { continue }
                mergeDetectedVideo(DetectedVideo(
                    url: url,
                    title: candidate["title"] as? String ?? pageTitle,
                    duration: (candidate["duration"] as? NSNumber)?
                        .doubleValue ?? 0,
                    isHLS: (candidate["isHLS"] as? NSNumber)?.boolValue
                        ?? url.path.lowercased().hasSuffix(".m3u8"),
                    headers: headers,
                    timestamp: Date(),
                    score: (candidate["score"] as? NSNumber)?.doubleValue ?? 0,
                    isLastPlayed: (candidate["isLastPlayed"] as? NSNumber)?
                        .boolValue ?? false,
                    isPlaying: !((candidate["paused"] as? NSNumber)?
                        .boolValue ?? true),
                    priority: 1,
                    frame: message.frameInfo
                ))
            }
            if !candidates.isEmpty, isValidVideo {
                activeVideoFrame = message.frameInfo
            }
        }

        if let stream = (body["url"] as? String) ?? (body["streamURL"] as? String),
           !stream.isEmpty,
           let url = URL(string: stream),
           Self.isCleanStreamURL(url) {
            let priority = (body["streamPriority"] as? NSNumber)?.intValue ?? 2
            mergeDetectedVideo(DetectedVideo(
                url: url,
                title: pageTitle,
                // Payload duration belongs to the DOM owner, which may
                // not be this network source; candidate merge fills it.
                duration: 0,
                isHLS: url.path.lowercased().hasSuffix(".m3u8"),
                headers: headers,
                timestamp: Date(),
                score: (body["score"] as? NSNumber)?.doubleValue ?? 0,
                isLastPlayed: (body["isLastPlayed"] as? NSNumber)?
                    .boolValue ?? false,
                isPlaying: !paused,
                priority: priority,
                frame: message.frameInfo
            ))
            if activeVideoFrame == nil {
                activeVideoFrame = message.frameInfo
            }
        }

        if event != "streamDetected", event != "candidates", isValidVideo {
            lastCurrentTime = currentTime
            lastDuration = duration
            lastRate = rate
            isVideoPlaying = !paused && event != "ended"
            overlayView.update(
                currentTime: currentTime,
                duration: duration,
                paused: paused,
                rate: rate
            )
            if isTheaterActive {
                NowPlayingManager.shared.update(
                    title: webView.title, currentTime: currentTime,
                    duration: duration, rate: paused ? 0 : rate
                )
            }
            if event == "pause" {
                saveHistoryNow()
            } else if !paused {
                saveHistoryThrottled()
            }
        }
        if event == "fullscreenRequested" {
            // The web player asked for fullscreen: open the app player
            // instead. Guard against loops/duplicates while the app
            // player is already open or was just auto-opened.
            let now = Date()
            let recentlyOpened = lastAutoOpenAt.map { now.timeIntervalSince($0) < 2 } ?? false
            if isValidVideo, !isTheaterActive, !isNativePlayerPresented, !recentlyOpened {
                lastAutoOpenAt = now
                activeVideoFrame = message.frameInfo
                hasDetectedVideo = true
                floatingPlayerTapped()
            }
        }
        if event == "ended" {
            isVideoPlaying = false
        }
        // "Phát mồi" payoff: the primed web playback just reported
        // a clean stream or a valid video. State above (candidates,
        // activeVideoFrame, streamFrameURL) is already merged, so
        // openPlayer reads the fresh source. Clear pending first
        // so this opens exactly once and never re-primes on failure.
        if pendingPrimeOpen {
            let cleanStream = ((body["url"] as? String)
                ?? (body["streamURL"] as? String))
                .flatMap(URL.init(string:))
                .map(Self.isCleanStreamURL) ?? false
            let primeEvidence = (event == "streamDetected" && cleanStream)
                || ((event == "videoDetected" || event == "play")
                    && isValidVideo)
            if primeEvidence {
                primeTimeoutTask?.cancel()
                primeTimeoutTask = nil
                pendingPrimeOpen = false
                let pip = pendingPrimePiP
                pendingPrimePiP = false
                if !isNativePlayerPresented, !isTheaterActive {
                    openPlayer(autoPlay: true, pip: pip)
                }
            }
        }
        scheduleAutoOpenFromHistory(event: event, duration: duration)
        updateFloatingButtonVisibility()
    }

    /// Scheme/host/port/path identity of a frame URL, ignoring
    /// query and fragment, for server-switch detection.
    static func frameIdentity(_ urlString: String) -> String {
        guard let components = URLComponents(string: urlString),
              let scheme = components.scheme?.lowercased(),
              let host = components.host?.lowercased() else {
            return urlString
        }
        let port = components.port.map { ":\($0)" } ?? ""
        return "\(scheme)://\(host)\(port)\(components.path)"
    }

    static func isCleanStreamURL(_ url: URL) -> Bool {
        let path = url.path.lowercased()
        guard path.hasSuffix(".m3u8") || path.hasSuffix(".mp4") else {
            return false
        }
        return !isAdStreamURL(url)
    }
}

// MARK: - VideoOverlayViewDelegate

extension BrowserViewController: VideoOverlayViewDelegate {
    func overlayDidTapPlayPause(_ overlay: VideoOverlayView) {
        evaluateInVideoFrame("window.__playerControl && window.__playerControl.togglePlay();")
    }

    func overlay(_ overlay: VideoOverlayView, didSeekTo seconds: Double) {
        evaluateInVideoFrame("window.__playerControl && window.__playerControl.seekTo(\(seconds));")
    }

    func overlay(_ overlay: VideoOverlayView, didSeekBy seconds: Double) {
        evaluateInVideoFrame("window.__playerControl && window.__playerControl.seekBy(\(seconds));")
    }

    func overlay(_ overlay: VideoOverlayView, didChangeRate rate: Double) {
        evaluateInVideoFrame("window.__playerControl && window.__playerControl.setRate(\(rate));")
    }

    func overlay(_ overlay: VideoOverlayView, didSetTemporaryRate rate: Double) {
        // Press-and-hold boost in the video frame; selected rate in the
        // controls is untouched and restored on release.
        evaluateInVideoFrame("window.__playerControl && window.__playerControl.setRate(\(rate));")
    }

    func overlay(_ overlay: VideoOverlayView, didToggleLoop isLooping: Bool) {
        evaluateInVideoFrame(
            "window.__playerControl && window.__playerControl.setLoop(\(isLooping));"
        )
    }

    func overlay(_ overlay: VideoOverlayView, didToggleGestures enabled: Bool) {
        // Swipe gestures live inside PlayerControlsView; nothing to do.
        _ = enabled
    }

    func overlayDidTapExit(_ overlay: VideoOverlayView) {
        exitTheaterFallback()
    }

    func overlayDidTapRotate(_ overlay: VideoOverlayView) {
        // Exactly one mask at a time so the geometry request wins over
        // the Control Center portrait lock.
        let target: UIInterfaceOrientationMask =
            OrientationManager.lockMask == .portrait ? .landscapeRight : .portrait
        OrientationManager.force(target, on: self)
    }

    func overlayDidTapPiP(_ overlay: VideoOverlayView) {
        evaluateInVideoFrame("window.__myBrowserEnterPiP && window.__myBrowserEnterPiP();")
    }

    func overlay(_ overlay: VideoOverlayView, didToggleFill isFill: Bool) {
        evaluateInVideoFrame(
            "window.__myBrowserSetFill && window.__myBrowserSetFill(\(isFill));"
        )
    }

    func overlayDidTapNextEpisode(_ overlay: VideoOverlayView) {
        openNextEpisode()
    }

    func overlayDidTapDownload(_ overlay: VideoOverlayView) {
        guard let streamURL = detectedStreamURL else {
            showToast("Chưa bắt được link phim để tải", seconds: 2)
            return
        }
        let title = webView.title ?? "Phim KinoX"
        let referer = streamFrameURL ?? webView.url?.absoluteString
        let userAgent = streamUserAgent
        webView.configuration.websiteDataStore.httpCookieStore.getAllCookies { [weak self] cookies in
            guard let self else { return }
            let cookie = Self.cookieHeader(
                from: cookies, streamURL: streamURL,
                referrers: [referer, self.webView.url?.absoluteString]
            )
            var headers: [String: String] = [:]
            if let referer { headers["Referer"] = referer }
            if let userAgent { headers["User-Agent"] = userAgent }
            if !cookie.isEmpty { headers["Cookie"] = cookie }
            DownloadManager.shared.start(title: title, url: streamURL, headers: headers)
            self.showToast("Đang tải phim về máy...", seconds: 2)
        }
    }

    func overlaySleepTimerDidFire(_ overlay: VideoOverlayView) {
        saveHistoryNow()
        evaluateInVideoFrame("window.__playerControl && window.__playerControl.pause();")
    }
}
