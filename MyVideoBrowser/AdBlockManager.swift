import Foundation
import WebKit

/// Lightweight native ad/popunder blocker built on
/// `WKContentRuleListStore`. Rules are compiled once, cached, and
/// added/removed from the web view's user content controller when the
/// user toggles the setting.
@MainActor
final class AdBlockManager {

    static let shared = AdBlockManager()

    private let defaults = UserDefaults.standard
    private let enabledKey = "pref_adblock_enabled"

    var isEnabled: Bool {
        get {
            // Default ON when the user has never touched the switch.
            if defaults.object(forKey: enabledKey) == nil { return true }
            return defaults.bool(forKey: enabledKey)
        }
        set { defaults.set(newValue, forKey: enabledKey) }
    }

    private var compiledRuleList: WKContentRuleList?
    private var isCompiling = false
    private weak var userContentController: WKUserContentController?

    private init() {}

    /// Remembers the controller and applies the current state.
    /// Compilation is async; if the user toggles while compiling, the
    /// completion re-checks `isEnabled` before adding the list.
    func apply(to controller: WKUserContentController) {
        userContentController = controller
        if let compiledRuleList {
            syncRuleList(compiledRuleList, on: controller)
            return
        }
        guard !isCompiling else { return }
        isCompiling = true
        WKContentRuleListStore.default().compileContentRuleList(
            forIdentifier: "CoreAdBlockRules",
            encodedContentRuleList: Self.encodedRules()
        ) { [weak self] ruleList, error in
            Task { @MainActor in
                guard let self else { return }
                self.isCompiling = false
                if let error {
                    NSLog(
                        "KinoX: adblock rule compile failed: %@",
                        error.localizedDescription
                    )
                    return
                }
                guard let ruleList else { return }
                self.compiledRuleList = ruleList
                if let controller = self.userContentController {
                    self.syncRuleList(ruleList, on: controller)
                }
            }
        }
    }

    /// Saves the toggle and adds/removes the rule list immediately.
    /// Returns true when a page reload is worthwhile (state changed).
    @discardableResult
    func setEnabled(_ enabled: Bool) -> Bool {
        let changed = enabled != isEnabled
        isEnabled = enabled
        if let userContentController {
            apply(to: userContentController)
        }
        return changed
    }

    private func syncRuleList(
        _ ruleList: WKContentRuleList,
        on controller: WKUserContentController
    ) {
        // remove() first so re-applying never stacks duplicates.
        controller.remove(ruleList)
        if isEnabled {
            controller.add(ruleList)
        }
    }

    // MARK: - Rules

    private static let blockedDomains = [
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google",
        "popads.net",
        "popcash.net",
        "exoclick.com",
        "juicyads.com",
        "propellerads.com",
        "mgid.com",
        "taboola.com",
        "outbrain.com",
        "adsterra.com",
        "clickadu.com",
        "hilltopads.net",
        "tsyndicate.com",
        "acscdn.com"
    ]

    private static let hiddenSelectors = [
        ".adsbygoogle",
        "[id^=\"div-gpt-ad\"]",
        ".ad-banner",
        ".popup-ad",
        "#ad-overlay"
    ]

    private static func encodedRules() -> String {
        var rules: [[String: Any]] = []
        for domain in blockedDomains {
            let escaped = domain.replacingOccurrences(of: ".", with: "\\.")
            rules.append([
                "trigger": ["url-filter": ".*\(escaped).*"],
                "action": ["type": "block"]
            ])
        }
        rules.append([
            "trigger": ["url-filter": ".*"],
            "action": [
                "type": "css-display-none",
                "selector": hiddenSelectors.joined(separator: ", ")
            ]
        ])
        guard let data = try? JSONSerialization.data(withJSONObject: rules),
              let json = String(data: data, encoding: .utf8) else {
            return "[]"
        }
        return json
    }
}
