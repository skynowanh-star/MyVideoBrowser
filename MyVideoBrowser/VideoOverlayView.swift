import MediaPlayer
import UIKit

protocol VideoOverlayViewDelegate: AnyObject {
    func overlayDidTapPlayPause(_ overlay: VideoOverlayView)
    func overlay(_ overlay: VideoOverlayView, didSeekTo seconds: Double)
    func overlay(_ overlay: VideoOverlayView, didSeekBy seconds: Double)
    func overlay(_ overlay: VideoOverlayView, didChangeRate rate: Double)
    func overlayDidTapExit(_ overlay: VideoOverlayView)
}

/// Transparent native control layer shown above the web video in theater mode.
///
/// The web page renders the video underneath; this view only owns gestures
/// (brightness / volume / seek) and the auto-hiding control bars.
final class VideoOverlayView: UIView {

    weak var delegate: VideoOverlayViewDelegate?

    private let topBar = UIView()
    private let bottomBar = UIView()
    private let exitButton = UIButton(type: .system)
    private let lockButton = UIButton(type: .system)
    private let playPauseButton = UIButton(type: .system)
    private let currentTimeLabel = UILabel()
    private let durationLabel = UILabel()
    private let timeSlider = UISlider()
    private let rateButton = UIButton(type: .system)
    private let feedbackLabel = UILabel()
    private let volumeView = MPVolumeView(frame: CGRect(x: -100, y: -100, width: 1, height: 1))

    private let rates: [Double] = [1.0, 1.25, 1.5, 2.0]
    private var rateIndex = 0
    private var duration: Double = 0
    private var isScrubbing = false
    private var isLocked = false
    private var hideWorkItem: DispatchWorkItem?

    private var panStartLocation: CGPoint = .zero
    private var panStartBrightness: CGFloat = 0
    private var panStartVolume: Float = 0
    private var panDirection: PanDirection = .undecided

    private enum PanDirection {
        case undecided
        case vertical
        case horizontal
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .clear
        isHidden = true
        setupSubviews()
        setupGestures()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    // MARK: - Public API

    func show() {
        isHidden = false
        setLocked(false)
        showControls()
    }

    func hide() {
        cancelAutoHide()
        isHidden = true
    }

    func update(currentTime: Double, duration: Double, paused: Bool, rate: Double) {
        self.duration = max(0, duration)
        timeSlider.maximumValue = Float(max(self.duration, 0.01))
        if !isScrubbing {
            timeSlider.value = Float(min(max(currentTime, 0), self.duration))
            currentTimeLabel.text = Self.formatTime(currentTime)
        }
        durationLabel.text = Self.formatTime(self.duration)
        let symbolName = paused ? "play.fill" : "pause.fill"
        playPauseButton.setImage(UIImage(systemName: symbolName), for: .normal)
        if let index = rates.firstIndex(where: { abs($0 - rate) < 0.01 }) {
            rateIndex = index
        }
        rateButton.setTitle(Self.formatRate(rates[rateIndex]), for: .normal)
    }

    // MARK: - Setup

    private func setupSubviews() {
        volumeView.showsVolumeSlider = true
        volumeView.showsRouteButton = false
        volumeView.alpha = 0.01
        addSubview(volumeView)

        [topBar, bottomBar].forEach { bar in
            bar.backgroundColor = UIColor.black.withAlphaComponent(0.55)
            bar.translatesAutoresizingMaskIntoConstraints = false
            addSubview(bar)
        }

        configureIconButton(exitButton, symbol: "xmark", action: #selector(exitTapped))
        configureIconButton(lockButton, symbol: "lock.open.fill", action: #selector(lockTapped))
        configureIconButton(playPauseButton, symbol: "pause.fill", action: #selector(playPauseTapped))

        rateButton.setTitle("1x", for: .normal)
        rateButton.setTitleColor(.white, for: .normal)
        rateButton.titleLabel?.font = .systemFont(ofSize: 15, weight: .semibold)
        rateButton.translatesAutoresizingMaskIntoConstraints = false
        rateButton.addTarget(self, action: #selector(rateTapped), for: .touchUpInside)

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

        feedbackLabel.textColor = .white
        feedbackLabel.font = .systemFont(ofSize: 17, weight: .semibold)
        feedbackLabel.textAlignment = .center
        feedbackLabel.backgroundColor = UIColor.black.withAlphaComponent(0.55)
        feedbackLabel.layer.cornerRadius = 10
        feedbackLabel.layer.masksToBounds = true
        feedbackLabel.alpha = 0
        feedbackLabel.translatesAutoresizingMaskIntoConstraints = false
        addSubview(feedbackLabel)

        topBar.addSubview(exitButton)
        addSubview(lockButton)
        bottomBar.addSubview(playPauseButton)
        bottomBar.addSubview(currentTimeLabel)
        bottomBar.addSubview(timeSlider)
        bottomBar.addSubview(durationLabel)
        bottomBar.addSubview(rateButton)

        NSLayoutConstraint.activate([
            topBar.topAnchor.constraint(equalTo: topAnchor),
            topBar.leadingAnchor.constraint(equalTo: leadingAnchor),
            topBar.trailingAnchor.constraint(equalTo: trailingAnchor),
            topBar.bottomAnchor.constraint(equalTo: safeAreaLayoutGuide.topAnchor, constant: 52),

            exitButton.leadingAnchor.constraint(equalTo: safeAreaLayoutGuide.leadingAnchor, constant: 12),
            exitButton.bottomAnchor.constraint(equalTo: topBar.bottomAnchor, constant: -6),
            exitButton.widthAnchor.constraint(equalToConstant: 40),
            exitButton.heightAnchor.constraint(equalToConstant: 40),

            lockButton.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -12),
            lockButton.topAnchor.constraint(equalTo: safeAreaLayoutGuide.topAnchor, constant: 6),
            lockButton.widthAnchor.constraint(equalToConstant: 40),
            lockButton.heightAnchor.constraint(equalToConstant: 40),

            bottomBar.leadingAnchor.constraint(equalTo: leadingAnchor),
            bottomBar.trailingAnchor.constraint(equalTo: trailingAnchor),
            bottomBar.bottomAnchor.constraint(equalTo: bottomAnchor),
            bottomBar.topAnchor.constraint(equalTo: safeAreaLayoutGuide.bottomAnchor, constant: -64),

            playPauseButton.leadingAnchor.constraint(equalTo: safeAreaLayoutGuide.leadingAnchor, constant: 12),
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
            rateButton.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -12),
            rateButton.centerYAnchor.constraint(equalTo: playPauseButton.centerYAnchor),
            rateButton.widthAnchor.constraint(equalToConstant: 52),
            rateButton.heightAnchor.constraint(equalToConstant: 40),

            feedbackLabel.centerXAnchor.constraint(equalTo: centerXAnchor),
            feedbackLabel.centerYAnchor.constraint(equalTo: centerYAnchor),
            feedbackLabel.widthAnchor.constraint(greaterThanOrEqualToConstant: 120),
            feedbackLabel.heightAnchor.constraint(equalToConstant: 44)
        ])
    }

    private func configureIconButton(_ button: UIButton, symbol: String, action: Selector) {
        button.setImage(UIImage(systemName: symbol), for: .normal)
        button.tintColor = .white
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
    }

    private func setupGestures() {
        let pan = UIPanGestureRecognizer(target: self, action: #selector(handlePan(_:)))
        addGestureRecognizer(pan)

        let doubleTap = UITapGestureRecognizer(target: self, action: #selector(handleDoubleTap(_:)))
        doubleTap.numberOfTapsRequired = 2
        addGestureRecognizer(doubleTap)

        let singleTap = UITapGestureRecognizer(target: self, action: #selector(handleSingleTap))
        singleTap.numberOfTapsRequired = 1
        singleTap.require(toFail: doubleTap)
        addGestureRecognizer(singleTap)
    }

    // MARK: - Controls visibility / lock

    private func showControls() {
        topBar.isHidden = isLocked
        bottomBar.isHidden = isLocked
        lockButton.isHidden = false
        scheduleAutoHide()
    }

    private func hideControls() {
        topBar.isHidden = true
        bottomBar.isHidden = true
        lockButton.isHidden = !isLocked
    }

    private func scheduleAutoHide() {
        cancelAutoHide()
        guard !isLocked, !isScrubbing else { return }
        let workItem = DispatchWorkItem { [weak self] in
            self?.hideControls()
        }
        hideWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + 3, execute: workItem)
    }

    private func cancelAutoHide() {
        hideWorkItem?.cancel()
        hideWorkItem = nil
    }

    private func setLocked(_ locked: Bool) {
        isLocked = locked
        let symbol = locked ? "lock.fill" : "lock.open.fill"
        lockButton.setImage(UIImage(systemName: symbol), for: .normal)
        if locked {
            cancelAutoHide()
            topBar.isHidden = true
            bottomBar.isHidden = true
            lockButton.isHidden = false
            showFeedback("Đã khóa cảm ứng")
        } else {
            showControls()
            showFeedback("Đã mở khóa")
        }
    }

    private func showFeedback(_ text: String) {
        feedbackLabel.text = text
        UIView.animate(withDuration: 0.15) {
            self.feedbackLabel.alpha = 1
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.9) { [weak self] in
            UIView.animate(withDuration: 0.25) {
                self?.feedbackLabel.alpha = 0
            }
        }
    }

    // MARK: - Actions

    @objc private func playPauseTapped() {
        delegate?.overlayDidTapPlayPause(self)
        scheduleAutoHide()
    }

    @objc private func exitTapped() {
        delegate?.overlayDidTapExit(self)
    }

    @objc private func lockTapped() {
        setLocked(!isLocked)
    }

    @objc private func rateTapped() {
        rateIndex = (rateIndex + 1) % rates.count
        let rate = rates[rateIndex]
        rateButton.setTitle(Self.formatRate(rate), for: .normal)
        showFeedback("Tốc độ \(Self.formatRate(rate))")
        delegate?.overlay(self, didChangeRate: rate)
        scheduleAutoHide()
    }

    @objc private func sliderTouchDown() {
        isScrubbing = true
        cancelAutoHide()
    }

    @objc private func sliderValueChanged() {
        currentTimeLabel.text = Self.formatTime(Double(timeSlider.value))
    }

    @objc private func sliderTouchUp() {
        isScrubbing = false
        delegate?.overlay(self, didSeekTo: Double(timeSlider.value))
        scheduleAutoHide()
    }

    // MARK: - Gestures

    @objc private func handleSingleTap() {
        guard !isLocked else { return }
        if bottomBar.isHidden {
            showControls()
        } else {
            cancelAutoHide()
            hideControls()
        }
    }

    @objc private func handleDoubleTap(_ recognizer: UITapGestureRecognizer) {
        guard !isLocked else { return }
        let location = recognizer.location(in: self)
        let seconds: Double = location.x < bounds.width / 2 ? -10 : 10
        showFeedback(seconds < 0 ? "◀◀ 10 giây" : "10 giây ▶▶")
        delegate?.overlay(self, didSeekBy: seconds)
    }

    @objc private func handlePan(_ recognizer: UIPanGestureRecognizer) {
        guard !isLocked else { return }
        let translation = recognizer.translation(in: self)

        switch recognizer.state {
        case .began:
            panStartLocation = recognizer.location(in: self)
            panStartBrightness = UIScreen.main.brightness
            panStartVolume = systemVolumeSlider?.value ?? 0.5
            panDirection = .undecided
            cancelAutoHide()
        case .changed:
            if panDirection == .undecided,
               abs(translation.x) + abs(translation.y) > 12 {
                panDirection = abs(translation.y) >= abs(translation.x) ? .vertical : .horizontal
            }
            switch panDirection {
            case .vertical:
                let delta = -translation.y / max(bounds.height, 1)
                if panStartLocation.x < bounds.width / 2 {
                    let brightness = min(max(panStartBrightness + delta, 0), 1)
                    UIScreen.main.brightness = brightness
                    showFeedback("Độ sáng \(Int(brightness * 100))%")
                } else {
                    let volume = min(max(panStartVolume + Float(delta), 0), 1)
                    setSystemVolume(volume)
                    showFeedback("Âm lượng \(Int(volume * 100))%")
                }
            case .horizontal:
                let seconds = seekSeconds(forHorizontalTranslation: translation.x)
                showFeedback(seconds >= 0 ? "▶▶ \(Int(seconds)) giây" : "◀◀ \(Int(-seconds)) giây")
            case .undecided:
                break
            }
        case .ended, .cancelled:
            if panDirection == .horizontal, recognizer.state == .ended {
                let seconds = seekSeconds(forHorizontalTranslation: translation.x)
                if abs(seconds) >= 1 {
                    delegate?.overlay(self, didSeekBy: seconds)
                }
            }
            panDirection = .undecided
            scheduleAutoHide()
        default:
            break
        }
    }

    private func seekSeconds(forHorizontalTranslation translationX: CGFloat) -> Double {
        // A full-width swipe seeks about 90 seconds.
        Double(translationX / max(bounds.width, 1)) * 90
    }

    // MARK: - System volume

    private var systemVolumeSlider: UISlider? {
        volumeView.subviews.compactMap { $0 as? UISlider }.first
    }

    private func setSystemVolume(_ value: Float) {
        guard let slider = systemVolumeSlider else { return }
        slider.setValue(value, animated: false)
        slider.sendActions(for: .valueChanged)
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

    private static func formatRate(_ rate: Double) -> String {
        if rate == rate.rounded() {
            return "\(Int(rate))x"
        }
        return String(format: "%gx", rate)
    }
}
