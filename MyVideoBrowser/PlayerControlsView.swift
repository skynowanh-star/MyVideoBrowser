import MediaPlayer
import UIKit

protocol PlayerControlsViewDelegate: AnyObject {
    func playerControlsDidTapPlayPause(_ controls: PlayerControlsView)
    func playerControls(_ controls: PlayerControlsView, didSeekTo seconds: Double)
    func playerControls(_ controls: PlayerControlsView, didSeekBy seconds: Double)
    func playerControls(_ controls: PlayerControlsView, didChangeRate rate: Double)
    func playerControlsDidTapClose(_ controls: PlayerControlsView)
    func playerControlsDidTapRotate(_ controls: PlayerControlsView)
    func playerControlsDidTapPiP(_ controls: PlayerControlsView)
    func playerControlsSleepTimerDidFire(_ controls: PlayerControlsView)
}

/// Shared Cốc Cốc-style player chrome used by both the native AVPlayer
/// screen and the web Theater overlay: gradient top/bottom bars inside
/// the safe area, auto-hide, touch lock, brightness/volume/seek gestures
/// with a center HUD. The owner only supplies playback state and reacts
/// to delegate actions.
final class PlayerControlsView: UIView {

    weak var delegate: PlayerControlsViewDelegate?

    private let topBar = GradientView(
        colors: [UIColor.black.withAlphaComponent(0.75), UIColor.black.withAlphaComponent(0)]
    )
    private let bottomBar = GradientView(
        colors: [UIColor.black.withAlphaComponent(0), UIColor.black.withAlphaComponent(0.75)]
    )
    private let closeButton = UIButton(type: .system)
    private let titleLabel = UILabel()
    private let rotateButton = UIButton(type: .system)
    private let pipButton = UIButton(type: .system)
    private let sleepButton = UIButton(type: .system)
    private let lockButton = UIButton(type: .system)
    private let unlockButton = UIButton(type: .system)
    private let playPauseButton = UIButton(type: .system)
    private let currentTimeLabel = UILabel()
    private let durationLabel = UILabel()
    private let timeSlider = UISlider()
    private let rateButton = UIButton(type: .system)
    private let centerControlsStack = UIStackView()
    private let centerBackButton = UIButton(type: .system)
    private let centerPlayPauseButton = UIButton(type: .system)
    private let centerForwardButton = UIButton(type: .system)
    private let hudLabel = UILabel()
    private let toastLabel = UILabel()
    private var toastHideWorkItem: DispatchWorkItem?
    private let volumeView = MPVolumeView(frame: CGRect(x: -100, y: -100, width: 1, height: 1))

    private let rates: [Double] = [0.75, 1.0, 1.25, 1.5, 2.0]
    private var rateIndex = 1
    private var sleepTimer: Timer?
    private var sleepMinutes = 0
    private var duration: Double = 0
    private var isScrubbing = false
    private var isLocked = false
    private var hideWorkItem: DispatchWorkItem?
    private var hudHideWorkItem: DispatchWorkItem?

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
        setupSubviews()
        setupGestures()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    // MARK: - Public API

    func setTitle(_ title: String?) {
        let trimmed = title?.trimmingCharacters(in: .whitespacesAndNewlines)
        titleLabel.text = (trimmed?.isEmpty == false) ? trimmed : "MyVideoBrowser"
    }

    func setPiPButtonVisible(_ visible: Bool) {
        pipButton.isHidden = !visible
    }

    /// Call when the player screen appears: unlock and show the bars.
    func resetForPresentation() {
        cancelSleepTimer()
        isLocked = false
        unlockButton.isHidden = true
        showControls()
    }

    /// Small diagnostic toast shown for 2 seconds when the player opens.
    /// Sits ABOVE the center button cluster so it never covers Play.
    func showToast(_ text: String) {
        toastLabel.text = text
        toastHideWorkItem?.cancel()
        UIView.animate(withDuration: 0.15) { self.toastLabel.alpha = 1 }
        let workItem = DispatchWorkItem { [weak self] in
            UIView.animate(withDuration: 0.25) { self?.toastLabel.alpha = 0 }
        }
        toastHideWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + 2, execute: workItem)
    }

    /// Cancels the sleep timer. Called when leaving the player (Native
    /// close/failure, Theater exit) so a later episode is not paused
    /// unexpectedly by a timer set in a previous session.
    func cancelSleepTimer() {
        sleepTimer?.invalidate()
        sleepTimer = nil
        sleepMinutes = 0
        sleepButton.tintColor = .white
    }

    func cancelAutoHide() {
        hideWorkItem?.cancel()
        hideWorkItem = nil
    }

    func update(currentTime: Double, duration: Double, paused: Bool, rate: Double) {
        self.duration = max(0, duration.isFinite ? duration : 0)
        timeSlider.maximumValue = Float(max(self.duration, 0.01))
        if !isScrubbing {
            let current = currentTime.isFinite ? currentTime : 0
            timeSlider.value = Float(min(max(current, 0), max(self.duration, 0.01)))
            currentTimeLabel.text = Self.formatTime(current)
        }
        durationLabel.text = Self.formatTime(self.duration)
        let playSymbol = paused ? "play.fill" : "pause.fill"
        playPauseButton.setImage(UIImage(systemName: playSymbol), for: .normal)
        centerPlayPauseButton.setImage(UIImage(systemName: playSymbol), for: .normal)
        if let index = rates.firstIndex(where: { abs($0 - rate) < 0.01 }) {
            rateIndex = index
        }
        rateButton.setTitle(Self.formatRate(rate > 0 ? rate : rates[rateIndex]), for: .normal)
    }

    // MARK: - Setup

    private func setupSubviews() {
        volumeView.showsVolumeSlider = true
        volumeView.showsRouteButton = false
        volumeView.alpha = 0.01
        addSubview(volumeView)

        [topBar, bottomBar].forEach { bar in
            bar.translatesAutoresizingMaskIntoConstraints = false
            addSubview(bar)
        }

        configureIconButton(closeButton, symbol: "xmark", action: #selector(closeTapped))
        configureIconButton(rotateButton, symbol: "arrow.triangle.2.circlepath", action: #selector(rotateTapped))
        configureIconButton(pipButton, symbol: "pip.enter", action: #selector(pipTapped))
        configureIconButton(sleepButton, symbol: "moon.zzz.fill", action: #selector(sleepTapped))
        configureIconButton(lockButton, symbol: "lock.open.fill", action: #selector(lockTapped))
        configureIconButton(unlockButton, symbol: "lock.fill", action: #selector(unlockTapped))
        configureIconButton(playPauseButton, symbol: "pause.fill", action: #selector(playPauseTapped))
        unlockButton.backgroundColor = UIColor.black.withAlphaComponent(0.45)
        unlockButton.layer.cornerRadius = 20
        unlockButton.isHidden = true

        titleLabel.text = "MyVideoBrowser"
        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 15, weight: .semibold)
        titleLabel.textAlignment = .center
        titleLabel.lineBreakMode = .byTruncatingTail
        titleLabel.translatesAutoresizingMaskIntoConstraints = false

        let topRightStack = UIStackView(arrangedSubviews: [sleepButton, rotateButton, pipButton, lockButton])
        topRightStack.axis = .horizontal
        topRightStack.spacing = 4
        topRightStack.translatesAutoresizingMaskIntoConstraints = false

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
        timeSlider.addTarget(
            self,
            action: #selector(sliderTouchUp),
            for: [.touchUpInside, .touchUpOutside, .touchCancel]
        )

        configureCenterButton(centerBackButton, symbol: "gobackward.10", action: #selector(centerBackTapped))
        configureCenterButton(centerPlayPauseButton, symbol: "pause.fill", action: #selector(playPauseTapped))
        configureCenterButton(centerForwardButton, symbol: "goforward.10", action: #selector(centerForwardTapped))
        centerControlsStack.axis = .horizontal
        centerControlsStack.alignment = .center
        centerControlsStack.spacing = 36
        centerControlsStack.translatesAutoresizingMaskIntoConstraints = false
        [centerBackButton, centerPlayPauseButton, centerForwardButton].forEach {
            centerControlsStack.addArrangedSubview($0)
        }

        hudLabel.textColor = .white
        hudLabel.font = .systemFont(ofSize: 17, weight: .semibold)
        hudLabel.textAlignment = .center
        hudLabel.numberOfLines = 2
        hudLabel.adjustsFontSizeToFitWidth = true
        hudLabel.minimumScaleFactor = 0.7
        hudLabel.backgroundColor = UIColor.black.withAlphaComponent(0.55)
        hudLabel.layer.cornerRadius = 10
        hudLabel.layer.masksToBounds = true
        hudLabel.alpha = 0
        hudLabel.translatesAutoresizingMaskIntoConstraints = false

        toastLabel.textColor = .white
        toastLabel.font = .systemFont(ofSize: 15, weight: .semibold)
        toastLabel.textAlignment = .center
        toastLabel.numberOfLines = 2
        toastLabel.adjustsFontSizeToFitWidth = true
        toastLabel.minimumScaleFactor = 0.7
        toastLabel.backgroundColor = UIColor.black.withAlphaComponent(0.55)
        toastLabel.layer.cornerRadius = 10
        toastLabel.layer.masksToBounds = true
        toastLabel.alpha = 0
        toastLabel.translatesAutoresizingMaskIntoConstraints = false

        topBar.addSubview(closeButton)
        topBar.addSubview(titleLabel)
        topBar.addSubview(topRightStack)
        bottomBar.addSubview(playPauseButton)
        bottomBar.addSubview(currentTimeLabel)
        bottomBar.addSubview(timeSlider)
        bottomBar.addSubview(durationLabel)
        bottomBar.addSubview(rateButton)
        addSubview(centerControlsStack)
        addSubview(unlockButton)
        addSubview(hudLabel)
        addSubview(toastLabel)

        NSLayoutConstraint.activate([
            topBar.topAnchor.constraint(equalTo: topAnchor),
            topBar.leadingAnchor.constraint(equalTo: leadingAnchor),
            topBar.trailingAnchor.constraint(equalTo: trailingAnchor),
            topBar.bottomAnchor.constraint(equalTo: safeAreaLayoutGuide.topAnchor, constant: 56),

            closeButton.leadingAnchor.constraint(equalTo: safeAreaLayoutGuide.leadingAnchor, constant: 12),
            closeButton.bottomAnchor.constraint(equalTo: topBar.bottomAnchor, constant: -8),
            closeButton.widthAnchor.constraint(equalToConstant: 40),
            closeButton.heightAnchor.constraint(equalToConstant: 40),

            topRightStack.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -12),
            topRightStack.bottomAnchor.constraint(equalTo: topBar.bottomAnchor, constant: -8),
            topRightStack.heightAnchor.constraint(equalToConstant: 40),
            sleepButton.widthAnchor.constraint(equalToConstant: 40),
            rotateButton.widthAnchor.constraint(equalToConstant: 40),
            pipButton.widthAnchor.constraint(equalToConstant: 40),
            lockButton.widthAnchor.constraint(equalToConstant: 40),

            titleLabel.leadingAnchor.constraint(equalTo: closeButton.trailingAnchor, constant: 8),
            titleLabel.trailingAnchor.constraint(equalTo: topRightStack.leadingAnchor, constant: -8),
            titleLabel.centerYAnchor.constraint(equalTo: closeButton.centerYAnchor),

            unlockButton.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -12),
            unlockButton.topAnchor.constraint(equalTo: safeAreaLayoutGuide.topAnchor, constant: 8),
            unlockButton.widthAnchor.constraint(equalToConstant: 40),
            unlockButton.heightAnchor.constraint(equalToConstant: 40),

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

            centerControlsStack.centerXAnchor.constraint(equalTo: centerXAnchor),
            centerControlsStack.centerYAnchor.constraint(equalTo: centerYAnchor),
            centerBackButton.widthAnchor.constraint(equalToConstant: 64),
            centerBackButton.heightAnchor.constraint(equalToConstant: 64),
            centerPlayPauseButton.widthAnchor.constraint(equalToConstant: 72),
            centerPlayPauseButton.heightAnchor.constraint(equalToConstant: 72),
            centerForwardButton.widthAnchor.constraint(equalToConstant: 64),
            centerForwardButton.heightAnchor.constraint(equalToConstant: 64),

            hudLabel.centerXAnchor.constraint(equalTo: centerXAnchor),
            hudLabel.centerYAnchor.constraint(equalTo: centerYAnchor),
            hudLabel.widthAnchor.constraint(greaterThanOrEqualToConstant: 120),
            hudLabel.leadingAnchor.constraint(greaterThanOrEqualTo: safeAreaLayoutGuide.leadingAnchor, constant: 16),
            hudLabel.trailingAnchor.constraint(lessThanOrEqualTo: safeAreaLayoutGuide.trailingAnchor, constant: -16),
            hudLabel.heightAnchor.constraint(equalToConstant: 44),

            toastLabel.centerXAnchor.constraint(equalTo: centerXAnchor),
            toastLabel.bottomAnchor.constraint(equalTo: centerControlsStack.topAnchor, constant: -16),
            toastLabel.widthAnchor.constraint(greaterThanOrEqualToConstant: 120),
            toastLabel.leadingAnchor.constraint(greaterThanOrEqualTo: safeAreaLayoutGuide.leadingAnchor, constant: 16),
            toastLabel.trailingAnchor.constraint(lessThanOrEqualTo: safeAreaLayoutGuide.trailingAnchor, constant: -16),
            toastLabel.heightAnchor.constraint(equalToConstant: 44)
        ])
    }

    private func configureIconButton(_ button: UIButton, symbol: String, action: Selector) {
        button.setImage(UIImage(systemName: symbol), for: .normal)
        button.tintColor = .white
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
    }

    private func configureCenterButton(_ button: UIButton, symbol: String, action: Selector) {
        button.setImage(UIImage(systemName: symbol), for: .normal)
        button.tintColor = .white
        button.backgroundColor = UIColor.black.withAlphaComponent(0.35)
        button.layer.cornerRadius = 32
        var config = button.configuration ?? UIButton.Configuration.plain()
        config.preferredSymbolConfigurationForImage =
            UIImage.SymbolConfiguration(pointSize: 30, weight: .semibold)
        button.configuration = config
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
    }

    private func setupGestures() {
        let pan = UIPanGestureRecognizer(target: self, action: #selector(handlePan(_:)))
        pan.delegate = self
        addGestureRecognizer(pan)

        let doubleTap = UITapGestureRecognizer(target: self, action: #selector(handleDoubleTap(_:)))
        doubleTap.numberOfTapsRequired = 2
        doubleTap.delegate = self
        addGestureRecognizer(doubleTap)

        let singleTap = UITapGestureRecognizer(target: self, action: #selector(handleSingleTap))
        singleTap.numberOfTapsRequired = 1
        // Double-tap seek must not flash the control bars.
        singleTap.require(toFail: doubleTap)
        singleTap.delegate = self
        addGestureRecognizer(singleTap)
    }

    // MARK: - Visibility / lock

    private func showControls() {
        guard !isLocked else { return }
        topBar.isHidden = false
        bottomBar.isHidden = false
        centerControlsStack.isHidden = false
        scheduleAutoHide()
    }

    private func hideControls() {
        topBar.isHidden = true
        bottomBar.isHidden = true
        centerControlsStack.isHidden = true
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

    private func setLocked(_ locked: Bool) {
        isLocked = locked
        if locked {
            cancelAutoHide()
            hideControls()
            unlockButton.isHidden = false
            showHUD("🔒 Đã khóa")
        } else {
            unlockButton.isHidden = true
            showControls()
            showHUD("🔓 Đã mở khóa")
        }
    }

    private func showHUD(_ text: String, duration: TimeInterval = 0.9) {
        hudLabel.text = text
        hudHideWorkItem?.cancel()
        UIView.animate(withDuration: 0.15) {
            self.hudLabel.alpha = 1
        }
        let workItem = DispatchWorkItem { [weak self] in
            UIView.animate(withDuration: 0.25) {
                self?.hudLabel.alpha = 0
            }
        }
        hudHideWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + duration, execute: workItem)
    }

    // MARK: - Actions

    @objc private func closeTapped() {
        delegate?.playerControlsDidTapClose(self)
    }

    @objc private func rotateTapped() {
        delegate?.playerControlsDidTapRotate(self)
        scheduleAutoHide()
    }

    @objc private func pipTapped() {
        delegate?.playerControlsDidTapPiP(self)
        scheduleAutoHide()
    }

    @objc private func lockTapped() {
        setLocked(true)
    }

    @objc private func unlockTapped() {
        setLocked(false)
    }

    @objc private func playPauseTapped() {
        delegate?.playerControlsDidTapPlayPause(self)
        scheduleAutoHide()
    }

    @objc private func centerBackTapped() {
        seekBy(-10)
        scheduleAutoHide()
    }

    @objc private func centerForwardTapped() {
        seekBy(10)
        scheduleAutoHide()
    }

    @objc private func sleepTapped() {
        cancelAutoHide()
        let sheet = UIAlertController(
            title: "Hẹn giờ tắt",
            message: sleepMinutes > 0 ? "Đang hẹn tắt sau \(sleepMinutes) phút" : nil,
            preferredStyle: .actionSheet
        )
        for minutes in [0, 15, 30, 60] {
            let title = minutes == 0 ? "Tắt" : "\(minutes) phút"
            sheet.addAction(UIAlertAction(title: title, style: .default) { [weak self] _ in
                self?.setSleepTimer(minutes: minutes)
            })
        }
        sheet.addAction(UIAlertAction(title: "Hủy", style: .cancel) { [weak self] _ in
            self?.scheduleAutoHide()
        })
        presentSheet(sheet, anchor: sleepButton)
    }

    private func setSleepTimer(minutes: Int) {
        sleepTimer?.invalidate()
        sleepTimer = nil
        sleepMinutes = minutes
        sleepButton.tintColor = minutes > 0 ? .systemYellow : .white
        if minutes > 0 {
            showHUD("🌙 Tắt sau \(minutes) phút")
            sleepTimer = Timer.scheduledTimer(
                withTimeInterval: TimeInterval(minutes * 60),
                repeats: false
            ) { [weak self] _ in
                guard let self else { return }
                self.sleepMinutes = 0
                self.sleepButton.tintColor = .white
                self.showHUD("🌙 Đã hẹn giờ tắt")
                self.delegate?.playerControlsSleepTimerDidFire(self)
            }
        } else {
            showHUD("🌙 Đã tắt hẹn giờ")
        }
        scheduleAutoHide()
    }

    private func presentSheet(_ sheet: UIAlertController, anchor: UIView) {
        if let popover = sheet.popoverPresentationController {
            popover.sourceView = anchor
            popover.sourceRect = anchor.bounds
        }
        var responder: UIResponder? = self
        while let current = responder {
            if let viewController = current as? UIViewController {
                viewController.present(sheet, animated: true)
                return
            }
            responder = current.next
        }
    }

    @objc private func rateTapped() {
        cancelAutoHide()
        let sheet = UIAlertController(
            title: "Tốc độ phát",
            message: nil,
            preferredStyle: .actionSheet
        )
        for (index, rate) in rates.enumerated() {
            let title = Self.formatRate(rate) + (index == rateIndex ? " ✓" : "")
            sheet.addAction(UIAlertAction(title: title, style: .default) { [weak self] _ in
                guard let self else { return }
                self.rateIndex = index
                self.rateButton.setTitle(Self.formatRate(rate), for: .normal)
                self.showHUD("Tốc độ \(Self.formatRate(rate))")
                self.delegate?.playerControls(self, didChangeRate: rate)
                self.scheduleAutoHide()
            })
        }
        sheet.addAction(UIAlertAction(title: "Hủy", style: .cancel) { [weak self] _ in
            self?.scheduleAutoHide()
        })
        presentSheet(sheet, anchor: rateButton)
    }

    @objc private func sliderTouchDown() {
        isScrubbing = true
        cancelAutoHide()
    }

    @objc private func sliderValueChanged() {
        // Keep scrubbing while dragging so timeupdate cannot fight the
        // thumb; the real seek happens on touch up.
        isScrubbing = true
        currentTimeLabel.text = Self.formatTime(Double(timeSlider.value))
    }

    @objc private func sliderTouchUp() {
        isScrubbing = false
        delegate?.playerControls(self, didSeekTo: Double(timeSlider.value))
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
        seekBy(location.x < bounds.width / 2 ? -10 : 10)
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
                    showHUD("☀ \(Int((brightness * 100).rounded()))%")
                } else {
                    let volume = min(max(panStartVolume + Float(delta), 0), 1)
                    setSystemVolume(volume)
                    showHUD("🔊 \(Int((volume * 100).rounded()))%")
                }
            case .horizontal:
                if abs(translation.x) > 40 {
                    showHUD(translation.x > 0 ? "⏩ +10s" : "⏪ -10s")
                }
            case .undecided:
                break
            }
        case .ended:
            if panDirection == .horizontal, abs(translation.x) > 40 {
                seekBy(translation.x > 0 ? 10 : -10)
            }
            panDirection = .undecided
            scheduleAutoHide()
        case .cancelled, .failed:
            panDirection = .undecided
            scheduleAutoHide()
        default:
            break
        }
    }

    private func seekBy(_ seconds: Double) {
        showHUD(seconds < 0 ? "⏪ -10s" : "⏩ +10s")
        delegate?.playerControls(self, didSeekBy: seconds)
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
        let size = CGSize(width: 14, height: 14)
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

// MARK: - UIGestureRecognizerDelegate

extension PlayerControlsView: UIGestureRecognizerDelegate {
    func gestureRecognizer(
        _ gestureRecognizer: UIGestureRecognizer,
        shouldReceive touch: UITouch
    ) -> Bool {
        // Locked: only the small unlock button (a UIControl, not a
        // gesture) may receive touches.
        guard !isLocked else { return false }
        // Absolute touch-stealing guard: any touch on a control or inside
        // the top/bottom bars or the center cluster belongs to those
        // controls — never turn it into tap/double-tap/pan gestures
        // (dragging the slider must not become a ±10s swipe, and the 1x
        // button must actually receive its tap).
        if let view = touch.view, view is UIControl || view.isDescendant(of: topBar) || view.isDescendant(of: bottomBar) || view.isDescendant(of: centerControlsStack) { return false }
        return true
    }
}

extension UIViewController {
    /// Requests an orientation with the iOS 16+ geometry API.
    /// Order matters: update the supported-orientations state first
    /// (`setNeedsUpdateOfSupportedInterfaceOrientations`), then ask the
    /// window scene for the geometry change. `UIDevice.current.setValue`
    /// no longer works on modern iOS.
    func requestPlayerOrientation(_ orientations: UIInterfaceOrientationMask) {
        setNeedsUpdateOfSupportedInterfaceOrientations()
        guard let windowScene = view.window?.windowScene else { return }
        windowScene.requestGeometryUpdate(.iOS(interfaceOrientations: orientations)) { error in
            NSLog("MyVideoBrowser: orientation update failed: %@", error.localizedDescription)
        }
    }
}

/// UIView backed by a vertical black gradient for the player bars.
private final class GradientView: UIView {
    private let gradientLayer = CAGradientLayer()

    init(colors: [UIColor]) {
        super.init(frame: .zero)
        backgroundColor = .clear
        gradientLayer.colors = colors.map { $0.cgColor }
        gradientLayer.startPoint = CGPoint(x: 0.5, y: 0)
        gradientLayer.endPoint = CGPoint(x: 0.5, y: 1)
        layer.addSublayer(gradientLayer)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        gradientLayer.frame = bounds
    }
}
