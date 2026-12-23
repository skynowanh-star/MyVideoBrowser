import UIKit

/// Floating browser-bar glass supplied for KinoX.
///
/// This view is only the backdrop. Foreground icons/text live in a
/// sibling container above it, and the outer container owns the
/// shadow with `clipsToBounds = false`, so neither the rim nor the
/// shadow is clipped and foreground content is never blurred.
final class GlassBackdropView: UIView {

    enum Mode {
        case liquidGlass
        case lowPowerScrim
    }

    var mode: Mode = .liquidGlass {
        didSet {
            guard mode != oldValue else { return }
            applyMode()
        }
    }

    private let blurView = UIVisualEffectView(effect: nil)
    private let tintOverlay = UIView()
    private let outerRimLayer = CAGradientLayer()
    private let innerHairlineLayer = CAShapeLayer()
    private let outerMaskLayer = CAShapeLayer()

    override init(frame: CGRect) {
        super.init(frame: frame)
        setup()
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        setup()
    }

    private func setup() {
        backgroundColor = .clear
        clipsToBounds = true
        isUserInteractionEnabled = false

        blurView.translatesAutoresizingMaskIntoConstraints = false
        blurView.isUserInteractionEnabled = false
        addSubview(blurView)

        tintOverlay.translatesAutoresizingMaskIntoConstraints = false
        tintOverlay.isUserInteractionEnabled = false
        addSubview(tintOverlay)

        NSLayoutConstraint.activate([
            blurView.topAnchor.constraint(equalTo: topAnchor),
            blurView.leadingAnchor.constraint(equalTo: leadingAnchor),
            blurView.trailingAnchor.constraint(equalTo: trailingAnchor),
            blurView.bottomAnchor.constraint(equalTo: bottomAnchor),
            tintOverlay.topAnchor.constraint(equalTo: topAnchor),
            tintOverlay.leadingAnchor.constraint(equalTo: leadingAnchor),
            tintOverlay.trailingAnchor.constraint(equalTo: trailingAnchor),
            tintOverlay.bottomAnchor.constraint(equalTo: bottomAnchor)
        ])

        outerRimLayer.colors = [
            UIColor.white.withAlphaComponent(0.55).cgColor,
            UIColor.white.withAlphaComponent(0.10).cgColor,
            UIColor.white.withAlphaComponent(0.32).cgColor
        ]
        outerRimLayer.startPoint = CGPoint(x: 0, y: 0)
        outerRimLayer.endPoint = CGPoint(x: 1, y: 1)
        outerMaskLayer.fillColor = UIColor.clear.cgColor
        outerMaskLayer.strokeColor = UIColor.black.cgColor
        outerMaskLayer.lineWidth = 1.2
        outerRimLayer.mask = outerMaskLayer
        layer.addSublayer(outerRimLayer)

        innerHairlineLayer.fillColor = UIColor.clear.cgColor
        innerHairlineLayer.strokeColor =
            UIColor.black.withAlphaComponent(0.32).cgColor
        innerHairlineLayer.lineWidth = 0.5
        layer.addSublayer(innerHairlineLayer)

        applyMode()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let radius = bounds.height / 2
        layer.cornerRadius = radius
        blurView.layer.cornerRadius = radius
        blurView.layer.masksToBounds = true

        outerRimLayer.frame = bounds
        outerMaskLayer.frame = bounds
        let outerRect = bounds.insetBy(dx: 0.6, dy: 0.6)
        outerMaskLayer.path = UIBezierPath(
            roundedRect: outerRect,
            cornerRadius: max(0, radius - 0.6)
        ).cgPath

        let innerRect = bounds.insetBy(dx: 1.8, dy: 1.8)
        innerHairlineLayer.frame = bounds
        innerHairlineLayer.path = UIBezierPath(
            roundedRect: innerRect,
            cornerRadius: max(0, innerRect.height / 2)
        ).cgPath
    }

    private func applyMode() {
        switch mode {
        case .liquidGlass:
            if let glassEffect = Self.makeSystemGlassEffect() {
                // iOS 26 Liquid Glass: real refraction, no tint.
                blurView.effect = glassEffect
                tintOverlay.isHidden = true
            } else {
                blurView.effect = UIBlurEffect(
                    style: .systemUltraThinMaterialDark
                )
                tintOverlay.isHidden = false
                tintOverlay.backgroundColor = UIColor(
                    red: 0.14, green: 0.16, blue: 0.22, alpha: 0.12
                )
            }
        case .lowPowerScrim:
            // No live blur while video is playing or the device is
            // thermally/power constrained; the rim and shadow keep
            // the floating-glass read without extra GPU work.
            blurView.effect = nil
            tintOverlay.isHidden = false
            tintOverlay.backgroundColor = UIColor(
                red: 0.06, green: 0.07, blue: 0.09, alpha: 0.90
            )
        }
    }
}

private extension GlassBackdropView {
    /// UIGlassEffect (iOS 26) resolved at runtime so this file
    /// still compiles with pre-26 SDKs, where the symbol does not
    /// exist at compile time. Returns nil below iOS 26 or if the
    /// class is unavailable; callers fall back to ultra-thin blur.
    static func makeSystemGlassEffect() -> UIVisualEffect? {
        guard #available(iOS 26.0, *),
              let effectClass = NSClassFromString("UIGlassEffect")
                as? UIVisualEffect.Type
        else { return nil }
        let effect = effectClass.init()
        // Never set isInteractive via KVC: UIGlassEffect is not
        // KVC-compliant for that key on device and setValue throws
        // an uncatchable NSException, crashing at launch. Only
        // enable interaction when the setter actually exists.
        if effect.responds(to: NSSelectorFromString("setInteractive:")) {
            effect.setValue(true, forKey: "interactive")
        }
        return effect
    }
}
