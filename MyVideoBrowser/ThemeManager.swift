import UIKit

enum AppTheme: String, CaseIterable {
    case dark
    case light
    case system

    var interfaceStyle: UIUserInterfaceStyle {
        switch self {
        case .dark: return .dark
        case .light: return .light
        case .system: return .unspecified
        }
    }
}

/// Light / dark / system appearance with dynamic colors. The video
/// player itself always stays dark (set on its view controllers).
final class ThemeManager {

    static let shared = ThemeManager()

    private let defaults = UserDefaults.standard
    private let storageKey = "pref_app_theme"

    var theme: AppTheme {
        get {
            AppTheme(rawValue: defaults.string(forKey: storageKey) ?? "") ?? .dark
        }
        set {
            defaults.set(newValue.rawValue, forKey: storageKey)
            apply()
        }
    }

    private init() {}

    /// Applies the saved theme to every window with a soft crossfade.
    /// Called from the theme setter on the main thread (Settings UI).
    func apply() {
        let style = theme.interfaceStyle
        for scene in UIApplication.shared.connectedScenes {
            guard let windowScene = scene as? UIWindowScene else { continue }
            for window in windowScene.windows {
                guard window.overrideUserInterfaceStyle != style else { continue }
                UIView.transition(
                    with: window,
                    duration: 0.25,
                    options: [.transitionCrossDissolve, .allowUserInteraction]
                ) {
                    window.overrideUserInterfaceStyle = style
                }
            }
        }
    }

    // MARK: - Dynamic colors

    private static func dynamic(
        dark: UIColor,
        light: UIColor
    ) -> UIColor {
        UIColor { trait in
            trait.userInterfaceStyle == .dark ? dark : light
        }
    }

    private static func hex(_ value: UInt32, alpha: CGFloat = 1) -> UIColor {
        UIColor(
            red: CGFloat((value >> 16) & 0xFF) / 255,
            green: CGFloat((value >> 8) & 0xFF) / 255,
            blue: CGFloat(value & 0xFF) / 255,
            alpha: alpha
        )
    }

    static var background: UIColor {
        dynamic(dark: hex(0x090C12), light: hex(0xF2F4F8))
    }

    static var pillSurface: UIColor {
        dynamic(
            dark: UIColor.white.withAlphaComponent(0.09),
            light: UIColor.black.withAlphaComponent(0.06)
        )
    }

    static var cardSurface: UIColor {
        dynamic(
            dark: UIColor.white.withAlphaComponent(0.06),
            light: UIColor.white.withAlphaComponent(0.92)
        )
    }

    static var cardBorder: UIColor {
        dynamic(
            dark: UIColor.white.withAlphaComponent(0.10),
            light: UIColor.black.withAlphaComponent(0.07)
        )
    }

    static var separator: UIColor {
        dynamic(
            dark: UIColor.white.withAlphaComponent(0.08),
            light: UIColor.black.withAlphaComponent(0.08)
        )
    }

    static var primaryText: UIColor {
        dynamic(dark: .white, light: hex(0x0F172A))
    }

    static var secondaryText: UIColor {
        dynamic(
            dark: UIColor.white.withAlphaComponent(0.55),
            light: hex(0x64748B)
        )
    }

    static var accent: UIColor {
        dynamic(dark: hex(0x38BDF8), light: hex(0x0284C7))
    }

    static var homeGradientTop: UIColor {
        dynamic(dark: hex(0x131B2E), light: hex(0xF8FAFC))
    }

    static var homeGradientBottom: UIColor {
        dynamic(dark: hex(0x090C12), light: hex(0xEEF2F7))
    }
}
