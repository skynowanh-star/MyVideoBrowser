import UIKit

/// One model drives both the new glass menu and the system menu on
/// iOS 16–25, so actions, selected state and nested choices stay aligned.
struct BrowserUtilityMenuItem {
    let title: String
    let subtitle: String?
    let image: UIImage?
    let state: UIMenuElement.State
    let children: [BrowserUtilityMenuItem]
    let action: () -> Void

    init(title: String, subtitle: String? = nil, image: UIImage? = nil,
         state: UIMenuElement.State = .off,
         children: [BrowserUtilityMenuItem] = [],
         action: @escaping () -> Void = {}) {
        self.title = title
        self.subtitle = subtitle
        self.image = image
        self.state = state
        self.children = children
        self.action = action
    }

    func systemElement() -> UIMenuElement {
        if !children.isEmpty {
            return UIMenu(title: title, subtitle: subtitle, image: image,
                          children: children.map { $0.systemElement() })
        }
        return UIAction(title: title, subtitle: subtitle, image: image,
                        state: state) { _ in action() }
    }
}

/// An anchored, scrollable utility menu — same real lens as the player.
/// The full-screen clear sibling catches outside taps without dimming
/// the web page (which would flatten the glass). Only the lens is live.
final class BrowserGlassMenuView: UIView {
    private let panel = UIView()
    private let backdrop = GlassBackdropView()
    private let scroll = UIScrollView()
    private let rows = UIStackView()
    private var preferredHeight: NSLayoutConstraint!
    private var pages: [(String, [BrowserUtilityMenuItem])] = []
    var onDismiss: (() -> Void)?

    init(items: [BrowserUtilityMenuItem], mode: GlassBackdropView.Mode) {
        super.init(frame: .zero)
        backgroundColor = .clear
        accessibilityViewIsModal = true

        let dismissArea = UIControl()
        dismissArea.translatesAutoresizingMaskIntoConstraints = false
        dismissArea.isAccessibilityElement = false
        dismissArea.addTarget(self, action: #selector(dismissTapped), for: .touchUpInside)
        addSubview(dismissArea)

        panel.translatesAutoresizingMaskIntoConstraints = false
        panel.backgroundColor = .clear
        addSubview(panel)

        backdrop.fixedCornerRadius = 26
        backdrop.prioritizesTextLegibility = true
        backdrop.mode = mode
        backdrop.translatesAutoresizingMaskIntoConstraints = false
        panel.addSubview(backdrop)

        scroll.translatesAutoresizingMaskIntoConstraints = false
        scroll.alwaysBounceVertical = false
        scroll.showsVerticalScrollIndicator = true
        scroll.contentInsetAdjustmentBehavior = .never
        panel.addSubview(scroll)
        rows.axis = .vertical
        rows.spacing = 2
        rows.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(rows)

        preferredHeight = panel.heightAnchor.constraint(equalToConstant: 480)
        preferredHeight.priority = .defaultHigh
        let preferredWidth = panel.widthAnchor.constraint(equalToConstant: 322)
        preferredWidth.priority = .defaultHigh
        NSLayoutConstraint.activate([
            dismissArea.leadingAnchor.constraint(equalTo: leadingAnchor),
            dismissArea.trailingAnchor.constraint(equalTo: trailingAnchor),
            dismissArea.topAnchor.constraint(equalTo: topAnchor),
            dismissArea.bottomAnchor.constraint(equalTo: bottomAnchor),
            panel.leadingAnchor.constraint(greaterThanOrEqualTo: safeAreaLayoutGuide.leadingAnchor, constant: 16),
            panel.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -16),
            panel.topAnchor.constraint(greaterThanOrEqualTo: safeAreaLayoutGuide.topAnchor, constant: 8),
            panel.heightAnchor.constraint(greaterThanOrEqualToConstant: 56),
            preferredWidth, preferredHeight,
            backdrop.leadingAnchor.constraint(equalTo: panel.leadingAnchor),
            backdrop.trailingAnchor.constraint(equalTo: panel.trailingAnchor),
            backdrop.topAnchor.constraint(equalTo: panel.topAnchor),
            backdrop.bottomAnchor.constraint(equalTo: panel.bottomAnchor),
            scroll.leadingAnchor.constraint(equalTo: panel.leadingAnchor, constant: 8),
            scroll.trailingAnchor.constraint(equalTo: panel.trailingAnchor, constant: -8),
            scroll.topAnchor.constraint(equalTo: panel.topAnchor, constant: 8),
            scroll.bottomAnchor.constraint(equalTo: panel.bottomAnchor, constant: -8),
            rows.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor),
            rows.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor),
            rows.leadingAnchor.constraint(equalTo: scroll.contentLayoutGuide.leadingAnchor),
            rows.trailingAnchor.constraint(equalTo: scroll.contentLayoutGuide.trailingAnchor),
            rows.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor)
        ])
        // Match the system menu’s visual order above the bottom bar.
        pages = [("Tiện ích", Array(items.reversed()))]
        renderPage()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    /// Set anchor after the overlay has entered the browser hierarchy.
    func anchor(above bar: UIView) {
        panel.bottomAnchor.constraint(equalTo: bar.topAnchor, constant: -8).isActive = true
        UIAccessibility.post(notification: .screenChanged, argument: panel)
    }

    /// Keep the automatically requested low-power/no-live-blur mode
    /// consistent even if battery/thermal status changes with menu open.
    func setMode(_ mode: GlassBackdropView.Mode) { backdrop.mode = mode }

    private func renderPage() {
        guard let (title, items) = pages.last else { return }
        rows.arrangedSubviews.forEach {
            rows.removeArrangedSubview($0)
            $0.removeFromSuperview()
        }

        // A clear title and 44-point close/back control stay available
        // without introducing a second native menu or another glass layer.
        let header = UIStackView()
        header.axis = .horizontal
        header.alignment = .center
        header.spacing = 8
        let label = UILabel()
        label.text = title
        label.font = .preferredFont(forTextStyle: .headline)
        label.adjustsFontForContentSizeCategory = true
        label.textColor = .white
        label.numberOfLines = 0
        label.accessibilityTraits = .header
        label.applyGlassContentShadow()
        let close = UIButton(type: .system)
        close.setImage(UIImage(systemName: pages.count > 1 ? "chevron.left" : "xmark"), for: .normal)
        close.tintColor = .white
        close.accessibilityLabel = pages.count > 1 ? "Quay lại" : "Đóng menu"
        close.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            if pages.count > 1 {
                pages.removeLast()
                renderPage()
            } else { onDismiss?() }
        }, for: .touchUpInside)
        close.widthAnchor.constraint(equalToConstant: 44).isActive = true
        close.heightAnchor.constraint(equalToConstant: 44).isActive = true
        close.applyGlassContentShadow()
        header.addArrangedSubview(label)
        header.addArrangedSubview(close)
        header.isLayoutMarginsRelativeArrangement = true
        header.layoutMargins = UIEdgeInsets(top: 0, left: 12, bottom: 0, right: 0)
        rows.addArrangedSubview(header)

        for item in items {
            let button = UIButton(type: .system)
            // A plain native button keeps press feedback and accessibility.
            var config = UIButton.Configuration.plain()
            config.title = item.children.isEmpty ? item.title : item.title + "  ›"
            config.subtitle = item.subtitle
            config.titleAlignment = .leading
            config.image = item.image ?? (item.state == .on ? UIImage(systemName: "checkmark") : nil)
            config.imagePlacement = .leading
            config.imagePadding = 12
            config.titlePadding = 3
            config.baseForegroundColor = .white
            config.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
                var attributes = incoming
                attributes.font = UIFontMetrics(forTextStyle: .body).scaledFont(
                    for: .systemFont(ofSize: 16, weight: .medium))
                return attributes
            }
            config.subtitleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
                var attributes = incoming
                attributes.font = UIFontMetrics(forTextStyle: .subheadline).scaledFont(
                    for: .systemFont(ofSize: 13, weight: .medium))
                attributes.foregroundColor = .white
                return attributes
            }
            config.contentInsets = NSDirectionalEdgeInsets(top: 7, leading: 12, bottom: 7, trailing: 12)
            config.titleLineBreakMode = .byWordWrapping
            config.subtitleLineBreakMode = .byWordWrapping
            button.configuration = config
            button.contentHorizontalAlignment = .leading
            button.heightAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true
            button.accessibilityLabel = item.title
            button.accessibilityValue = item.subtitle
            if item.state == .on {
                button.accessibilityTraits.insert(.selected)
                button.configuration?.image = UIImage(systemName: "checkmark.circle.fill")
            }
            button.layer.shadowColor = UIColor.black.cgColor
            button.layer.shadowOpacity = 0.60
            button.layer.shadowRadius = 2
            button.layer.shadowOffset = CGSize(width: 0, height: 1)
            button.addAction(UIAction { [weak self] _ in
                guard let self else { return }
                if !item.children.isEmpty {
                    pages.append((item.title, item.children))
                    renderPage()
                } else {
                    // Remove the overlay before an action presents a sheet
                    // or triggers navigation, as with the system UIMenu.
                    onDismiss?()
                    item.action()
                }
            }, for: .touchUpInside)
            rows.addArrangedSubview(button)
        }
        // Compact height for short submenus; larger menus scroll in
        // landscape or small windows. Required safe-area anchors win.
        preferredHeight.constant = CGFloat(64 + items.reduce(0) {
            $0 + ($1.subtitle == nil ? 48 : 66)
        })
        scroll.setContentOffset(.zero, animated: false)
    }

    @objc private func dismissTapped() { onDismiss?() }
    override func accessibilityPerformEscape() -> Bool {
        onDismiss?()
        return true
    }
}
