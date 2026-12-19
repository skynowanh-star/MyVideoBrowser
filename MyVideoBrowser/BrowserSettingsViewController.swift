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

/// Dark glass settings sheet: address bar position, anti-blocking
/// (DPI / free proxy / manual proxy) and privacy data clearing.
/// All side effects are delegated back to the browser via closures.
final class BrowserSettingsViewController: UIViewController {

    var onAddressPositionChange: ((AddressBarPosition) -> Void)?
    /// Called after bypass settings were saved; browser applies + reloads.
    var onApplyBypass: (() -> Void)?
    /// (label, since) — since nil means clear everything.
    var onClearData: ((String, Date?) -> Void)?
    /// Hunt a different free proxy; browser owns the async work.
    var onHuntFreeProxy: (() -> Void)?
    /// Ad-block toggle changed; browser applies rules + reloads.
    var onAdBlockChange: ((Bool) -> Void)?

    private let accentCyan = UIColor(red: 56 / 255, green: 189 / 255, blue: 248 / 255, alpha: 1)
    private let dangerRed = UIColor(red: 239 / 255, green: 68 / 255, blue: 68 / 255, alpha: 1)

    private let scrollView = UIScrollView()
    private let stack = UIStackView()

    private let positionSegment = UISegmentedControl(items: ["Mép trên", "Mép dưới"])
    private let bypassSegment = UISegmentedControl(items: ["Tắt", "DPI", "Proxy Free", "Nhập tay"])
    private let autoFallbackSwitch = UISwitch()
    private let huntButton = UIButton(type: .system)
    private let manualTypeSegment = UISegmentedControl(items: ["SOCKS5", "HTTP"])
    private let manualHostField = UITextField()
    private let manualPortField = UITextField()
    private let manualUserField = UITextField()
    private let manualPassField = UITextField()
    private let manualStack = UIStackView()
    private let applyButton = UIButton(type: .system)
    private let clearButton = UIButton(type: .system)
    private let adBlockSwitch = UISwitch()
    private let introSegment = UISegmentedControl(items: ["60s", "85s", "90s", "120s"])

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor(red: 11 / 255, green: 15 / 255, blue: 23 / 255, alpha: 1)
        title = "Cài đặt"
        navigationController?.navigationBar.titleTextAttributes = [.foregroundColor: UIColor.white]
        navigationController?.navigationBar.tintColor = .white
        navigationItem.leftBarButtonItem = UIBarButtonItem(
            barButtonSystemItem: .close, target: self, action: #selector(closeTapped)
        )

        scrollView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(scrollView)
        stack.axis = .vertical
        stack.spacing = 14
        stack.translatesAutoresizingMaskIntoConstraints = false
        scrollView.addSubview(stack)
        NSLayoutConstraint.activate([
            scrollView.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            scrollView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scrollView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            scrollView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            stack.topAnchor.constraint(equalTo: scrollView.contentLayoutGuide.topAnchor, constant: 18),
            stack.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 18),
            stack.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -18),
            stack.bottomAnchor.constraint(equalTo: scrollView.contentLayoutGuide.bottomAnchor, constant: -28)
        ])

        buildPositionSection()
        buildPlayerSection()
        buildBypassSection()
        buildPrivacySection()
        refreshFromPreferences()
    }

    // MARK: - Sections

    private func buildPositionSection() {
        stack.addArrangedSubview(sectionLabel("Vị trí thanh địa chỉ"))
        styleSegment(positionSegment)
        positionSegment.addTarget(self, action: #selector(positionChanged), for: .valueChanged)
        stack.addArrangedSubview(positionSegment)
    }

    private func buildPlayerSection() {
        stack.addArrangedSubview(sectionLabel("Trình phát & Quảng cáo"))
        let adBlockRow = UIStackView()
        adBlockRow.axis = .horizontal
        adBlockRow.alignment = .center
        adBlockRow.spacing = 10
        let adBlockLabel = bodyLabel("Chặn quảng cáo & Pop-up")
        adBlockLabel.setContentHuggingPriority(.defaultLow, for: .horizontal)
        adBlockSwitch.onTintColor = accentCyan
        adBlockSwitch.addTarget(self, action: #selector(adBlockChanged), for: .valueChanged)
        adBlockRow.addArrangedSubview(adBlockLabel)
        adBlockRow.addArrangedSubview(adBlockSwitch)
        stack.addArrangedSubview(adBlockRow)

        stack.addArrangedSubview(bodyLabel("Nhảy Intro"))
        styleSegment(introSegment)
        introSegment.addTarget(self, action: #selector(introChanged), for: .valueChanged)
        stack.addArrangedSubview(introSegment)
    }

    private func buildBypassSection() {
        stack.addArrangedSubview(sectionLabel("Vượt chặn"))
        if #unavailable(iOS 17.0) {
            stack.addArrangedSubview(noteLabel(
                "Vượt chặn yêu cầu iOS 17 trở lên. Thiết bị hiện tại chỉ lưu được cài đặt."
            ))
        }
        styleSegment(bypassSegment)
        bypassSegment.addTarget(self, action: #selector(bypassModeChanged), for: .valueChanged)
        stack.addArrangedSubview(bypassSegment)

        let fallbackRow = UIStackView()
        fallbackRow.axis = .horizontal
        fallbackRow.alignment = .center
        fallbackRow.spacing = 10
        let fallbackLabel = bodyLabel("DPI lỗi thì tự săn Proxy Free")
        fallbackLabel.setContentHuggingPriority(.defaultLow, for: .horizontal)
        autoFallbackSwitch.onTintColor = accentCyan
        autoFallbackSwitch.addTarget(self, action: #selector(autoFallbackChanged), for: .valueChanged)
        fallbackRow.addArrangedSubview(fallbackLabel)
        fallbackRow.addArrangedSubview(autoFallbackSwitch)
        stack.addArrangedSubview(fallbackRow)

        huntButton.setTitle("Đổi Proxy Free khác", for: .normal)
        huntButton.setTitleColor(accentCyan, for: .normal)
        huntButton.titleLabel?.font = .systemFont(ofSize: 16, weight: .semibold)
        huntButton.addTarget(self, action: #selector(huntTapped), for: .touchUpInside)
        stack.addArrangedSubview(huntButton)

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
        stack.addArrangedSubview(manualStack)

        applyButton.setTitle("Áp dụng", for: .normal)
        applyButton.setTitleColor(.black, for: .normal)
        applyButton.backgroundColor = accentCyan
        applyButton.layer.cornerRadius = 12
        applyButton.titleLabel?.font = .systemFont(ofSize: 16, weight: .bold)
        applyButton.heightAnchor.constraint(equalToConstant: 46).isActive = true
        applyButton.addTarget(self, action: #selector(applyTapped), for: .touchUpInside)
        stack.addArrangedSubview(applyButton)
    }

    private func buildPrivacySection() {
        stack.addArrangedSubview(sectionLabel("Quyền riêng tư"))
        clearButton.setTitle("Xóa lịch sử & dữ liệu web", for: .normal)
        clearButton.setTitleColor(.white, for: .normal)
        clearButton.backgroundColor = dangerRed
        clearButton.layer.cornerRadius = 12
        clearButton.titleLabel?.font = .systemFont(ofSize: 16, weight: .bold)
        clearButton.heightAnchor.constraint(equalToConstant: 46).isActive = true
        clearButton.addTarget(self, action: #selector(clearTapped), for: .touchUpInside)
        stack.addArrangedSubview(clearButton)
    }

    // MARK: - Styling helpers

    private func sectionLabel(_ text: String) -> UILabel {
        let label = UILabel()
        label.text = text
        label.textColor = .white
        label.font = .systemFont(ofSize: 17, weight: .bold)
        return label
    }

    private func bodyLabel(_ text: String) -> UILabel {
        let label = UILabel()
        label.text = text
        label.textColor = .white
        label.font = .systemFont(ofSize: 15)
        label.numberOfLines = 0
        return label
    }

    private func noteLabel(_ text: String) -> UILabel {
        let label = bodyLabel(text)
        label.textColor = UIColor.white.withAlphaComponent(0.55)
        label.font = .systemFont(ofSize: 13)
        return label
    }

    private func styleSegment(_ segment: UISegmentedControl) {
        segment.selectedSegmentTintColor = accentCyan
        segment.setTitleTextAttributes(
            [.foregroundColor: UIColor.white], for: .normal
        )
        segment.setTitleTextAttributes(
            [.foregroundColor: UIColor.black], for: .selected
        )
        segment.backgroundColor = UIColor.white.withAlphaComponent(0.09)
        segment.heightAnchor.constraint(equalToConstant: 36).isActive = true
    }

    private func styleField(_ field: UITextField, placeholder: String) {
        field.borderStyle = .none
        field.backgroundColor = UIColor.white.withAlphaComponent(0.09)
        field.layer.cornerRadius = 10
        field.textColor = .white
        field.tintColor = accentCyan
        field.attributedPlaceholder = NSAttributedString(
            string: placeholder,
            attributes: [.foregroundColor: UIColor.white.withAlphaComponent(0.45)]
        )
        field.autocapitalizationType = .none
        field.autocorrectionType = .no
        field.leftView = UIView(frame: CGRect(x: 0, y: 0, width: 12, height: 1))
        field.leftViewMode = .always
        field.heightAnchor.constraint(equalToConstant: 42).isActive = true
    }

    // MARK: - State

    private func refreshFromPreferences() {
        positionSegment.selectedSegmentIndex = AddressBarPosition.current == .top ? 0 : 1
        adBlockSwitch.isOn = AdBlockManager.shared.isEnabled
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
        huntButton.isHidden = mode != .autoProxy
        manualStack.isHidden = mode != .manualProxy
    }

    // MARK: - Actions

    @objc private func closeTapped() {
        dismiss(animated: true)
    }

    @objc private func positionChanged() {
        let position: AddressBarPosition = positionSegment.selectedSegmentIndex == 0 ? .top : .bottom
        AddressBarPosition.current = position
        onAddressPositionChange?(position)
    }

    @objc private func adBlockChanged() {
        onAdBlockChange?(adBlockSwitch.isOn)
    }

    @objc private func introChanged() {
        let introOptions = [60, 85, 90, 120]
        let index = max(0, min(introSegment.selectedSegmentIndex, introOptions.count - 1))
        PlayerPreferences.shared.introSkipSeconds = introOptions[index]
    }

    @objc private func bypassModeChanged() {
        updateBypassVisibility()
    }

    @objc private func autoFallbackChanged() {
        BypassManager.shared.autoFallbackToProxy = autoFallbackSwitch.isOn
    }

    @objc private func huntTapped() {
        onHuntFreeProxy?()
    }

    @objc private func applyTapped() {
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
        view.endEditing(true)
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
            popover.sourceView = clearButton
            popover.sourceRect = clearButton.bounds
        }
        present(sheet, animated: true)
    }
}
