import AVFoundation
import AVKit
import UIKit

/// Full-screen native player (AVPlayer) used when a clean `.m3u8` / `.mp4`
/// stream URL was sniffed from the web page — the "Cốc Cốc style" player.
///
/// The asset is created with HTTP header fields (User-Agent, Referer,
/// Cookie) so CDNs that check them do not answer 403. Supports Picture in
/// Picture and background audio playback (`.playback` audio session +
/// `UIBackgroundModes: audio` are configured by the app).
final class NativePlayerViewController: UIViewController {

    /// Called when the player is closed, with the last playback position so
    /// the browser can sync the web video back to the same spot.
    var onClose: ((Double) -> Void)?

    /// Called when the stream still fails after the Referer retry: the
    /// browser should dismiss this player (already done here) and switch
    /// to the web Theater Mode fallback instead of leaving a black screen.
    var onFailureFallback: ((Double) -> Void)?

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
    private var isScrubbing = false
    private var didSeekToStartTime = false

    private let closeButton = UIButton(type: .system)
    private let pipButton = UIButton(type: .system)
    private let bottomBar = UIView()
    private let playPauseButton = UIButton(type: .system)
    private let currentTimeLabel = UILabel()
    private let durationLabel = UILabel()
    private let timeSlider = UISlider()
    private let rateButton = UIButton(type: .system)
    private let statusLabel = UILabel()

    private let rates: [Float] = [1.0, 1.25, 1.5, 2.0]
    private var rateIndex = 0

    init(
        streamURL: URL,
        httpHeaders: [String: String],
        fallbackHTTPHeaders: [String: String]? = nil,
        startTime: Double,
        rate: Double
    ) {
        self.streamURL = streamURL
        self.httpHeaders = httpHeaders
        self.fallbackHTTPHeaders = fallbackHTTPHeaders
        self.startTime = max(0, startTime)
        self.desiredRate = Float(rate > 0 ? rate : 1)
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
        .allButUpsideDown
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
        let position = player.currentTime().seconds
        player.pause()
        dismiss(animated: true) { [weak self] in
            self?.onFailureFallback?(position.isFinite && position > 0 ? position : self?.startTime ?? 0)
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
        configureIconButton(closeButton, symbol: "xmark", action: #selector(closeTapped))
        configureIconButton(pipButton, symbol: "pip.enter", action: #selector(pipTapped))
        pipButton.isHidden = pictureInPictureController == nil

        bottomBar.backgroundColor = UIColor.black.withAlphaComponent(0.55)
        bottomBar.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(bottomBar)

        configureIconButton(playPauseButton, symbol: "pause.fill", action: #selector(playPauseTapped))

        [currentTimeLabel, durationLabel].forEach { label in
            label.text = "0:00"
            label.textColor = .white
            label.font = .monospacedDigitSystemFont(ofSize: 13, weight: .regular)
            label.translatesAutoresizingMaskIntoConstraints = false
        }

        timeSlider.minimumValue = 0
        timeSlider.maximumValue = 0.01
        timeSlider.value = 0
        timeSlider.setThumbImage(Self.sliderThumbImage(), for: .normal)
        timeSlider.translatesAutoresizingMaskIntoConstraints = false
        timeSlider.addTarget(self, action: #selector(sliderTouchDown), for: .touchDown)
        timeSlider.addTarget(self, action: #selector(sliderValueChanged), for: .valueChanged)
        timeSlider.addTarget(self, action: #selector(sliderTouchUp), for: [.touchUpInside, .touchUpOutside, .touchCancel])

        rateButton.setTitle(Self.formatRate(desiredRate), for: .normal)
        rateButton.setTitleColor(.white, for: .normal)
        rateButton.titleLabel?.font = .systemFont(ofSize: 15, weight: .semibold)
        rateButton.translatesAutoresizingMaskIntoConstraints = false
        rateButton.addTarget(self, action: #selector(rateTapped), for: .touchUpInside)

        statusLabel.textColor = .white
        statusLabel.font = .systemFont(ofSize: 15, weight: .medium)
        statusLabel.textAlignment = .center
        statusLabel.numberOfLines = 0
        statusLabel.isHidden = true
        statusLabel.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(statusLabel)

        view.addSubview(closeButton)
        view.addSubview(pipButton)
        bottomBar.addSubview(playPauseButton)
        bottomBar.addSubview(currentTimeLabel)
        bottomBar.addSubview(timeSlider)
        bottomBar.addSubview(durationLabel)
        bottomBar.addSubview(rateButton)
    }

    private func configureIconButton(_ button: UIButton, symbol: String, action: Selector) {
        button.setImage(UIImage(systemName: symbol), for: .normal)
        button.tintColor = .white
        button.backgroundColor = UIColor.black.withAlphaComponent(0.45)
        button.layer.cornerRadius = 20
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
    }

    private func layoutControls() {
        NSLayoutConstraint.activate([
            closeButton.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            closeButton.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 12),
            closeButton.widthAnchor.constraint(equalToConstant: 40),
            closeButton.heightAnchor.constraint(equalToConstant: 40),

            pipButton.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),
            pipButton.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 12),
            pipButton.widthAnchor.constraint(equalToConstant: 40),
            pipButton.heightAnchor.constraint(equalToConstant: 40),

            bottomBar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            bottomBar.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            bottomBar.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            bottomBar.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -64),

            playPauseButton.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            playPauseButton.topAnchor.constraint(equalTo: bottomBar.topAnchor, constant: 12),
            playPauseButton.widthAnchor.constraint(equalToConstant: 40),
            playPauseButton.heightAnchor.constraint(equalToConstant: 40),

            currentTimeLabel.leadingAnchor.constraint(equalTo: playPauseButton.trailingAnchor, constant: 8),
            currentTimeLabel.centerYAnchor.constraint(equalTo: playPauseButton.centerYAnchor),

            timeSlider.leadingAnchor.constraint(equalTo: currentTimeLabel.trailingAnchor, constant: 8),
            timeSlider.centerYAnchor.constraint(equalTo: playPauseButton.centerYAnchor),

            durationLabel.leadingAnchor.constraint(equalTo: timeSlider.trailingAnchor, constant: 8),
            durationLabel.centerYAnchor.constraint(equalTo: playPauseButton.centerYAnchor),

            rateButton.leadingAnchor.constraint(equalTo: durationLabel.trailingAnchor, constant: 8),
            rateButton.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),
            rateButton.centerYAnchor.constraint(equalTo: playPauseButton.centerYAnchor),
            rateButton.widthAnchor.constraint(equalToConstant: 52),
            rateButton.heightAnchor.constraint(equalToConstant: 40),

            statusLabel.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            statusLabel.centerYAnchor.constraint(equalTo: view.centerYAnchor),
            statusLabel.leadingAnchor.constraint(greaterThanOrEqualTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 24),
            statusLabel.trailingAnchor.constraint(lessThanOrEqualTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -24)
        ])
    }

    // MARK: - UI updates

    private func updateTimeUI(currentSeconds: Double) {
        let durationSeconds = player.currentItem?.duration.seconds ?? 0
        let duration = durationSeconds.isFinite ? max(0, durationSeconds) : 0
        timeSlider.maximumValue = Float(max(duration, 0.01))
        if !isScrubbing, currentSeconds.isFinite {
            timeSlider.value = Float(min(max(currentSeconds, 0), max(duration, 0.01)))
            currentTimeLabel.text = Self.formatTime(currentSeconds)
        }
        durationLabel.text = Self.formatTime(duration)
        updatePlayPauseButton()
    }

    private func updatePlayPauseButton() {
        let symbol = player.rate == 0 ? "play.fill" : "pause.fill"
        playPauseButton.setImage(UIImage(systemName: symbol), for: .normal)
    }

    // MARK: - Actions

    @objc private func closeTapped() {
        guard !isClosing, !didFallBackToTheater else { return }
        isClosing = true
        let position = player.currentTime().seconds
        player.pause()
        dismiss(animated: true) { [weak self] in
            self?.onClose?(position.isFinite ? position : 0)
        }
    }

    @objc private func pipTapped() {
        guard let pictureInPictureController,
              !pictureInPictureController.isPictureInPictureActive else { return }
        pictureInPictureController.startPictureInPicture()
    }

    @objc private func playPauseTapped() {
        if player.rate == 0 {
            player.play()
            player.rate = desiredRate
        } else {
            player.pause()
        }
        updatePlayPauseButton()
    }

    @objc private func rateTapped() {
        rateIndex = (rateIndex + 1) % rates.count
        desiredRate = rates[rateIndex]
        rateButton.setTitle(Self.formatRate(desiredRate), for: .normal)
        if player.rate != 0 {
            player.rate = desiredRate
        }
    }

    @objc private func sliderTouchDown() {
        isScrubbing = true
    }

    @objc private func sliderValueChanged() {
        currentTimeLabel.text = Self.formatTime(Double(timeSlider.value))
    }

    @objc private func sliderTouchUp() {
        isScrubbing = false
        let target = CMTime(
            seconds: Double(timeSlider.value),
            preferredTimescale: 600
        )
        player.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero)
    }

    // MARK: - Formatting

    private static func sliderThumbImage() -> UIImage? {
        let size = CGSize(width: 16, height: 16)
        let renderer = UIGraphicsImageRenderer(size: size)
        return renderer.image { context in
            UIColor.white.setFill()
            context.cgContext.fillEllipse(in: CGRect(origin: .zero, size: size))
        }
    }

    private static func formatTime(_ seconds: Double) -> String {
        guard seconds.isFinite, seconds >= 0 else { return "0:00" }
        let total = Int(seconds.rounded())
        let hours = total / 3600
        let minutes = (total % 3600) / 60
        let secs = total % 60
        if hours > 0 {
            return String(format: "%d:%02d:%02d", hours, minutes, secs)
        }
        return String(format: "%d:%02d", minutes, secs)
    }

    private static func formatRate(_ rate: Float) -> String {
        if rate == rate.rounded() {
            return "\(Int(rate))x"
        }
        return String(format: "%gx", rate)
    }
}
