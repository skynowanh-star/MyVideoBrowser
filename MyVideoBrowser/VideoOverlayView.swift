import UIKit

protocol VideoOverlayViewDelegate: AnyObject {
    func overlayDidTapPlayPause(_ overlay: VideoOverlayView)
    func overlay(_ overlay: VideoOverlayView, didSeekTo seconds: Double)
    func overlay(_ overlay: VideoOverlayView, didSeekBy seconds: Double)
    func overlay(_ overlay: VideoOverlayView, didChangeRate rate: Double)
    func overlay(_ overlay: VideoOverlayView, didSetTemporaryRate rate: Double)
    func overlay(_ overlay: VideoOverlayView, didToggleLoop isLooping: Bool)
    func overlay(_ overlay: VideoOverlayView, didToggleGestures enabled: Bool)
    func overlayDidTapExit(_ overlay: VideoOverlayView)
    func overlayDidTapRotate(_ overlay: VideoOverlayView)
    func overlayDidTapPiP(_ overlay: VideoOverlayView)
    func overlay(_ overlay: VideoOverlayView, didToggleFill isFill: Bool)
    func overlaySleepTimerDidFire(_ overlay: VideoOverlayView)
    /// Optional (default empty): forwarded from the "Tập sau" pill.
    func overlayDidTapNextEpisode(_ overlay: VideoOverlayView)
    /// Optional (default empty): forwarded from the ⋯ menu
    /// "Tải phim về máy" row.
    func overlayDidTapDownload(_ overlay: VideoOverlayView)
}

extension VideoOverlayViewDelegate {
    func overlay(_ overlay: VideoOverlayView, didSetTemporaryRate rate: Double) {}
    func overlay(_ overlay: VideoOverlayView, didToggleLoop isLooping: Bool) {}
    func overlay(_ overlay: VideoOverlayView, didToggleGestures enabled: Bool) {}
    func overlayDidTapNextEpisode(_ overlay: VideoOverlayView) {}
    func overlayDidTapDownload(_ overlay: VideoOverlayView) {}
}

/// Native control layer shown above the web video in Theater mode.
///
/// The web page renders the video underneath; this view hosts the shared
/// `PlayerControlsView` chrome (gradient bars, gestures, HUD, lock) and
/// forwards its actions to the browser, which evaluates them in the
/// frame that owns the `<video>`. PiP and Fit/Fill are shown here too:
/// they drive the web `<video>` via JS in its own frame.
final class VideoOverlayView: UIView {

    weak var delegate: VideoOverlayViewDelegate?

    private let controlsView = PlayerControlsView()

    override init(frame: CGRect) {
        super.init(frame: frame)
        overrideUserInterfaceStyle = .dark
        backgroundColor = .clear
        isHidden = true
        controlsView.delegate = self
        controlsView.setPiPButtonVisible(true)
        controlsView.translatesAutoresizingMaskIntoConstraints = false
        addSubview(controlsView)
        NSLayoutConstraint.activate([
            controlsView.topAnchor.constraint(equalTo: topAnchor),
            controlsView.leadingAnchor.constraint(equalTo: leadingAnchor),
            controlsView.trailingAnchor.constraint(equalTo: trailingAnchor),
            controlsView.bottomAnchor.constraint(equalTo: bottomAnchor)
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func setTitle(_ title: String?) {
        controlsView.setTitle(title)
    }

    func setNextEpisodeVisible(_ visible: Bool) {
        controlsView.setNextEpisodeVisible(visible)
    }

    func setDownloadVisible(_ visible: Bool) {
        controlsView.setDownloadVisible(visible)
    }

    func show() {
        isHidden = false
        controlsView.resetForPresentation()
    }

    func hide() {
        controlsView.cancelAutoHide()
        controlsView.cancelSleepTimer()
        isHidden = true
    }

    func showResumeBanner(seconds: Double, onRestart: @escaping () -> Void) {
        controlsView.showResumeBanner(seconds: seconds, onRestart: onRestart)
    }

    func update(currentTime: Double, duration: Double, paused: Bool, rate: Double) {
        controlsView.update(
            currentTime: currentTime,
            duration: duration,
            paused: paused,
            rate: rate
        )
    }
}

// MARK: - PlayerControlsViewDelegate

extension VideoOverlayView: PlayerControlsViewDelegate {
    func playerControlsDidTapPlayPause(_ controls: PlayerControlsView) {
        delegate?.overlayDidTapPlayPause(self)
    }

    func playerControls(_ controls: PlayerControlsView, didSeekTo seconds: Double) {
        delegate?.overlay(self, didSeekTo: seconds)
    }

    func playerControls(_ controls: PlayerControlsView, didSeekBy seconds: Double) {
        delegate?.overlay(self, didSeekBy: seconds)
    }

    func playerControls(_ controls: PlayerControlsView, didChangeRate rate: Double) {
        delegate?.overlay(self, didChangeRate: rate)
    }

    func playerControls(_ controls: PlayerControlsView, didSetTemporaryRate rate: Double) {
        delegate?.overlay(self, didSetTemporaryRate: rate)
    }

    func playerControls(_ controls: PlayerControlsView, didToggleLoop isLooping: Bool) {
        delegate?.overlay(self, didToggleLoop: isLooping)
    }

    func playerControls(_ controls: PlayerControlsView, didToggleGestures enabled: Bool) {
        delegate?.overlay(self, didToggleGestures: enabled)
    }

    func playerControlsDidTapClose(_ controls: PlayerControlsView) {
        delegate?.overlayDidTapExit(self)
    }

    func playerControlsDidTapRotate(_ controls: PlayerControlsView) {
        delegate?.overlayDidTapRotate(self)
    }

    func playerControlsDidTapPiP(_ controls: PlayerControlsView) {
        delegate?.overlayDidTapPiP(self)
    }

    func playerControls(_ controls: PlayerControlsView, didToggleFill isFill: Bool) {
        delegate?.overlay(self, didToggleFill: isFill)
    }

    func playerControlsSleepTimerDidFire(_ controls: PlayerControlsView) {
        delegate?.overlaySleepTimerDidFire(self)
    }

    func playerControlsDidTapNextEpisode(_ controls: PlayerControlsView) {
        delegate?.overlayDidTapNextEpisode(self)
    }

    func playerControlsDidTapDownload(_ controls: PlayerControlsView) {
        delegate?.overlayDidTapDownload(self)
    }
}
