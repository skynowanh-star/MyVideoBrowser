import UIKit
import WebKit

/// Owns floating browser chrome behavior only: glass mode, scroll
/// auto-hide, web content insets and bar actions. Playback/session
/// logic stays in BrowserViewController; no visual-effect view is
/// ever nested in AVPlayerLayer/NativePlayer.
final class FloatingBrowserBarsController: NSObject, UIScrollViewDelegate {

    struct Actions {
        var back: () -> Void = {}
        var forward: () -> Void = {}
        var home: () -> Void = {}
        var tabs: () -> Void = {}
        var more: () -> Void = {}
        var pin: () -> Void = {}
        var reload: () -> Void = {}
    }

    var actions = Actions()
    var onGlassModeChanged: ((GlassBackdropView.Mode) -> Void)?
    var urlAtBottom = false {
        didSet { updateContentInsets() }
    }
    var isAutoHideEnabled = true {
        didSet {
            if !isAutoHideEnabled { setBarsHidden(false, animated: true) }
        }
    }
    private(set) var isVideoPlaying = false
    var forcedLowPowerMode = UserDefaults.standard.bool(
        forKey: "pref_low_power_glass"
    ) {
        didSet { refreshGlassMode() }
    }
    private var keyboardHeight: CGFloat = 0

    private weak var hostView: UIView?
    private weak var addressContainer: UIView?
    private weak var bottomBar: UIView?
    private weak var webView: WKWebView?
    private let backdrops: [GlassBackdropView]
    private var lastOffsetY: CGFloat = 0
    private var accumulatedDelta: CGFloat = 0
    private var barsHidden = false

    init(
        hostView: UIView,
        addressContainer: UIView,
        bottomBar: UIView,
        backdrops: [GlassBackdropView]
    ) {
        self.hostView = hostView
        self.addressContainer = addressContainer
        self.bottomBar = bottomBar
        self.backdrops = backdrops
        super.init()
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(powerStateChanged),
            name: Notification.Name.NSProcessInfoPowerStateDidChange,
            object: nil
        )
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(powerStateChanged),
            name: ProcessInfo.thermalStateDidChangeNotification,
            object: nil
        )
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(keyboardFrameChanged(_:)),
            name: UIResponder.keyboardWillChangeFrameNotification,
            object: nil
        )
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(keyboardFrameChanged(_:)),
            name: UIResponder.keyboardWillHideNotification,
            object: nil
        )
        refreshGlassMode()
    }

    deinit {
        NotificationCenter.default.removeObserver(self)
    }

    func wireActions(
        back: UIButton,
        forward: UIButton,
        home: UIButton,
        tabs: UIButton,
        more: UIButton,
        pin: UIButton,
        reload: UIButton
    ) {
        back.removeTarget(nil, action: nil, for: .touchUpInside)
        forward.removeTarget(nil, action: nil, for: .touchUpInside)
        home.removeTarget(nil, action: nil, for: .touchUpInside)
        tabs.removeTarget(nil, action: nil, for: .touchUpInside)
        pin.removeTarget(nil, action: nil, for: .touchUpInside)
        reload.removeTarget(nil, action: nil, for: .touchUpInside)
        back.addTarget(self, action: #selector(backTapped), for: .touchUpInside)
        forward.addTarget(self, action: #selector(forwardTapped), for: .touchUpInside)
        home.addTarget(self, action: #selector(homeTapped), for: .touchUpInside)
        tabs.addTarget(self, action: #selector(tabsTapped), for: .touchUpInside)
        pin.addTarget(self, action: #selector(pinTapped), for: .touchUpInside)
        reload.addTarget(self, action: #selector(reloadTapped), for: .touchUpInside)
        // More keeps its UIMenu as primary action; refresh it on touch.
        more.addTarget(self, action: #selector(moreTouched), for: .touchDown)
        // All bar foreground is in the hierarchy by now; give
        // icons/text a soft shadow so they stay readable over
        // the clearer glass core.
        if let addressContainer { applyForegroundShadow(addressContainer) }
        if let bottomBar { applyForegroundShadow(bottomBar) }
    }

    private func applyForegroundShadow(_ view: UIView) {
        if view is UIButton || view is UILabel
            || view is UITextField || view is UIImageView {
            view.clipsToBounds = false
            view.layer.shadowColor = UIColor.black.cgColor
            view.layer.shadowOpacity = 0.45
            view.layer.shadowRadius = 4
            view.layer.shadowOffset = CGSize(width: 0, height: 1)
        }
        // Button/text-field layers already shadow their whole
        // content; recursing into their internal image/label
        // subviews would double the shadow.
        guard !(view is UIButton), !(view is UITextField) else { return }
        view.subviews.forEach { applyForegroundShadow($0) }
    }

    func attach(webView: WKWebView) {
        self.webView = webView
        webView.scrollView.delegate = self
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        lastOffsetY = webView.scrollView.contentOffset.y
        accumulatedDelta = 0
        updateContentInsets()
    }

    /// Video playback (web or native) forces low-power scrim: live
    /// blur is removed from both floating bars while video runs.
    func setVideoPlayingMode(_ playing: Bool) {
        isVideoPlaying = playing
        refreshGlassMode()
    }

    @objc private func keyboardFrameChanged(_ note: Notification) {
        if note.name == UIResponder.keyboardWillHideNotification {
            keyboardHeight = 0
        } else if let frame = note.userInfo?[
            UIResponder.keyboardFrameEndUserInfoKey
        ] as? CGRect, let hostView {
            keyboardHeight = max(0, hostView.bounds.height - frame.minY)
        }
        setBarsHidden(false, animated: true)
        updateContentInsets()
    }

    @objc private func powerStateChanged() {
        refreshGlassMode()
    }

    func refreshGlassMode() {
        let thermal = ProcessInfo.processInfo.thermalState
        let constrained = forcedLowPowerMode || isVideoPlaying
            || ProcessInfo.processInfo.isLowPowerModeEnabled
            || thermal == .serious
            || thermal == .critical
        let mode: GlassBackdropView.Mode = constrained
            ? .lowPowerScrim : .liquidGlass
        backdrops.forEach { $0.mode = mode }
        onGlassModeChanged?(mode)
    }

    /// Web view is full-screen edge-to-edge; insets only reserve
    /// scroll room so page ends are not trapped under floating bars.
    func updateContentInsets() {
        guard let hostView, let webView else { return }
        let safe = hostView.safeAreaInsets
        let urlReserve: CGFloat = 44 + 16
        let bottomReserve: CGFloat = 54 + 16
        let top = urlAtBottom ? safe.top : safe.top + urlReserve
        var bottom = urlAtBottom
            ? safe.bottom + bottomReserve + urlReserve
            : safe.bottom + bottomReserve
        if keyboardHeight > 0 {
            // URL pill rides above the keyboard in bottom mode via
            // keyboardLayoutGuide; reserve the same room in content.
            bottom = max(bottom, keyboardHeight + urlReserve)
        }
        webView.scrollView.contentInset = UIEdgeInsets(
            top: top, left: 0, bottom: bottom, right: 0
        )
        webView.scrollView.verticalScrollIndicatorInsets = UIEdgeInsets(
            top: top, left: 0, bottom: bottom, right: 0
        )
    }

    func setBarsHidden(_ hidden: Bool, animated: Bool) {
        guard barsHidden != hidden || !animated else { return }
        barsHidden = hidden
        // Native glass must keep its view and ancestors at alpha 1.
        // Move the whole bar well beyond the safe area on iOS 26.
        let native: Bool
        if #available(iOS 26.0, *) { native = true } else { native = false }
        let addressY: CGFloat = hidden
            ? (urlAtBottom ? (native ? 220 : 130) : (native ? -180 : -110)) : 0
        let bottomY: CGFloat = hidden ? (native ? 140 : 96) : 0
        addressContainer?.isUserInteractionEnabled = !hidden
        bottomBar?.isUserInteractionEnabled = !hidden
        addressContainer?.accessibilityElementsHidden = hidden
        bottomBar?.accessibilityElementsHidden = hidden
        let apply = { [weak self] in
            self?.addressContainer?.transform =
                CGAffineTransform(translationX: 0, y: addressY)
            self?.addressContainer?.alpha = native || !hidden ? 1 : 0
            self?.bottomBar?.transform =
                CGAffineTransform(translationX: 0, y: bottomY)
            self?.bottomBar?.alpha = native || !hidden ? 1 : 0
        }
        guard animated else {
            apply()
            return
        }
        UIView.animate(
            withDuration: 0.42,
            delay: 0,
            usingSpringWithDamping: 0.86,
            initialSpringVelocity: 0.4,
            options: [.beginFromCurrentState, .allowUserInteraction],
            animations: apply
        )
    }

    func scrollViewDidScroll(_ scrollView: UIScrollView) {
        let y = scrollView.contentOffset.y
        let delta = y - lastOffsetY
        lastOffsetY = y
        guard isAutoHideEnabled else { return }
        accumulatedDelta += delta
        if y > 80, accumulatedDelta > 10 {
            accumulatedDelta = 0
            setBarsHidden(true, animated: true)
        } else if accumulatedDelta < -10 {
            accumulatedDelta = 0
            setBarsHidden(false, animated: true)
        }
    }

    func scrollViewDidEndDragging(
        _ scrollView: UIScrollView,
        willDecelerate decelerate: Bool
    ) {
        if scrollView.contentOffset.y <= 80 {
            setBarsHidden(false, animated: true)
        }
    }

    @objc private func backTapped() { actions.back() }
    @objc private func forwardTapped() { actions.forward() }
    @objc private func homeTapped() { actions.home() }
    @objc private func tabsTapped() { actions.tabs() }
    @objc private func moreTouched() { actions.more() }
    @objc private func pinTapped() { actions.pin() }
    @objc private func reloadTapped() { actions.reload() }
}
