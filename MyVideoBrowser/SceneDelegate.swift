import UIKit

final class SceneDelegate: UIResponder, UIWindowSceneDelegate {

    var window: UIWindow?

    /// Full-window privacy blur shown while the app is locked or inactive.
    private var privacyBlurView: UIView?
    /// True when the next activation must authenticate before revealing content.
    private var needsUnlock = false
    /// True while an authenticate prompt is in flight. The prompt itself
    /// resigns active, so this guard prevents re-locking/re-prompting loops.
    private var isAuthenticating = false
    /// Set after a failed/cancelled authenticate: don't immediately
    /// re-prompt on the following activation (that would trap the user
    /// in a prompt loop). Cleared on a real foreground return or when
    /// the user taps the blur to retry.
    private var suppressAutoAuth = false

    func scene(
        _ scene: UIScene,
        willConnectTo session: UISceneSession,
        options connectionOptions: UIScene.ConnectionOptions
    ) {
        guard let windowScene = scene as? UIWindowScene else { return }
        let window = UIWindow(windowScene: windowScene)
        window.rootViewController = BrowserViewController()
        window.overrideUserInterfaceStyle = ThemeManager.shared.theme.interfaceStyle
        window.makeKeyAndVisible()
        self.window = window
        // First launch is locked too: cover before the first activation,
        // which then runs authenticate.
        if AppLockManager.shared.isEnabled {
            needsUnlock = true
            showPrivacyBlur()
        }
    }

    func sceneWillResignActive(_ scene: UIScene) {
        guard AppLockManager.shared.isEnabled else { return }
        showPrivacyBlur()
        // Resigning because our own Face ID prompt appeared must not
        // re-arm the lock, or success would immediately prompt again.
        if !isAuthenticating {
            needsUnlock = true
        }
    }

    func sceneWillEnterForeground(_ scene: UIScene) {
        // A genuine return from the background may prompt again even if
        // the previous attempt was cancelled.
        suppressAutoAuth = false
        if AppLockManager.shared.isEnabled {
            needsUnlock = true
            showPrivacyBlur()
        }
    }

    func sceneDidBecomeActive(_ scene: UIScene) {
        guard AppLockManager.shared.isEnabled else {
            needsUnlock = false
            removePrivacyBlur()
            return
        }
        guard needsUnlock, !isAuthenticating, !suppressAutoAuth else { return }
        startAuthenticate()
    }

    // MARK: - App lock

    private func startAuthenticate() {
        guard !isAuthenticating else { return }
        showPrivacyBlur()
        isAuthenticating = true
        AppLockManager.shared.authenticate { [weak self] success in
            DispatchQueue.main.async {
                guard let self else { return }
                self.isAuthenticating = false
                if success {
                    self.needsUnlock = false
                    self.suppressAutoAuth = false
                    self.removePrivacyBlur()
                } else {
                    // Stay covered; tapping the blur retries.
                    self.suppressAutoAuth = true
                    self.showPrivacyBlur()
                }
            }
        }
    }

    @objc private func privacyBlurTapped() {
        guard AppLockManager.shared.isEnabled else {
            needsUnlock = false
            removePrivacyBlur()
            return
        }
        guard needsUnlock, !isAuthenticating else { return }
        suppressAutoAuth = false
        startAuthenticate()
    }

    private func showPrivacyBlur() {
        guard let window else { return }
        if let existing = privacyBlurView {
            // Cancel any in-flight fade-out so the cover stays opaque.
            existing.layer.removeAllAnimations()
            existing.alpha = 1
            window.bringSubviewToFront(existing)
            return
        }
        let blur = AppLockManager.shared.makePrivacyBlur()
        blur.frame = window.bounds
        blur.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        blur.isUserInteractionEnabled = true
        blur.addGestureRecognizer(
            UITapGestureRecognizer(target: self, action: #selector(privacyBlurTapped))
        )
        window.addSubview(blur)
        privacyBlurView = blur
    }

    private func removePrivacyBlur() {
        guard let blur = privacyBlurView else { return }
        privacyBlurView = nil
        UIView.animate(withDuration: 0.25, animations: {
            blur.alpha = 0
        }, completion: { _ in
            blur.removeFromSuperview()
        })
    }
}
