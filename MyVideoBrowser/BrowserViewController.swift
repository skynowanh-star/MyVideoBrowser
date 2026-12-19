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

    private let topBar = UIView()
    private let backButton = UIButton(type: .system)
    private let forwardButton = UIButton(type: .system)
    private let reloadButton = UIButton(type: .system)
    private let homeButton = UIButton(type: .system)
    private let urlTextField = UITextField()
    private let progressView = UIProgressView(progressViewStyle: .bar)
    private let floatingPlayerButton = UIButton(type: .system)
    private let overlayView = VideoOverlayView()

    private var webView: WKWebView!
    private var progressObservation: NSKeyValueObservation?
    private var isVideoPlaying = false
    private var isTheaterActive = false

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
        .allButUpsideDown
    }

    override var shouldAutorotate: Bool { true }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        configureAudioSession()
        setupWebView()
        setupTopBar()
        setupFloatingButton()
        setupOverlay()
        layoutViews()
        loadHome()
    }

    deinit {
        progressObservation?.invalidate()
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

    private func setupTopBar() {
        topBar.backgroundColor = .secondarySystemBackground
        topBar.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(topBar)

        configureBarButton(backButton, symbol: "chevron.left", action: #selector(backTapped))
        configureBarButton(forwardButton, symbol: "chevron.right", action: #selector(forwardTapped))
        configureBarButton(reloadButton, symbol: "arrow.clockwise", action: #selector(reloadTapped))
        configureBarButton(homeButton, symbol: "house", action: #selector(homeTapped))

        urlTextField.placeholder = "Nhập địa chỉ web hoặc từ khóa tìm kiếm"
        urlTextField.borderStyle = .roundedRect
        urlTextField.keyboardType = .URL
        urlTextField.autocapitalizationType = .none
        urlTextField.autocorrectionType = .no
        urlTextField.clearButtonMode = .whileEditing
        urlTextField.returnKeyType = .go
        urlTextField.delegate = self
        urlTextField.translatesAutoresizingMaskIntoConstraints = false

        progressView.trackTintColor = .clear
        progressView.isHidden = true
        progressView.translatesAutoresizingMaskIntoConstraints = false

        topBar.addSubview(backButton)
        topBar.addSubview(forwardButton)
        topBar.addSubview(reloadButton)
        topBar.addSubview(homeButton)
        topBar.addSubview(urlTextField)
        view.addSubview(progressView)
    }

    private func configureBarButton(_ button: UIButton, symbol: String, action: Selector) {
        button.setImage(UIImage(systemName: symbol), for: .normal)
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
    }

    private func setupFloatingButton() {
        var configuration = UIButton.Configuration.filled()
        configuration.title = "Trình phát riêng"
        configuration.image = UIImage(systemName: "play.rectangle.fill")
        configuration.imagePadding = 6
        configuration.cornerStyle = .capsule
        floatingPlayerButton.configuration = configuration
        floatingPlayerButton.isHidden = true
        floatingPlayerButton.translatesAutoresizingMaskIntoConstraints = false
        floatingPlayerButton.addTarget(self, action: #selector(floatingPlayerTapped), for: .touchUpInside)
        view.addSubview(floatingPlayerButton)
    }

    private func setupOverlay() {
        overlayView.delegate = self
        overlayView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(overlayView)
    }

    private func layoutViews() {
        NSLayoutConstraint.activate([
            topBar.topAnchor.constraint(equalTo: view.topAnchor),
            topBar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            topBar.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            topBar.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 52),

            backButton.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 8),
            backButton.bottomAnchor.constraint(equalTo: topBar.bottomAnchor, constant: -8),
            backButton.widthAnchor.constraint(equalToConstant: 36),
            backButton.heightAnchor.constraint(equalToConstant: 36),

            forwardButton.leadingAnchor.constraint(equalTo: backButton.trailingAnchor, constant: 4),
            forwardButton.bottomAnchor.constraint(equalTo: topBar.bottomAnchor, constant: -8),
            forwardButton.widthAnchor.constraint(equalToConstant: 36),
            forwardButton.heightAnchor.constraint(equalToConstant: 36),

            reloadButton.leadingAnchor.constraint(equalTo: forwardButton.trailingAnchor, constant: 4),
            reloadButton.bottomAnchor.constraint(equalTo: topBar.bottomAnchor, constant: -8),
            reloadButton.widthAnchor.constraint(equalToConstant: 36),
            reloadButton.heightAnchor.constraint(equalToConstant: 36),

            homeButton.leadingAnchor.constraint(equalTo: reloadButton.trailingAnchor, constant: 4),
            homeButton.bottomAnchor.constraint(equalTo: topBar.bottomAnchor, constant: -8),
            homeButton.widthAnchor.constraint(equalToConstant: 36),
            homeButton.heightAnchor.constraint(equalToConstant: 36),

            urlTextField.leadingAnchor.constraint(equalTo: homeButton.trailingAnchor, constant: 8),
            urlTextField.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -8),
            urlTextField.bottomAnchor.constraint(equalTo: topBar.bottomAnchor, constant: -8),
            urlTextField.heightAnchor.constraint(equalToConstant: 36),

            progressView.topAnchor.constraint(equalTo: topBar.bottomAnchor),
            progressView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            progressView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            progressView.heightAnchor.constraint(equalToConstant: 2),

            webView.topAnchor.constraint(equalTo: topBar.bottomAnchor),
            webView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            webView.bottomAnchor.constraint(equalTo: view.bottomAnchor),

            floatingPlayerButton.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16),
            floatingPlayerButton.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -16),
            floatingPlayerButton.heightAnchor.constraint(equalToConstant: 44),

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
        if !urlTextField.isFirstResponder, let url = webView.url {
            urlTextField.text = url.absoluteString
        }
    }

    @objc private func backTapped() {
        if webView.canGoBack { webView.goBack() }
    }

    @objc private func forwardTapped() {
        if webView.canGoForward { webView.goForward() }
    }

    @objc private func reloadTapped() {
        webView.reload()
    }

    @objc private func homeTapped() {
        loadHome()
    }

    @objc private func floatingPlayerTapped() {
        isTheaterActive = true
        floatingPlayerButton.isHidden = true
        evaluatePlayerScript("window.__playerControl && window.__playerControl.enterTheaterMode(true);")
        overlayView.show()
    }

    private func evaluatePlayerScript(_ script: String) {
        webView.evaluateJavaScript(script) { _, error in
            if let error {
                NSLog("MyVideoBrowser: player script failed: %@", error.localizedDescription)
            }
        }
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
        updateNavigationButtons()
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        progressView.isHidden = true
        updateNavigationButtons()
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

        isVideoPlaying = !paused && event != "ended"
        overlayView.update(
            currentTime: currentTime,
            duration: duration,
            paused: paused,
            rate: rate
        )
        if !isTheaterActive {
            floatingPlayerButton.isHidden = !isVideoPlaying
        }
    }
}

// MARK: - VideoOverlayViewDelegate

extension BrowserViewController: VideoOverlayViewDelegate {
    func overlayDidTapPlayPause(_ overlay: VideoOverlayView) {
        evaluatePlayerScript("window.__playerControl && window.__playerControl.togglePlay();")
    }

    func overlay(_ overlay: VideoOverlayView, didSeekTo seconds: Double) {
        evaluatePlayerScript("window.__playerControl && window.__playerControl.seekTo(\(seconds));")
    }

    func overlay(_ overlay: VideoOverlayView, didSeekBy seconds: Double) {
        evaluatePlayerScript("window.__playerControl && window.__playerControl.seekBy(\(seconds));")
    }

    func overlay(_ overlay: VideoOverlayView, didChangeRate rate: Double) {
        evaluatePlayerScript("window.__playerControl && window.__playerControl.setRate(\(rate));")
    }

    func overlayDidTapExit(_ overlay: VideoOverlayView) {
        isTheaterActive = false
        evaluatePlayerScript("window.__playerControl && window.__playerControl.enterTheaterMode(false);")
        overlayView.hide()
        floatingPlayerButton.isHidden = !isVideoPlaying
    }
}
