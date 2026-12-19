import Foundation

/// Persisted player settings (seek interval, press-and-hold speed).
final class PlayerPreferences {
    static let shared = PlayerPreferences()
    private let defaults = UserDefaults.standard

    var seekInterval: Int {
        get {
            let v = defaults.integer(forKey: "pref_seek_interval")
            return v > 0 ? v : 10
        }
        set { defaults.set(newValue, forKey: "pref_seek_interval") }
    }

    var longPressSpeed: Float {
        get {
            let v = defaults.float(forKey: "pref_long_press_speed")
            return v > 0 ? v : 2.0
        }
        set { defaults.set(newValue, forKey: "pref_long_press_speed") }
    }

    /// Seconds skipped by the player's intro-skip pill (default 90).
    var introSkipSeconds: Int {
        get {
            let v = defaults.integer(forKey: "pref_intro_skip_seconds")
            return v > 0 ? v : 90
        }
        set { defaults.set(newValue, forKey: "pref_intro_skip_seconds") }
    }
}
