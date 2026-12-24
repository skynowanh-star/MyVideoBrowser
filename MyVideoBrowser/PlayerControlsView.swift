import AVKit
import MediaPlayer
import UIKit

protocol PlayerControlsViewDelegate: AnyObject {
    func playerControlsDidTapPlayPause(_ controls: PlayerControlsView)
    func playerControls(_ controls: PlayerControlsView, didSeekTo seconds: Double)
    func playerControls(_ controls: PlayerControlsView, didSeekBy seconds: Double)
    func playerControls(_ controls: PlayerControlsView, didChangeRate rate: Double)
    /// Temporary rate from press-and-hold boost. Must NOT overwrite the
    /// user's selected rate; the restore call passes the previous rate.
    func playerControls(_ controls: PlayerControlsView, didSetTemporaryRate rate: Double)
    func playerControls(_ controls: PlayerControlsView, didToggleLoop isLooping: Bool)
    func playerControls(_ controls: PlayerControlsView, didToggleGestures enabled: Bool)
    func playerControlsDidTapClose(_ controls: PlayerControlsView)
    func playerControlsDidTapRotate(_ controls: PlayerControlsView)
    func playerControlsDidTapPiP(_ controls: PlayerControlsView)
    func playerControls(_ controls: PlayerControlsView, didToggleFill isFill: Bool)
    func playerControlsSleepTimerDidFire(_ controls: PlayerControlsView)
    /// Optional (default empty): "Tập sau" pill, shown only after
    /// `setNextEpisodeVisible(true)`.
    func playerControlsDidTapNextEpisode(_ controls: PlayerControlsView)
    /// Optional (default empty): "Tải phim về máy" side-menu row,
    /// shown only after `setDownloadVisible(true)`.
    func playerControlsDidTapDownload(_ controls: PlayerControlsView)
}

// Defaults keep older conformers compiling; owners override what they use.
extension PlayerControlsViewDelegate {
    func playerControls(_ controls: PlayerControlsView, didSetTemporaryRate rate: Double) {}
    func playerControls(_ controls: PlayerControlsView, didToggleLoop isLooping: Bool) {}
    func playerControls(_ controls: PlayerControlsView, didToggleGestures enabled: Bool) {}
    func playerControlsDidTapNextEpisode(_ controls: PlayerControlsView) {}
    func playerControlsDidTapDownload(_ controls: PlayerControlsView) {}
}

/// Shared Cốc Cốc-style frosted-glass player chrome used by both the
/// native AVPlayer screen and the web Theater overlay: glass top capsule
/// (PiP/Rotate/Aspect/Rate), right side menu (lock/sleep/rate/gestures),
/// glass center cluster, glass bottom seek capsule with AirPlay + loop,
/// press-and-hold boost, auto-hide, brightness/volume/seek gestures
/// with a HUD above the center cluster. The owner only supplies playback
/// state and reacts to delegate actions.
final class PlayerControlsView: UIView {

    weak var delegate: PlayerControlsViewDelegate?

    private let topBar = UIView()
    private var topControlPill: LiquidGlassView?
    private var capsuleStack: UIStackView?
    private let bottomBar = UIView()
    private let bottomGradientView = CAGradientLayer()
    private let bottomGradientHost = UIView()
    private let closeButton = UIButton(type: .system)
    private let moreButton = UIButton(type: .system)
    private let rotateButton = UIButton(type: .system)
    private let bottomRotateButton = UIButton(type: .system)
    private var bottomRightStack: UIStackView?
    private let titleLabel = UILabel()
    private var pipGlass: LiquidGlassView?
    private let pipButton = UIButton(type: .system)
    private let aspectRatioButton = UIButton(type: .system)
    private let rateButton = UIButton(type: .system)
    private let unlockButton = UIButton(type: .system)
    private let currentTimeLabel = UILabel()
    private let durationLabel = UILabel()
    private let timeSlider = SeekSlider()
    private let loopButton = UIButton(type: .system)
    private let routePickerView = AVRoutePickerView()
    private let centerControlsStack = UIStackView()
    private let centerBackButton = UIButton(type: .system)
    private let centerPlayPauseButton = UIButton(type: .system)
    private let centerForwardButton = UIButton(type: .system)
    // Menu keeps a denser blur + dark tint so its rows stay
    // readable over subtitles; everything else is ultra-clear.
    private let sideMenuView = LiquidGlassView(
        cornerRadius: 20,
        blurAlpha: 0.68,
        tintColor: UIColor.black.withAlphaComponent(0.15)
    )
    private let lockMenuButton = UIButton(type: .system)
    private let sleepMenuButton = UIButton(type: .system)
    private let rateMenuButton = UIButton(type: .system)
    private let gesturesMenuButton = UIButton(type: .system)
    private let longPressMenuButton = UIButton(type: .system)
    private let seekIntervalMenuButton = UIButton(type: .system)
    private let downloadMenuButton = UIButton(type: .system)
    private var menuButtonHeightConstraints: [NSLayoutConstraint] = []
    private let nextEpisodeButton = UIButton(type: .system)
    private var nextEpisodeGlass: LiquidGlassView?
    private let hudLabel = UILabel()
    private let resumeBanner = LiquidGlassView(cornerRadius: 20)
    private let resumeLabel = UILabel()
    private let resumeRestartButton = UIButton(type: .system)
    private let introSkipButton = UIButton(type: .system)
    private var introSkipGlass: LiquidGlassView?
    private var resumeRestartAction: (() -> Void)?
    private var resumeHideWorkItem: DispatchWorkItem?
    private let volumeView = MPVolumeView(frame: CGRect(x: -100, y: -100, width: 1, height: 1))

    private var loopGlass: LiquidGlassView?
    private var unlockGlass: LiquidGlassView?
    private var panGesture: UIPanGestureRecognizer?
    private var longPressGesture: UILongPressGestureRecognizer?

    private let rates: [Double] = [0.75, 1.0, 1.25, 1.5, 2.0]
    private var rateIndex = 1
    /// Rate the user picked; boost never overwrites this.
    private var selectedRate: Double = 1
    private var rateBeforeBoost: Double = 1
    private var isBoosting = false
    private var sleepTimer: Timer?
    private var sleepMinutes = 0
    private var sleepEndDate: Date?
    private var duration: Double = 0
    private var currentTime: Double = 0
    private var isScrubbing = false
    private var isLocked = false
    private var isFill = false
    private var isLooping = false
    private var gesturesEnabled = true
    private var isSideMenuOpen = false
    private var isNextEpisodeVisible = false
    private var isDownloadVisible = false
    /// Near-end (<30s left) auto-show already fired for this pass;
    /// reset when playback moves back out of the last 30 seconds.
    private var didPromptNextEpisode = false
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

    override func layoutSubviews() {
        super.layoutSubviews()
        bottomGradientView.frame = bottomGradientHost.bounds
        // Portrait: title hidden inside the unified top capsule
        // (no empty glass left behind), bottom-right pills collapse
        // so the seek bar keeps the full width. Landscape >= 520
        // shows Xoay / rate / aspect pills.
        titleLabel.isHidden = bounds.width < 420
            || (titleLabel.text?.isEmpty ?? true)
        bottomRightStack?.isHidden = bounds.width < 520
        // Side-menu rows: 40pt portrait, 38pt landscape; the menu
        // scrolls internally instead of overflowing the seek bar.
        let rowHeight: CGFloat = bounds.width > bounds.height ? 38 : 40
        for constraint in menuButtonHeightConstraints
        where constraint.constant != rowHeight {
            constraint.constant = rowHeight
        }
    }

    // MARK: - Public API

    func setTitle(_ title: String?) {
        titleLabel.text = title
        titleLabel.isHidden = bounds.width < 420
            || (title?.isEmpty ?? true)
    }

    func setPiPButtonVisible(_ visible: Bool) {
        pipGlass?.isHidden = !visible
        pipButton.isHidden = !visible
    }

    /// Shows/hides the "Tập sau" pill (left of the +90s pill). The
    /// pill still follows the controls chrome: it hides with the
    /// bars on auto-hide and stays hidden while touch-locked.
    func setNextEpisodeVisible(_ visible: Bool) {
        isNextEpisodeVisible = visible
        if !visible {
            didPromptNextEpisode = false
        }
        refreshNextEpisodeVisibility()
    }

    /// Shows/hides the "Tải phim về máy" row in the ⋯ side menu.
    func setDownloadVisible(_ visible: Bool) {
        isDownloadVisible = visible
        downloadMenuButton.isHidden = !visible
    }

    private func refreshNextEpisodeVisibility() {
        nextEpisodeGlass?.isHidden =
            !isNextEpisodeVisible || isLocked || bottomBar.isHidden
    }

    /// Call when the player screen appears: unlock and show the bars.
    func resetForPresentation() {
        cancelSleepTimer()
        isScrubbing = false
        isLocked = false
        isFill = false
        gesturesEnabled = true
        isBoosting = false
        if isLooping {
            isLooping = false
            delegate?.playerControls(self, didToggleLoop: false)
        }
        didPromptNextEpisode = false
        updateAspectRatioButton()
        updateLoopButton()
        updateIntroSkipButton()
        updateCenterSeekButtons()
        updateMenuTitles()
        setSideMenuOpen(false, animated: false)
        unlockGlass?.isHidden = true
        hideResumeBanner()
        // showControls() also (re)starts the 3-second auto-hide timer,
        // so controls always fade out after the player opens.
        showControls()
    }

    /// Cancels the sleep timer. Called when leaving the player (Native
    /// close/failure, Theater exit) so a later episode is not paused
    /// unexpectedly by a timer set in a previous session.
    func cancelSleepTimer() {
        sleepTimer?.invalidate()
        sleepTimer = nil
        sleepMinutes = 0
        sleepEndDate = nil
        updateMenuTitles()
    }

    func cancelAutoHide() {
        hideWorkItem?.cancel()
        hideWorkItem = nil
    }

    /// Glass resume banner above the bottom bar, auto-hides after 4s.
    func showResumeBanner(seconds: Double, onRestart: @escaping () -> Void) {
        resumeLabel.text = "Đã tiếp tục từ \(Self.formatTime(seconds))"
        resumeRestartAction = onRestart
        resumeHideWorkItem?.cancel()
        resumeBanner.isHidden = false
        UIView.animate(withDuration: 0.2) { self.resumeBanner.alpha = 1 }
        let workItem = DispatchWorkItem { [weak self] in
            self?.hideResumeBanner()
        }
        resumeHideWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + 4, execute: workItem)
    }

    func hideResumeBanner() {
        resumeHideWorkItem?.cancel()
        resumeHideWorkItem = nil
        UIView.animate(withDuration: 0.2, animations: {
            self.resumeBanner.alpha = 0
        }, completion: { _ in
            self.resumeBanner.isHidden = true
        })
    }

    @objc private func resumeRestartTapped() {
        hideResumeBanner()
        resumeRestartAction?()
        resumeRestartAction = nil
    }

    func update(currentTime: Double, duration: Double, paused: Bool, rate: Double) {
        // Only trust finite, positive durations: a transient 0/NaN from
        // the web player must not wipe the slider range or labels and
        // freeze the time UI at 0:00.
        if duration.isFinite, duration > 0 {
            self.duration = duration
            timeSlider.maximumValue = Float(duration)
            durationLabel.text = Self.formatTime(duration)
        }
        if currentTime.isFinite {
            self.currentTime = max(currentTime, 0)
        }
        if !isScrubbing, currentTime.isFinite {
            let current = max(currentTime, 0)
            timeSlider.value = Float(min(current, max(self.duration, 0.01)))
            currentTimeLabel.text = Self.formatTime(current)
        }
        let playSymbol = paused ? "play.fill" : "pause.fill"
        centerPlayPauseButton.setImage(UIImage(systemName: playSymbol), for: .normal)
        // While boosting, the reported rate is temporary; never
        // let it overwrite the user's selected rate.
        if !isBoosting, rate > 0,
           let index = rates.firstIndex(where: { abs($0 - rate) < 0.01 }) {
            rateIndex = index
            selectedRate = rates[index]
        }
        rateButton.setTitle(
            selectedRate == 1 ? "Tốc độ" : Self.formatRate(selectedRate),
            for: .normal
        )
        updateMenuTitles()
        updateNextEpisodePrompt()
    }

    /// In the last 30 seconds, pop the controls (with the "Tập sau"
    /// pill) up once so the viewer can jump straight to the next
    /// episode. Fires only on entering the window — repeated
    /// `update()` ticks must not keep resetting the auto-hide timer.
    private func updateNextEpisodePrompt() {
        guard isNextEpisodeVisible, duration > 0 else { return }
        let remaining = duration - currentTime
        if remaining >= 30 {
            // Seeked back out of the window: allow one more prompt.
            didPromptNextEpisode = false
            return
        }
        guard remaining > 0, !didPromptNextEpisode, !isLocked else { return }
        didPromptNextEpisode = true
        if bottomBar.isHidden {
            showControls()
        } else {
            refreshNextEpisodeVisibility()
        }
    }

    // MARK: - Glass helper

    private func makeGlassView(
        cornerRadius: CGFloat,
        blurAlpha: CGFloat = 0.30,
        tintColor: UIColor = UIColor.white.withAlphaComponent(0.03)
    ) -> LiquidGlassView {
        let view = LiquidGlassView(
            cornerRadius: cornerRadius,
            blurAlpha: blurAlpha,
            tintColor: tintColor
        )
        view.translatesAutoresizingMaskIntoConstraints = false
        return view
    }

    /// Round glass button of the given diameter hosting `button`.
    private func makeGlassCircle(
        diameter: CGFloat,
        button: UIButton,
        blurAlpha: CGFloat = 0.30,
        highlightedRim: Bool = false,
        tintColor: UIColor = UIColor.white.withAlphaComponent(0.03),
        rimWidth: CGFloat = 0,
        touchInset: CGFloat = 0
    ) -> LiquidGlassView {
        let glass = makeGlassView(
            cornerRadius: diameter / 2, blurAlpha: blurAlpha, tintColor: tintColor
        )
        glass.isRimHighlighted = highlightedRim
        if rimWidth > 0 {
            glass.layer.borderWidth = rimWidth
            glass.layer.borderColor =
                UIColor.white.withAlphaComponent(0.38).cgColor
        }
        button.translatesAutoresizingMaskIntoConstraints = false
        glass.contentView.addSubview(button)
        NSLayoutConstraint.activate([
            glass.widthAnchor.constraint(equalToConstant: diameter),
            glass.heightAnchor.constraint(equalToConstant: diameter),
            button.topAnchor.constraint(
                equalTo: glass.contentView.topAnchor, constant: -touchInset),
            button.leadingAnchor.constraint(
                equalTo: glass.contentView.leadingAnchor, constant: -touchInset),
            button.trailingAnchor.constraint(
                equalTo: glass.contentView.trailingAnchor, constant: touchInset),
            button.bottomAnchor.constraint(
                equalTo: glass.contentView.bottomAnchor, constant: touchInset)
        ])
        return glass
    }

    // MARK: - Setup

    private func setupSubviews() {
        volumeView.showsVolumeSlider = true
        volumeView.showsRouteButton = false
        volumeView.alpha = 0.01
        addSubview(volumeView)

        topBar.translatesAutoresizingMaskIntoConstraints = false
        bottomBar.translatesAutoresizingMaskIntoConstraints = false
        // Soft bottom scrim instead of a solid block over subtitles.
        bottomGradientHost.isUserInteractionEnabled = false
        bottomGradientHost.translatesAutoresizingMaskIntoConstraints = false
        bottomGradientView.colors = [
            UIColor.clear.cgColor,
            UIColor.black.withAlphaComponent(0.42).cgColor
        ]
        bottomGradientView.locations = [0, 1]
        bottomGradientHost.layer.addSublayer(bottomGradientView)
        addSubview(bottomGradientHost)
        addSubview(topBar)
        addSubview(bottomBar)

        configureIconButton(closeButton, symbol: "xmark", action: #selector(closeTapped))
        configureIconButton(moreButton, symbol: "ellipsis", action: #selector(moreTapped))
        configureCapsuleButton(pipButton, symbol: "pip.enter", title: "PiP", action: #selector(pipTapped))
        configureCapsuleButton(rotateButton, symbol: "rotate.right", title: "Xoay", action: #selector(rotateTapped))
        configureCapsuleButton(
            bottomRotateButton,
            symbol: "rotate.right",
            title: "Xoay",
            action: #selector(rotateTapped)
        )
        configureCapsuleButton(
            aspectRatioButton,
            symbol: "arrow.up.left.and.arrow.down.right",
            title: "Tỷ lệ",
            action: #selector(aspectRatioTapped)
        )
        configureCapsuleButton(
            rateButton,
            symbol: "speedometer",
            title: "Tốc độ",
            action: #selector(rateTapped(_:))
        )
        configureIconButton(unlockButton, symbol: "lock.fill", action: #selector(unlockTapped))
        configureIconButton(loopButton, symbol: "repeat", action: #selector(loopTapped))

        let closeGlass = makeGlassCircle(diameter: 38, button: closeButton, blurAlpha: 0.42, tintColor: UIColor.black.withAlphaComponent(0.12), touchInset: 3)
        let moreGlass = makeGlassCircle(diameter: 38, button: moreButton, blurAlpha: 0.42, tintColor: UIColor.black.withAlphaComponent(0.12), touchInset: 3)
        let unlock = makeGlassCircle(diameter: 40, button: unlockButton)
        unlock.isHidden = true
        unlockGlass = unlock

        // AirPlay lives in the unified top capsule now.
        routePickerView.tintColor = .white
        routePickerView.activeTintColor = .systemBlue
        routePickerView.backgroundColor = .clear
        routePickerView.translatesAutoresizingMaskIntoConstraints = false
        routePickerView.applyGlassContentShadow()
        let routeGlass = makeGlassView(cornerRadius: 19)
        routeGlass.contentView.addSubview(routePickerView)
        NSLayoutConstraint.activate([
            routeGlass.widthAnchor.constraint(equalToConstant: 38),
            routeGlass.heightAnchor.constraint(equalToConstant: 38),
            routePickerView.topAnchor.constraint(equalTo: routeGlass.contentView.topAnchor),
            routePickerView.leadingAnchor.constraint(equalTo: routeGlass.contentView.leadingAnchor),
            routePickerView.trailingAnchor.constraint(equalTo: routeGlass.contentView.trailingAnchor),
            routePickerView.bottomAnchor.constraint(equalTo: routeGlass.contentView.bottomAnchor)
        ])

        titleLabel.font = .systemFont(ofSize: 15, weight: .semibold)
        titleLabel.textColor = .white
        titleLabel.numberOfLines = 1
        titleLabel.lineBreakMode = .byTruncatingTail
        titleLabel.setContentHuggingPriority(.defaultLow, for: .horizontal)
        titleLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        titleLabel.translatesAutoresizingMaskIntoConstraints = false
        titleLabel.applyGlassContentShadow()

        // One unified long glass capsule: X + title | PiP AirPlay Xoay ...
        let topCapsule = makeGlassView(cornerRadius: 18, blurAlpha: 0.42, tintColor: UIColor.black.withAlphaComponent(0.12))
        topCapsule.isRimHighlighted = true
        topCapsule.isHidden = false
        topCapsule.alpha = 1
        topControlPill = topCapsule
        let rightStack = UIStackView(
            arrangedSubviews: [pipButton, rotateButton, aspectRatioButton, rateButton]
        )
        rightStack.axis = .horizontal
        rightStack.alignment = .center
        rightStack.spacing = 0
        rightStack.translatesAutoresizingMaskIntoConstraints = false
        capsuleStack = rightStack
        titleLabel.isHidden = true
        let topRow = UIStackView(arrangedSubviews: [rightStack])
        topRow.axis = .horizontal
        topRow.alignment = .center
        topRow.spacing = 10
        topRow.translatesAutoresizingMaskIntoConstraints = false
        topCapsule.contentView.addSubview(topRow)
        NSLayoutConstraint.activate([
            topRow.topAnchor.constraint(equalTo: topCapsule.contentView.topAnchor),
            topRow.bottomAnchor.constraint(equalTo: topCapsule.contentView.bottomAnchor),
            topRow.leadingAnchor.constraint(
                equalTo: topCapsule.contentView.leadingAnchor, constant: 8
            ),
            topRow.trailingAnchor.constraint(
                equalTo: topCapsule.contentView.trailingAnchor, constant: -8
            )
        ])
        topBar.addSubview(closeGlass)
        topBar.addSubview(topCapsule)
        topBar.addSubview(moreGlass)
        NSLayoutConstraint.activate([
            closeGlass.leadingAnchor.constraint(equalTo: topBar.leadingAnchor),
            closeGlass.centerYAnchor.constraint(equalTo: topBar.centerYAnchor),
            moreGlass.trailingAnchor.constraint(equalTo: topBar.trailingAnchor),
            moreGlass.centerYAnchor.constraint(equalTo: topBar.centerYAnchor),
            topCapsule.centerXAnchor.constraint(equalTo: topBar.centerXAnchor),
            topCapsule.centerYAnchor.constraint(equalTo: topBar.centerYAnchor),
            topCapsule.heightAnchor.constraint(equalToConstant: 36),
            topCapsule.leadingAnchor.constraint(greaterThanOrEqualTo: closeGlass.trailingAnchor, constant: 8),
            topCapsule.trailingAnchor.constraint(lessThanOrEqualTo: moreGlass.leadingAnchor, constant: -8)
        ])

        // Side menu card
        sideMenuView.isHidden = true
        sideMenuView.alpha = 0
        sideMenuView.layer.borderWidth = 1
        sideMenuView.layer.borderColor =
            UIColor.white.withAlphaComponent(0.28).cgColor
        sideMenuView.translatesAutoresizingMaskIntoConstraints = false
        configureMenuButton(lockMenuButton, symbol: "lock.fill", action: #selector(lockTapped))
        configureMenuButton(sleepMenuButton, symbol: "moon.zzz.fill", action: #selector(sleepTapped(_:)))
        configureMenuButton(rateMenuButton, symbol: "speedometer", action: #selector(rateTapped(_:)))
        configureMenuButton(gesturesMenuButton, symbol: "hand.draw.fill", action: #selector(gesturesTapped))
        configureMenuButton(longPressMenuButton, symbol: "forward.fill", action: #selector(longPressSpeedTapped(_:)))
        configureMenuButton(seekIntervalMenuButton, symbol: "goforward.10", action: #selector(seekIntervalTapped(_:)))
        configureMenuButton(downloadMenuButton, symbol: "arrow.down.circle", action: #selector(downloadTapped))
        downloadMenuButton.isHidden = !isDownloadVisible
        let menuStack = UIStackView(
            arrangedSubviews: [lockMenuButton, sleepMenuButton, rateMenuButton, gesturesMenuButton, longPressMenuButton, seekIntervalMenuButton, downloadMenuButton]
        )
        menuStack.axis = .vertical
        menuStack.spacing = 2
        menuStack.translatesAutoresizingMaskIntoConstraints = false
        // Scrollable menu card: in landscape the full row list is
        // taller than the space between the top capsule and the
        // seek bar, so the rows scroll inside the glass card.
        let menuScrollView = UIScrollView()
        menuScrollView.showsVerticalScrollIndicator = false
        menuScrollView.alwaysBounceVertical = false
        menuScrollView.translatesAutoresizingMaskIntoConstraints = false
        sideMenuView.contentView.addSubview(menuScrollView)
        menuScrollView.addSubview(menuStack)
        // Preferred height = full menu; the required bottom cap
        // below wins in landscape and the scroll view takes over.
        let preferredMenuHeight = menuScrollView.heightAnchor
            .constraint(equalTo: menuStack.heightAnchor, constant: 24)
        preferredMenuHeight.priority = .defaultHigh
        menuButtonHeightConstraints = [
            lockMenuButton, sleepMenuButton, rateMenuButton,
            gesturesMenuButton, longPressMenuButton,
            seekIntervalMenuButton, downloadMenuButton
        ].map { $0.heightAnchor.constraint(equalToConstant: 40) }
        NSLayoutConstraint.activate([
            menuScrollView.topAnchor.constraint(
                equalTo: sideMenuView.contentView.topAnchor),
            menuScrollView.leadingAnchor.constraint(
                equalTo: sideMenuView.contentView.leadingAnchor),
            menuScrollView.trailingAnchor.constraint(
                equalTo: sideMenuView.contentView.trailingAnchor),
            menuScrollView.bottomAnchor.constraint(
                equalTo: sideMenuView.contentView.bottomAnchor),
            menuStack.topAnchor.constraint(
                equalTo: menuScrollView.contentLayoutGuide.topAnchor,
                constant: 12),
            menuStack.bottomAnchor.constraint(
                equalTo: menuScrollView.contentLayoutGuide.bottomAnchor,
                constant: -12),
            menuStack.leadingAnchor.constraint(
                equalTo: menuScrollView.contentLayoutGuide.leadingAnchor,
                constant: 12),
            menuStack.trailingAnchor.constraint(
                equalTo: menuScrollView.contentLayoutGuide.trailingAnchor,
                constant: -12),
            menuStack.widthAnchor.constraint(
                equalTo: menuScrollView.frameLayoutGuide.widthAnchor,
                constant: -24),
            preferredMenuHeight
        ] + menuButtonHeightConstraints)
        updateMenuTitles()

        // Center cluster: refined clear-glass circles 46 | 62 | 46.
        // No hard border (the LiquidGlass specular rim alone reads
        // as the lens edge); dark whisper tint keeps white icons
        // legible without turning the circles milky.
        configureCenterButton(centerBackButton, symbol: "gobackward.10", pointSize: 20, action: #selector(centerBackTapped))
        configureCenterButton(centerPlayPauseButton, symbol: "pause.fill", pointSize: 26, action: #selector(playPauseTapped))
        configureCenterButton(centerForwardButton, symbol: "goforward.10", pointSize: 20, action: #selector(centerForwardTapped))
        updateCenterSeekButtons()
        centerControlsStack.axis = .horizontal
        centerControlsStack.alignment = .center
        centerControlsStack.spacing = 34
        centerControlsStack.translatesAutoresizingMaskIntoConstraints = false
        let centerTint = UIColor.black.withAlphaComponent(0.16)
        centerControlsStack.addArrangedSubview(makeGlassCircle(diameter: 46, button: centerBackButton, blurAlpha: 0.28, tintColor: centerTint))
        centerControlsStack.addArrangedSubview(makeGlassCircle(diameter: 62, button: centerPlayPauseButton, blurAlpha: 0.28, tintColor: centerTint))
        centerControlsStack.addArrangedSubview(makeGlassCircle(diameter: 46, button: centerForwardButton, blurAlpha: 0.28, tintColor: centerTint))

        // Bottom: one unified long glass capsule.
        [currentTimeLabel, durationLabel].forEach { label in
            label.text = "0:00"
            label.textColor = .white
            label.font = .monospacedDigitSystemFont(ofSize: 11, weight: .regular)
            label.translatesAutoresizingMaskIntoConstraints = false
            label.setContentHuggingPriority(.required, for: .horizontal)
            label.applyGlassContentShadow()
        }

        timeSlider.minimumValue = 0
        timeSlider.maximumValue = 0.01
        timeSlider.value = 0
timeSlider.minimumTrackTintColor = .white
        timeSlider.maximumTrackTintColor = UIColor.white.withAlphaComponent(0.25)
        timeSlider.setThumbImage(Self.seekThumbImage(), for: .normal)
        timeSlider.setThumbImage(Self.seekThumbImage(), for: .highlighted)
        timeSlider.translatesAutoresizingMaskIntoConstraints = false
        timeSlider.applyGlassContentShadow()
        timeSlider.addTarget(self, action: #selector(sliderTouchDown), for: .touchDown)
        timeSlider.addTarget(self, action: #selector(sliderValueChanged), for: .valueChanged)
        timeSlider.addTarget(
            self,
            action: #selector(sliderTouchUp),
            for: [.touchUpInside, .touchUpOutside, .touchCancel]
        )

        let bottomCapsule = makeGlassView(cornerRadius: 21, blurAlpha: 0.42, tintColor: UIColor.black.withAlphaComponent(0.12))
        bottomCapsule.isRimHighlighted = true
        let seekStack = UIStackView(
            arrangedSubviews: [currentTimeLabel, timeSlider, durationLabel]
        )
        seekStack.axis = .horizontal
        seekStack.alignment = .center
        seekStack.spacing = 6
        seekStack.translatesAutoresizingMaskIntoConstraints = false

        // Landscape pills: Xoay dọc/ngang | 1.0x | Tỷ lệ | Loop.
        func makeBottomPill(_ button: UIButton) -> LiquidGlassView {
            let pill = makeGlassView(cornerRadius: 18)
            pill.contentView.addSubview(button)
            NSLayoutConstraint.activate([
                pill.heightAnchor.constraint(equalToConstant: 34),
                button.topAnchor.constraint(equalTo: pill.contentView.topAnchor),
                button.leadingAnchor.constraint(
                    equalTo: pill.contentView.leadingAnchor, constant: 6
                ),
                button.trailingAnchor.constraint(
                    equalTo: pill.contentView.trailingAnchor, constant: -6
                ),
                button.bottomAnchor.constraint(equalTo: pill.contentView.bottomAnchor)
            ])
            return pill
        }
        let loop = makeGlassCircle(diameter: 30, button: loopButton, touchInset: 7)
        loopGlass = loop
        let bottomRight = UIStackView(arrangedSubviews: [loop])
        bottomRight.axis = .horizontal
        bottomRight.alignment = .center
        bottomRight.spacing = 6
        bottomRight.translatesAutoresizingMaskIntoConstraints = false
        bottomRightStack = bottomRight

        let bottomRow = UIStackView(arrangedSubviews: [seekStack, bottomRight])
        bottomRow.axis = .horizontal
        bottomRow.alignment = .center
        bottomRow.spacing = 6
        bottomRow.translatesAutoresizingMaskIntoConstraints = false
        bottomCapsule.contentView.addSubview(bottomRow)
        NSLayoutConstraint.activate([
            bottomRow.topAnchor.constraint(equalTo: bottomCapsule.contentView.topAnchor),
            bottomRow.bottomAnchor.constraint(equalTo: bottomCapsule.contentView.bottomAnchor),
            bottomRow.leadingAnchor.constraint(
                equalTo: bottomCapsule.contentView.leadingAnchor, constant: 10
            ),
            bottomRow.trailingAnchor.constraint(
                equalTo: bottomCapsule.contentView.trailingAnchor, constant: -10
            )
        ])
        bottomBar.addSubview(routeGlass)
        bottomBar.addSubview(bottomCapsule)
        let bottomRotateGlass = makeGlassCircle(diameter: 38, button: bottomRotateButton, blurAlpha: 0.42, tintColor: UIColor.black.withAlphaComponent(0.12), touchInset: 3)
        bottomRotateButton.setTitle(nil, for: .normal)
        bottomBar.addSubview(bottomRotateGlass)
        NSLayoutConstraint.activate([
            routeGlass.leadingAnchor.constraint(equalTo: bottomBar.leadingAnchor),
            routeGlass.centerYAnchor.constraint(equalTo: bottomBar.centerYAnchor),
            bottomRotateGlass.trailingAnchor.constraint(equalTo: bottomBar.trailingAnchor),
            bottomRotateGlass.centerYAnchor.constraint(equalTo: bottomBar.centerYAnchor)
        ])

        // Prompt text only: no background box, small faded white text
        // with a shadow so it stays readable on bright scenes.
        hudLabel.textColor = UIColor.white.withAlphaComponent(0.78)
        hudLabel.font = .systemFont(ofSize: 13, weight: .semibold)
        hudLabel.textAlignment = .center
        hudLabel.numberOfLines = 1
        hudLabel.adjustsFontSizeToFitWidth = true
        hudLabel.minimumScaleFactor = 0.7
        hudLabel.backgroundColor = .clear
        hudLabel.applyGlassContentShadow()
        hudLabel.alpha = 0
        hudLabel.translatesAutoresizingMaskIntoConstraints = false

        // Resume banner: glass pill above the bottom bar.
        resumeBanner.alpha = 0
        resumeBanner.isHidden = true
        resumeBanner.translatesAutoresizingMaskIntoConstraints = false
        resumeLabel.textColor = .white
        resumeLabel.font = .systemFont(ofSize: 14, weight: .medium)
        resumeLabel.translatesAutoresizingMaskIntoConstraints = false
        resumeLabel.applyGlassContentShadow()
        resumeRestartButton.setTitle("Xem từ đầu", for: .normal)
        resumeRestartButton.setTitleColor(
            UIColor(red: 56 / 255, green: 189 / 255, blue: 248 / 255, alpha: 1),
            for: .normal
        )
        resumeRestartButton.titleLabel?.font = .systemFont(ofSize: 14, weight: .semibold)
        resumeRestartButton.translatesAutoresizingMaskIntoConstraints = false
        resumeRestartButton.applyGlassContentShadow()
        resumeRestartButton.addTarget(self, action: #selector(resumeRestartTapped), for: .touchUpInside)
        let resumeStack = UIStackView(arrangedSubviews: [resumeLabel, resumeRestartButton])
        resumeStack.axis = .horizontal
        resumeStack.alignment = .center
        resumeStack.spacing = 14
        resumeStack.translatesAutoresizingMaskIntoConstraints = false
        resumeBanner.contentView.addSubview(resumeStack)
        NSLayoutConstraint.activate([
            resumeStack.topAnchor.constraint(equalTo: resumeBanner.contentView.topAnchor, constant: 10),
            resumeStack.bottomAnchor.constraint(equalTo: resumeBanner.contentView.bottomAnchor, constant: -10),
            resumeStack.leadingAnchor.constraint(equalTo: resumeBanner.contentView.leadingAnchor, constant: 16),
            resumeStack.trailingAnchor.constraint(equalTo: resumeBanner.contentView.trailingAnchor, constant: -16)
        ])

        // Intro-skip pill, bottom-right above the seek bar.
        var introConfig = UIButton.Configuration.plain()
        introConfig.image = UIImage(systemName: "forward.end.fill")
        introConfig.title = "+90s"
        introConfig.baseForegroundColor = .white
        introConfig.imagePadding = 4
        introConfig.preferredSymbolConfigurationForImage = UIImage.SymbolConfiguration(pointSize: 11, weight: .semibold)
        introConfig.contentInsets = NSDirectionalEdgeInsets(
            top: 5, leading: 10, bottom: 5, trailing: 10
        )
        introSkipButton.configuration = introConfig
        introSkipButton.titleLabel?.font = .systemFont(ofSize: 12, weight: .semibold)
        introSkipButton.applyGlassContentShadow()
        introSkipButton.translatesAutoresizingMaskIntoConstraints = false
        introSkipButton.addTarget(
            self, action: #selector(introSkipTapped), for: .touchUpInside
        )
        let introGlass = makeGlassView(cornerRadius: 15)
        introGlass.contentView.addSubview(introSkipButton)
        introSkipGlass = introGlass
        updateIntroSkipButton()

        // Next-episode pill, immediately left of the +90s pill.
        var nextConfig = UIButton.Configuration.plain()
        nextConfig.image = UIImage(systemName: "forward.end.fill")
        nextConfig.title = "Tập sau"
        nextConfig.baseForegroundColor = .white
        nextConfig.imagePadding = 4
        nextConfig.preferredSymbolConfigurationForImage = UIImage.SymbolConfiguration(pointSize: 11, weight: .semibold)
        nextConfig.contentInsets = NSDirectionalEdgeInsets(
            top: 5, leading: 10, bottom: 5, trailing: 10
        )
        nextEpisodeButton.configuration = nextConfig
        nextEpisodeButton.titleLabel?.font = .systemFont(ofSize: 12, weight: .semibold)
        nextEpisodeButton.applyGlassContentShadow()
        nextEpisodeButton.translatesAutoresizingMaskIntoConstraints = false
        nextEpisodeButton.addTarget(
            self, action: #selector(nextEpisodeTapped), for: .touchUpInside
        )
        let nextGlass = makeGlassView(cornerRadius: 15)
        nextGlass.contentView.addSubview(nextEpisodeButton)
        nextGlass.isHidden = true
        nextEpisodeGlass = nextGlass

        addSubview(centerControlsStack)
        addSubview(introGlass)
        addSubview(nextGlass)
        addSubview(resumeBanner)
        addSubview(unlock)
        addSubview(sideMenuView)
        addSubview(hudLabel)

        NSLayoutConstraint.activate([
            topBar.topAnchor.constraint(equalTo: safeAreaLayoutGuide.topAnchor, constant: 8),
            topBar.leadingAnchor.constraint(equalTo: safeAreaLayoutGuide.leadingAnchor, constant: 12),
            topBar.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -12),
            topBar.heightAnchor.constraint(equalToConstant: 38),


            sideMenuView.topAnchor.constraint(equalTo: topBar.bottomAnchor, constant: 8),
            sideMenuView.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -12),
            sideMenuView.widthAnchor.constraint(equalToConstant: 240),
            // Never overlap the +90s pill / seek capsule, even in
            // landscape: the card is capped and scrolls internally.
            sideMenuView.bottomAnchor.constraint(
                lessThanOrEqualTo: bottomBar.topAnchor, constant: -10),

            unlock.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -12),
            unlock.topAnchor.constraint(equalTo: safeAreaLayoutGuide.topAnchor, constant: 8),

            bottomGradientHost.leadingAnchor.constraint(equalTo: leadingAnchor),
            bottomGradientHost.trailingAnchor.constraint(equalTo: trailingAnchor),
            bottomGradientHost.bottomAnchor.constraint(equalTo: bottomAnchor),
            bottomGradientHost.heightAnchor.constraint(equalToConstant: 110),

            bottomBar.leadingAnchor.constraint(equalTo: safeAreaLayoutGuide.leadingAnchor, constant: 12),
            bottomBar.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -12),
            bottomBar.bottomAnchor.constraint(equalTo: safeAreaLayoutGuide.bottomAnchor, constant: -8),
            bottomBar.heightAnchor.constraint(equalToConstant: 42),

            bottomCapsule.topAnchor.constraint(equalTo: bottomBar.topAnchor),
            bottomCapsule.leadingAnchor.constraint(equalTo: bottomBar.leadingAnchor, constant: 48),
            bottomCapsule.trailingAnchor.constraint(equalTo: bottomBar.trailingAnchor, constant: -48),
            bottomCapsule.bottomAnchor.constraint(equalTo: bottomBar.bottomAnchor),

            centerControlsStack.centerXAnchor.constraint(equalTo: centerXAnchor),
            centerControlsStack.centerYAnchor.constraint(equalTo: centerYAnchor),


            // HUD prompt sits near the top edge, just below the top
            // glass capsule (8pt margin + 48pt tall), never over Play.
            hudLabel.centerXAnchor.constraint(equalTo: centerXAnchor),
            hudLabel.topAnchor.constraint(
                equalTo: safeAreaLayoutGuide.topAnchor, constant: 64),
            hudLabel.widthAnchor.constraint(greaterThanOrEqualToConstant: 44),
            hudLabel.leadingAnchor.constraint(greaterThanOrEqualTo: safeAreaLayoutGuide.leadingAnchor, constant: 16),
            hudLabel.trailingAnchor.constraint(lessThanOrEqualTo: safeAreaLayoutGuide.trailingAnchor, constant: -16),
            hudLabel.heightAnchor.constraint(equalToConstant: 24),

            introGlass.trailingAnchor.constraint(
                equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -12
            ),
            introGlass.bottomAnchor.constraint(equalTo: bottomBar.topAnchor, constant: -8),
            introGlass.heightAnchor.constraint(equalToConstant: 30),
            introSkipButton.topAnchor.constraint(equalTo: introGlass.contentView.topAnchor, constant: -6),
            introSkipButton.leadingAnchor.constraint(equalTo: introGlass.contentView.leadingAnchor),
            introSkipButton.trailingAnchor.constraint(equalTo: introGlass.contentView.trailingAnchor),
            introSkipButton.bottomAnchor.constraint(equalTo: introGlass.contentView.bottomAnchor, constant: 6),

            nextGlass.trailingAnchor.constraint(equalTo: introGlass.leadingAnchor, constant: -8),
            nextGlass.bottomAnchor.constraint(equalTo: bottomBar.topAnchor, constant: -8),
            nextGlass.heightAnchor.constraint(equalToConstant: 30),
            nextEpisodeButton.topAnchor.constraint(equalTo: nextGlass.contentView.topAnchor, constant: -6),
            nextEpisodeButton.leadingAnchor.constraint(equalTo: nextGlass.contentView.leadingAnchor),
            nextEpisodeButton.trailingAnchor.constraint(equalTo: nextGlass.contentView.trailingAnchor),
            nextEpisodeButton.bottomAnchor.constraint(equalTo: nextGlass.contentView.bottomAnchor, constant: 6),

            resumeBanner.centerXAnchor.constraint(equalTo: centerXAnchor),
            resumeBanner.bottomAnchor.constraint(equalTo: bottomBar.topAnchor, constant: -56),
            resumeBanner.leadingAnchor.constraint(greaterThanOrEqualTo: safeAreaLayoutGuide.leadingAnchor, constant: 12),
            resumeBanner.trailingAnchor.constraint(lessThanOrEqualTo: safeAreaLayoutGuide.trailingAnchor, constant: -12)
        ])
    }

    private func configureIconButton(_ button: UIButton, symbol: String, action: Selector) {
        button.setImage(UIImage(systemName: symbol), for: .normal)
        button.setPreferredSymbolConfiguration(
            UIImage.SymbolConfiguration(pointSize: 15, weight: .semibold),
            forImageIn: .normal
        )
        button.tintColor = .white
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
        button.applyGlassContentShadow()
    }

    private func configureCapsuleButton(
        _ button: UIButton,
        symbol: String,
        title: String,
        action: Selector
    ) {
        button.setImage(UIImage(systemName: symbol), for: .normal)
        button.setTitle(title, for: .normal)
        button.setTitleColor(.white, for: .normal)
        button.titleLabel?.font = .systemFont(ofSize: 12.5, weight: .semibold)
        button.tintColor = .white
        button.setPreferredSymbolConfiguration(
            UIImage.SymbolConfiguration(pointSize: 12.5, weight: .semibold),
            forImageIn: .normal
        )
        button.imageEdgeInsets = UIEdgeInsets(top: 0, left: 0, bottom: 0, right: 3)
        button.contentEdgeInsets = UIEdgeInsets(top: 4, left: 6, bottom: 4, right: 6)
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
        button.applyGlassContentShadow()
    }

    private func configureMenuButton(_ button: UIButton, symbol: String, action: Selector) {
        button.setImage(UIImage(systemName: symbol), for: .normal)
        button.setTitleColor(.white, for: .normal)
        button.titleLabel?.font = .systemFont(ofSize: 15, weight: .medium)
        button.tintColor = .white
        button.contentHorizontalAlignment = .left
        button.imageEdgeInsets = UIEdgeInsets(top: 0, left: 0, bottom: 0, right: 10)
        button.contentEdgeInsets = UIEdgeInsets(top: 0, left: 12, bottom: 0, right: 12)
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
        button.applyGlassContentShadow()
    }

    private func configureCenterButton(
        _ button: UIButton,
        symbol: String,
        pointSize: CGFloat,
        action: Selector
    ) {
        button.setImage(UIImage(systemName: symbol), for: .normal)
        button.tintColor = .white
        var config = button.configuration ?? UIButton.Configuration.plain()
        config.preferredSymbolConfigurationForImage =
            UIImage.SymbolConfiguration(pointSize: pointSize, weight: .medium)
        button.configuration = config
        button.translatesAutoresizingMaskIntoConstraints = false
        button.addTarget(self, action: action, for: .touchUpInside)
        button.applyGlassContentShadow()
    }

    private func setupGestures() {
        let pan = UIPanGestureRecognizer(target: self, action: #selector(handlePan(_:)))
        pan.delegate = self
        addGestureRecognizer(pan)
        panGesture = pan

        let longPress = UILongPressGestureRecognizer(
            target: self,
            action: #selector(handleLongPress(_:))
        )
        longPress.minimumPressDuration = 0.36
        longPress.allowableMovement = 15
        longPress.delegate = self
        addGestureRecognizer(longPress)
        longPressGesture = longPress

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

    // MARK: - Visibility / lock / menu

    private func showControls() {
        guard !isLocked else { return }
        topBar.isHidden = false
        bottomBar.isHidden = false
        bottomGradientHost.isHidden = false
        centerControlsStack.isHidden = false
        topControlPill?.isHidden = false
        topControlPill?.alpha = 1
        introSkipGlass?.isHidden = false
        introSkipGlass?.alpha = 1
        nextEpisodeGlass?.isHidden = !isNextEpisodeVisible
        nextEpisodeGlass?.alpha = 1
        updateIntroSkipButton()
        scheduleAutoHide()
    }

    private func hideControls() {
        topBar.isHidden = true
        bottomBar.isHidden = true
        bottomGradientHost.isHidden = true
        centerControlsStack.isHidden = true
        introSkipGlass?.isHidden = true
        nextEpisodeGlass?.isHidden = true
        setSideMenuOpen(false, animated: false)
    }

    private func scheduleAutoHide() {
        cancelAutoHide()
        // While the side menu is open the controls must not auto-hide
        // from under it; closing the menu reschedules the timer.
        guard !isLocked, !isScrubbing, !isSideMenuOpen else { return }
        let workItem = DispatchWorkItem { [weak self] in
            self?.hideControls()
        }
        hideWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.8, execute: workItem)
    }

    private func setLocked(_ locked: Bool) {
        isLocked = locked
        if locked {
            cancelAutoHide()
            setSideMenuOpen(false, animated: false)
            hideControls()
            unlockGlass?.isHidden = false
            showHUD("Đã khóa")
        } else {
            unlockGlass?.isHidden = true
            showControls()
            showHUD("Đã mở khóa")
        }
    }

    private func setSideMenuOpen(_ open: Bool, animated: Bool) {
        isSideMenuOpen = open
        if open {
            cancelAutoHide()
            updateMenuTitles()
            sideMenuView.isHidden = false
            sideMenuView.transform = CGAffineTransform(translationX: 24, y: 0)
            UIView.animate(withDuration: animated ? 0.22 : 0) {
                self.sideMenuView.alpha = 1
                self.sideMenuView.transform = .identity
            }
        } else {
            if animated, !sideMenuView.isHidden {
                UIView.animate(withDuration: 0.18, animations: {
                    self.sideMenuView.alpha = 0
                    self.sideMenuView.transform = CGAffineTransform(translationX: 24, y: 0)
                }, completion: { _ in
                    self.sideMenuView.isHidden = true
                    self.sideMenuView.transform = .identity
                })
            } else {
                sideMenuView.alpha = 0
                sideMenuView.isHidden = true
                sideMenuView.transform = .identity
            }
        }
    }

    private func updateMenuTitles() {
        lockMenuButton.setTitle("Khóa cảm ứng", for: .normal)
        if let sleepEndDate {
            let remaining = max(0, Int(ceil(sleepEndDate.timeIntervalSinceNow / 60)))
            sleepMenuButton.setTitle("Hẹn giờ tắt · còn \(remaining)p", for: .normal)
            sleepMenuButton.tintColor = .systemYellow
        } else {
            sleepMenuButton.setTitle("Hẹn giờ tắt", for: .normal)
            sleepMenuButton.tintColor = .white
        }
        rateMenuButton.setTitle(
            "Tốc độ phát · \(Self.formatRate(selectedRate))",
            for: .normal
        )
        gesturesMenuButton.setTitle(
            "Cử chỉ vuốt · \(gesturesEnabled ? "Bật" : "Tắt")",
            for: .normal
        )
        gesturesMenuButton.tintColor = gesturesEnabled ? .white : .systemGray
        longPressMenuButton.setTitle(
            "Tốc độ nhấn giữ (\(Self.formatRate(Double(PlayerPreferences.shared.longPressSpeed))))",
            for: .normal
        )
        seekIntervalMenuButton.setTitle(
            "Thời gian tua (\(PlayerPreferences.shared.seekInterval)s)",
            for: .normal
        )
        downloadMenuButton.setTitle("Tải phim về máy", for: .normal)
    }

    /// Center seek buttons follow the saved seek interval: SF Symbol
    /// gobackward.N/goforward.N when iOS provides it, plain bold text
    /// otherwise.
    private func updateCenterSeekButtons() {
        let sec = PlayerPreferences.shared.seekInterval
        updateCenterSeekButton(centerBackButton, symbol: "gobackward.\(sec)", title: "-\(sec)s")
        updateCenterSeekButton(centerForwardButton, symbol: "goforward.\(sec)", title: "+\(sec)s")
    }

    private func updateCenterSeekButton(_ button: UIButton, symbol: String, title: String) {
        if let image = UIImage(systemName: symbol) {
            button.setImage(image, for: .normal)
            button.setTitle(nil, for: .normal)
        } else {
            button.setImage(nil, for: .normal)
            button.setTitle(title, for: .normal)
            button.setTitleColor(.white, for: .normal)
            button.titleLabel?.font = .systemFont(ofSize: 15, weight: .bold)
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

    @objc private func moreTapped() {
        setSideMenuOpen(!isSideMenuOpen, animated: true)
        if !isSideMenuOpen {
            scheduleAutoHide()
        }
    }

    @objc private func rotateTapped() {
        delegate?.playerControlsDidTapRotate(self)
        scheduleAutoHide()
    }

    @objc private func pipTapped() {
        // Hide every control before PiP starts so nothing covers the
        // iOS PiP notice; a tap brings the controls back.
        cancelAutoHide()
        hideControls()
        delegate?.playerControlsDidTapPiP(self)
    }

    @objc private func aspectRatioTapped() {
        isFill.toggle()
        updateAspectRatioButton()
        showHUD(isFill ? "Tỷ lệ: Fill" : "Tỷ lệ: Fit")
        delegate?.playerControls(self, didToggleFill: isFill)
        scheduleAutoHide()
    }

    private func updateAspectRatioButton() {
        let symbol = isFill
            ? "arrow.down.right.and.arrow.up.left"
            : "arrow.up.left.and.arrow.down.right"
        aspectRatioButton.setImage(UIImage(systemName: symbol), for: .normal)
    }

    @objc private func lockTapped() {
        setLocked(true)
    }

    @objc private func unlockTapped() {
        setLocked(false)
    }

    @objc private func gesturesTapped() {
        gesturesEnabled.toggle()
        updateMenuTitles()
        showHUD(gesturesEnabled ? "Cử chỉ vuốt: Bật" : "Cử chỉ vuốt: Tắt")
        delegate?.playerControls(self, didToggleGestures: gesturesEnabled)
    }

    @objc private func longPressSpeedTapped(_ sender: UIButton) {
        cancelAutoHide()
        let sheet = UIAlertController(
            title: "Tốc độ nhấn giữ",
            message: nil,
            preferredStyle: .actionSheet
        )
        for speed in [Float(1.5), 2.0, 2.5, 3.0] {
            let isCurrent = abs(PlayerPreferences.shared.longPressSpeed - speed) < 0.01
            let title = Self.formatRate(Double(speed)) + (isCurrent ? " ✓" : "")
            sheet.addAction(UIAlertAction(title: title, style: .default) { [weak self] _ in
                PlayerPreferences.shared.longPressSpeed = speed
                self?.updateMenuTitles()
                self?.scheduleAutoHide()
            })
        }
        sheet.addAction(UIAlertAction(title: "Hủy", style: .cancel) { [weak self] _ in
            self?.scheduleAutoHide()
        })
        presentSheet(sheet, anchor: sender)
    }

    @objc private func seekIntervalTapped(_ sender: UIButton) {
        cancelAutoHide()
        let sheet = UIAlertController(
            title: "Thời gian tua",
            message: nil,
            preferredStyle: .actionSheet
        )
        for sec in [5, 10, 15, 30, 60, 90] {
            let title = "\(sec)s" + (PlayerPreferences.shared.seekInterval == sec ? " ✓" : "")
            sheet.addAction(UIAlertAction(title: title, style: .default) { [weak self] _ in
                PlayerPreferences.shared.seekInterval = sec
                self?.updateMenuTitles()
                self?.updateCenterSeekButtons()
                self?.scheduleAutoHide()
            })
        }
        sheet.addAction(UIAlertAction(title: "Hủy", style: .cancel) { [weak self] _ in
            self?.scheduleAutoHide()
        })
        presentSheet(sheet, anchor: sender)
    }

    @objc private func loopTapped() {
        isLooping.toggle()
        updateLoopButton()
        showHUD(isLooping ? "Lặp lại: Bật" : "Lặp lại: Tắt")
        delegate?.playerControls(self, didToggleLoop: isLooping)
        scheduleAutoHide()
    }

    private func updateLoopButton() {
        loopButton.tintColor = isLooping ? .systemBlue : .white
        loopGlass?.isRimHighlighted = isLooping
    }

    @objc private func playPauseTapped() {
        delegate?.playerControlsDidTapPlayPause(self)
        scheduleAutoHide()
    }

    @objc private func centerBackTapped() {
        seekBy(-Double(PlayerPreferences.shared.seekInterval))
        scheduleAutoHide()
    }

    @objc private func centerForwardTapped() {
        seekBy(Double(PlayerPreferences.shared.seekInterval))
        scheduleAutoHide()
    }

    private func updateIntroSkipButton() {
        introSkipButton.configuration?.title =
            "+\(PlayerPreferences.shared.introSkipSeconds)s"
    }

    @objc private func introSkipTapped() {
        guard !isLocked else { return }
        let skip = PlayerPreferences.shared.introSkipSeconds
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        showHUD("Nhảy Intro +\(skip)s")
        isScrubbing = false
        if duration > 0 {
            let target = min(currentTime + Double(skip), max(duration - 1, 0))
            currentTime = target
            timeSlider.value = Float(target)
            currentTimeLabel.text = Self.formatTime(target)
            delegate?.playerControls(self, didSeekTo: target)
        } else {
            delegate?.playerControls(self, didSeekBy: Double(skip))
        }
        scheduleAutoHide()
    }

    @objc private func nextEpisodeTapped() {
        guard !isLocked else { return }
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        delegate?.playerControlsDidTapNextEpisode(self)
        scheduleAutoHide()
    }

    @objc private func downloadTapped() {
        setSideMenuOpen(false, animated: true)
        delegate?.playerControlsDidTapDownload(self)
        scheduleAutoHide()
    }

    @objc private func sleepTapped(_ sender: UIButton) {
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
        presentSheet(sheet, anchor: sender)
    }

    private func setSleepTimer(minutes: Int) {
        sleepTimer?.invalidate()
        sleepTimer = nil
        sleepMinutes = minutes
        sleepEndDate = minutes > 0
            ? Date().addingTimeInterval(TimeInterval(minutes * 60))
            : nil
        updateMenuTitles()
        if minutes > 0 {
            showHUD("Tắt sau \(minutes) phút")
            sleepTimer = Timer.scheduledTimer(
                withTimeInterval: TimeInterval(minutes * 60),
                repeats: false
            ) { [weak self] _ in
                guard let self else { return }
                self.sleepMinutes = 0
                self.sleepEndDate = nil
                self.updateMenuTitles()
                self.showHUD("Đã hẹn giờ tắt")
                self.delegate?.playerControlsSleepTimerDidFire(self)
            }
        } else {
            showHUD("Đã tắt hẹn giờ")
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

    @objc private func rateTapped(_ sender: UIButton) {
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
                self.selectedRate = rate
                self.rateButton.setTitle(rate == 1 ? "Tốc độ" : Self.formatRate(rate), for: .normal)
                self.updateMenuTitles()
                self.showHUD("Tốc độ \(Self.formatRate(rate))")
                self.delegate?.playerControls(self, didChangeRate: rate)
                self.scheduleAutoHide()
            })
        }
        sheet.addAction(UIAlertAction(title: "Hủy", style: .cancel) { [weak self] _ in
            self?.scheduleAutoHide()
        })
        presentSheet(sheet, anchor: sender)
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

    @objc private func handleLongPress(_ recognizer: UILongPressGestureRecognizer) {
        switch recognizer.state {
        case .began:
            guard !isLocked, !isBoosting else { return }
            isBoosting = true
            rateBeforeBoost = selectedRate
            // Pan must not run while boosting.
            panGesture?.isEnabled = false
            setSideMenuOpen(false, animated: true)
            UIImpactFeedbackGenerator(style: .light).impactOccurred()
            let speed = Double(PlayerPreferences.shared.longPressSpeed)
            showHUD("\(Self.formatRate(speed))", duration: 60)
            delegate?.playerControls(self, didSetTemporaryRate: speed)
        case .ended, .cancelled, .failed:
            guard isBoosting else { return }
            isBoosting = false
            panGesture?.isEnabled = true
            hudHideWorkItem?.cancel()
            UIView.animate(withDuration: 0.15) { self.hudLabel.alpha = 0 }
            delegate?.playerControls(self, didSetTemporaryRate: rateBeforeBoost)
        default:
            break
        }
    }

    @objc private func handleSingleTap() {
        guard !isLocked else { return }
        if isSideMenuOpen {
            // Tap outside the menu closes it, controls stay up.
            setSideMenuOpen(false, animated: true)
            scheduleAutoHide()
            return
        }
        if bottomBar.isHidden {
            showControls()
        } else {
            cancelAutoHide()
            hideControls()
        }
    }

    @objc private func handleDoubleTap(_ recognizer: UITapGestureRecognizer) {
        guard !isLocked, !isBoosting else { return }
        let location = recognizer.location(in: self)
        let interval = Double(PlayerPreferences.shared.seekInterval)
        seekBy(location.x < bounds.width / 2 ? -interval : interval)
    }

    @objc private func handlePan(_ recognizer: UIPanGestureRecognizer) {
        guard !isLocked, gesturesEnabled, !isBoosting else { return }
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
                    showHUD("Độ sáng \(Int((brightness * 100).rounded()))%")
                } else {
                    let volume = min(max(panStartVolume + Float(delta), 0), 1)
                    setSystemVolume(volume)
                    showHUD("Âm lượng \(Int((volume * 100).rounded()))%")
                }
            case .horizontal:
                if abs(translation.x) > 40 {
                    let sec = PlayerPreferences.shared.seekInterval
                    showHUD(translation.x > 0 ? "+\(sec)s" : "-\(sec)s")
                }
            case .undecided:
                break
            }
        case .ended:
            if panDirection == .horizontal, abs(translation.x) > 40 {
                let interval = Double(PlayerPreferences.shared.seekInterval)
                seekBy(translation.x > 0 ? interval : -interval)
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
        let sec = Int(abs(seconds).rounded())
        showHUD(seconds < 0 ? "-\(sec)s" : "+\(sec)s")
        // Optimistic progress update so the slider/labels move now,
        // not on the next 500ms sync tick.
        isScrubbing = false
        let target = min(
            max(Double(timeSlider.value) + seconds, 0),
            max(duration, Double(timeSlider.maximumValue))
        )
        timeSlider.value = Float(target)
        currentTime = target
        currentTimeLabel.text = Self.formatTime(target)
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

    /// White 12pt seek thumb with a soft shadow; the transparent
    /// padding keeps the shadow from being clipped.
    private static func seekThumbImage() -> UIImage? {
        let size = CGSize(width: 22, height: 22)
        let renderer = UIGraphicsImageRenderer(size: size)
        return renderer.image { context in
            let rect = CGRect(x: 4, y: 4, width: 14, height: 14)
            context.cgContext.setShadow(
                offset: CGSize(width: 0, height: 1),
                blur: 3,
                color: UIColor.black.withAlphaComponent(0.45).cgColor
            )
            UIColor.white.setFill()
            UIBezierPath(ovalIn: rect).fill()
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
        // Swipe gestures off: pan never receives touches (tap, double
        // tap and press-and-hold boost still work).
        if gestureRecognizer === panGesture, !gesturesEnabled { return false }
        // Absolute touch-stealing guard: any touch on a control or inside
        // the top/bottom bars, the center cluster or the side menu
        // belongs to those controls — never turn it into
        // tap/double-tap/pan/long-press gestures (dragging the slider
        // must not become a seek swipe, and buttons must receive taps).
        if let view = touch.view, view is UIControl || view.isDescendant(of: topBar) || view.isDescendant(of: bottomBar) || view.isDescendant(of: centerControlsStack) || view.isDescendant(of: sideMenuView) || view.isDescendant(of: resumeBanner) || (introSkipGlass.map { view.isDescendant(of: $0) } ?? false) || (nextEpisodeGlass.map { view.isDescendant(of: $0) } ?? false) { return false }
        return true
    }
}

/// Seek slider with a 6pt rounded track and a white 12pt thumb.
private final class SeekSlider: UISlider {
    override func trackRect(forBounds bounds: CGRect) -> CGRect {
        var rect = super.trackRect(forBounds: bounds)
        rect.size.height = 6
        rect.origin.y = (bounds.height - 6) / 2
        return rect
    }
}
