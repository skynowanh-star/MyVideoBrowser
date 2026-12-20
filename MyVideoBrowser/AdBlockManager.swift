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

    private final class WeakController {
        weak var value: WKUserContentController?
        init(_ value: WKUserContentController) { self.value = value }
    }
    private var controllers: [ObjectIdentifier: WeakController] = [:]
    private var scriptedControllers: Set<ObjectIdentifier> = []

    private var liveControllers: [WKUserContentController] {
        controllers = controllers.filter { $0.value.value != nil }
        return controllers.values.compactMap(\.value)
    }

    private init() {}

    /// Remembers the controller and applies the current state.
    /// Compilation is async; if the user toggles while compiling, the
    /// completion re-checks `isEnabled` before adding the list.
    func apply(to controller: WKUserContentController) {
        controllers[ObjectIdentifier(controller)] = WeakController(controller)
        if !scriptedControllers.contains(ObjectIdentifier(controller)) {
            installUserScripts(on: controller)
        }
        if let compiledRuleList {
            syncRuleList(compiledRuleList, on: controller)
            return
        }
        guard !isCompiling else { return }
        isCompiling = true
        WKContentRuleListStore.default().compileContentRuleList(
            forIdentifier: "CoreAdBlockRulesV342",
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
                for controller in self.liveControllers {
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
        for controller in liveControllers {
            // Rebuild scripts so the anti-clickjacking layer follows
            // the toggle after the caller's reload. The message
            // handler survives removeAllUserScripts().
            installUserScripts(on: controller)
            if let compiledRuleList {
                syncRuleList(compiledRuleList, on: controller)
            } else {
                apply(to: controller)
            }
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

    private func installUserScripts(on controller: WKUserContentController) {
        scriptedControllers.insert(ObjectIdentifier(controller))
        controller.removeAllUserScripts()
        controller.addUserScript(WKUserScript(
            source: VideoBridgeScript.source,
            injectionTime: .atDocumentStart,
            forMainFrameOnly: false
        ))
        guard isEnabled else { return }
        controller.addUserScript(WKUserScript(
            source: Self.antiClickjackingStartScript,
            injectionTime: .atDocumentStart,
            forMainFrameOnly: false
        ))
        controller.addUserScript(WKUserScript(
            source: Self.antiClickjackingEndScript,
            injectionTime: .atDocumentEnd,
            forMainFrameOnly: false
        ))
    }

    /// True when a main-frame navigation target looks like an ad /
    /// redirect intermediary rather than a page the user asked for.
    static func isBlockedRedirect(_ url: URL) -> Bool {
        let haystack = (url.host ?? "") + url.path
        let lowered = haystack.lowercased()
        return blockedKeywords.contains { lowered.contains($0) }
    }

    private static let blockedKeywords = [
        "popads", "popcash", "adsterra", "propellerads", "exoclick",
        "clickadu", "hilltopads", "juicyads", "mgid", "tsyndicate",
        "acscdn", "onclkds", "monetag", "trafficjunky", "doubleclick",
        "googlesyndication", "adserver", "vast", "banner", "popunder",
        "clickunder", "redirect-ad", "ad-redirect"
    ]

    // MARK: - Anti-clickjacking user scripts

    private static let cleanDomainGuard = #"""
        var host = (location.hostname || '').toLowerCase();
        var cleanHosts = ['youtube.com', 'google.com', 'facebook.com',
            'x.com', 'github.com'];
        if (cleanHosts.some(function (d) {
            return host === d || host.endsWith('.' + d);
        })) { return; }
    """#

    private static var antiClickjackingStartScript: String {
        "(function(){'use strict';if(window.__kinoxAntiClickStart)return;" +
        "window.__kinoxAntiClickStart=true;" + cleanDomainGuard + #"""
        try { window.open = function () { return null; }; } catch (e) {}
        var lastTrustedTarget = null;
        var lastTrustedAt = 0;
        document.addEventListener('pointerdown', function (event) {
            if (event.isTrusted) {
                lastTrustedTarget = event.target;
                lastTrustedAt = Date.now();
            }
        }, true);
        try {
            var originalAnchorClick = HTMLAnchorElement.prototype.click;
            HTMLAnchorElement.prototype.click = function () {
                try {
                    var targetHost = (this.hostname || '').toLowerCase();
                    if (targetHost && targetHost !== location.hostname) {
                        var direct = Date.now() - lastTrustedAt < 1000 &&
                            lastTrustedTarget &&
                            (lastTrustedTarget === this ||
                             this.contains(lastTrustedTarget));
                        if (!direct) { return; }
                    }
                } catch (e) {}
                return originalAnchorClick.apply(this, arguments);
            };
        } catch (e) {}
        function isTransparentOverlay(el) {
            if (!el || el === document.body ||
                el === document.documentElement) { return false; }
            var style = getComputedStyle(el);
            var rect = el.getBoundingClientRect();
            var large = rect.width >= window.innerWidth * 0.5 &&
                rect.height >= window.innerHeight * 0.35;
            if (!large) { return false; }
            var opacity = parseFloat(style.opacity || '1');
            var bg = style.backgroundColor || '';
            var transparent = opacity === 0 ||
                bg === 'transparent' || bg === 'rgba(0, 0, 0, 0)';
            var positioned = style.position === 'fixed' ||
                style.position === 'absolute';
            return positioned && transparent;
        }
        document.addEventListener('click', function (event) {
            var target = event.target;
            if (!target || !target.closest) { return; }
            var anchor = target.closest('a');
            var node = target;
            var trap = null;
            for (var i = 0; i < 5 && node; i++) {
                if (isTransparentOverlay(node)) { trap = node; break; }
                node = node.parentElement;
            }
            var externalBlank = false;
            if (anchor && anchor.hostname &&
                anchor.hostname !== location.hostname &&
                (anchor.target === '_blank' || trap)) {
                var rect = anchor.getBoundingClientRect();
                var text = (anchor.textContent || '').trim();
                var overVideo = !!anchor.querySelector('video') ||
                    isTransparentOverlay(anchor);
                externalBlank = !!trap || overVideo ||
                    (text.length === 0 &&
                     rect.width >= window.innerWidth * 0.5);
            }
            if (trap || externalBlank) {
                event.preventDefault();
                event.stopImmediatePropagation();
                event.stopPropagation();
                var removeNode = trap || anchor;
                if (removeNode && removeNode.remove) { removeNode.remove(); }
            }
        }, true);
        })();
        """#
    }

    private static var antiClickjackingEndScript: String {
        "(function(){'use strict';if(window.__kinoxAntiClickEnd)return;" +
        "window.__kinoxAntiClickEnd=true;" + cleanDomainGuard + #"""
        var adClassPattern = /(float|sticky-ad|catfish|balloon|popup|overlay-ad|banner-ad|ad-box|quangcao|qc-)/i;
        function containsMainVideo(el) {
            var videos = el.querySelectorAll ? el.querySelectorAll('video') : [];
            for (var i = 0; i < videos.length; i++) {
                var rect = videos[i].getBoundingClientRect();
                var duration = isFinite(videos[i].duration) ?
                    videos[i].duration : 0;
                if (rect.width >= 220 && rect.height >= 130 &&
                    (duration === 0 || duration >= 30)) {
                    return true;
                }
            }
            return false;
        }
        function hasExternalLink(el) {
            var links = el.tagName === 'A' ? [el] :
                Array.from(el.querySelectorAll('a[href]'));
            return links.some(function (a) {
                return a.hostname && a.hostname !== location.hostname;
            });
        }
        function hasBannerMedia(el) {
            if (el.querySelector('img[src*=".gif"],img[src*=".GIF"]')) {
                return true;
            }
            var videos = el.querySelectorAll('video');
            for (var i = 0; i < videos.length; i++) {
                if (videos[i].autoplay && videos[i].muted && videos[i].loop) {
                    return true;
                }
            }
            return el.tagName === 'VIDEO' && el.autoplay && el.muted && el.loop;
        }
        function shouldRemove(el) {
            if (!el || el === document.body ||
                el === document.documentElement) { return false; }
            if (containsMainVideo(el)) { return false; }
            var style = getComputedStyle(el);
            var rect = el.getBoundingClientRect();
            var name = ((el.id || '') + ' ' +
                (typeof el.className === 'string' ? el.className : ''));
            var adNamed = adClassPattern.test(name);
            var fixed = style.position === 'fixed' ||
                style.position === 'sticky';
            var z = parseInt(style.zIndex || '0', 10);
            if (fixed && z >= 99 &&
                (hasExternalLink(el) || hasBannerMedia(el) || adNamed)) {
                return true;
            }
            if (adNamed && (fixed || hasExternalLink(el) ||
                hasBannerMedia(el))) {
                return true;
            }
            var emptyTransparent = (el.tagName === 'DIV' ||
                el.tagName === 'A') &&
                style.position === 'fixed' &&
                rect.width >= window.innerWidth * 0.7 &&
                rect.height >= window.innerHeight * 0.5 &&
                (parseFloat(style.opacity || '1') === 0 ||
                 style.backgroundColor === 'transparent' ||
                 style.backgroundColor === 'rgba(0, 0, 0, 0)') &&
                !(el.textContent || '').trim();
            return emptyTransparent;
        }
        function cleanup() {
            var nodes = document.querySelectorAll(
                'div,a,section,aside,video,iframe');
            // Deepest first so a banner inside a player shell is
            // removed without taking the shell (and main video) out.
            Array.from(nodes).reverse().forEach(function (el) {
                try {
                    if (shouldRemove(el)) {
                        el.style.setProperty('display', 'none', 'important');
                        el.style.setProperty('pointer-events', 'none', 'important');
                        el.remove();
                    }
                } catch (e) {}
            });
        }
        cleanup();
        var timer = null;
        try {
            var observer = new MutationObserver(function () {
                clearTimeout(timer);
                timer = setTimeout(cleanup, 300);
            });
            observer.observe(document.documentElement || document,
                { childList: true, subtree: true });
        } catch (e) {}
        })();
        """#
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
        "acscdn.com",
        "onclkds.com",
        "monetag.com",
        "trafficjunky.net"
    ]

    private static let hiddenSelectors = [
        ".adsbygoogle",
        "[id^=\"div-gpt-ad\"]",
        ".ad-banner",
        ".popup-ad",
        "#ad-overlay",
        "[class*='sticky-ad']",
        "[class*='catfish']",
        "[class*='balloon']",
        "[class*='overlay-ad']",
        "[class*='banner-ad']",
        "[class*='ad-box']",
        "[class*='quangcao']",
        "[id*='quangcao']"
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
        for keyword in blockedKeywords {
            rules.append([
                "trigger": ["url-filter": ".*\(keyword).*"],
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
