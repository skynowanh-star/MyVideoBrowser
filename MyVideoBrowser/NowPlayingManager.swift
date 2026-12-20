import Foundation
import MediaPlayer

/// Lock-screen / Control Center now-playing info + remote commands.
///
/// One shared instance serves both the native player and the web-theater
/// player. The two owners use slightly different callback names, so both
/// sets exist; registering one set clears the other (see `didSet`s) so a
/// stale owner can never swallow a command meant for the current one:
///
/// - Native player: `onPlay`, `onPause`, `onTogglePlayPause`,
///   `onSkipForward`, `onSkipBackward`, `onSeek`.
/// - Web theater: `onPlay`, `onPause`, `onToggle`, `onSkip`, `onSeek`.
///
/// `clear()` removes the now-playing info and disables the commands, but
/// deliberately does NOT nil the callbacks: the owner that comes back on
/// screen is expected to re-register its callbacks (which, via the
/// `didSet` sync, also evicts the previous owner's variant callbacks).
@MainActor
final class NowPlayingManager {

    static let shared = NowPlayingManager()

    // MARK: - Callbacks (invoked on the main actor)

    var onPlay: (() -> Void)?
    var onPause: (() -> Void)?
    var onSeek: ((Double) -> Void)?

    /// Web-theater toggle. Setting it evicts `onTogglePlayPause`.
    var onToggle: (() -> Void)? {
        didSet {
            if onToggle != nil { evictToggleVariant() }
        }
    }

    /// Native-player toggle. Setting it evicts `onToggle`.
    var onTogglePlayPause: (() -> Void)? {
        didSet {
            if onTogglePlayPause != nil { evictToggle() }
        }
    }

    /// Web-theater skip, signed seconds. Setting it evicts
    /// `onSkipForward` / `onSkipBackward`.
    var onSkip: ((Double) -> Void)? {
        didSet {
            if onSkip != nil { evictSkipVariants() }
        }
    }

    /// Native-player skip forward (owner decides the interval).
    /// Setting it evicts `onSkip`.
    var onSkipForward: (() -> Void)? {
        didSet {
            if onSkipForward != nil { evictSkip() }
        }
    }

    /// Native-player skip backward (owner decides the interval).
    /// Setting it evicts `onSkip`.
    var onSkipBackward: (() -> Void)? {
        didSet {
            if onSkipBackward != nil { evictSkip() }
        }
    }

    /// Guards the cross-clearing `didSet`s against recursion.
    private var isSyncingCallbacks = false

    private func evictToggle() {
        guard !isSyncingCallbacks else { return }
        isSyncingCallbacks = true
        onToggle = nil
        isSyncingCallbacks = false
    }

    private func evictToggleVariant() {
        guard !isSyncingCallbacks else { return }
        isSyncingCallbacks = true
        onTogglePlayPause = nil
        isSyncingCallbacks = false
    }

    private func evictSkip() {
        guard !isSyncingCallbacks else { return }
        isSyncingCallbacks = true
        onSkip = nil
        isSyncingCallbacks = false
    }

    private func evictSkipVariants() {
        guard !isSyncingCallbacks else { return }
        isSyncingCallbacks = true
        onSkipForward = nil
        onSkipBackward = nil
        isSyncingCallbacks = false
    }

    // MARK: - Setup

    private init() {
        let center = MPRemoteCommandCenter.shared()

        center.playCommand.addTarget { [weak self] _ in
            Task { @MainActor in self?.onPlay?() }
            return .success
        }
        center.pauseCommand.addTarget { [weak self] _ in
            Task { @MainActor in self?.onPause?() }
            return .success
        }
        center.togglePlayPauseCommand.addTarget { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                if let onTogglePlayPause = self.onTogglePlayPause {
                    onTogglePlayPause()
                } else {
                    self.onToggle?()
                }
            }
            return .success
        }
        center.skipForwardCommand.preferredIntervals = [NSNumber(value: 10)]
        center.skipForwardCommand.addTarget { [weak self] event in
            let interval = Self.skipInterval(from: event)
            Task { @MainActor in
                guard let self else { return }
                if let onSkipForward = self.onSkipForward {
                    onSkipForward()
                } else {
                    self.onSkip?(interval)
                }
            }
            return .success
        }
        center.skipBackwardCommand.preferredIntervals = [NSNumber(value: 10)]
        center.skipBackwardCommand.addTarget { [weak self] event in
            let interval = Self.skipInterval(from: event)
            Task { @MainActor in
                guard let self else { return }
                if let onSkipBackward = self.onSkipBackward {
                    onSkipBackward()
                } else {
                    self.onSkip?(-interval)
                }
            }
            return .success
        }
        center.changePlaybackPositionCommand.addTarget { [weak self] event in
            let position = (event as? MPChangePlaybackPositionCommandEvent)?
                .positionTime ?? 0
            Task { @MainActor in self?.onSeek?(max(0, position)) }
            return .success
        }

        // Commands KinoX never handles: keep them off so the system does
        // not render dead buttons.
        center.nextTrackCommand.isEnabled = false
        center.previousTrackCommand.isEnabled = false
        center.changePlaybackRateCommand.isEnabled = false
        center.seekForwardCommand.isEnabled = false
        center.seekBackwardCommand.isEnabled = false
        center.likeCommand.isEnabled = false
        center.dislikeCommand.isEnabled = false
        center.bookmarkCommand.isEnabled = false
        center.ratingCommand.isEnabled = false

        setCommandsEnabled(false)
    }

    private nonisolated static func skipInterval(
        from event: MPRemoteCommandEvent
    ) -> Double {
        let interval = (event as? MPSkipIntervalCommandEvent)?.interval ?? 10
        return interval.isFinite && interval > 0 ? interval : 10
    }

    // MARK: - Commands on/off

    func setCommandsEnabled(_ enabled: Bool) {
        let center = MPRemoteCommandCenter.shared()
        center.playCommand.isEnabled = enabled
        center.pauseCommand.isEnabled = enabled
        center.togglePlayPauseCommand.isEnabled = enabled
        center.skipForwardCommand.isEnabled = enabled
        center.skipBackwardCommand.isEnabled = enabled
        center.changePlaybackPositionCommand.isEnabled = enabled
    }

    func enableCommands() { setCommandsEnabled(true) }
    func disableCommands() { setCommandsEnabled(false) }

    // MARK: - Now-playing info

    /// Full form used by the native player.
    func update(
        title: String?,
        currentTime: Double,
        duration: Double,
        isPlaying: Bool,
        rate: Double
    ) {
        let cleanTitle = (title?.isEmpty == false) ? title! : "KinoX"
        let cleanCurrent = currentTime.isFinite ? max(0, currentTime) : 0
        let cleanRate: Double
        if isPlaying {
            cleanRate = (rate.isFinite && rate > 0) ? rate : 1
        } else {
            cleanRate = 0
        }

        var info: [String: Any] = [
            MPMediaItemPropertyTitle: cleanTitle,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: cleanCurrent,
            MPNowPlayingInfoPropertyPlaybackRate: cleanRate,
            MPNowPlayingInfoPropertyDefaultPlaybackRate: 1.0,
            MPNowPlayingInfoPropertyMediaType:
                NSNumber(value: MPNowPlayingInfoMediaType.video.rawValue),
            MPNowPlayingInfoPropertyIsLiveStream: NSNumber(value: false)
        ]
        if duration.isFinite, duration > 0 {
            info[MPMediaItemPropertyPlaybackDuration] = duration
        }

        let center = MPNowPlayingInfoCenter.default()
        center.nowPlayingInfo = info
        center.playbackState = isPlaying ? .playing : .paused
        setCommandsEnabled(true)
    }

    /// Form used by the web theater (playing state derived from `rate`).
    func update(
        title: String?,
        currentTime: Double,
        duration: Double,
        rate: Double
    ) {
        update(
            title: title,
            currentTime: currentTime,
            duration: duration,
            isPlaying: rate.isFinite && rate != 0,
            rate: rate
        )
    }

    /// Compact form: `update(title:current:duration:rate:)`.
    func update(title: String, current: Double, duration: Double, rate: Float) {
        update(
            title: title,
            currentTime: current,
            duration: duration,
            isPlaying: rate != 0,
            rate: Double(rate)
        )
    }

    /// Removes now-playing info and disables remote commands.
    /// Callbacks are kept; the next owner re-registers its own.
    func clear() {
        let center = MPNowPlayingInfoCenter.default()
        center.nowPlayingInfo = nil
        center.playbackState = .stopped
        setCommandsEnabled(false)
    }
}
