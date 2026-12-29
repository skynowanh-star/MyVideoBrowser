import UIKit

enum AddressBarPosition: String {
    case top
    case bottom

    static var current: AddressBarPosition {
        get {
            AddressBarPosition(
                rawValue: UserDefaults.standard.string(forKey: "pref_address_bar_pos") ?? ""
            ) ?? .top
        }
        set {
            UserDefaults.standard.set(newValue.rawValue, forKey: "pref_address_bar_pos")
        }
    }
}

/// iOS inset-grouped settings: appearance, viewing experience,
/// anti-blocking and privacy. Changes apply immediately.
final class BrowserSettingsViewController: UIViewController {

    var onAddressPositionChange: ((AddressBarPosition) -> Void)?
    var onApplyBypass: (() -> Void)?
    var onClearData: ((String, Date?) -> Void)?
    var onHuntFreeProxy: (() -> Void)?
    var onAdBlockChange: ((Bool) -> Void)?
    var onAdBlockLevelChange: (() -> Void)?
    var onForceDarkChange: ((Bool) -> Void)?
    var onDesktopChange: ((Bool) -> Void)?

    private let scrollView = UIScrollView()
    private let stack = UIStackView()

    private let themeSegment = UISegmentedControl(items: ["Tối", "Sáng", "Hệ thống"])
    private let positionSegment = UISegmentedControl(items: ["Mép trên", "Mép dưới"])
    private let forceDarkSwitch = UISwitch()
    private let adBlockSwitch = UISwitch()
    private let adLevelSegment = UISegmentedControl(items: ["Nhẹ", "Vừa", "Mạnh"])
    private let glassSlider = UISlider()
    private let glassValueLabel = UILabel()
    private let glassPreview = GlassBackdropView()
    private let glassPresetSegment = UISegmentedControl(
        items: ["Trong veo", "Cân bằng", "Đậm"])
    private let remoteListField = UITextField()
    private let desktopSwitch = UISwitch()
    private let faceIDLockSwitch = UISwitch()
    private let introSegment = UISegmentedControl(items: ["60s", "85s", "90s", "120s"])
    private let bypassSegment = UISegmentedControl(items: ["Tắt", "DPI", "Proxy Free", "Nhập tay"])
    private let autoFallbackSwitch = UISwitch()
    private let huntRow = UIControl()
    private let manualTypeSegment = UISegmentedControl(items: ["SOCKS5", "HTTP"])
    private let manualHostField = UITextField()
    private let manualPortField = UITextField()
    private let manualUserField = UITextField()
    private let manualPassField = UITextField()
    private let manualStack = UIStackView()
    private let saveManualButton = UIButton(type: .system)
    private let clearRow = UIControl()

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = ThemeManager.background
        title = "Cài đặt"
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            barButtonSystemItem: .close, target: self, action: #selector(closeTapped)
        )
        configureNavigationBarAppearance()

        scrollView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(scrollView)
        stack.axis = .vertical
        stack.spacing = 22
        stack.translatesAutoresizingMaskIntoConstraints = false
        scrollView.addSubview(stack)
        NSLayoutConstraint.activate([
            scrollView.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            scrollView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scrollView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            scrollView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            stack.topAnchor.constraint(
                equalTo: scrollView.contentLayoutGuide.topAnchor, constant: 18
            ),
            stack.leadingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 16
            ),
            stack.trailingAnchor.constraint(
                equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16
            ),
            stack.bottomAnchor.constraint(
                equalTo: scrollView.contentLayoutGuide.bottomAnchor, constant: -28
            )
        ])

        buildAppearanceCard()
        buildExperienceCard()
        buildBypassCard()
        buildPrivacyCard()
        refreshFromPreferences()
    }

    override func traitCollectionDidChange(_ previousTraitCollection: UITraitCollection?) {
        super.traitCollectionDidChange(previousTraitCollection)
        view.backgroundColor = ThemeManager.background
        configureNavigationBarAppearance()
        refreshCardBorders(in: view)
    }

    private func configureNavigationBarAppearance() {
        let appearance = UINavigationBarAppearance()
        appearance.configureWithOpaqueBackground()
        appearance.backgroundColor = ThemeManager.background
        appearance.titleTextAttributes = [
            .foregroundColor: ThemeManager.primaryText
        ]
        navigationController?.navigationBar.standardAppearance = appearance
        navigationController?.navigationBar.scrollEdgeAppearance = appearance
        navigationController?.navigationBar.compactAppearance = appearance
    }

    private func refreshCardBorders(in root: UIView) {
        if root.layer.cornerRadius == 16, root.layer.borderWidth == 0.5 {
            root.layer.borderColor = ThemeManager.cardBorder.cgColor
        }
        root.subviews.forEach { refreshCardBorders(in: $0) }
    }

    // MARK: - Cards

    private func buildAppearanceCard() {
        styleSegment(themeSegment)
        themeSegment.addTarget(self, action: #selector(themeChanged), for: .valueChanged)
        styleSegment(positionSegment)
        positionSegment.addTarget(self, action: #selector(positionChanged), for: .valueChanged)
        forceDarkSwitch.onTintColor = ThemeManager.accent
        forceDarkSwitch.addTarget(self, action: #selector(forceDarkChanged), for: .valueChanged)
        addCard(title: "GIAO DIỆN", rows: [
            makeStackedRow(
                icon: "paintbrush.fill",
                color: ThemeManager.accent,
                label: "Chế độ hiển thị",
                control: themeSegment
            ),
            makeRow(
                icon: "rectangle.topthird.inset.filled",
                color: UIColor(red: 59 / 255, green: 130 / 255, blue: 246 / 255, alpha: 1),
                label: "Thanh địa chỉ",
                control: positionSegment
            ),
            makeGlassRow(),
            makeRow(
                icon: "moon.fill",
                color: UIColor(red: 99 / 255, green: 102 / 255, blue: 241 / 255, alpha: 1),
                label: "Ép nền tối cho web",
                control: forceDarkSwitch
            )
        ])
    }

    private func buildExperienceCard() {
        adBlockSwitch.onTintColor = ThemeManager.accent
        adBlockSwitch.addTarget(self, action: #selector(adBlockChanged), for: .valueChanged)
        styleSegment(adLevelSegment)
        adLevelSegment.addTarget(
            self, action: #selector(adLevelChanged), for: .valueChanged)
        styleSegment(introSegment)
        introSegment.addTarget(self, action: #selector(introChanged), for: .valueChanged)
        desktopSwitch.onTintColor = ThemeManager.accent
        desktopSwitch.addTarget(self, action: #selector(desktopChanged), for: .valueChanged)
        addCard(title: "TRẢI NGHIỆM XEM", rows: [
            makeRow(
                icon: "hand.raised.fill",
                color: UIColor(red: 168 / 255, green: 85 / 255, blue: 247 / 255, alpha: 1),
                label: "Chặn quảng cáo & Pop-up",
                control: adBlockSwitch
            ),
            makeStackedRow(
                icon: "slider.horizontal.3",
                color: UIColor(red: 168 / 255, green: 85 / 255, blue: 247 / 255, alpha: 1),
                label: "Mức chặn quảng cáo",
                control: adLevelSegment
            ),
            makeRemoteListRow(),
            makeRow(
                icon: "forward.end.fill",
                color: UIColor(red: 34 / 255, green: 197 / 255, blue: 94 / 255, alpha: 1),
                label: "Nhảy Intro",
                control: introSegment
            ),
            makeRow(
                icon: "desktopcomputer",
                color: UIColor(red: 20 / 255, green: 184 / 255, blue: 166 / 255, alpha: 1),
                label: "Chế độ Máy tính",
                control: desktopSwitch
            )
        ])
    }

    private func makeGlassRow() -> UIView {
        styleSegment(glassPresetSegment)
        glassPresetSegment.addTarget(
            self, action: #selector(glassPresetChanged), for: .valueChanged)
        glassSlider.minimumValue = 10
        glassSlider.maximumValue = 100
        glassSlider.value = Float(GlassTransparency.value)
        glassSlider.accessibilityLabel = "Độ xuyên thấu kính"
        glassSlider.accessibilityValue = "\(Int(GlassTransparency.value.rounded())) phần trăm"
        glassSlider.addTarget(
            self, action: #selector(glassSliderChanged), for: .valueChanged)
        glassValueLabel.font = .systemFont(ofSize: 13, weight: .semibold)
        glassValueLabel.textColor = ThemeManager.secondaryText
        glassValueLabel.text = "\(Int(GlassTransparency.value))%"

        let container = UIView()
        let header = makeRowContent(
            icon: "sparkles",
            color: UIColor(red: 56 / 255, green: 189 / 255, blue: 248 / 255, alpha: 1),
            labelView: rowLabel("Độ xuyên thấu kính"),
            control: glassValueLabel)
        // Live preview pill over a colourful strip so the rim and
        // core transparency read like they do over web posters.
        let strip = UIView()
        strip.layer.cornerRadius = 14
        strip.clipsToBounds = true
        let gradient = CAGradientLayer()
        gradient.colors = [
            UIColor(red: 0.15, green: 0.25, blue: 0.55, alpha: 1).cgColor,
            UIColor(red: 0.85, green: 0.35, blue: 0.45, alpha: 1).cgColor,
            UIColor(red: 0.95, green: 0.75, blue: 0.35, alpha: 1).cgColor
        ]
        gradient.startPoint = CGPoint(x: 0, y: 0.5)
        gradient.endPoint = CGPoint(x: 1, y: 0.5)
        strip.layer.addSublayer(gradient)
        strip.tag = 902
        let previewLabel = UILabel()
        previewLabel.text = "KinoX  •••"
        previewLabel.textColor = .white
        previewLabel.font = .systemFont(ofSize: 14, weight: .semibold)
        previewLabel.layer.shadowColor = UIColor.black.cgColor
        previewLabel.layer.shadowOpacity = 0.45
        previewLabel.layer.shadowRadius = 4
        previewLabel.layer.shadowOffset = CGSize(width: 0, height: 1)
        for view in [header, strip, glassPreview, previewLabel,
                     glassSlider, glassPresetSegment] {
            view.translatesAutoresizingMaskIntoConstraints = false
            container.addSubview(view)
        }
        NSLayoutConstraint.activate([
            header.topAnchor.constraint(equalTo: container.topAnchor),
            header.leadingAnchor.constraint(equalTo: container.leadingAnchor),
            header.trailingAnchor.constraint(equalTo: container.trailingAnchor),
            strip.topAnchor.constraint(equalTo: header.bottomAnchor, constant: 2),
            strip.leadingAnchor.constraint(
                equalTo: container.leadingAnchor, constant: 14),
            strip.trailingAnchor.constraint(
                equalTo: container.trailingAnchor, constant: -14),
            strip.heightAnchor.constraint(equalToConstant: 64),
            glassPreview.centerYAnchor.constraint(equalTo: strip.centerYAnchor),
            glassPreview.leadingAnchor.constraint(
                equalTo: strip.leadingAnchor, constant: 16),
            glassPreview.trailingAnchor.constraint(
                equalTo: strip.trailingAnchor, constant: -16),
            glassPreview.heightAnchor.constraint(equalToConstant: 44),
            previewLabel.centerXAnchor.constraint(
                equalTo: glassPreview.centerXAnchor),
            previewLabel.centerYAnchor.constraint(
                equalTo: glassPreview.centerYAnchor),
            glassSlider.topAnchor.constraint(equalTo: strip.bottomAnchor, constant: 8),
            glassSlider.leadingAnchor.constraint(
                equalTo: container.leadingAnchor, constant: 14),
            glassSlider.trailingAnchor.constraint(
                equalTo: container.trailingAnchor, constant: -14),
            glassPresetSegment.topAnchor.constraint(
                equalTo: glassSlider.bottomAnchor, constant: 8),
            glassPresetSegment.leadingAnchor.constraint(
                equalTo: container.leadingAnchor, constant: 14),
            glassPresetSegment.trailingAnchor.constraint(
                equalTo: container.trailingAnchor, constant: -14),
            glassPresetSegment.bottomAnchor.constraint(
                equalTo: container.bottomAnchor, constant: -12)
        ])
        return container
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        if let strip = view.viewWithTag(902),
           let gradient = strip.layer.sublayers?.first {
            gradient.frame = strip.bounds
        }
    }

    @objc private func glassSliderChanged() {
        let value = Double(glassSlider.value.rounded())
        GlassTransparency.value = value
        glassValueLabel.text = "\(Int(value))%"
        glassSlider.accessibilityValue = "\(Int(value)) phần trăm"
        glassPresetSegment.selectedSegmentIndex = -1
    }

    @objc private func glassPresetChanged() {
        let presets: [Double] = [92, 68, 35]
        let index = max(0, min(glassPresetSegment.selectedSegmentIndex, 2))
        GlassTransparency.value = presets[index]
        glassSlider.value = Float(presets[index])
        glassValueLabel.text = "\(Int(presets[index]))%"
        glassSlider.accessibilityValue = "\(Int(presets[index])) phần trăm"
        haptic()
    }

    private func makeRemoteListRow() -> UIView {
        styleField(remoteListField,
                   placeholder: "URL danh sách chặn (để trống = mặc định)")
        remoteListField.keyboardType = .URL
        remoteListField.returnKeyType = .done
        remoteListField.addTarget(
            self, action: #selector(remoteListChanged),
            for: .editingDidEndOnExit)
        return makeStackedRow(
            icon: "list.bullet.rectangle",
            color: UIColor(red: 168 / 255, green: 85 / 255, blue: 247 / 255, alpha: 1),
            label: "Danh sách chặn từ xa",
            control: remoteListField)
    }

    @objc private func remoteListChanged() {
        AdBlockManager.shared.remoteListURL =
            remoteListField.text?.trimmingCharacters(in: .whitespaces) ?? ""
        view.endEditing(true)
        haptic()
    }

    private func buildBypassCard() {
        styleSegment(bypassSegment)
        bypassSegment.addTarget(self, action: #selector(bypassModeChanged), for: .valueChanged)
        autoFallbackSwitch.onTintColor = ThemeManager.accent
        autoFallbackSwitch.addTarget(
            self, action: #selector(autoFallbackChanged), for: .valueChanged
        )

        let huntLabel = rowLabel("Đổi Proxy Free khác")
        huntLabel.textColor = ThemeManager.accent
        huntRow.addTarget(self, action: #selector(huntTapped), for: .touchUpInside)
        let huntContent = makeRowContent(
            icon: "arrow.triangle.2.circlepath",
            color: ThemeManager.accent,
            labelView: huntLabel,
            control: nil
        )
        huntContent.isUserInteractionEnabled = false
        huntContent.translatesAutoresizingMaskIntoConstraints = false
        huntRow.addSubview(huntContent)
        NSLayoutConstraint.activate([
            huntContent.topAnchor.constraint(equalTo: huntRow.topAnchor),
            huntContent.leadingAnchor.constraint(equalTo: huntRow.leadingAnchor),
            huntContent.trailingAnchor.constraint(equalTo: huntRow.trailingAnchor),
            huntContent.bottomAnchor.constraint(equalTo: huntRow.bottomAnchor)
        ])

        manualStack.axis = .vertical
        manualStack.spacing = 10
        styleSegment(manualTypeSegment)
        manualStack.addArrangedSubview(manualTypeSegment)
        styleField(manualHostField, placeholder: "Host (vd: 1.2.3.4)")
        manualPortField.keyboardType = .numberPad
        styleField(manualPortField, placeholder: "Port (vd: 1080)")
        styleField(manualUserField, placeholder: "Username (không bắt buộc)")
        manualPassField.isSecureTextEntry = true
        styleField(manualPassField, placeholder: "Password (không bắt buộc)")
        manualStack.addArrangedSubview(manualHostField)
        manualStack.addArrangedSubview(manualPortField)
        manualStack.addArrangedSubview(manualUserField)
        manualStack.addArrangedSubview(manualPassField)
        saveManualButton.setTitle("Lưu & kết nối", for: .normal)
        saveManualButton.setTitleColor(ThemeManager.accent, for: .normal)
        saveManualButton.titleLabel?.font = .systemFont(ofSize: 15, weight: .semibold)
        saveManualButton.addTarget(self, action: #selector(applyTapped), for: .touchUpInside)
        manualStack.addArrangedSubview(saveManualButton)

        var rows: [UIView] = [
            makeStackedRow(
                icon: "shield.lefthalf.filled",
                color: UIColor(red: 245 / 255, green: 158 / 255, blue: 11 / 255, alpha: 1),
                label: "Chế độ",
                control: bypassSegment
            ),
            makeRow(
                icon: "arrow.triangle.2.circlepath",
                color: ThemeManager.accent,
                label: "Tự săn Proxy khi DPI lỗi",
                control: autoFallbackSwitch
            ),
            huntRow
        ]
        let manualContainer = UIView()
        manualStack.translatesAutoresizingMaskIntoConstraints = false
        manualContainer.addSubview(manualStack)
        NSLayoutConstraint.activate([
            manualStack.topAnchor.constraint(equalTo: manualContainer.topAnchor, constant: 10),
            manualStack.leadingAnchor.constraint(
                equalTo: manualContainer.leadingAnchor, constant: 14
            ),
            manualStack.trailingAnchor.constraint(
                equalTo: manualContainer.trailingAnchor, constant: -14
            ),
            manualStack.bottomAnchor.constraint(
                equalTo: manualContainer.bottomAnchor, constant: -12
            )
        ])
        rows.append(manualContainer)
        if #unavailable(iOS 17.0) {
            let note = UILabel()
            note.text = "Tính năng vượt chặn yêu cầu iOS 17+"
            note.textColor = ThemeManager.secondaryText
            note.font = .systemFont(ofSize: 12)
            note.numberOfLines = 0
            let noteContainer = UIView()
            note.translatesAutoresizingMaskIntoConstraints = false
            noteContainer.addSubview(note)
            NSLayoutConstraint.activate([
                note.topAnchor.constraint(equalTo: noteContainer.topAnchor, constant: 8),
                note.leadingAnchor.constraint(equalTo: noteContainer.leadingAnchor, constant: 14),
                note.trailingAnchor.constraint(equalTo: noteContainer.trailingAnchor, constant: -14),
                note.bottomAnchor.constraint(equalTo: noteContainer.bottomAnchor, constant: -10)
            ])
            rows.append(noteContainer)
        }
        addCard(title: "VƯỢT CHẶN MẠNG (iOS 17+)", rows: rows)
        // Keep references for visibility toggling.
        manualContainer.tag = 901
    }

    private func buildPrivacyCard() {
        let label = rowLabel("Xóa lịch sử & dữ liệu web")
        label.textColor = UIColor(
            red: 255 / 255, green: 69 / 255, blue: 58 / 255, alpha: 1
        )
        let chevron = UIImageView(image: UIImage(systemName: "chevron.right"))
        chevron.tintColor = ThemeManager.secondaryText
        chevron.contentMode = .scaleAspectFit
        chevron.translatesAutoresizingMaskIntoConstraints = false
        chevron.widthAnchor.constraint(equalToConstant: 12).isActive = true
        chevron.heightAnchor.constraint(equalToConstant: 16).isActive = true
        clearRow.addTarget(self, action: #selector(clearTapped), for: .touchUpInside)
        let content = makeRowContent(
            icon: "trash.fill",
            color: UIColor(red: 255 / 255, green: 69 / 255, blue: 58 / 255, alpha: 1),
            labelView: label,
            control: chevron
        )
        content.isUserInteractionEnabled = false
        content.translatesAutoresizingMaskIntoConstraints = false
        clearRow.addSubview(content)
        NSLayoutConstraint.activate([
            content.topAnchor.constraint(equalTo: clearRow.topAnchor),
            content.leadingAnchor.constraint(equalTo: clearRow.leadingAnchor),
            content.trailingAnchor.constraint(equalTo: clearRow.trailingAnchor),
            content.bottomAnchor.constraint(equalTo: clearRow.bottomAnchor)
        ])
        faceIDLockSwitch.onTintColor = ThemeManager.accent
        faceIDLockSwitch.addTarget(self, action: #selector(faceIDLockChanged), for: .valueChanged)
        addCard(title: "QUYỀN RIÊNG TƯ & DỮ LIỆU", rows: [
            makeRow(
                icon: "faceid",
                color: UIColor(red: 16 / 255, green: 185 / 255, blue: 129 / 255, alpha: 1),
                label: "Khóa Face ID",
                control: faceIDLockSwitch
            ),
            clearRow
        ])
    }

    // MARK: - Row / card builders

    private func addCard(title: String, rows: [UIView]) {
        let header = UILabel()
        header.text = title
        header.textColor = ThemeManager.secondaryText
        header.font = .systemFont(ofSize: 12, weight: .semibold)
        stack.addArrangedSubview(header)
        stack.setCustomSpacing(8, after: header)

        let card = UIView()
        card.backgroundColor = ThemeManager.cardSurface
        card.layer.cornerRadius = 16
        card.layer.borderWidth = 0.5
        card.layer.borderColor = ThemeManager.cardBorder.cgColor
        card.clipsToBounds = true

        let cardStack = UIStackView()
        cardStack.axis = .vertical
        cardStack.translatesAutoresizingMaskIntoConstraints = false
        card.addSubview(cardStack)
        NSLayoutConstraint.activate([
            cardStack.topAnchor.constraint(equalTo: card.topAnchor),
            cardStack.leadingAnchor.constraint(equalTo: card.leadingAnchor),
            cardStack.trailingAnchor.constraint(equalTo: card.trailingAnchor),
            cardStack.bottomAnchor.constraint(equalTo: card.bottomAnchor)
        ])
        for (index, row) in rows.enumerated() {
            if index > 0 {
                let hairline = UIView()
                hairline.backgroundColor = ThemeManager.separator
                hairline.translatesAutoresizingMaskIntoConstraints = false
                hairline.heightAnchor.constraint(equalToConstant: 0.5).isActive = true
                let inset = UIView()
                inset.addSubview(hairline)
                NSLayoutConstraint.activate([
                    hairline.leadingAnchor.constraint(
                        equalTo: inset.leadingAnchor, constant: 56
                    ),
                    hairline.trailingAnchor.constraint(equalTo: inset.trailingAnchor),
                    hairline.topAnchor.constraint(equalTo: inset.topAnchor),
                    hairline.bottomAnchor.constraint(equalTo: inset.bottomAnchor)
                ])
                cardStack.addArrangedSubview(inset)
            }
            cardStack.addArrangedSubview(row)
        }
        stack.addArrangedSubview(card)
    }

    private func rowLabel(_ text: String) -> UILabel {
        let label = UILabel()
        label.text = text
        label.textColor = ThemeManager.primaryText
        label.font = .systemFont(ofSize: 15)
        label.numberOfLines = 1
        label.lineBreakMode = .byTruncatingTail
        label.setContentHuggingPriority(.defaultLow, for: .horizontal)
        label.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        return label
    }

    private func makeRow(
        icon: String,
        color: UIColor,
        label: String,
        control: UIView?
    ) -> UIView {
        makeRowContent(icon: icon, color: color, labelView: rowLabel(label), control: control)
    }

    private func makeStackedRow(
        icon: String,
        color: UIColor,
        label: String,
        control: UIView
    ) -> UIView {
        let container = UIView()
        let headerRow = makeRowContent(
            icon: icon,
            color: color,
            labelView: rowLabel(label),
            control: nil
        )
        headerRow.translatesAutoresizingMaskIntoConstraints = false
        control.translatesAutoresizingMaskIntoConstraints = false
        container.addSubview(headerRow)
        container.addSubview(control)
        NSLayoutConstraint.activate([
            headerRow.topAnchor.constraint(equalTo: container.topAnchor),
            headerRow.leadingAnchor.constraint(equalTo: container.leadingAnchor),
            headerRow.trailingAnchor.constraint(equalTo: container.trailingAnchor),
            control.topAnchor.constraint(equalTo: headerRow.bottomAnchor, constant: 4),
            control.leadingAnchor.constraint(equalTo: container.leadingAnchor, constant: 14),
            control.trailingAnchor.constraint(equalTo: container.trailingAnchor, constant: -14),
            control.bottomAnchor.constraint(equalTo: container.bottomAnchor, constant: -12)
        ])
        return container
    }

    private func makeRowContent(
        icon: String,
        color: UIColor,
        labelView: UILabel,
        control: UIView?
    ) -> UIView {
        let row = UIView()
        let iconBox = UIView()
        iconBox.backgroundColor = color.withAlphaComponent(0.18)
        iconBox.layer.cornerRadius = 7
        iconBox.translatesAutoresizingMaskIntoConstraints = false
        let iconView = UIImageView(
            image: UIImage(
                systemName: icon,
                withConfiguration: UIImage.SymbolConfiguration(
                    pointSize: 14, weight: .semibold
                )
            )
        )
        iconView.tintColor = color
        iconView.contentMode = .scaleAspectFit
        iconView.translatesAutoresizingMaskIntoConstraints = false
        iconBox.addSubview(iconView)

        labelView.translatesAutoresizingMaskIntoConstraints = false
        row.addSubview(iconBox)
        row.addSubview(labelView)
        var constraints = [
            row.heightAnchor.constraint(greaterThanOrEqualToConstant: 50),
            iconBox.leadingAnchor.constraint(equalTo: row.leadingAnchor, constant: 14),
            iconBox.centerYAnchor.constraint(equalTo: row.centerYAnchor),
            iconBox.widthAnchor.constraint(equalToConstant: 28),
            iconBox.heightAnchor.constraint(equalToConstant: 28),
            iconView.centerXAnchor.constraint(equalTo: iconBox.centerXAnchor),
            iconView.centerYAnchor.constraint(equalTo: iconBox.centerYAnchor),
            labelView.leadingAnchor.constraint(equalTo: iconBox.trailingAnchor, constant: 12),
            labelView.centerYAnchor.constraint(equalTo: row.centerYAnchor)
        ]
        if let control {
            control.translatesAutoresizingMaskIntoConstraints = false
            row.addSubview(control)
            constraints += [
                control.leadingAnchor.constraint(
                    greaterThanOrEqualTo: labelView.trailingAnchor, constant: 10
                ),
                control.trailingAnchor.constraint(equalTo: row.trailingAnchor, constant: -14),
                control.centerYAnchor.constraint(equalTo: row.centerYAnchor)
            ]
        } else {
            constraints.append(
                labelView.trailingAnchor.constraint(
                    lessThanOrEqualTo: row.trailingAnchor, constant: -14
                )
            )
        }
        NSLayoutConstraint.activate(constraints)
        return row
    }

    private func styleSegment(_ segment: UISegmentedControl) {
        segment.selectedSegmentTintColor = UIColor { trait in
            trait.userInterfaceStyle == .dark
                ? UIColor.white.withAlphaComponent(0.22)
                : UIColor.white
        }
        segment.setTitleTextAttributes(
            [.foregroundColor: ThemeManager.secondaryText], for: .normal
        )
        segment.setTitleTextAttributes(
            [.foregroundColor: ThemeManager.primaryText], for: .selected
        )
        segment.backgroundColor = ThemeManager.pillSurface
        segment.heightAnchor.constraint(equalToConstant: 32).isActive = true
    }

    private func styleField(_ field: UITextField, placeholder: String) {
        field.borderStyle = .none
        field.backgroundColor = ThemeManager.pillSurface
        field.layer.cornerRadius = 10
        field.textColor = ThemeManager.primaryText
        field.tintColor = ThemeManager.accent
        field.attributedPlaceholder = NSAttributedString(
            string: placeholder,
            attributes: [.foregroundColor: ThemeManager.secondaryText]
        )
        field.autocapitalizationType = .none
        field.autocorrectionType = .no
        field.leftView = UIView(frame: CGRect(x: 0, y: 0, width: 12, height: 1))
        field.leftViewMode = .always
        field.heightAnchor.constraint(equalToConstant: 42).isActive = true
    }

    // MARK: - State

    private func refreshFromPreferences() {
        themeSegment.selectedSegmentIndex =
            AppTheme.allCases.firstIndex(of: ThemeManager.shared.theme) ?? 0
        positionSegment.selectedSegmentIndex = AddressBarPosition.current == .top ? 0 : 1
        forceDarkSwitch.isOn = UserDefaults.standard.bool(forKey: "pref_force_dark_web")
        adBlockSwitch.isOn = AdBlockManager.shared.isEnabled
        adLevelSegment.selectedSegmentIndex =
            max(0, AdBlockManager.shared.globalLevel.rank - 1)
        adLevelSegment.isEnabled = adBlockSwitch.isOn
        remoteListField.text = AdBlockManager.shared.remoteListURL
        glassSlider.value = Float(GlassTransparency.value)
        glassValueLabel.text = "\(Int(GlassTransparency.value.rounded()))%"
        glassSlider.accessibilityValue = "\(Int(GlassTransparency.value.rounded())) phần trăm"
        desktopSwitch.isOn = UserDefaults.standard.bool(forKey: "pref_desktop_site")
        faceIDLockSwitch.isOn = AppLockManager.shared.isEnabled
        let introOptions = [60, 85, 90, 120]
        introSegment.selectedSegmentIndex =
            introOptions.firstIndex(of: PlayerPreferences.shared.introSkipSeconds) ?? 2
        let manager = BypassManager.shared
        bypassSegment.selectedSegmentIndex = BypassMode.allCases.firstIndex(of: manager.mode) ?? 0
        autoFallbackSwitch.isOn = manager.autoFallbackToProxy
        manualTypeSegment.selectedSegmentIndex =
            ManualProxyType.allCases.firstIndex(of: manager.manualProxyType) ?? 0
        manualHostField.text = manager.manualProxyHost
        manualPortField.text = manager.manualProxyPort > 0 ? String(manager.manualProxyPort) : ""
        manualUserField.text = manager.manualProxyUsername
        manualPassField.text = manager.manualProxyPassword
        updateBypassVisibility()
    }

    private func updateBypassVisibility() {
        let mode = BypassMode.allCases[max(0, bypassSegment.selectedSegmentIndex)]
        huntRow.isHidden = mode != .autoProxy
        view.viewWithTag(901)?.isHidden = mode != .manualProxy
    }

    private func haptic() {
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
    }

    // MARK: - Actions

    @objc private func closeTapped() {
        dismiss(animated: true)
    }

    @objc private func themeChanged() {
        let theme = AppTheme.allCases[max(0, themeSegment.selectedSegmentIndex)]
        ThemeManager.shared.theme = theme
        haptic()
    }

    @objc private func positionChanged() {
        let position: AddressBarPosition = positionSegment.selectedSegmentIndex == 0 ? .top : .bottom
        AddressBarPosition.current = position
        onAddressPositionChange?(position)
        haptic()
    }

    @objc private func adBlockChanged() {
        adLevelSegment.isEnabled = adBlockSwitch.isOn
        onAdBlockChange?(adBlockSwitch.isOn)
        haptic()
    }

    @objc private func adLevelChanged() {
        let levels: [AdBlockLevel] = [.light, .medium, .strict]
        let index = max(0, min(adLevelSegment.selectedSegmentIndex, 2))
        AdBlockManager.shared.globalLevel = levels[index]
        onAdBlockLevelChange?()
        haptic()
    }

    @objc private func forceDarkChanged() {
        UserDefaults.standard.set(forceDarkSwitch.isOn, forKey: "pref_force_dark_web")
        onForceDarkChange?(forceDarkSwitch.isOn)
        haptic()
    }

    @objc private func desktopChanged() {
        UserDefaults.standard.set(desktopSwitch.isOn, forKey: "pref_desktop_site")
        onDesktopChange?(desktopSwitch.isOn)
        haptic()
    }

    @objc private func faceIDLockChanged() {
        // Toggling the lock either way requires proving ownership first;
        // the preference is only written after a successful authenticate,
        // otherwise the switch reverts to the stored state.
        let target = faceIDLockSwitch.isOn
        faceIDLockSwitch.isEnabled = false
        AppLockManager.shared.authenticate { [weak self] success in
            DispatchQueue.main.async {
                guard let self else { return }
                self.faceIDLockSwitch.isEnabled = true
                if success {
                    UserDefaults.standard.set(target, forKey: "pref_face_id_lock")
                    self.haptic()
                } else {
                    self.faceIDLockSwitch.setOn(!target, animated: true)
                }
            }
        }
    }

    @objc private func introChanged() {
        let introOptions = [60, 85, 90, 120]
        let index = max(0, min(introSegment.selectedSegmentIndex, introOptions.count - 1))
        PlayerPreferences.shared.introSkipSeconds = introOptions[index]
        haptic()
    }

    @objc private func bypassModeChanged() {
        updateBypassVisibility()
        haptic()
        // Immediate apply for non-manual modes; manual waits for
        // "Lưu & kết nối" so half-typed hosts are not applied.
        let mode = BypassMode.allCases[max(0, bypassSegment.selectedSegmentIndex)]
        if mode != .manualProxy {
            saveBypassSettings()
            onApplyBypass?()
        }
    }

    @objc private func autoFallbackChanged() {
        BypassManager.shared.autoFallbackToProxy = autoFallbackSwitch.isOn
        haptic()
    }

    @objc private func huntTapped() {
        haptic()
        onHuntFreeProxy?()
    }

    private func saveBypassSettings() {
        let manager = BypassManager.shared
        manager.mode = BypassMode.allCases[max(0, bypassSegment.selectedSegmentIndex)]
        manager.autoFallbackToProxy = autoFallbackSwitch.isOn
        manager.manualProxyType =
            ManualProxyType.allCases[max(0, manualTypeSegment.selectedSegmentIndex)]
        manager.manualProxyHost = manualHostField.text?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        manager.manualProxyPort = Int(manualPortField.text ?? "") ?? 0
        manager.manualProxyUsername = manualUserField.text ?? ""
        manager.manualProxyPassword = manualPassField.text ?? ""
    }

    @objc private func applyTapped() {
        saveBypassSettings()
        view.endEditing(true)
        haptic()
        onApplyBypass?()
    }

    @objc private func clearTapped() {
        let sheet = UIAlertController(
            title: "Xóa lịch sử & dữ liệu web",
            message: "Chọn khoảng thời gian cần xóa",
            preferredStyle: .actionSheet
        )
        let now = Date()
        let options: [(String, Date?)] = [
            ("30 phút qua", now.addingTimeInterval(-30 * 60)),
            ("1 ngày qua", now.addingTimeInterval(-24 * 3600)),
            ("7 ngày qua", now.addingTimeInterval(-7 * 24 * 3600)),
            ("30 ngày qua", now.addingTimeInterval(-30 * 24 * 3600)),
            ("Toàn bộ", nil)
        ]
        for (label, since) in options {
            sheet.addAction(UIAlertAction(
                title: label,
                style: since == nil ? .destructive : .default
            ) { [weak self] _ in
                self?.onClearData?(label, since)
            })
        }
        sheet.addAction(UIAlertAction(title: "Hủy", style: .cancel))
        if let popover = sheet.popoverPresentationController {
            popover.sourceView = clearRow
            popover.sourceRect = clearRow.bounds
        }
        present(sheet, animated: true)
    }
}
