import LocalAuthentication
import UIKit

/// Face ID / Touch ID / passcode app lock.
///
/// `isEnabled` is backed by the `pref_face_id_lock` UserDefaults key
/// (default `false`). `authenticate` ALWAYS runs the system prompt —
/// it does not check `isEnabled` — so the settings toggle can verify
/// identity before flipping the stored value, and the scene delegate
/// decides when a prompt is due. Completions are always delivered on
/// the main queue, and concurrent calls are coalesced into one prompt.
@MainActor
final class AppLockManager {

    static let shared = AppLockManager()

    private let defaults = UserDefaults.standard
    private let enabledKey = "pref_face_id_lock"

    /// Completions waiting on the in-flight prompt, if any.
    private var pendingCompletions: [(Bool) -> Void] = []
    private var isAuthenticating = false

    private init() {}

    var isEnabled: Bool {
        get { defaults.bool(forKey: enabledKey) }
        set { defaults.set(newValue, forKey: enabledKey) }
    }

    /// Whether the device can evaluate owner authentication at all
    /// (biometry enrolled or a passcode set).
    var canUseDeviceAuthentication: Bool {
        var error: NSError?
        return LAContext().canEvaluatePolicy(
            .deviceOwnerAuthentication, error: &error
        )
    }

    /// Prompts with `.deviceOwnerAuthentication` (Face ID / Touch ID,
    /// falling back to the device passcode).
    ///
    /// If the device has no passcode set there is nothing to verify
    /// against, so this reports success rather than locking the user
    /// out of their own app forever; every other failure (cancel,
    /// mismatch, lockout) reports `false`.
    func authenticate(completion: @escaping (Bool) -> Void) {
        pendingCompletions.append(completion)
        guard !isAuthenticating else { return }
        isAuthenticating = true

        let context = LAContext()
        context.localizedFallbackTitle = "Dùng mật khẩu"
        context.localizedCancelTitle = "Hủy"

        var error: NSError?
        guard context.canEvaluatePolicy(
            .deviceOwnerAuthentication, error: &error
        ) else {
            let noPasscode = (error as? LAError)?.code == .passcodeNotSet
            finish(success: noPasscode)
            return
        }

        context.evaluatePolicy(
            .deviceOwnerAuthentication,
            localizedReason: "Mở khóa KinoX"
        ) { [weak self] success, _ in
            context.invalidate()
            Task { @MainActor in
                self?.finish(success: success)
            }
        }
    }

    private func finish(success: Bool) {
        isAuthenticating = false
        let completions = pendingCompletions
        pendingCompletions = []
        DispatchQueue.main.async {
            completions.forEach { $0(success) }
        }
    }

    // MARK: - Privacy cover

    /// Full-screen dark blur with the KinoX wordmark, for covering the
    /// window while locked or inactive (app-switcher snapshot, Face ID
    /// prompt, ...). The caller sets the frame/constraints and may add
    /// a tap gesture to retry authentication; touches are absorbed so
    /// nothing underneath is reachable.
    func makePrivacyBlur() -> UIVisualEffectView {
        let blurView = UIVisualEffectView(
            effect: UIBlurEffect(style: .dark)
        )
        blurView.overrideUserInterfaceStyle = .dark
        blurView.isUserInteractionEnabled = true
        blurView.accessibilityLabel = "KinoX đang khóa"

        let iconView = UIImageView(
            image: UIImage(systemName: "lock.fill")
        )
        iconView.tintColor = .white
        iconView.contentMode = .scaleAspectFit
        iconView.preferredSymbolConfiguration = UIImage.SymbolConfiguration(
            pointSize: 28, weight: .semibold
        )

        let titleLabel = UILabel()
        titleLabel.text = "KinoX"
        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 34, weight: .bold)
        titleLabel.textAlignment = .center

        let stackView = UIStackView(arrangedSubviews: [iconView, titleLabel])
        stackView.axis = .vertical
        stackView.alignment = .center
        stackView.spacing = 12
        stackView.translatesAutoresizingMaskIntoConstraints = false
        blurView.contentView.addSubview(stackView)
        NSLayoutConstraint.activate([
            stackView.centerXAnchor.constraint(
                equalTo: blurView.contentView.centerXAnchor
            ),
            stackView.centerYAnchor.constraint(
                equalTo: blurView.contentView.centerYAnchor
            )
        ])

        return blurView
    }
}
