import UIKit

/// Ultra-clear liquid glass used by the player chrome.
///
/// The blur is deliberately only a whisper (`blurAlpha` 0.30 by
/// default, 0.25 for the center cluster): the film behind the
/// controls stays visible through the button, and the specular
/// rim + crystal sheen are what make the glass read as glass.
/// Content lives in `contentView`, above every glass layer, so
/// icons and labels are never dimmed by the blur alpha.
final class LiquidGlassView: UIView {

    enum NativeStyle { case clear, regular }

    let contentView = UIView()
    private(set) var usesNativeGlass = false

    private let blurView = UIVisualEffectView(
        effect: UIBlurEffect(style: .systemUltraThinMaterial)
    )
    private let tintView = UIView()
    private let sheenLayer = CAGradientLayer()
    private let rimGradientLayer = CAGradientLayer()
    private let rimMaskLayer = CAShapeLayer()
    private let innerEdgeLayer = CAShapeLayer()

    private let glassCornerRadius: CGFloat

    /// Stronger rim for toggled-on states (e.g. loop enabled).
    var isRimHighlighted = false {
        didSet { applyRimColors() }
    }

    init(
        cornerRadius: CGFloat,
        blurAlpha: CGFloat = 0.30,
        tintColor: UIColor = UIColor.white.withAlphaComponent(0.03),
        nativeStyle: NativeStyle? = nil,
        interactive: Bool = false
    ) {
        glassCornerRadius = cornerRadius
        super.init(frame: .zero)

        backgroundColor = .clear
        // Player chrome opts in to system glass on iOS 26. Keep the
        // existing material for other callers and iOS 16–25.
        if #available(iOS 26.0, *), let nativeStyle {
            usesNativeGlass = true
            let effect: UIGlassEffect
            switch nativeStyle {
            case .clear: effect = UIGlassEffect(style: .clear)
            case .regular: effect = UIGlassEffect(style: .regular)
            }
            effect.isInteractive = interactive
            blurView.effect = effect
            blurView.cornerConfiguration = .corners(radius: .fixed(Double(cornerRadius)))
            blurView.alpha = 1
            blurView.translatesAutoresizingMaskIntoConstraints = false
            addSubview(blurView)
            contentView.translatesAutoresizingMaskIntoConstraints = false
            blurView.contentView.addSubview(contentView)
            // Pin to the wrapper, not the UIKit-managed intermediate
            // contentView frame, so intrinsic capsule widths can resolve.
            NSLayoutConstraint.activate([
                blurView.topAnchor.constraint(equalTo: topAnchor),
                blurView.leadingAnchor.constraint(equalTo: leadingAnchor),
                blurView.trailingAnchor.constraint(equalTo: trailingAnchor),
                blurView.bottomAnchor.constraint(equalTo: bottomAnchor),
                contentView.topAnchor.constraint(equalTo: topAnchor),
                contentView.leadingAnchor.constraint(equalTo: leadingAnchor),
                contentView.trailingAnchor.constraint(equalTo: trailingAnchor),
                contentView.bottomAnchor.constraint(equalTo: bottomAnchor)
            ])
            // System glass supplies the rim, refraction and highlights.
            // No manual stroke, opacity blend or clipping on this path.
            return
        }

        layer.cornerRadius = cornerRadius
        layer.masksToBounds = true

        // Ultra-light blur: only softens detail behind the glass,
        // never turns it milky gray.
        blurView.alpha = blurAlpha
        blurView.isUserInteractionEnabled = false
        blurView.translatesAutoresizingMaskIntoConstraints = false
        insertSubview(blurView, at: 0)

        tintView.backgroundColor = tintColor
        tintView.isUserInteractionEnabled = false
        tintView.translatesAutoresizingMaskIntoConstraints = false
        insertSubview(tintView, at: 1)

        // Crystal sheen: diagonal, clear through the middle so the
        // center of every button is fully see-through.
        sheenLayer.colors = [
            UIColor.white.withAlphaComponent(0.18).cgColor,
            UIColor.white.withAlphaComponent(0.02).cgColor,
            UIColor.clear.cgColor,
            UIColor.white.withAlphaComponent(0.08).cgColor
        ]
        sheenLayer.locations = [0.0, 0.25, 0.75, 1.0]
        sheenLayer.startPoint = CGPoint(x: 0, y: 0)
        sheenLayer.endPoint = CGPoint(x: 1, y: 1)
        layer.addSublayer(sheenLayer)

        // contentView MUST be constraint-pinned to the glass, not
        // frame-set in layoutSubviews: children pin to contentView,
        // and only real constraints let their intrinsic size flow
        // back out to size the glass. Frame-only content collapsed
        // intrinsic-width glass (top capsule, +90s/next pills) to
        // width 0. Content sits above blur/tint/sheen, below rim.
        contentView.translatesAutoresizingMaskIntoConstraints = false
        insertSubview(contentView, at: 2)
        NSLayoutConstraint.activate([
            blurView.topAnchor.constraint(equalTo: topAnchor),
            blurView.leadingAnchor.constraint(equalTo: leadingAnchor),
            blurView.trailingAnchor.constraint(equalTo: trailingAnchor),
            blurView.bottomAnchor.constraint(equalTo: bottomAnchor),
            tintView.topAnchor.constraint(equalTo: topAnchor),
            tintView.leadingAnchor.constraint(equalTo: leadingAnchor),
            tintView.trailingAnchor.constraint(equalTo: trailingAnchor),
            tintView.bottomAnchor.constraint(equalTo: bottomAnchor),
            contentView.topAnchor.constraint(equalTo: topAnchor),
            contentView.leadingAnchor.constraint(equalTo: leadingAnchor),
            contentView.trailingAnchor.constraint(equalTo: trailingAnchor),
            contentView.bottomAnchor.constraint(equalTo: bottomAnchor)
        ])

        // Specular rim: 1pt gradient stroke, bright top-left,
        // fading through the middle, catching light bottom-right.
        rimGradientLayer.startPoint = CGPoint(x: 0, y: 0)
        rimGradientLayer.endPoint = CGPoint(x: 1, y: 1)
        rimGradientLayer.locations = [0.0, 0.45, 1.0]
        applyRimColors()
        rimMaskLayer.fillColor = UIColor.clear.cgColor
        rimMaskLayer.strokeColor = UIColor.black.cgColor
        rimMaskLayer.lineWidth = 1.0
        rimGradientLayer.mask = rimMaskLayer
        layer.addSublayer(rimGradientLayer)

        // Inner edge glow: a hairline just inside the rim fakes the
        // refraction at the edge of a glass lens.
        innerEdgeLayer.fillColor = UIColor.clear.cgColor
        innerEdgeLayer.strokeColor =
            UIColor.black.withAlphaComponent(0.18).cgColor
        innerEdgeLayer.lineWidth = 0.5
        layer.addSublayer(innerEdgeLayer)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    private func applyRimColors() {
        guard !usesNativeGlass else { return }
        if isRimHighlighted {
            rimGradientLayer.colors = [
                UIColor.white.withAlphaComponent(0.95).cgColor,
                UIColor.white.withAlphaComponent(0.35).cgColor,
                UIColor.white.withAlphaComponent(0.75).cgColor
            ]
        } else {
            rimGradientLayer.colors = [
                UIColor.white.withAlphaComponent(0.75).cgColor,
                UIColor.white.withAlphaComponent(0.10).cgColor,
                UIColor.white.withAlphaComponent(0.48).cgColor
            ]
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard !usesNativeGlass else { return }
        // Frame-based layers follow bounds on every rotation/resize.
        sheenLayer.frame = bounds
        rimGradientLayer.frame = bounds

        let rimRect = bounds.insetBy(dx: 0.5, dy: 0.5)
        rimMaskLayer.frame = bounds
        rimMaskLayer.path = UIBezierPath(
            roundedRect: rimRect,
            cornerRadius: max(glassCornerRadius - 0.5, 0)
        ).cgPath

        let innerRect = bounds.insetBy(dx: 1.25, dy: 1.25)
        innerEdgeLayer.frame = bounds
        innerEdgeLayer.path = UIBezierPath(
            roundedRect: innerRect,
            cornerRadius: max(glassCornerRadius - 1.25, 0)
        ).cgPath
    }
}

extension UIView {
    /// Soft shadow that keeps white icons/labels readable on top of
    /// ultra-clear glass over bright film frames. On a button the
    /// shadow lands on its icon and title, not the whole button.
    func applyGlassContentShadow() {
        if let button = self as? UIButton {
            button.imageView?.applyGlassContentShadow()
            button.titleLabel?.applyGlassContentShadow()
            return
        }
        layer.shadowColor = UIColor.black.cgColor
        layer.shadowOpacity = 0.60
        layer.shadowRadius = 4.0
        layer.shadowOffset = CGSize(width: 0, height: 1)
        layer.masksToBounds = false
    }
}
