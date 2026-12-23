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

        outerRimLayer.colors = [
            UIColor.white.withAlphaComponent(0.75).cgColor,
            UIColor.white.withAlphaComponent(0.15).cgColor,
            UIColor.white.withAlphaComponent(0.45).cgColor
        ]
        outerRimLayer.startPoint = CGPoint(x: 0.5, y: 0)
        outerRimLayer.endPoint = CGPoint(x: 0.5, y: 1)
        outerMaskLayer.fillColor = UIColor.clear.cgColor
        outerMaskLayer.strokeColor = UIColor.black.cgColor
        outerMaskLayer.lineWidth = 1.0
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
        let outerRect = bounds.insetBy(dx: 0.5, dy: 0.5)
        outerMaskLayer.path = UIBezierPath(
            roundedRect: outerRect,
            cornerRadius: max(0, radius - 0.5)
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
            // Adaptive ultra-thin material: light over light pages,
            // dark over dark pages, so web content scrolls visibly
            // blurred under the bars instead of solid black. The
            // dynamic iOS 26 glass class is deliberately not used:
            // resolved at runtime without the iOS 26 SDK it renders
            // opaque black on device.
            blurView.effect = UIBlurEffect(
                style: .systemUltraThinMaterial
            )
            // Reduce the material's default frost so the bars read
            // clearer, while the rim + parent shadow keep the pill
            // boundary visible on white pages.
            blurView.alpha = 0.75
            tintOverlay.isHidden = false
            tintOverlay.backgroundColor =
                UIColor.white.withAlphaComponent(0.04)
        case .lowPowerScrim:
            // No live blur while video is playing or the device is
            // thermally/power constrained; the rim and shadow keep
            // the floating-glass read without extra GPU work.
            blurView.effect = nil
            blurView.alpha = 1.0
            tintOverlay.isHidden = false
            tintOverlay.backgroundColor = UIColor(
                red: 0.06, green: 0.07, blue: 0.09, alpha: 0.90
            )
        }
    }
}

