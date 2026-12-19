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
    /// browser should dismiss this player (already done here) and switch
    /// to the web Theater Mode fallback instead of leaving a black screen.
    var onFailureFallback: ((Double, Int?) -> Void)?

    private let streamURL: URL
    /// Primary headers: Referer is the player iframe URL.
    private let httpHeaders: [String: String]
    /// Retry headers: Referer is the parent page URL. Nil when identical.
    private let fallbackHTTPHeaders: [String: String]?
    private var didRetryWithFallbackReferer = false
    private var didFallBackToTheater = false
    private var isClosing = false
    private var itemStatusObservation: NSKeyValueObservation?
    private let startTime: Double
    private var desiredRate: Float

    private var player: AVPlayer!
    private var playerLayer: AVPlayerLayer!
    private var pictureInPictureController: AVPictureInPictureController?
    private var timeObserver: Any?
    private var didSeekToStartTime = false

    private let controlsView = PlayerControlsView()
    private let statusLabel = UILabel()
    private let playerTitle: String?

    private let rates: [Float] = [0.75, 1.0, 1.25, 1.5, 2.0]
    private var rateIndex = 1
    private var playerOrientationMask: UIInterfaceOrientationMask?

    init(
        streamURL: URL,
        httpHeaders: [String: String],
        fallbackHTTPHeaders: [String: String]? = nil,
        startTime: Double,
        rate: Double,
        title: String? = nil
    ) {
        self.streamURL = streamURL
        self.httpHeaders = httpHeaders
        self.fallbackHTTPHeaders = fallbackHTTPHeaders
        self.startTime = max(0, startTime)
        self.desiredRate = Float(rate > 0 ? rate : 1)
        self.playerTitle = title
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
        playerOrientationMask ?? .allButUpsideDown
    }

    override var shouldAutorotate: Bool { true }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        setupPlayer()
        setupControls()
        layoutControls()
        observeAppLifecycle()
        startPlayback()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        if let playerLayer {
            playerLayer.frame = view.bounds
        }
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

    private func makePlayerItem(headers: [String: String]) -> AVPlayerItem {
        let asset = AVURLAsset(
            url: streamURL,
            // The AVURLAssetHTTPHeaderFieldsKey constant is not exposed to
            // Swift, so the documented string key is used directly.
            options: ["AVURLAssetHTTPHeaderFieldsKey": headers]
        )
        return AVPlayerItem(asset: asset)
    }

    private func setupPlayer() {
        player = AVPlayer(playerItem: makePlayerItem(headers: httpHeaders))
        player.allowsExternalPlayback = true

        playerLayer = AVPlayerLayer(player: player)
        playerLayer.videoGravity = .resizeAspect
        playerLayer.backgroundColor = UIColor.black.cgColor
        view.layer.addSublayer(playerLayer)

        if AVPictureInPictureController.isPictureInPictureSupported() {
            pictureInPictureController = AVPictureInPictureController(playerLayer: playerLayer)
            pictureInPictureController?.canStartPictureInPictureAutomaticallyFromInline = true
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

    private func observeCurrentItemStatus() {
        itemStatusObservation?.invalidate()
        itemStatusObservation = player.currentItem?.observe(\.status, options: [.new]) { [weak self] _, _ in
            DispatchQueue.main.async { self?.checkItemStatus() }
        }
    }

    private func checkItemStatus() {
        guard let item = player.currentItem else { return }
        if item.status == .failed {
            handleItemFailure(item)
        } else if item.status == .readyToPlay {
            statusLabel.isHidden = true
            seekToStartTimeIfNeeded()
        }
    }

    /// Stream failed (often a 403 from Referer checking). Retry exactly
    /// once with the parent-page Referer; if that also fails, hand back to
    /// the browser's Theater Mode fallback rather than a black screen.
    private func handleItemFailure(_ item: AVPlayerItem) {
        guard !isClosing, !didFallBackToTheater else { return }
        if !didRetryWithFallbackReferer, let fallbackHTTPHeaders {
            didRetryWithFallbackReferer = true
            let position = player.currentTime().seconds
            let resumeTime = position.isFinite && position > 1 ? position : startTime
            didSeekToStartTime = false
            player.replaceCurrentItem(with: makePlayerItem(headers: fallbackHTTPHeaders))
            observeCurrentItemStatus()
            if resumeTime > 1 {
                let target = CMTime(seconds: resumeTime, preferredTimescale: 600)
                player.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero)
                didSeekToStartTime = true
            }
            player.play()
            player.rate = desiredRate
            return
        }
        didFallBackToTheater = true
        controlsView.cancelSleepTimer()
        let errorCode = (item.error as NSError?)?.code
        let position = player.currentTime().seconds
        player.pause()
        dismiss(animated: true) { [weak self] in
            self?.onFailureFallback?(position.isFinite && position > 0 ? position : self?.startTime ?? 0, errorCode)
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

    @objc private func appWillEnterForeground() {
        if playerLayer.player == nil {
            playerLayer.player = player
        }
    }

    private func startPlayback() {
        seekToStartTimeIfNeeded()
        player.play()
        player.rate = desiredRate
        updatePlayPauseButton()
    }

    private func seekToStartTimeIfNeeded() {
        guard !didSeekToStartTime, startTime > 1 else { return }
        didSeekToStartTime = true
        let target = CMTime(seconds: startTime, preferredTimescale: 600)
        player.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero)
    }

    // MARK: - Controls setup

    private func setupControls() {
        controlsView.delegate = self
        controlsView.setTitle(playerTitle)
        controlsView.setPiPButtonVisible(pictureInPictureController != nil)
        controlsView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(controlsView)

        statusLabel.textColor = .white
        statusLabel.font = .systemFont(ofSize: 15, weight: .medium)
        statusLabel.textAlignment = .center
        statusLabel.numberOfLines = 0
        statusLabel.isHidden = true
        statusLabel.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(statusLabel)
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
            statusLabel.trailingAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -24)
        ])
        controlsView.resetForPresentation()
        controlsView.showToast("Chế độ: AVPlayer")
    }

    // MARK: - UI updates

    private func updateTimeUI(currentSeconds: Double) {
        let durationSeconds = player.currentItem?.duration.seconds ?? 0
        let duration = durationSeconds.isFinite ? max(0, durationSeconds) : 0
        controlsView.update(
            currentTime: currentSeconds.isFinite ? currentSeconds : 0,
            duration: duration,
            paused: player.rate == 0,
            rate: Double(desiredRate)
        )
    }

    private func updatePlayPauseButton() {
        updateTimeUI(currentSeconds: player.currentTime().seconds)
    }

}

// MARK: - PlayerControlsViewDelegate

extension NativePlayerViewController: PlayerControlsViewDelegate {
    func playerControlsDidTapPlayPause(_ controls: PlayerControlsView) {
        if player.rate == 0 {
            player.play()
            player.rate = desiredRate
        } else {
            player.pause()
        }
        updatePlayPauseButton()
    }

    func playerControls(_ controls: PlayerControlsView, didSeekTo seconds: Double) {
        let target = CMTime(seconds: max(0, seconds), preferredTimescale: 600)
        player.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero)
    }

    func playerControls(_ controls: PlayerControlsView, didSeekBy seconds: Double) {
        let current = player.currentTime().seconds
        guard current.isFinite else { return }
        let duration = player.currentItem?.duration.seconds ?? 0
        var target = max(0, current + seconds)
        if duration.isFinite, duration > 0 {
            target = min(target, duration)
        }
        player.seek(
            to: CMTime(seconds: target, preferredTimescale: 600),
            toleranceBefore: .zero,
            toleranceAfter: .zero
        )
    }

    func playerControls(_ controls: PlayerControlsView, didChangeRate rate: Double) {
        desiredRate = Float(rate)
        if let index = rates.firstIndex(where: { abs(Double($0) - rate) < 0.01 }) {
            rateIndex = index
        }
        if player.rate != 0 {
            player.rate = desiredRate
        }
    }

    func playerControlsDidTapClose(_ controls: PlayerControlsView) {
        guard !isClosing, !didFallBackToTheater else { return }
        isClosing = true
        controlsView.cancelSleepTimer()
        let position = player.currentTime().seconds
        player.pause()
        dismiss(animated: true) { [weak self] in
            self?.onClose?(position.isFinite ? position : 0)
        }
    }

    func playerControlsDidTapRotate(_ controls: PlayerControlsView) {
        let isPortrait = view.window?.windowScene?.interfaceOrientation.isPortrait ?? true
        playerOrientationMask = isPortrait ? .landscape : .portrait
        requestPlayerOrientation(playerOrientationMask ?? .allButUpsideDown)
    }

    func playerControlsSleepTimerDidFire(_ controls: PlayerControlsView) {
        player.pause()
        updatePlayPauseButton()
    }

    func playerControlsDidTapPiP(_ controls: PlayerControlsView) {
        guard let pictureInPictureController,
              !pictureInPictureController.isPictureInPictureActive else { return }
        pictureInPictureController.startPictureInPicture()
    }
}
