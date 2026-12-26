import AVFoundation
import AVKit
import UIKit

/// Full-screen native player (AVPlayer) used when a clean `.m3u8` / `.mp4`
/// stream URL was sniffed from the web page — the "Cốc Cốc style" player.
///
/// The asset is created with HTTP header fields (User-Agent, Referer,
/// Origin, Cookie) so CDNs that check them do not answer 403. Supports Picture in
/// Picture and background audio playback (`.playback` audio session +
/// `UIBackgroundModes: audio` are configured by the app).
final class NativePlayerViewController: UIViewController {

    /// Called when the player is closed, with the last playback position so
    /// the browser can sync the web video back to the same spot.
    var onClose: ((Double) -> Void)?

    /// Called when the stream still fails after the Referer retry: the
    /// browser dismisses this player and toasts instead of leaving a
    /// black screen or automatically entering Theater.
    var onFailureFallback: ((Double, Int?, String?) -> Void)?

    /// Called once when the first frame is ready for display.
    var onReadyToPlay: (() -> Void)?

    /// Called after this player has paused and dismissed itself when
    /// the viewer taps "Tập sau"; the browser opens `nextEpisodeURL`.
    /// May be set via init or assigned later like `onClose`.
    var onNextEpisode: (() -> Void)?

    private let streamURL: URL
    /// Attempt 1: Referer = frameURL, Origin = frameOrigin.
    private let referer: String?
    private let origin: String?
    private let userAgent: String?
    private let cookieHeader: String
    /// Attempt 2 (retry): Referer = pageURL, Origin = scheme://host of it.
    private let fallbackReferer: String?
    private let fallbackOrigin: String?
    private var didRetryWithFallbackReferer = false
    private var retryStage = 0
    let sessionId: UInt64
    private var itemReady = false
    private var layerReady = false
    private var didFinishWithFailure = false
    private var isClosing = false
    private var itemStatusObservation: NSKeyValueObservation?
    private var readyForDisplayObservation: NSKeyValueObservation?
    private var noFrameWorkItem: DispatchWorkItem?
    private var didStartPlayback = false
    private var effectiveStartTime: Double = 0
    private let loadingIndicator = UIActivityIndicatorView(style: .large)
    private let startTime: Double
    private var desiredRate: Float

    private var resourceLoader: StreamResourceLoader?
    private var lastStreamErrorMessage: String?
    private var player: AVPlayer!
    private var playerLayer: AVPlayerLayer!
    private var pictureInPictureController: AVPictureInPictureController?
    private var pipPossibleObserver: NSKeyValueObservation?
    private var pipSelfRetain: NativePlayerViewController?
    private var didRestoreFromPiP = false
    private var timeObserver: Any?
    private var didSeekToStartTime = false
    private var pendingSeekTarget: Double?
    private var seekDebounceWorkItem: DispatchWorkItem?
    private static let fastSeekTolerance = CMTime(seconds: 0.5, preferredTimescale: 600)

    private let controlsView = PlayerControlsView()
    private let statusLabel = UILabel()
    private let playerTitle: String?
    /// Next episode page/stream URL; nil hides the "Tập sau" pill.
    private let nextEpisodeURL: URL?
    private var downloadToastWorkItem: DispatchWorkItem?
    /// Film page URL for watch history (never the stream URL).
    private let pageURL: String?
    /// Saved position resumed from, 0 = no resume banner.
    private let resumeBannerSeconds: Double
    private var lastHistorySaveTime: CFTimeInterval = 0

    private let rates: [Float] = [0.75, 1.0, 1.25, 1.5, 2.0]
    private var rateIndex = 1
    private var didNotifyReadyToPlay = false
    private var autoStartPiP: Bool
    private var didAutoStartPiP = false
    private var isLooping = false

    init(
        streamURL: URL,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookieHeader: String,
        fallbackReferer: String? = nil,
        fallbackOrigin: String? = nil,
        startTime: Double,
        rate: Double,
        title: String? = nil,
        pageURL: String? = nil,
        resumeBannerSeconds: Double = 0,
        nextEpisodeURL: URL? = nil,
        onNextEpisode: (() -> Void)? = nil,
        autoStartPiP: Bool = false,
        sessionId: UInt64 = 0
    ) {
        self.streamURL = streamURL
        self.referer = referer
        self.origin = origin
        self.userAgent = userAgent
        self.cookieHeader = cookieHeader
        self.fallbackReferer = fallbackReferer
        self.fallbackOrigin = fallbackOrigin
        self.startTime = max(0, startTime)
        self.effectiveStartTime = max(0, startTime)
        self.desiredRate = Float(rate > 0 ? rate : 1)
        self.playerTitle = title
        self.pageURL = pageURL
        self.resumeBannerSeconds = resumeBannerSeconds
        self.nextEpisodeURL = nextEpisodeURL
        self.onNextEpisode = onNextEpisode
        self.autoStartPiP = autoStartPiP
        self.sessionId = sessionId
        super.init(nibName: nil, bundle: nil)
        modalPresentationStyle = .fullScreen
        if let index = rates.firstIndex(where: { abs($0 - desiredRate) < 0.01 }) {
            rateIndex = index
            desiredRate = rates[index]
        }
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override var prefersStatusBarHidden: Bool { true }

    override var prefersHomeIndicatorAutoHidden: Bool { true }

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
        OrientationManager.lockMask
    }

    override var shouldAutorotate: Bool { true }

    override func viewDidLoad() {
        super.viewDidLoad()
        overrideUserInterfaceStyle = .dark
        view.backgroundColor = .black
        // .playback so audio keeps playing with the screen locked /
        // in PiP and the lock-screen controls have a session to bind.
        try? AVAudioSession.sharedInstance().setCategory(
            .playback, mode: .moviePlayback
        )
        try? AVAudioSession.sharedInstance().setActive(true)
        setupPlayer()
        setupNowPlaying()
        setupControls()
        layoutControls()
        observeAppLifecycle()
        startPlayback()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        if let playerLayer {
            CATransaction.begin(); CATransaction.setDisableActions(true)
            playerLayer.frame = view.bounds
            CATransaction.commit()
        }
    }

    override func viewWillTransition(
        to size: CGSize,
        with coordinator: UIViewControllerTransitionCoordinator
    ) {
        super.viewWillTransition(to: size, with: coordinator)
        coordinator.animate(alongsideTransition: { [weak self] _ in
            guard let self, let playerLayer = self.playerLayer else { return }
            CATransaction.begin(); CATransaction.setDisableActions(true)
            playerLayer.frame = self.view.bounds
            CATransaction.commit()
        }, completion: { [weak self] _ in
            guard let self, let playerLayer = self.playerLayer else { return }
            CATransaction.begin(); CATransaction.setDisableActions(true)
            playerLayer.frame = self.view.bounds
            CATransaction.commit()
        })
    }

    deinit {
        controlsView.cancelSleepTimer()
        if let timeObserver, let player {
            player.removeTimeObserver(timeObserver)
        }
        itemStatusObservation?.invalidate()
        NotificationCenter.default.removeObserver(self)
    }

    // MARK: - Player setup

    /// Builds the asset with the full header set CDNs check. Origin is
    /// dropped when empty or the literal "null" (opaque origin).
    private func makeAsset(
        url: URL,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookieHeader: String
    ) -> AVURLAsset {
        var headers: [String: String] = [:]
        if let userAgent, !userAgent.isEmpty {
            headers["User-Agent"] = userAgent
        }
        if let referer, !referer.isEmpty {
            headers["Referer"] = referer
        }
        if let origin, !origin.isEmpty, origin != "null" {
            headers["Origin"] = origin
        }
        if !cookieHeader.isEmpty {
            headers["Cookie"] = cookieHeader
        }
        // Custom scheme + resource loader: every request (redirects,
        // HLS segments/keys) goes through URLSession with these exact
        // iframe headers. AVURLAssetHTTPHeaderFieldsKey alone is not
        // reliably applied beyond the first request.
        guard let customURL = StreamResourceLoader.customURL(for: url) else {
            return AVURLAsset(url: url,
                options: ["AVURLAssetHTTPHeaderFieldsKey": headers])
        }
        let loader = StreamResourceLoader(headers: headers,
            sessionId: sessionId) { [weak self] status, _ in
            DispatchQueue.main.async {
                guard let self, !self.isClosing else { return }
                self.lastStreamErrorMessage =
                    "Nguồn bị chặn (HTTP \(status))"
                self.statusLabel.text =
                    "  Nguồn bị chặn (HTTP \(status)), đang thử lại…  "
                self.statusLabel.isHidden = false
                if (status == 401 || status == 403), !self.layerReady,
                   self.retryStage < 2, let item = self.player?.currentItem {
                    self.handleItemFailure(item)
                }
            }
        }
        resourceLoader?.invalidate()
        resourceLoader = loader
        let asset = AVURLAsset(url: customURL)
        asset.resourceLoader.setDelegate(
            loader, queue: DispatchQueue(label: "kinox.stream.loader"))
        return asset
    }

    private func makePlayerItem(referer: String?, origin: String?) -> AVPlayerItem {
        AVPlayerItem(asset: makeAsset(
            url: streamURL,
            referer: referer,
            origin: origin,
            userAgent: userAgent,
            cookieHeader: cookieHeader
        ))
    }

    private func setupPlayer() {
        player = AVPlayer(playerItem: makePlayerItem(referer: referer, origin: origin))
        player.allowsExternalPlayback = true
        // QA8: vào hình nhanh — không chờ đệm dài, buffer đầu nhỏ;
        // có khung hình đầu tiên mới nâng buffer chống giật.
        player.automaticallyWaitsToMinimizeStalling = false
        player.currentItem?.preferredForwardBufferDuration = 8

        playerLayer = AVPlayerLayer(player: player)
        playerLayer.videoGravity = .resizeAspect
        playerLayer.backgroundColor = UIColor.black.cgColor
        playerLayer.frame = view.bounds
        playerLayer.contentsScale = UIScreen.main.scale
        view.layer.insertSublayer(playerLayer, at: 0)
        readyForDisplayObservation = playerLayer.observe(\.isReadyForDisplay, options: [.new]) { [weak self] layer, _ in
            DispatchQueue.main.async {
                guard let self, layer.isReadyForDisplay, !self.isClosing else { return }
                self.layerReady = true
                self.player?.currentItem?.preferredForwardBufferDuration = 30
                self.noFrameWorkItem?.cancel()
                self.noFrameWorkItem = nil
                self.loadingIndicator.stopAnimating()
                if self.downloadToastWorkItem == nil { self.statusLabel.isHidden = true }
                self.notifyFirstFrameIfReady()
            }
        }

        if AVPictureInPictureController.isPictureInPictureSupported() {
            pictureInPictureController = AVPictureInPictureController(playerLayer: playerLayer)
            pictureInPictureController?.delegate = self
            pictureInPictureController?.canStartPictureInPictureAutomaticallyFromInline = true
            if autoStartPiP {
                armAutoStartPiP()
            }
        }

        observeCurrentItemStatus()
        let interval = CMTime(seconds: 0.5, preferredTimescale: 600)
        timeObserver = player.addPeriodicTimeObserver(forInterval: interval, queue: .main) { [weak self] time in
            DispatchQueue.main.async {
                self?.checkItemStatus()
                self?.updateTimeUI(currentSeconds: time.seconds)
            }
        }
    }


    /// Wait until PiP is actually possible (first frame / ready item)
    /// before starting; calling start too early is a silent no-op.
    private func armAutoStartPiP() {
        guard let pip = pictureInPictureController else { return }
        autoStartPiP = true
        pipPossibleObserver?.invalidate()
        pipPossibleObserver = pip.observe(
            \.isPictureInPicturePossible, options: [.new, .initial]
        ) { [weak self] controller, _ in
            guard let self, controller.isPictureInPicturePossible,
                  self.layerReady, self.itemReady,
                  self.autoStartPiP, !self.didAutoStartPiP else { return }
            self.autoStartPiP = false
            self.didAutoStartPiP = true
            self.pipPossibleObserver?.invalidate()
            self.pipPossibleObserver = nil
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
                controller.startPictureInPicture()
            }
        }
    }

    private func observeCurrentItemStatus() {
        itemStatusObservation?.invalidate()
        itemStatusObservation = player.currentItem?.observe(\.status, options: [.new]) { [weak self] _, _ in
            DispatchQueue.main.async { self?.checkItemStatus() }
        }
    }

    private func notifyFirstFrameIfReady() {
        guard itemReady, layerReady, !didNotifyReadyToPlay, !isClosing else { return }
        didNotifyReadyToPlay = true
        onReadyToPlay?()
    }

    private func checkItemStatus() {
        guard let item = player.currentItem else { return }
        if item.status == .failed {
            handleItemFailure(item)
        } else if item.status == .readyToPlay {
            itemReady = true
            notifyFirstFrameIfReady()
            if !didStartPlayback {
                didStartPlayback = true
                seekToStartTimeIfNeeded { [weak self] in
                    guard let self, !self.isClosing else { return }
                    self.player.playImmediately(atRate: self.desiredRate)
                    self.updatePlayPauseButton()
                    self.syncNowPlaying()
                    self.scheduleNoFrameFallback()
                }
            }
        }
    }

    /// Release the decoder back to WebKit so exiting and re-entering
    /// the player never leaves a black frame. A fresh VC/asset/item/
    /// player is built on every open; nothing here is reused.
    private func teardownPlayer() {
        seekDebounceWorkItem?.cancel(); seekDebounceWorkItem = nil
        pendingSeekTarget = nil
        pipPossibleObserver?.invalidate(); pipPossibleObserver = nil
        noFrameWorkItem?.cancel(); noFrameWorkItem = nil
        readyForDisplayObservation?.invalidate(); readyForDisplayObservation = nil
        loadingIndicator.stopAnimating()
        itemStatusObservation?.invalidate()
        itemStatusObservation = nil
        if let timeObserver {
            player?.removeTimeObserver(timeObserver)
            self.timeObserver = nil
        }
        resourceLoader?.invalidate()
        resourceLoader = nil
        player?.pause()
        player?.replaceCurrentItem(with: nil)
        playerLayer?.player = nil
    }

    private func showLoading() {
        statusLabel.text = "  Đang lấy hình…  "
        statusLabel.isHidden = false
        loadingIndicator.startAnimating()
    }

    /// Time/seek advancing with no decoded frame is still a failure:
    /// after 5s without isReadyForDisplay, retry Referer once, then
    /// dismiss with a toast instead of leaving a black player.
    private func scheduleNoFrameFallback() {
        guard !playerLayer.isReadyForDisplay else { return }
        showLoading()
        noFrameWorkItem?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self, !self.isClosing, !self.didFinishWithFailure,
                  !self.playerLayer.isReadyForDisplay,
                  let item = self.player.currentItem else { return }
            self.handleItemFailure(item)
        }
        noFrameWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 5, execute: work)
    }

    /// Stream failed (often a 403 from Referer checking). Retry exactly
    /// once with the parent-page Referer; if that also fails, dismiss
    /// and toast rather than leaving a black screen.
    private func handleItemFailure(_ item: AVPlayerItem) {
        guard !isClosing, !didFinishWithFailure else { return }
        // Stage 1: drop Origin, keep Referer. Stage 2: parent
        // Referer, no Origin. Then fail to toast, no black player.
        if retryStage < 2 {
            retryStage += 1
            didRetryWithFallbackReferer = retryStage > 1
            let position = player.currentTime().seconds
            let resumeTime = position.isFinite && position > 1 ? position : startTime
            didSeekToStartTime = false
            didStartPlayback = false
            itemReady = false
            layerReady = false
            effectiveStartTime = resumeTime
            let retryReferer = retryStage == 1 ? referer : (fallbackReferer ?? referer)
            player.replaceCurrentItem(with: makePlayerItem(referer: retryReferer, origin: nil))
            player.currentItem?.preferredForwardBufferDuration = 8
            observeCurrentItemStatus()
            showLoading()
            scheduleNoFrameFallback()
            return
        }
        didFinishWithFailure = true
        controlsView.cancelSleepTimer()
        NowPlayingManager.shared.clear()
        let nsError = item.error as NSError?
        let errorCode = nsError?.code
        NSLog("KinoX session=%llu player failed code=%ld %@",
              sessionId, errorCode ?? 0,
              nsError?.localizedDescription ?? "no first frame")
        let message = lastStreamErrorMessage
            ?? "Nguồn này chỉ phát được trên web"
        let position = player.currentTime().seconds
        teardownPlayer()
        dismiss(animated: true) { [weak self] in
            self?.onFailureFallback?(position.isFinite && position > 0 ? position : self?.startTime ?? 0, errorCode, message)
        }
    }

    // MARK: - Background audio

    private func observeAppLifecycle() {
        let center = NotificationCenter.default
        center.addObserver(
            self,
            selector: #selector(appDidEnterBackground),
            name: UIApplication.didEnterBackgroundNotification,
            object: nil
        )
        center.addObserver(
            self,
            selector: #selector(playerItemDidPlayToEnd(_:)),
            name: .AVPlayerItemDidPlayToEndTime,
            object: nil
        )
        center.addObserver(
            self,
            selector: #selector(appWillResignActive),
            name: UIApplication.willResignActiveNotification,
            object: nil
        )
        center.addObserver(
            self,
            selector: #selector(appWillEnterForeground),
            name: UIApplication.willEnterForegroundNotification,
            object: nil
        )
    }

    @objc private func appDidEnterBackground() {
        // Detach the player from its layer so iOS does not pause audio
        // when the screen locks. PiP keeps the layer attached.
        guard pictureInPictureController?.isPictureInPictureActive != true else { return }
        playerLayer.player = nil
    }

    @objc private func playerItemDidPlayToEnd(_ notification: Notification) {
        guard isLooping,
              let item = notification.object as? AVPlayerItem,
              item === player.currentItem else { return }
        player.seek(to: .zero, toleranceBefore: .zero, toleranceAfter: .zero)
        player.play()
        player.rate = desiredRate
    }

    @objc private func appWillResignActive() {
        saveHistoryNow()
    }

    @objc private func appWillEnterForeground() {
        if playerLayer.player == nil {
            playerLayer.player = player
        }
    }

    private func startPlayback() {
        // Wait for readyToPlay: playing/seeking an unready HLS item
        // can advance time with a permanently black layer.
        showLoading()
        updatePlayPauseButton()
        checkItemStatus()
    }

    private func seekToStartTimeIfNeeded(completion: @escaping () -> Void) {
        guard !didSeekToStartTime, effectiveStartTime > 1 else { completion(); return }
        didSeekToStartTime = true
        let target = CMTime(seconds: effectiveStartTime, preferredTimescale: 600)
        let tolerance = CMTime(seconds: 1, preferredTimescale: 600)
        player.seek(to: target, toleranceBefore: tolerance, toleranceAfter: tolerance) { finished in
            DispatchQueue.main.async { _ = finished; completion() }
        }
    }

    // MARK: - Controls setup

    private func setupControls() {
        controlsView.delegate = self
        controlsView.setTitle(playerTitle)
        controlsView.setPiPButtonVisible(pictureInPictureController != nil)
        // Offline (local file) playback has nothing to download.
        controlsView.setDownloadVisible(!streamURL.isFileURL)
        controlsView.setNextEpisodeVisible(nextEpisodeURL != nil)
        controlsView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(controlsView)

        statusLabel.textColor = .white
        statusLabel.font = .systemFont(ofSize: 15, weight: .medium)
        statusLabel.textAlignment = .center
        statusLabel.numberOfLines = 0
        statusLabel.backgroundColor = UIColor.black.withAlphaComponent(0.55)
        statusLabel.layer.cornerRadius = 10
        statusLabel.layer.masksToBounds = true
        statusLabel.isHidden = true
        statusLabel.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(statusLabel)
        loadingIndicator.color = .white
        loadingIndicator.hidesWhenStopped = true
        loadingIndicator.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(loadingIndicator)
    }

    private func layoutControls() {
        NSLayoutConstraint.activate([
            controlsView.topAnchor.constraint(equalTo: view.topAnchor),
            controlsView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            controlsView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            controlsView.bottomAnchor.constraint(equalTo: view.bottomAnchor),

            statusLabel.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            statusLabel.centerYAnchor.constraint(equalTo: view.centerYAnchor),
            statusLabel.leadingAnchor.constraint(greaterThanOrEqualTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 24),
            statusLabel.trailingAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -24),
            loadingIndicator.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            loadingIndicator.bottomAnchor.constraint(equalTo: statusLabel.topAnchor, constant: -12)
        ])
        controlsView.resetForPresentation()
        if resumeBannerSeconds > 0 {
            controlsView.showResumeBanner(seconds: resumeBannerSeconds) { [weak self] in
                self?.player.seek(
                    to: .zero, toleranceBefore: .zero, toleranceAfter: .zero
                )
            }
        }
    }

    // MARK: - UI updates

    /// Throttled (5s) watch-history save from the periodic observer.
    private func saveHistoryThrottled(current: Double, duration: Double) {
        let now = CACurrentMediaTime()
        guard now - lastHistorySaveTime >= 5 else { return }
        lastHistorySaveTime = now
        saveHistory(current: current, duration: duration)
    }

    private func saveHistoryNow() {
        guard let player else { return }
        lastHistorySaveTime = CACurrentMediaTime()
        saveHistory(
            current: player.currentTime().seconds,
            duration: player.currentItem?.duration.seconds ?? 0
        )
    }

    private func saveHistory(current: Double, duration: Double) {
        guard let pageURL, !pageURL.isEmpty else { return }
        WatchHistoryManager.shared.save(
            url: pageURL,
            title: playerTitle,
            currentTime: current,
            duration: duration
        )
    }

    private func updateTimeUI(currentSeconds: Double) {
        let durationSeconds = player.currentItem?.duration.seconds ?? 0
        let duration = durationSeconds.isFinite ? max(0, durationSeconds) : 0
        controlsView.update(
            currentTime: currentSeconds.isFinite ? currentSeconds : 0,
            duration: duration,
            paused: player.rate == 0,
            rate: Double(desiredRate)
        )
        if player.rate != 0 {
            saveHistoryThrottled(current: currentSeconds, duration: duration)
        }
    }

    private func syncNowPlaying() {
        guard let player else { return }
        let current = player.currentTime().seconds
        let durationSeconds = player.currentItem?.duration.seconds ?? 0
        let duration = durationSeconds.isFinite ? max(0, durationSeconds) : 0
        NowPlayingManager.shared.update(
            title: playerTitle,
            currentTime: current.isFinite ? max(0, current) : 0,
            duration: duration,
            isPlaying: player.rate != 0,
            rate: Double(player.rate)
        )
    }

    // MARK: - Now Playing / remote commands

    private func setupNowPlaying() {
        let manager = NowPlayingManager.shared
        manager.onPlay = { [weak self] in
            guard let self, !self.isClosing else { return }
            self.player.play()
            self.player.rate = self.desiredRate
            self.updatePlayPauseButton()
            self.syncNowPlaying()
        }
        manager.onPause = { [weak self] in
            guard let self, !self.isClosing else { return }
            self.player.pause()
            self.saveHistoryNow()
            self.updatePlayPauseButton()
            self.syncNowPlaying()
        }
        manager.onTogglePlayPause = { [weak self] in
            guard let self, !self.isClosing else { return }
            self.togglePlayback()
        }
        manager.onSkipForward = { [weak self] in
            self?.seekBy(Double(PlayerPreferences.shared.seekInterval))
        }
        manager.onSkipBackward = { [weak self] in
            self?.seekBy(-Double(PlayerPreferences.shared.seekInterval))
        }
        manager.onSeek = { [weak self] seconds in
            guard let self, !self.isClosing else { return }
            let target = CMTime(seconds: max(0, seconds), preferredTimescale: 600)
            self.player.seek(to: target, toleranceBefore: Self.fastSeekTolerance, toleranceAfter: Self.fastSeekTolerance) { [weak self] _ in
                DispatchQueue.main.async { self?.syncNowPlaying() }
            }
        }
    }

    private func togglePlayback() {
        if player.rate == 0 {
            player.play()
            player.rate = desiredRate
        } else {
            player.pause()
            saveHistoryNow()
        }
        updatePlayPauseButton()
        syncNowPlaying()
    }

    private func seekBy(_ seconds: Double) {
        let base = pendingSeekTarget ?? player.currentTime().seconds
        guard base.isFinite else { return }
        let duration = player.currentItem?.duration.seconds ?? 0
        var target = max(0, base + seconds)
        if duration.isFinite, duration > 0 {
            target = min(target, duration)
        }
        pendingSeekTarget = target
        seekDebounceWorkItem?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self, !self.isClosing, let finalTarget = self.pendingSeekTarget else { return }
            self.pendingSeekTarget = nil
            self.player.seek(
                to: CMTime(seconds: finalTarget, preferredTimescale: 600),
                toleranceBefore: Self.fastSeekTolerance,
                toleranceAfter: Self.fastSeekTolerance
            ) { [weak self] _ in
                DispatchQueue.main.async { self?.syncNowPlaying() }
            }
        }
        seekDebounceWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.12, execute: work)
    }

    // MARK: - Download

    /// Headers for DownloadManager: same Referer/Origin/UA/Cookie set
    /// the asset uses (fallback Referer once the retry has happened),
    /// so the CDN does not 403 the download.
    private func downloadHeaders() -> [String: String] {
        var headers: [String: String] = [:]
        let effectiveReferer = didRetryWithFallbackReferer
            ? (fallbackReferer ?? referer) : referer
        let effectiveOrigin = didRetryWithFallbackReferer
            ? (fallbackOrigin ?? origin) : origin
        if let userAgent, !userAgent.isEmpty {
            headers["User-Agent"] = userAgent
        }
        if let effectiveReferer, !effectiveReferer.isEmpty {
            headers["Referer"] = effectiveReferer
        }
        if let effectiveOrigin, !effectiveOrigin.isEmpty, effectiveOrigin != "null" {
            headers["Origin"] = effectiveOrigin
        }
        if !cookieHeader.isEmpty {
            headers["Cookie"] = cookieHeader
        }
        return headers
    }

    private func showDownloadToast() {
        downloadToastWorkItem?.cancel()
        statusLabel.text = "  Đang tải về máy…  "
        statusLabel.isHidden = false
        let workItem = DispatchWorkItem { [weak self] in
            self?.downloadToastWorkItem = nil
            self?.statusLabel.isHidden = true
        }
        downloadToastWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.5, execute: workItem)
    }

    private func updatePlayPauseButton() {
        updateTimeUI(currentSeconds: player.currentTime().seconds)
    }

}

// MARK: - PlayerControlsViewDelegate

extension NativePlayerViewController: PlayerControlsViewDelegate {
    func playerControlsDidTapPlayPause(_ controls: PlayerControlsView) {
        togglePlayback()
    }

    func playerControls(_ controls: PlayerControlsView, didSeekTo seconds: Double) {
        pendingSeekTarget = nil
        seekDebounceWorkItem?.cancel()
        let target = CMTime(seconds: max(0, seconds), preferredTimescale: 600)
        player.seek(to: target, toleranceBefore: Self.fastSeekTolerance, toleranceAfter: Self.fastSeekTolerance) { [weak self] _ in
            DispatchQueue.main.async { self?.syncNowPlaying() }
        }
    }

    func playerControls(_ controls: PlayerControlsView, didSeekBy seconds: Double) {
        seekBy(seconds)
    }

    func playerControls(_ controls: PlayerControlsView, didChangeRate rate: Double) {
        desiredRate = Float(rate)
        if let index = rates.firstIndex(where: { abs(Double($0) - rate) < 0.01 }) {
            rateIndex = index
        }
        if player.rate != 0 {
            player.rate = desiredRate
        }
        syncNowPlaying()
    }

    func playerControls(_ controls: PlayerControlsView, didSetTemporaryRate rate: Double) {
        // Press-and-hold boost: temporary only, desiredRate (the user's
        // selected rate) is untouched. Setting player.rate while paused
        // would start playback, so only apply while playing.
        if player.rate != 0 {
            player.rate = Float(rate)
        }
    }

    func playerControls(_ controls: PlayerControlsView, didToggleLoop isLooping: Bool) {
        self.isLooping = isLooping
    }

    func playerControls(_ controls: PlayerControlsView, didToggleGestures enabled: Bool) {
        // Swipe gestures live inside PlayerControlsView; nothing to do.
        _ = enabled
    }

    func playerControlsDidTapClose(_ controls: PlayerControlsView) {
        guard !isClosing, !didFinishWithFailure else { return }
        isClosing = true
        controlsView.cancelSleepTimer()
        NowPlayingManager.shared.clear()
        OrientationManager.force(.portrait, on: self)
        let position = player.currentTime().seconds
        saveHistoryNow()
        teardownPlayer()
        dismiss(animated: true) { [weak self] in
            self?.onClose?(position.isFinite ? position : 0)
        }
    }

    func playerControlsDidTapRotate(_ controls: PlayerControlsView) {
        // Exactly one mask at a time so the geometry request wins over
        // the Control Center portrait lock.
        let target: UIInterfaceOrientationMask =
            OrientationManager.lockMask == .portrait ? .landscapeRight : .portrait
        OrientationManager.force(target, on: self)
    }

    func playerControls(_ controls: PlayerControlsView, didToggleFill isFill: Bool) {
        playerLayer.videoGravity = isFill ? .resizeAspectFill : .resizeAspect
    }

    func playerControlsSleepTimerDidFire(_ controls: PlayerControlsView) {
        saveHistoryNow()
        player.pause()
        updatePlayPauseButton()
    }

    func playerControlsDidTapNextEpisode(_ controls: PlayerControlsView) {
        guard !isClosing, !didFinishWithFailure,
              nextEpisodeURL != nil, onNextEpisode != nil else { return }
        isClosing = true
        controlsView.cancelSleepTimer()
        NowPlayingManager.shared.clear()
        saveHistoryNow()
        teardownPlayer()
        // Callback only after dismissal so the browser can present
        // the next episode without a presentation conflict.
        dismiss(animated: true) { [weak self] in
            self?.onNextEpisode?()
        }
    }

    func playerControlsDidTapDownload(_ controls: PlayerControlsView) {
        guard !streamURL.isFileURL else { return }
        DownloadManager.shared.start(
            title: playerTitle,
            url: streamURL,
            headers: downloadHeaders()
        )
        showDownloadToast()
    }

    func playerControlsDidTapPiP(_ controls: PlayerControlsView) {
        guard let pictureInPictureController,
              !pictureInPictureController.isPictureInPictureActive else { return }
        if !layerReady {
            statusLabel.text = "  PiP cần video có hình trước  "
            statusLabel.isHidden = false
        }
        didAutoStartPiP = false
        armAutoStartPiP()
    }
}


extension NativePlayerViewController: AVPictureInPictureControllerDelegate {
    func pictureInPictureControllerDidStartPictureInPicture(
        _ pictureInPictureController: AVPictureInPictureController
    ) {
        // Keep VC/player alive while PiP floats over the web page.
        pipSelfRetain = self
        didRestoreFromPiP = false
        if presentingViewController != nil {
            dismiss(animated: true)
        }
    }

    func pictureInPictureController(
        _ pictureInPictureController: AVPictureInPictureController,
        restoreUserInterfaceForPictureInPictureStopWithCompletionHandler
            completionHandler: @escaping (Bool) -> Void
    ) {
        didRestoreFromPiP = true
        modalPresentationStyle = .fullScreen
        view.backgroundColor = .black
        guard presentingViewController == nil else {
            completionHandler(true)
            return
        }
        let scenes = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
        var top = scenes.flatMap(\.windows)
            .first(where: \.isKeyWindow)?.rootViewController
        while let presented = top?.presentedViewController {
            top = presented
        }
        guard let top else {
            completionHandler(false)
            return
        }
        top.present(self, animated: true) {
            completionHandler(true)
        }
    }

    func pictureInPictureControllerDidStopPictureInPicture(
        _ pictureInPictureController: AVPictureInPictureController
    ) {
        let wasRestored = didRestoreFromPiP
        didRestoreFromPiP = false
        if !wasRestored, presentingViewController == nil, !isClosing {
            // PiP closed with X: save position, release decoder, notify.
            isClosing = true
            let position = player?.currentTime().seconds ?? 0
            saveHistoryNow()
            teardownPlayer()
            onClose?(position.isFinite && position > 0 ? position : 0)
        }
        pipSelfRetain = nil
    }
}
