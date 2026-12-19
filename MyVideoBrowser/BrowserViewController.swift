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

    private let accentCyan = UIColor(red: 56 / 255, green: 189 / 255, blue: 248 / 255, alpha: 1)
    private let bottomGlassBar = UIVisualEffectView(
        effect: UIBlurEffect(style: .systemUltraThinMaterialDark)
    )
    private let urlPill = UIView()
    private let navigationStack = UIStackView()
    private let backButton = UIButton(type: .system)
    private let forwardButton = UIButton(type: .system)
    private let reloadButton = UIButton(type: .system)
    private let homeButton = UIButton(type: .system)
    private let historyButton = UIButton(type: .system)
    private let urlTextField = UITextField()
    private let progressView = UIProgressView(progressViewStyle: .bar)
    private let floatingPlayerButton = UIButton(type: .system)
    private let overlayView = VideoOverlayView()

    private var webView: WKWebView!
    private var progressObservation: NSKeyValueObservation?
    private var webViewTopBrowserConstraint: NSLayoutConstraint!
    private var webViewTopFullScreenConstraint: NSLayoutConstraint!
    private var webViewBottomBrowserConstraint: NSLayoutConstraint!
    private var webViewBottomFullScreenConstraint: NSLayoutConstraint!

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
        effect: UIBlurEffect(style: .systemUltraThinMaterialDark)
    )
    private let historyToastLabel = UILabel()

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
        OrientationManager.lockMask
    }

    override var shouldAutorotate: Bool { true }

    override var prefersStatusBarHidden: Bool { isTheaterActive }

    override var preferredStatusBarStyle: UIStatusBarStyle { .lightContent }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor(red: 11 / 255, green: 15 / 255, blue: 23 / 255, alpha: 1)
        configureAudioSession()
        setupWebView()
        setupGlassBrowserUI()
        setupHistoryToast()
        setupFloatingButton()
        setupOverlay()
        layoutViews()
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(appWillResignActive),
            name: UIApplication.willResignActiveNotification,
            object: nil
        )
        loadHome()
    }

    deinit {
        progressObservation?.invalidate()
        NotificationCenter.default.removeObserver(self)
    }

    @objc private func appWillResignActive() {
        saveHistoryNow()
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
        // Dark glass bottom bar: URL pill on top, navigation row below.
        bottomGlassBar.layer.cornerRadius = 20
        bottomGlassBar.layer.maskedCorners = [.layerMinXMinYCorner, .layerMaxXMinYCorner]
        bottomGlassBar.clipsToBounds = true
        bottomGlassBar.layer.borderWidth = 0.8
        bottomGlassBar.layer.borderColor = UIColor.white.withAlphaComponent(0.16).cgColor
        bottomGlassBar.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(bottomGlassBar)

        urlPill.backgroundColor = UIColor.white.withAlphaComponent(0.09)
        urlPill.layer.cornerRadius = 18
        urlPill.layer.borderWidth = 0.6
        urlPill.layer.borderColor = UIColor.white.withAlphaComponent(0.15).cgColor
        urlPill.clipsToBounds = true
        urlPill.translatesAutoresizingMaskIntoConstraints = false
        bottomGlassBar.contentView.addSubview(urlPill)

        urlTextField.borderStyle = .none
        urlTextField.textColor = .white
        urlTextField.tintColor = accentCyan
        urlTextField.attributedPlaceholder = NSAttributedString(
            string: "Nhập địa chỉ hoặc tìm kiếm...",
            attributes: [.foregroundColor: UIColor.white.withAlphaComponent(0.45)]
        )
        urlTextField.keyboardType = .URL
        urlTextField.autocapitalizationType = .none
        urlTextField.autocorrectionType = .no
        urlTextField.clearButtonMode = .whileEditing
        urlTextField.returnKeyType = .go
        urlTextField.delegate = self
        urlTextField.translatesAutoresizingMaskIntoConstraints = false
        urlPill.addSubview(urlTextField)

        progressView.progressTintColor = accentCyan
        progressView.trackTintColor = .clear
        progressView.isHidden = true
        progressView.translatesAutoresizingMaskIntoConstraints = false
        bottomGlassBar.contentView.addSubview(progressView)

        configureBarButton(backButton, symbol: "chevron.backward", action: #selector(backTapped))
        configureBarButton(forwardButton, symbol: "chevron.forward", action: #selector(forwardTapped))
        configureBarButton(homeButton, symbol: "house", action: #selector(homeTapped))
        configureBarButton(reloadButton, symbol: "arrow.clockwise", action: #selector(reloadTapped))
        configureBarButton(historyButton, symbol: "clock.arrow.circlepath", action: #selector(historyTapped))

        navigationStack.axis = .horizontal
        navigationStack.distribution = .fillEqually
        navigationStack.alignment = .center
        navigationStack.translatesAutoresizingMaskIntoConstraints = false
        navigationStack.addArrangedSubview(backButton)
        navigationStack.addArrangedSubview(forwardButton)
        navigationStack.addArrangedSubview(homeButton)
        navigationStack.addArrangedSubview(reloadButton)
        navigationStack.addArrangedSubview(historyButton)
        bottomGlassBar.contentView.addSubview(navigationStack)
    }

    private func configureBarButton(_ button: UIButton, symbol: String, action: Selector) {
        button.setImage(UIImage(systemName: symbol), for: .normal)
        button.tintColor = .white
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
    }

    private func setupHistoryToast() {
        historyToast.layer.cornerRadius = 18
        historyToast.clipsToBounds = true
        historyToast.layer.borderWidth = 0.8
        historyToast.layer.borderColor = accentCyan.withAlphaComponent(0.6).cgColor
        historyToast.alpha = 0
        historyToast.isHidden = true
        historyToast.isUserInteractionEnabled = false
        historyToast.translatesAutoresizingMaskIntoConstraints = false
        historyToastLabel.text = "Đang mở lại video..."
        historyToastLabel.textColor = .white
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
            self.floatingPlayerTapped(autoPlay: true)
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
        pillBlur.layer.borderColor = accentCyan.withAlphaComponent(0.85).cgColor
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

    private func layoutViews() {
        webViewTopBrowserConstraint = webView.topAnchor.constraint(
            equalTo: view.safeAreaLayoutGuide.topAnchor
        )
        webViewTopFullScreenConstraint = webView.topAnchor.constraint(equalTo: view.topAnchor)
        webViewBottomBrowserConstraint = webView.bottomAnchor.constraint(
            equalTo: bottomGlassBar.topAnchor
        )
        webViewBottomFullScreenConstraint = webView.bottomAnchor.constraint(
            equalTo: view.bottomAnchor
        )

        NSLayoutConstraint.activate([
            webViewTopBrowserConstraint,
            webViewBottomBrowserConstraint,
            webView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: view.trailingAnchor),

            bottomGlassBar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            bottomGlassBar.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            bottomGlassBar.bottomAnchor.constraint(equalTo: view.bottomAnchor),

            urlPill.topAnchor.constraint(
                equalTo: bottomGlassBar.contentView.topAnchor, constant: 10
            ),
            urlPill.leadingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12
            ),
            urlPill.trailingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12
            ),
            urlPill.heightAnchor.constraint(equalToConstant: 36),

            urlTextField.topAnchor.constraint(equalTo: urlPill.topAnchor),
            urlTextField.bottomAnchor.constraint(equalTo: urlPill.bottomAnchor),
            urlTextField.leadingAnchor.constraint(equalTo: urlPill.leadingAnchor, constant: 14),
            urlTextField.trailingAnchor.constraint(equalTo: urlPill.trailingAnchor, constant: -8),

            progressView.topAnchor.constraint(equalTo: bottomGlassBar.contentView.topAnchor),
            progressView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            progressView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            progressView.heightAnchor.constraint(equalToConstant: 2),

            navigationStack.topAnchor.constraint(equalTo: urlPill.bottomAnchor, constant: 6),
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
            historyToast.bottomAnchor.constraint(
                equalTo: bottomGlassBar.topAnchor, constant: -14
            ),

            floatingPlayerButton.trailingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -14
            ),
            floatingPlayerButton.bottomAnchor.constraint(
                equalTo: bottomGlassBar.topAnchor, constant: -14
            ),
            floatingPlayerButton.heightAnchor.constraint(equalToConstant: 40),

            overlayView.topAnchor.constraint(equalTo: view.topAnchor),
            overlayView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            overlayView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            overlayView.bottomAnchor.constraint(equalTo: view.bottomAnchor)
        ])
    }

    // MARK: - Navigation

    private func loadHome() {
        webView.load(URLRequest(url: Self.homeURL))
    }

    private func loadAddress(_ rawText: String) {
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
        cancelAutoPlayFromHistory()
        if webView.canGoBack { webView.goBack() }
    }

    @objc private func forwardTapped() {
        cancelAutoPlayFromHistory()
        if webView.canGoForward { webView.goForward() }
    }

    @objc private func reloadTapped() {
        cancelAutoPlayFromHistory()
        webView.reload()
    }

    @objc private func homeTapped() {
        cancelAutoPlayFromHistory()
        loadHome()
    }

    @objc private func historyTapped() {
        let history = WatchHistoryViewController()
        history.onSelectURL = { [weak self] urlString in
            guard let self else { return }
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
            self.webView.load(URLRequest(
                url: url,
                cachePolicy: .reloadIgnoringLocalCacheData
            ))
        }
        let navigation = UINavigationController(rootViewController: history)
        navigation.modalPresentationStyle = .pageSheet
        navigation.navigationBar.backgroundColor = UIColor(
            red: 11 / 255, green: 15 / 255, blue: 23 / 255, alpha: 1
        )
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
        floatingPlayerButton.isHidden = isTheaterActive || !hasDetectedVideo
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
        floatingPlayerTapped(autoPlay: false)
    }

    private func floatingPlayerTapped(autoPlay: Bool) {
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
        bottomGlassBar.isHidden = true
        progressView.isHidden = true
        webViewTopBrowserConstraint.isActive = false
        webViewBottomBrowserConstraint.isActive = false
        webViewTopFullScreenConstraint.isActive = true
        webViewBottomFullScreenConstraint.isActive = true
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
        view.backgroundColor = UIColor(red: 11 / 255, green: 15 / 255, blue: 23 / 255, alpha: 1)
        OrientationManager.force(.portrait, on: self)
        evaluateInVideoFrame("window.__playerControl && window.__playerControl.enterTheaterMode(false);")
        evaluateInMainFrame("window.__playerControl && window.__playerControl.enterIframeTheater(false);")
        overlayView.hide()
        bottomGlassBar.isHidden = false
        webViewTopFullScreenConstraint.isActive = false
        webViewBottomFullScreenConstraint.isActive = false
        webViewTopBrowserConstraint.isActive = true
        webViewBottomBrowserConstraint.isActive = true
        setNeedsStatusBarAppearanceUpdate()
        updateFloatingButtonVisibility()
    }
}

// MARK: - UITextFieldDelegate

extension BrowserViewController: UITextFieldDelegate {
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
        // Open target="_blank" links in the same web view.
        if navigationAction.targetFrame == nil, let url = navigationAction.request.url {
            webView.load(URLRequest(url: url))
        }
        return nil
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
