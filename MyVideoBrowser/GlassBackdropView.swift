import UIKit

/// Floating browser-bar glass supplied for KinoX.
///
/// This view is only the backdrop. Foreground icons/text live in a
/// sibling container above it, and the outer container owns the
/// shadow with `clipsToBounds = false`, so neither the rim nor the
/// shadow is clipped and foreground content is never blurred.
extension Notification.Name {
    static let glassTransparencyChanged =
        Notification.Name("kinox.glassTransparencyChanged")
}

/// User glass transparency 10...100 (%). Default 68 maps to the
/// previous fixed blur alpha 0.40.
enum GlassTransparency {
    static var value: Double {
        get {
            let stored = UserDefaults.standard.double(
                forKey: "pref_glass_transparency")
            return stored == 0 ? 68 : min(100, max(10, stored))
        }
        set {
            let clamped = min(100, max(10, newValue))
            guard clamped != value else { return }
            UserDefaults.standard.set(
                clamped, forKey: "pref_glass_transparency")
            NotificationCenter.default.post(
                name: .glassTransparencyChanged, object: nil)
        }
    }
}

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

    /// Optional fixed corner radius for non-pill surfaces (browser menu).
    var fixedCornerRadius: CGFloat? {
        didSet { setNeedsLayout() }
    }
    private(set) var usesNativeGlass = false
    /// The menu has dense white text and needs a stronger contrast floor.
    /// The URL/tab bars and settings preview use the clearer lens.
    var prioritizesTextLegibility = false {
        didSet {
            guard prioritizesTextLegibility != oldValue else { return }
            applyMode()
        }
    }
    // Native refraction stays at full opacity. Only the cheap scrim
    // changes during a slider drag; no effect recreation per step.
    private var nativeClearStyle: Bool?
    private let blurView = UIVisualEffectView(effect: nil)
    private let tintOverlay = UIView()
    private let refractionSheenLayer = CAGradientLayer()
    private let outerRimLayer = CAGradientLayer()
    private let verticalRimLayer = CAGradientLayer()
    private let innerHairlineLayer = CAShapeLayer()
    private let outerMaskLayer = CAShapeLayer()
    private let verticalMaskLayer = CAShapeLayer()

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
        blurView.backgroundColor = .clear
        blurView.contentView.backgroundColor = .clear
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

        // Lens-like refraction wash: clear through the core, a
        // soft catch-light at each end of the pill.
        refractionSheenLayer.colors = [
            UIColor.white.withAlphaComponent(0.20).cgColor,
            UIColor.white.withAlphaComponent(0.0).cgColor,
            UIColor.white.withAlphaComponent(0.0).cgColor,
            UIColor.white.withAlphaComponent(0.20).cgColor
        ]
        refractionSheenLayer.locations = [0, 0.28, 0.72, 1]
        refractionSheenLayer.startPoint = CGPoint(x: 0, y: 0.5)
        refractionSheenLayer.endPoint = CGPoint(x: 1, y: 0.5)
        refractionSheenLayer.masksToBounds = true
        layer.addSublayer(refractionSheenLayer)

        // Horizontal rim: bright refraction at both ends, a faint
        // violet/pink cast on the left and warm amber on the
        // right, quiet through the middle so poster colours are
        // not overwhelmed.
        outerRimLayer.colors = [
            UIColor(red: 0.78, green: 0.62, blue: 1.0, alpha: 0.32).cgColor,
            UIColor.white.withAlphaComponent(0.95).cgColor,
            UIColor.white.withAlphaComponent(0.18).cgColor,
            UIColor.white.withAlphaComponent(0.10).cgColor,
            UIColor.white.withAlphaComponent(0.18).cgColor,
            UIColor.white.withAlphaComponent(0.95).cgColor,
            UIColor(red: 1.0, green: 0.72, blue: 0.48, alpha: 0.30).cgColor
        ]
        outerRimLayer.locations = [0, 0.07, 0.28, 0.5, 0.72, 0.93, 1]
        outerRimLayer.startPoint = CGPoint(x: 0, y: 0.5)
        outerRimLayer.endPoint = CGPoint(x: 1, y: 0.5)
        outerMaskLayer.fillColor = UIColor.clear.cgColor
        outerMaskLayer.strokeColor = UIColor.black.cgColor
        outerMaskLayer.lineWidth = 1.2
        outerRimLayer.mask = outerMaskLayer
        layer.addSublayer(outerRimLayer)

        // Vertical rim so the top and bottom edges catch light
        // too: bright on top, quiet in the middle, a softer
        // bounce along the bottom.
        verticalRimLayer.colors = [
            UIColor.white.withAlphaComponent(0.85).cgColor,
            UIColor.white.withAlphaComponent(0.12).cgColor,
            UIColor.white.withAlphaComponent(0.45).cgColor
        ]
        verticalRimLayer.locations = [0, 0.5, 1]
        verticalRimLayer.startPoint = CGPoint(x: 0.5, y: 0)
        verticalRimLayer.endPoint = CGPoint(x: 0.5, y: 1)
        verticalMaskLayer.fillColor = UIColor.clear.cgColor
        verticalMaskLayer.strokeColor = UIColor.black.cgColor
        verticalMaskLayer.lineWidth = 1.0
        verticalRimLayer.mask = verticalMaskLayer
        layer.addSublayer(verticalRimLayer)

        innerHairlineLayer.fillColor = UIColor.clear.cgColor
        innerHairlineLayer.strokeColor =
            UIColor.black.withAlphaComponent(0.32).cgColor
        innerHairlineLayer.lineWidth = 0.5
        layer.addSublayer(innerHairlineLayer)

        NotificationCenter.default.addObserver(
            self, selector: #selector(transparencyChanged),
            name: .glassTransparencyChanged, object: nil)
        applyMode()
    }

    @objc private func transparencyChanged() {
        if usesNativeGlass {
            applyNativeScrim()
        } else if mode != .lowPowerScrim {
            applyMode()
        }
    }

    private func applyNativeScrim() {
        // Map the entire 10–100 range continuously; the native material
        // stays a real lens, independent of the chosen tint opacity.
        let density = CGFloat((100 - GlassTransparency.value) / 90)
        let minimum: CGFloat = prioritizesTextLegibility ? 0.32 : 0.06
        let maximum: CGFloat = prioritizesTextLegibility ? 0.72 : 0.62
        tintOverlay.backgroundColor = .black
        tintOverlay.alpha = minimum + (maximum - minimum) * density
    }

    /// Temporary extra frost while scrolling fast; restored by the
    /// bars controller when scrolling settles.
    var scrollFrostBoost: CGFloat = 0 {
        didSet {
            if mode == .liquidGlass, !usesNativeGlass {
                blurView.alpha = min(0.9, baseBlurAlpha + scrollFrostBoost)
            }
        }
    }
    private var baseBlurAlpha: CGFloat {
        // 10% transparency -> 0.85 frost, 100% -> 0.15 clear core.
        CGFloat(0.85 - (GlassTransparency.value - 10) / 90 * 0.70)
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let radius = min(fixedCornerRadius ?? bounds.height / 2,
                         min(bounds.width, bounds.height) / 2)
        if #available(iOS 26.0, *), usesNativeGlass {
            blurView.cornerConfiguration = .corners(radius: .fixed(Double(radius)))
            tintOverlay.layer.cornerRadius = radius
            tintOverlay.layer.cornerCurve = .continuous
            return
        }
        layer.cornerRadius = radius
        blurView.layer.cornerRadius = radius
        blurView.layer.masksToBounds = true

        refractionSheenLayer.frame = bounds
        refractionSheenLayer.cornerRadius = radius

        outerRimLayer.frame = bounds
        outerMaskLayer.frame = bounds
        let outerRect = bounds.insetBy(dx: 0.6, dy: 0.6)
        outerMaskLayer.path = UIBezierPath(
            roundedRect: outerRect,
            cornerRadius: max(0, radius - 0.6)
        ).cgPath

        verticalRimLayer.frame = bounds
        verticalMaskLayer.frame = bounds
        let verticalRect = bounds.insetBy(dx: 1.4, dy: 1.4)
        verticalMaskLayer.path = UIBezierPath(
            roundedRect: verticalRect,
            cornerRadius: max(0, radius - 1.4)
        ).cgPath

        let innerRect = bounds.insetBy(dx: 1.8, dy: 1.8)
        innerHairlineLayer.frame = bounds
        innerHairlineLayer.path = UIBezierPath(
            roundedRect: innerRect,
            cornerRadius: max(0, radius - 1.8)
        ).cgPath
    }

    private func applyMode() {
        // Use real iOS 26 refraction at full opacity. Choose a stable
        // native style per surface, not per slider threshold. A rounded
        // scrim gives a visibly continuous density adjustment and
        // never changes the opacity of the effect or its foreground.
        if #available(iOS 26.0, *), mode == .liquidGlass {
            let clearStyle = !prioritizesTextLegibility
            if !usesNativeGlass || nativeClearStyle != clearStyle {
                let effect = UIGlassEffect(style: clearStyle ? .clear : .regular)
                effect.isInteractive = false
                blurView.effect = effect
                nativeClearStyle = clearStyle
            }
            usesNativeGlass = true
            blurView.alpha = 1
            layer.cornerRadius = 0
            clipsToBounds = false
            blurView.layer.cornerRadius = 0
            blurView.layer.masksToBounds = false
            tintOverlay.isHidden = false
            applyNativeScrim()
            refractionSheenLayer.isHidden = true
            outerRimLayer.isHidden = true
            verticalRimLayer.isHidden = true
            innerHairlineLayer.isHidden = true
            setNeedsLayout()
            return
        }

        if usesNativeGlass {
            usesNativeGlass = false
            nativeClearStyle = nil
            tintOverlay.layer.cornerRadius = 0
            if #available(iOS 26.0, *) {
                blurView.cornerConfiguration = .corners(radius: .fixed(0))
            }
        }
        clipsToBounds = true
        refractionSheenLayer.isHidden = false
        outerRimLayer.isHidden = false
        verticalRimLayer.isHidden = false
        innerHairlineLayer.isHidden = false
        setNeedsLayout()
        switch mode {
        case .liquidGlass:
            // iOS 16–25 retains the original continuously adjustable
            // material and manually drawn rim.
            blurView.effect = UIBlurEffect(
                style: .systemUltraThinMaterial
            )
            // Reduce the material's default frost so the bars read
            // clearer, while the rim + parent shadow keep the pill
            // boundary visible on white pages.
            blurView.alpha = min(0.9, baseBlurAlpha + scrollFrostBoost)
            // Clear core: no grey frost over the blurred page.
            tintOverlay.isHidden = false
            // Denser setting gets a whisper of white tint; the
            // clearest setting stays fully clear in the core.
            tintOverlay.alpha = CGFloat(
                (100 - GlassTransparency.value) / 100 * 0.16)
            tintOverlay.backgroundColor = .white
            let rim = Float(0.55 + GlassTransparency.value / 100 * 0.45)
            refractionSheenLayer.opacity = rim
            outerRimLayer.opacity = rim
            verticalRimLayer.opacity = rim
        case .lowPowerScrim:
            // No live blur while video is playing or the device is
            // thermally/power constrained; the rim and shadow keep
            // the floating-glass read without extra GPU work.
            blurView.effect = nil
            blurView.alpha = 1.0
            tintOverlay.isHidden = false
            tintOverlay.alpha = 1.0
            refractionSheenLayer.opacity = 0.35
            outerRimLayer.opacity = 1.0
            verticalRimLayer.opacity = 1.0
            tintOverlay.backgroundColor = UIColor(
                red: 0.06, green: 0.07, blue: 0.09, alpha: 0.90
            )
        }
    }
}

