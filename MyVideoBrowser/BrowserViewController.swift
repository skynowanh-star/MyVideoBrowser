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
    /// Bottom navigation toolbar, always docked at the bottom.
    private let navToolbar = UIVisualEffectView(
        effect: UIBlurEffect(style: .systemUltraThinMaterial)
    )
    private let navHairline = UIView()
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
    private let historyButton = UIButton(type: .system)
    private let shieldButton = UIButton(type: .system)
    private let settingsButton = UIButton(type: .system)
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
    private var isVideoPlaying = false
    private var isTheaterActive = false
    private var isNativePlayerPresented = false
    private var lastAutoOpenAt: Date?
    /// Stream hosts whose native playback already failed (e.g. -12642).
    /// Reopening a stream from one of these goes straight to Theater
    /// instead of flashing a black native player first.
    private var failedNativeHosts: Set<String> = []
    private var lastHistorySaveTime: CFTimeInterval = 0
    private var didResumeCurrentSession = false
    /// One-tap history reopen: after loading a history URL, the first
    /// real video detection auto-opens the player and resumes.
    private var shouldAutoPlayFromHistory = false
    private var autoPlayTimeoutTask: DispatchWorkItem?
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
        view.backgroundColor = ThemeManager.background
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
        // Home screen is the speed dial, not a web page.
        showSpeedDial()
    }

    override func traitCollectionDidChange(_ previousTraitCollection: UITraitCollection?) {
        super.traitCollectionDidChange(previousTraitCollection)
        urlPill.layer.borderColor = ThemeManager.cardBorder.cgColor
        suggestionPanel.layer.borderColor = ThemeManager.cardBorder.cgColor
        blockedBanner.layer.borderColor = ThemeManager.cardBorder.cgColor
        historyToast.layer.borderColor = ThemeManager.cardBorder.cgColor
        setNeedsStatusBarAppearanceUpdate()
    }

    deinit {
        progressObservation?.invalidate()
        NotificationCenter.default.removeObserver(self)
    }

    @objc private func appWillResignActive() {
        saveHistoryNow()
    }

    @objc private func appWillEnterForeground() {
        BypassManager.shared.restartDPIOnForeground(
            dataStore: webView.configuration.websiteDataStore
        )
    }

    // MARK: - Watch history

    /// Saves the current web-video position under the film page URL.
    private func saveHistoryNow() {
        // While the native player is up it owns history saving; the web
        // video is paused at a stale position and must not overwrite it.
        guard !isNativePlayerPresented,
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

    private func setupWebView() {
        let configuration = WKWebViewConfiguration()
        configuration.allowsInlineMediaPlayback = true
        configuration.allowsPictureInPictureMediaPlayback = true
        configuration.mediaTypesRequiringUserActionForPlayback = []
        configuration.allowsAirPlayForMediaPlayback = true

        let userContentController = WKUserContentController()
        let userScript = WKUserScript(
            source: VideoBridgeScript.source,
            injectionTime: .atDocumentStart,
            forMainFrameOnly: false
        )
        userContentController.addUserScript(userScript)
        userContentController.add(WeakScriptMessageHandler(delegate: self), name: "videoBridge")
        configuration.userContentController = userContentController
        AdBlockManager.shared.apply(to: userContentController)

        webView = WKWebView(frame: .zero, configuration: configuration)
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = true
        webView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(webView)

        progressObservation = webView.observe(\.estimatedProgress, options: [.new]) { [weak self] webView, _ in
            DispatchQueue.main.async {
                guard let self else { return }
                let progress = Float(webView.estimatedProgress)
                self.progressView.setProgress(progress, animated: true)
                self.progressView.isHidden = progress >= 1.0 || progress <= 0.0
            }
        }
    }

    private func setupGlassBrowserUI() {
        // Safari-style: transparent address container with one floating
        // glass pill; toolbar is edge-to-edge blur with a hairline.
        addressContainer.backgroundColor = .clear
        addressContainer.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(addressContainer)
        navToolbar.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(navToolbar)
        navHairline.backgroundColor = ThemeManager.separator
        navHairline.translatesAutoresizingMaskIntoConstraints = false
        navToolbar.contentView.addSubview(navHairline)

        urlPill.backgroundColor = ThemeManager.pillSurface
        urlPill.layer.cornerRadius = 21
        urlPill.layer.borderWidth = 0.5
        urlPill.layer.borderColor = ThemeManager.cardBorder.cgColor
        urlPill.layer.shadowColor = UIColor.black.cgColor
        urlPill.layer.shadowOpacity = 0.12
        urlPill.layer.shadowRadius = 10
        urlPill.layer.shadowOffset = CGSize(width: 0, height: 3)
        urlPill.translatesAutoresizingMaskIntoConstraints = false
        addressContainer.addSubview(urlPill)

        searchIcon.image = UIImage(
            systemName: "magnifyingglass",
            withConfiguration: UIImage.SymbolConfiguration(pointSize: 14, weight: .medium)
        )
        searchIcon.tintColor = ThemeManager.secondaryText
        searchIcon.contentMode = .scaleAspectFit
        searchIcon.translatesAutoresizingMaskIntoConstraints = false
        urlPill.addSubview(searchIcon)

        urlTextField.borderStyle = .none
        urlTextField.textColor = ThemeManager.primaryText
        urlTextField.tintColor = ThemeManager.accent
        urlTextField.font = .systemFont(ofSize: 15)
        urlTextField.attributedPlaceholder = NSAttributedString(
            string: "Tìm kiếm hoặc nhập URL",
            attributes: [.foregroundColor: ThemeManager.secondaryText]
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

        pinButton.tintColor = ThemeManager.secondaryText
        pinButton.translatesAutoresizingMaskIntoConstraints = false
        pinButton.addTarget(self, action: #selector(pinTapped), for: .touchUpInside)
        urlPill.addSubview(pinButton)

        reloadButton.tintColor = ThemeManager.secondaryText
        reloadButton.translatesAutoresizingMaskIntoConstraints = false
        reloadButton.addTarget(self, action: #selector(reloadTapped), for: .touchUpInside)
        urlPill.addSubview(reloadButton)
        updatePillButtons()

        progressView.progressTintColor = ThemeManager.accent
        progressView.trackTintColor = .clear
        progressView.isHidden = true
        progressView.translatesAutoresizingMaskIntoConstraints = false
        addressContainer.addSubview(progressView)

        configureBarButton(backButton, symbol: "chevron.left", action: #selector(backTapped))
        configureBarButton(forwardButton, symbol: "chevron.right", action: #selector(forwardTapped))
        configureBarButton(homeButton, symbol: "house", action: #selector(homeTapped))
        configureBarButton(historyButton, symbol: "clock", action: #selector(historyTapped))
        configureBarButton(shieldButton, symbol: "shield", action: #selector(shieldTapped))
        configureBarButton(settingsButton, symbol: "gearshape", action: #selector(settingsTapped))

        navigationStack.axis = .horizontal
        navigationStack.distribution = .fillEqually
        navigationStack.alignment = .center
        navigationStack.translatesAutoresizingMaskIntoConstraints = false
        navigationStack.addArrangedSubview(backButton)
        navigationStack.addArrangedSubview(forwardButton)
        navigationStack.addArrangedSubview(homeButton)
        navigationStack.addArrangedSubview(historyButton)
        navigationStack.addArrangedSubview(shieldButton)
        navigationStack.addArrangedSubview(settingsButton)
        navToolbar.contentView.addSubview(navigationStack)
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
        pinButton.isHidden = editing
        let pinned = currentPageIsPinned()
        pinButton.setImage(
            UIImage(
                systemName: pinned ? "pin.fill" : "pin",
                withConfiguration: config
            ),
            for: .normal
        )
        pinButton.tintColor = pinned ? ThemeManager.accent : ThemeManager.secondaryText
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
        button.tintColor = ThemeManager.primaryText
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
    /// native player wins over Theater when possible.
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
        // Above the web view, below floating button / overlay / bars.
        view.insertSubview(speedDialView, aboveSubview: webView)
    }

    private func showSpeedDial() {
        speedDialView.refresh()
        speedDialView.isHidden = false
        urlTextField.text = ""
        updateFloatingButtonVisibility()
    }

    private func hideSpeedDial() {
        speedDialView.isHidden = true
        updateFloatingButtonVisibility()
    }

    private func layoutViews() {
        // Static internal layout of both glass bars.
        NSLayoutConstraint.activate([
            webView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: view.trailingAnchor),

            addressContainer.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            addressContainer.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            navToolbar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            navToolbar.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            navToolbar.bottomAnchor.constraint(equalTo: view.bottomAnchor),

            urlPill.topAnchor.constraint(
                equalTo: addressContainer.topAnchor, constant: 8
            ),
            urlPill.leadingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12
            ),
            urlPill.trailingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12
            ),
            urlPill.heightAnchor.constraint(equalToConstant: 42),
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
            pinButton.widthAnchor.constraint(equalToConstant: 34),
            pinButton.heightAnchor.constraint(equalToConstant: 34),
            pinButton.trailingAnchor.constraint(equalTo: reloadButton.leadingAnchor),
            reloadButton.centerYAnchor.constraint(equalTo: urlPill.centerYAnchor),
            reloadButton.widthAnchor.constraint(equalToConstant: 34),
            reloadButton.heightAnchor.constraint(equalToConstant: 34),
            reloadButton.trailingAnchor.constraint(equalTo: urlPill.trailingAnchor, constant: -6),

            navHairline.topAnchor.constraint(equalTo: navToolbar.contentView.topAnchor),
            navHairline.leadingAnchor.constraint(equalTo: navToolbar.leadingAnchor),
            navHairline.trailingAnchor.constraint(equalTo: navToolbar.trailingAnchor),
            navHairline.heightAnchor.constraint(equalToConstant: 0.5),

            suggestionPanel.leadingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12
            ),
            suggestionPanel.trailingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12
            ),

            progressView.bottomAnchor.constraint(equalTo: addressContainer.bottomAnchor),
            progressView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            progressView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            progressView.heightAnchor.constraint(equalToConstant: 2),

            navigationStack.topAnchor.constraint(
                equalTo: navToolbar.contentView.topAnchor, constant: 2
            ),
            navigationStack.leadingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12
            ),
            navigationStack.trailingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12
            ),
            navigationStack.heightAnchor.constraint(equalToConstant: 44),
            navigationStack.bottomAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -4
            ),

            historyToast.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            blockedBanner.centerXAnchor.constraint(equalTo: view.centerXAnchor),

            floatingPlayerButton.trailingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -14
            ),
            floatingPlayerButton.heightAnchor.constraint(equalToConstant: 40),

            speedDialView.topAnchor.constraint(equalTo: webView.topAnchor),
            speedDialView.leadingAnchor.constraint(equalTo: webView.leadingAnchor),
            speedDialView.trailingAnchor.constraint(equalTo: webView.trailingAnchor),
            speedDialView.bottomAnchor.constraint(equalTo: webView.bottomAnchor),

            overlayView.topAnchor.constraint(equalTo: view.topAnchor),
            overlayView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            overlayView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            overlayView.bottomAnchor.constraint(equalTo: view.bottomAnchor)
        ])

        // Top mode: address docked under the safe area, web view between
        // address bar and nav toolbar; floating UI sits above the toolbar.
        topModeConstraints = [
            addressContainer.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            webView.topAnchor.constraint(equalTo: addressContainer.bottomAnchor),
            webView.bottomAnchor.constraint(equalTo: navToolbar.topAnchor),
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
            equalTo: navToolbar.topAnchor
        )
        dockConstraint.priority = .defaultHigh
        bottomModeConstraints = [
            keyboardConstraint,
            dockConstraint,
            webView.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            webView.bottomAnchor.constraint(equalTo: addressContainer.topAnchor),
            historyToast.bottomAnchor.constraint(equalTo: addressContainer.topAnchor, constant: -14),
            blockedBanner.bottomAnchor.constraint(equalTo: addressContainer.topAnchor, constant: -14),
            floatingPlayerButton.bottomAnchor.constraint(equalTo: addressContainer.topAnchor, constant: -14),
            suggestionPanel.bottomAnchor.constraint(
                equalTo: addressContainer.topAnchor, constant: -8
            )
        ]
        theaterConstraints = [
            webView.topAnchor.constraint(equalTo: view.topAnchor),
            webView.bottomAnchor.constraint(equalTo: view.bottomAnchor)
        ]
        applyAddressBarPosition(AddressBarPosition.current, animated: false)
    }

    private func applyAddressBarPosition(_ position: AddressBarPosition, animated: Bool) {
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
        return components.url ?? homeURL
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

    @objc private func shieldTapped() {
        settingsTapped()
    }

    @objc private func settingsTapped() {
        let settings = BrowserSettingsViewController()
        settings.onAddressPositionChange = { [weak self] position in
            self?.applyAddressBarPosition(position, animated: true)
        }
        settings.onApplyBypass = { [weak self] in
            guard let self else { return }
            Task {
                let ok = await BypassManager.shared.apply(
                    to: self.webView.configuration.websiteDataStore
                )
                self.updateShieldButton()
                if BypassManager.shared.mode == .autoProxy,
                   BypassManager.shared.activeAutoProxyHost.isEmpty {
                    self.huntFreeProxy(reloadAfter: true)
                } else if ok {
                    self.webView.reload()
                } else {
                    self.showToast("Chưa áp dụng được vượt chặn (cần iOS 17+ / đủ host-port)", seconds: 3)
                }
            }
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
            shieldButton.tintColor = ThemeManager.primaryText
        case .dpi:
            shieldButton.tintColor = UIColor(
                red: 56 / 255, green: 189 / 255, blue: 248 / 255, alpha: 1
            )
        case .autoProxy, .manualProxy:
            shieldButton.tintColor = UIColor(
                red: 245 / 255, green: 158 / 255, blue: 11 / 255, alpha: 1
            )
        }
    }

    /// Generic glass toast reusing the history toast pill.
    private func showToast(_ text: String, seconds: Double) {
        historyToastLabel.text = text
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
        activeVideoFrame = nil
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
        floatingPlayerButton.isHidden = isTheaterActive || !hasDetectedVideo || !speedDialView.isHidden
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

    /// JSON-encodes a string into a safe JavaScript string literal.
    static func javaScriptStringLiteral(_ value: String) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: [value]),
              let json = String(data: data, encoding: .utf8),
              json.count >= 2 else {
            return "\"\""
        }
        return String(json.dropFirst().dropLast())
    }

    // MARK: - Opening the dedicated player (hybrid)

    @objc private func floatingPlayerTapped() {
        openPlayer(autoPlay: false)
    }

    private func openPlayer(autoPlay: Bool) {
        // Through a proxy/DPI tunnel AVPlayer would bypass the tunnel
        // (it does not use the web view proxy), so stay in Theater.
        if BypassManager.shared.mode != .off {
            enterTheaterFallback(autoPlay: autoPlay)
            return
        }
        if let streamURL = detectedStreamURL,
           !failedNativeHosts.contains(streamURL.host?.lowercased() ?? "") {
            openNativePlayer(streamURL: streamURL)
        } else {
            enterTheaterFallback(autoPlay: autoPlay)
        }
    }

    /// Case A: clean `.m3u8` / `.mp4` stream -> native AVPlayer.
    private func openNativePlayer(streamURL: URL) {
        // Do NOT pause the web video yet: if AVPlayer fails (e.g.
        // -12642) and falls back to Theater, a pre-paused web video
        // shows black. It is paused from onReadyToPlay instead.

        // Primary Referer: the player iframe URL itself (most film CDNs
        // check the embedded player's domain). Retry Referer: the parent
        // page (document.referrer of the video frame, else the main URL).
        let primaryReferer = streamFrameURL
            ?? activeVideoFrame?.request.url?.absoluteString
        var fallbackReferer = streamReferrer
        if fallbackReferer == nil || fallbackReferer?.isEmpty == true {
            fallbackReferer = webView.url?.absoluteString
        }
        if fallbackReferer == primaryReferer {
            fallbackReferer = webView.url?.absoluteString
            if fallbackReferer == primaryReferer { fallbackReferer = nil }
        }
        let userAgent = streamUserAgent
        let primaryOrigin = streamFrameOrigin ?? Self.originString(from: primaryReferer)
        let fallbackOrigin = Self.originString(from: fallbackReferer)
        let resume = resumePosition()
        let startTime = resume ?? lastCurrentTime
        if resume != nil { didResumeCurrentSession = true }
        let rate = lastRate
        let parentURL = webView.url?.absoluteString

        webView.configuration.websiteDataStore.httpCookieStore.getAllCookies { [weak self] cookies in
            guard let self else { return }
            // Cookies only for stream host + iframe host + parent host.
            let cookieHeader = Self.cookieHeader(
                from: cookies,
                streamURL: streamURL,
                referrers: [primaryReferer, fallbackReferer, parentURL]
            )

            let player = NativePlayerViewController(
                streamURL: streamURL,
                referer: primaryReferer,
                origin: primaryOrigin,
                userAgent: userAgent,
                cookieHeader: cookieHeader,
                fallbackReferer: fallbackReferer,
                fallbackOrigin: fallbackOrigin,
                startTime: startTime,
                rate: rate,
                title: self.webView.title,
                pageURL: parentURL,
                resumeBannerSeconds: resume ?? 0
            )
            player.onClose = { [weak self] position in
                self?.isNativePlayerPresented = false
                self?.didResumeCurrentSession = false
                guard position > 0 else { return }
                self?.evaluateInVideoFrame(
                    "window.__playerControl && window.__playerControl.seekTo(\(position));"
                )
            }
            player.onReadyToPlay = { [weak self] in
                // Native playback is real now: pause the web video in
                // its own frame so audio does not double up.
                self?.evaluateInVideoFrame(
                    "window.__playerControl && window.__playerControl.pause();"
                )
            }
            player.onFailureFallback = { [weak self] position, _ in
                guard let self else { return }
                self.isNativePlayerPresented = false
                if let host = streamURL.host?.lowercased() {
                    self.failedNativeHosts.insert(host)
                }
                self.enterTheaterFallback(resume: false)
                if position > 0 {
                    self.evaluateInVideoFrame(
                        "window.__playerControl && window.__playerControl.seekTo(\(position));"
                    )
                }
                self.evaluateInVideoFrame(
                    "window.__playerControl && window.__playerControl.play();"
                )
            }
            self.isNativePlayerPresented = true
            self.present(player, animated: true)
        }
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

    /// Case B: `blob:` stream that AVPlayer cannot open -> fullscreen web
    /// theater: hide browser chrome, stretch the iframe (main frame) and
    /// the video inside it (video frame), show the native overlay controls.
    private func enterTheaterFallback(resume: Bool = true, autoPlay: Bool = false) {
        isTheaterActive = true
        // Black backdrop + web view cover the ENTIRE screen (topAnchor to
        // bottomAnchor, no safe-area gap) so the website header cannot
        // peek above the player; only the control bars sit in safe area.
        view.backgroundColor = .black
        webView.backgroundColor = .black
        webView.scrollView.backgroundColor = .black
        webView.scrollView.contentInset = .zero
        additionalSafeAreaInsets = .zero
        addressContainer.isHidden = true
        navToolbar.isHidden = true
        speedDialView.isHidden = true
        progressView.isHidden = true
        NSLayoutConstraint.deactivate(topModeConstraints + bottomModeConstraints)
        NSLayoutConstraint.activate(theaterConstraints)
        setNeedsStatusBarAppearanceUpdate()
        updateFloatingButtonVisibility()

        // Order matters: install the main-frame postMessage listener
        // first, then tell the video frame to announce itself so the
        // main frame can match iframe.contentWindow === event.source.
        let expectedFrameURL = activeVideoFrame?.request.url?.absoluteString ?? streamFrameURL ?? ""
        let expectedLiteral = Self.javaScriptStringLiteral(expectedFrameURL)
        evaluateInMainFrame(
            "window.__playerControl && window.__playerControl.enterIframeTheater(true, \(expectedLiteral));"
        )
        evaluateInVideoFrame(
            "window.__playerControl && window.__playerControl.announceVideoIframe();"
        )
        evaluateInVideoFrame("window.__playerControl && window.__playerControl.enterTheaterMode(true);")
        overlayView.setTitle(webView.title)
        overlayView.show()
        if resume, let position = resumePosition() {
            didResumeCurrentSession = true
            // Seek + play in the video frame (muted retry inside JS if
            // the browser blocks unmuted autoplay), then move the
            // native slider/labels immediately instead of waiting for
            // the next 500ms sync tick.
            evaluateInVideoFrame(
                "window.__playerControl && window.__playerControl.resumeAt(\(position));"
            )
            overlayView.update(
                currentTime: position,
                duration: lastDuration,
                paused: false,
                rate: lastRate
            )
            overlayView.showResumeBanner(seconds: position) { [weak self] in
                self?.evaluateInVideoFrame(
                    "window.__playerControl && window.__playerControl.seekTo(0);"
                )
            }
        } else if autoPlay {
            evaluateInVideoFrame(
                "window.__playerControl && window.__playerControl.resumeAt(-1);"
            )
        }
    }

    private func exitTheaterFallback() {
        saveHistoryNow()
        didResumeCurrentSession = false
        isTheaterActive = false
        view.backgroundColor = ThemeManager.background
        OrientationManager.force(.portrait, on: self)
        evaluateInVideoFrame("window.__playerControl && window.__playerControl.enterTheaterMode(false);")
        evaluateInMainFrame("window.__playerControl && window.__playerControl.enterIframeTheater(false);")
        overlayView.hide()
        addressContainer.isHidden = false
        navToolbar.isHidden = false
        NSLayoutConstraint.deactivate(theaterConstraints)
        applyAddressBarPosition(AddressBarPosition.current, animated: false)
        setNeedsStatusBarAppearanceUpdate()
        updateFloatingButtonVisibility()
    }
}

// MARK: - UITextFieldDelegate

extension BrowserViewController: UITextFieldDelegate {
    func textFieldDidBeginEditing(_ textField: UITextField) {
        updatePillButtons()
        updateSuggestions()
        if AddressBarPosition.current == .bottom {
            UIView.animate(withDuration: 0.2) { self.navToolbar.alpha = 0 }
        }
    }

    func textFieldDidEndEditing(_ textField: UITextField) {
        suggestionPanel.isHidden = true
        updatePillButtons()
        UIView.animate(withDuration: 0.2) { self.navToolbar.alpha = 1 }
    }

    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        loadAddress(textField.text ?? "")
        textField.resignFirstResponder()
        return true
    }
}

// MARK: - WKNavigationDelegate

extension BrowserViewController: WKNavigationDelegate {
    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        progressView.isHidden = false
        resetVideoState()
        updateNavigationButtons()
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        progressView.isHidden = true
        updateNavigationButtons()
        updatePillButtons()
        if let url = webView.url?.absoluteString, url.hasPrefix("http") {
            UserDefaults.standard.set(url, forKey: "last_visited_url")
            UserDefaults.standard.set(webView.title ?? "", forKey: "last_visited_title")
        }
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
        if AdBlockManager.shared.isEnabled,
           let requestDomain, let currentDomain,
           requestDomain != currentDomain {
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
        guard message.name == "videoBridge",
              let body = message.body as? [String: Any] else { return }

        let event = body["event"] as? String ?? ""
        let currentTime = (body["currentTime"] as? NSNumber)?.doubleValue ?? 0
        let duration = (body["duration"] as? NSNumber)?.doubleValue ?? 0
        let paused = (body["paused"] as? NSNumber)?.boolValue ?? true
        let rate = (body["rate"] as? NSNumber)?.doubleValue ?? 1

        // Remember WHICH frame owns the video. Film sites embed the player
        // in a cross-origin iframe; without this, control commands land in
        // the main frame (which has no <video>) and do nothing.
        let videoEvents: Set<String> = [
            "videoDetected", "play", "pause", "timeupdate",
            "loadedmetadata", "seeked", "ratechange", "ended",
            "theaterOn", "theaterOff"
        ]
        if videoEvents.contains(event) {
            activeVideoFrame = message.frameInfo
            hasDetectedVideo = true
        }

        if let stream = body["streamURL"] as? String,
           !stream.isEmpty,
           let url = URL(string: stream),
           Self.isCleanStreamURL(url) {
            let priority = (body["streamPriority"] as? NSNumber)?.intValue ?? 2
            // 1 currentSrc, 2 XHR/fetch, 3 performance: overwrite only
            // when new priority <= current priority.
            if detectedStreamURL == nil || priority <= detectedStreamPriority {
                detectedStreamURL = url
                detectedStreamPriority = priority
            }
            if event == "streamDetected", activeVideoFrame == nil {
                activeVideoFrame = message.frameInfo
            }
        }
        if let frameOrigin = body["frameOrigin"] as? String, !frameOrigin.isEmpty {
            streamFrameOrigin = frameOrigin
        }
        if let referrer = body["referrer"] as? String, !referrer.isEmpty {
            streamReferrer = referrer
        }
        if let frameURL = body["frameURL"] as? String, !frameURL.isEmpty {
            streamFrameURL = frameURL
        } else if let pageURL = body["pageURL"] as? String, !pageURL.isEmpty {
            streamFrameURL = pageURL
        }
        if let userAgent = body["userAgent"] as? String, !userAgent.isEmpty {
            streamUserAgent = userAgent
        }

        if event != "streamDetected" {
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
            if !isTheaterActive, !isNativePlayerPresented, !recentlyOpened {
                lastAutoOpenAt = now
                activeVideoFrame = message.frameInfo
                hasDetectedVideo = true
                floatingPlayerTapped()
            }
        }
        if event == "ended" {
            isVideoPlaying = false
        }
        scheduleAutoOpenFromHistory(event: event, duration: duration)
        updateFloatingButtonVisibility()
    }

    static func isCleanStreamURL(_ url: URL) -> Bool {
        let path = url.path.lowercased()
        return path.hasSuffix(".m3u8") || path.hasSuffix(".mp4")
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

    func overlaySleepTimerDidFire(_ overlay: VideoOverlayView) {
        saveHistoryNow()
        evaluateInVideoFrame("window.__playerControl && window.__playerControl.pause();")
    }
}
