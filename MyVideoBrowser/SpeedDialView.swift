import UIKit

/// KinoX home: gradient backdrop, brand header, 4-column pinned grid,
/// "Lần duyệt web trước" card and a horizontal "Đang xem dở" row.
final class SpeedDialView: UIView {

    var onSelectItem: ((SpeedDialItem) -> Void)?
    var onSelectHistory: ((WatchHistoryItem) -> Void)?
    var onSelectLastVisited: ((String) -> Void)?
    var onTapSearch: (() -> Void)?

    private let gradientLayer = CAGradientLayer()
    private let topGlowLayer = CAGradientLayer()
    private let bottomGlowLayer = CAGradientLayer()
    private let scrollView = UIScrollView()
    private let stack = UIStackView()
    private let titleLabel = UILabel()
    private let subtitleLabel = UILabel()
    private var searchPill: UIControl?
    private let collectionView: UICollectionView
    private var collectionHeight: NSLayoutConstraint?
    private let lastVisitedCard = UIControl()
    private let lastVisitedURLLabel = UILabel()
    private let continueLabel = UILabel()
    private let continueScroll = UIScrollView()
    private let continueStack = UIStackView()
    private var faviconCache: [String: UIImage] = [:]

    override init(frame: CGRect) {
        let layout = UICollectionViewFlowLayout()
        layout.minimumInteritemSpacing = 14
        layout.minimumLineSpacing = 20
        collectionView = UICollectionView(frame: .zero, collectionViewLayout: layout)
        super.init(frame: frame)
        backgroundColor = UIColor(red: 0.03, green: 0.04, blue: 0.06, alpha: 1)
        layer.insertSublayer(gradientLayer, at: 0)
        // Ambient glow: soft radial light behind the logo and the
        // bottom bar so glass surfaces refract against colour.
        for (glow, hex, alpha) in [
            (topGlowLayer, (0x1E, 0x3A, 0x5F), 0.32),
            (bottomGlowLayer, (0x1B, 0x28, 0x48), 0.28)
        ] {
            glow.type = .radial
            glow.colors = [
                UIColor(
                    red: CGFloat(hex.0) / 255,
                    green: CGFloat(hex.1) / 255,
                    blue: CGFloat(hex.2) / 255,
                    alpha: alpha
                ).cgColor,
                UIColor.clear.cgColor
            ]
            glow.locations = [NSNumber(value: 0), NSNumber(value: 1)]
            glow.startPoint = CGPoint(x: 0.5, y: 0.5)
            glow.endPoint = CGPoint(x: 1, y: 1)
            layer.insertSublayer(glow, at: 1)
        }
        setupSubviews()
        refresh()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        gradientLayer.frame = bounds
        let glowWidth = bounds.width * 1.3
        topGlowLayer.frame = CGRect(
            x: (bounds.width - glowWidth) / 2, y: -60,
            width: glowWidth, height: 420
        )
        bottomGlowLayer.frame = CGRect(
            x: (bounds.width - glowWidth) / 2,
            y: bounds.height - 300,
            width: glowWidth, height: 380
        )
        updateGradientColors()
        updateCollectionHeight()
    }

    override func traitCollectionDidChange(_ previousTraitCollection: UITraitCollection?) {
        super.traitCollectionDidChange(previousTraitCollection)
        updateGradientColors()
        lastVisitedCard.layer.borderColor = ThemeManager.cardBorder.cgColor
        collectionView.reloadData()
        rebuildContinueRow()
    }

    private func updateGradientColors() {
        // Deep backdrop with a blue tint through the middle/lower
        // area so the floating glass bars refract against colour
        // instead of flat black: #141B29 -> #0B0E16 -> #111724.
        gradientLayer.colors = [
            UIColor(red: 0x14/255, green: 0x1B/255, blue: 0x29/255, alpha: 1).cgColor,
            UIColor(red: 0x0B/255, green: 0x0E/255, blue: 0x16/255, alpha: 1).cgColor,
            UIColor(red: 0x11/255, green: 0x17/255, blue: 0x24/255, alpha: 1).cgColor
        ]
        gradientLayer.locations = [
            NSNumber(value: 0), NSNumber(value: 0.55), NSNumber(value: 1)
        ]
        gradientLayer.startPoint = CGPoint(x: 0.5, y: 0)
        gradientLayer.endPoint = CGPoint(x: 0.5, y: 1)
    }

    /// While the real address field is being edited on Home, hide
    /// the brand cluster and the fake search pill so there are not
    /// two search bars and the address pill never overlaps the
    /// KinoX logo. Restored when editing ends.
    func setSearchActive(_ active: Bool) {
        searchPill?.isUserInteractionEnabled = !active
        UIView.animate(withDuration: 0.2) {
            self.titleLabel.alpha = active ? 0 : 1
            self.subtitleLabel.alpha = active ? 0 : 1
            self.searchPill?.alpha = active ? 0 : 1
        }
    }

    func refresh() {
        collectionView.reloadData()
        refreshLastVisited()
        rebuildContinueRow()
        setNeedsLayout()
    }

    // MARK: - Setup

    private func setupSubviews() {
        scrollView.translatesAutoresizingMaskIntoConstraints = false
        addSubview(scrollView)

        stack.axis = .vertical
        stack.spacing = 20
        stack.translatesAutoresizingMaskIntoConstraints = false
        scrollView.addSubview(stack)

        titleLabel.text = "KinoX"
        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 42, weight: .bold)
        titleLabel.textAlignment = .center
        titleLabel.layer.shadowColor = UIColor.white.withAlphaComponent(0.4).cgColor
        titleLabel.layer.shadowOpacity = 1
        titleLabel.layer.shadowRadius = 14
        titleLabel.layer.shadowOffset = .zero
        stack.addArrangedSubview(titleLabel)

        subtitleLabel.text = "Trình duyệt thông minh"
        subtitleLabel.textColor = UIColor.white.withAlphaComponent(0.55)
        subtitleLabel.font = .systemFont(ofSize: 14)
        subtitleLabel.textAlignment = .center
        stack.addArrangedSubview(subtitleLabel)
        stack.setCustomSpacing(6, after: titleLabel)
        stack.setCustomSpacing(24, after: subtitleLabel)

        let searchPill = makeSearchPill()
        self.searchPill = searchPill
        stack.addArrangedSubview(searchPill)
        stack.setCustomSpacing(28, after: searchPill)

        collectionView.backgroundColor = .clear
        collectionView.isScrollEnabled = false
        collectionView.dataSource = self
        collectionView.delegate = self
        collectionView.register(SpeedDialCell.self, forCellWithReuseIdentifier: "cell")
        collectionView.translatesAutoresizingMaskIntoConstraints = false
        stack.addArrangedSubview(collectionView)
        collectionHeight = collectionView.heightAnchor.constraint(equalToConstant: 90)
        collectionHeight?.isActive = true

        setupLastVisitedCard()
        stack.addArrangedSubview(lastVisitedCard)

        continueLabel.text = "Đang xem dở"
        continueLabel.textColor = ThemeManager.primaryText
        continueLabel.font = .systemFont(ofSize: 17, weight: .bold)
        stack.addArrangedSubview(continueLabel)

        continueScroll.showsHorizontalScrollIndicator = false
        continueScroll.translatesAutoresizingMaskIntoConstraints = false
        continueStack.axis = .horizontal
        continueStack.spacing = 12
        continueStack.alignment = .top
        continueStack.translatesAutoresizingMaskIntoConstraints = false
        continueScroll.addSubview(continueStack)
        stack.addArrangedSubview(continueScroll)

        let longPress = UILongPressGestureRecognizer(
            target: self,
            action: #selector(handleLongPress(_:))
        )
        collectionView.addGestureRecognizer(longPress)

        NSLayoutConstraint.activate([
            scrollView.topAnchor.constraint(equalTo: topAnchor),
            scrollView.leadingAnchor.constraint(equalTo: leadingAnchor),
            scrollView.trailingAnchor.constraint(equalTo: trailingAnchor),
            scrollView.bottomAnchor.constraint(equalTo: bottomAnchor),
            stack.topAnchor.constraint(
                equalTo: scrollView.contentLayoutGuide.topAnchor, constant: 56
            ),
            stack.leadingAnchor.constraint(
                equalTo: safeAreaLayoutGuide.leadingAnchor, constant: 16
            ),
            stack.trailingAnchor.constraint(
                equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -16
            ),
            stack.bottomAnchor.constraint(
                equalTo: scrollView.contentLayoutGuide.bottomAnchor, constant: -28
            ),
            continueScroll.heightAnchor.constraint(equalToConstant: 96),
            continueStack.topAnchor.constraint(
                equalTo: continueScroll.contentLayoutGuide.topAnchor
            ),
            continueStack.leadingAnchor.constraint(
                equalTo: continueScroll.contentLayoutGuide.leadingAnchor
            ),
            continueStack.trailingAnchor.constraint(
                equalTo: continueScroll.contentLayoutGuide.trailingAnchor
            ),
            continueStack.bottomAnchor.constraint(
                equalTo: continueScroll.contentLayoutGuide.bottomAnchor
            ),
            continueStack.heightAnchor.constraint(
                equalTo: continueScroll.frameLayoutGuide.heightAnchor
            )
        ])
    }

    private func setupLastVisitedCard() {
        lastVisitedCard.backgroundColor = ThemeManager.cardSurface
        lastVisitedCard.layer.cornerRadius = 16
        lastVisitedCard.layer.borderWidth = 0.5
        lastVisitedCard.layer.borderColor = ThemeManager.cardBorder.cgColor
        lastVisitedCard.translatesAutoresizingMaskIntoConstraints = false
        lastVisitedCard.addTarget(
            self, action: #selector(lastVisitedTapped), for: .touchUpInside
        )

        let icon = UIImageView(
            image: UIImage(systemName: "clock.arrow.circlepath")
        )
        icon.tintColor = ThemeManager.accent
        icon.contentMode = .scaleAspectFit
        icon.translatesAutoresizingMaskIntoConstraints = false

        let title = UILabel()
        title.text = "Lần duyệt web trước"
        title.textColor = ThemeManager.primaryText
        title.font = .systemFont(ofSize: 15, weight: .semibold)
        title.translatesAutoresizingMaskIntoConstraints = false

        lastVisitedURLLabel.textColor = ThemeManager.accent
        lastVisitedURLLabel.font = .systemFont(ofSize: 13)
        lastVisitedURLLabel.lineBreakMode = .byTruncatingTail
        lastVisitedURLLabel.translatesAutoresizingMaskIntoConstraints = false

        let chevron = UIImageView(image: UIImage(systemName: "chevron.right"))
        chevron.tintColor = ThemeManager.secondaryText
        chevron.contentMode = .scaleAspectFit
        chevron.translatesAutoresizingMaskIntoConstraints = false

        lastVisitedCard.addSubview(icon)
        lastVisitedCard.addSubview(title)
        lastVisitedCard.addSubview(lastVisitedURLLabel)
        lastVisitedCard.addSubview(chevron)
        NSLayoutConstraint.activate([
            lastVisitedCard.heightAnchor.constraint(equalToConstant: 62),
            icon.leadingAnchor.constraint(
                equalTo: lastVisitedCard.leadingAnchor, constant: 16
            ),
            icon.centerYAnchor.constraint(equalTo: lastVisitedCard.centerYAnchor),
            icon.widthAnchor.constraint(equalToConstant: 26),
            icon.heightAnchor.constraint(equalToConstant: 26),
            title.topAnchor.constraint(
                equalTo: lastVisitedCard.topAnchor, constant: 11
            ),
            title.leadingAnchor.constraint(equalTo: icon.trailingAnchor, constant: 12),
            title.trailingAnchor.constraint(
                equalTo: chevron.leadingAnchor, constant: -8
            ),
            lastVisitedURLLabel.topAnchor.constraint(
                equalTo: title.bottomAnchor, constant: 2
            ),
            lastVisitedURLLabel.leadingAnchor.constraint(equalTo: title.leadingAnchor),
            lastVisitedURLLabel.trailingAnchor.constraint(equalTo: title.trailingAnchor),
            chevron.trailingAnchor.constraint(
                equalTo: lastVisitedCard.trailingAnchor, constant: -14
            ),
            chevron.centerYAnchor.constraint(equalTo: lastVisitedCard.centerYAnchor),
            chevron.widthAnchor.constraint(equalToConstant: 12),
            chevron.heightAnchor.constraint(equalToConstant: 18)
        ])
    }

    private func refreshLastVisited() {
        let url = UserDefaults.standard.string(forKey: "last_visited_url") ?? ""
        lastVisitedCard.isHidden = url.isEmpty
        lastVisitedURLLabel.text = Self.shortURL(url)
    }

    @objc private func lastVisitedTapped() {
        guard let url = UserDefaults.standard.string(forKey: "last_visited_url"),
              !url.isEmpty else { return }
        if let item = WatchHistoryManager.shared.item(for: url) {
            onSelectHistory?(item)
        } else {
            onSelectLastVisited?(url)
        }
    }

    private static func shortURL(_ raw: String) -> String {
        var text = raw
        for prefix in ["https://", "http://"] where text.hasPrefix(prefix) {
            text = String(text.dropFirst(prefix.count))
        }
        return text
    }

    private func cellSize() -> CGSize {
        let width = max(bounds.width - 32, 240)
        let side = floor((width - 42) / 4)
        return CGSize(width: side, height: 64 + 5 + 15)
    }

    private func makeSearchPill() -> UIControl {
        let pill = UIControl()
        pill.backgroundColor = .clear
        pill.layer.cornerRadius = 24
        pill.layer.shadowColor = UIColor.black.cgColor
        pill.layer.shadowOpacity = 0.24
        pill.layer.shadowRadius = 12
        pill.layer.shadowOffset = CGSize(width: 0, height: 5)
        pill.translatesAutoresizingMaskIntoConstraints = false
        pill.addTarget(self, action: #selector(searchPillTapped), for: .touchUpInside)

        let glass = GlassBackdropView()
        glass.translatesAutoresizingMaskIntoConstraints = false
        pill.addSubview(glass)

        let searchIcon = UIImageView(image: UIImage(
            systemName: "magnifyingglass",
            withConfiguration: UIImage.SymbolConfiguration(pointSize: 15, weight: .medium)
        ))
        searchIcon.tintColor = UIColor.white.withAlphaComponent(0.72)
        searchIcon.contentMode = .scaleAspectFit
        searchIcon.isUserInteractionEnabled = false
        searchIcon.translatesAutoresizingMaskIntoConstraints = false
        pill.addSubview(searchIcon)

        let placeholder = UILabel()
        placeholder.text = "Tìm kiếm hoặc nhập URL"
        placeholder.textColor = UIColor.white.withAlphaComponent(0.6)
        placeholder.font = .systemFont(ofSize: 15)
        placeholder.isUserInteractionEnabled = false
        placeholder.translatesAutoresizingMaskIntoConstraints = false
        pill.addSubview(placeholder)

        let micIcon = UIImageView(image: UIImage(
            systemName: "mic.fill",
            withConfiguration: UIImage.SymbolConfiguration(pointSize: 15, weight: .medium)
        ))
        micIcon.tintColor = UIColor.white.withAlphaComponent(0.72)
        micIcon.contentMode = .scaleAspectFit
        micIcon.isUserInteractionEnabled = false
        micIcon.translatesAutoresizingMaskIntoConstraints = false
        pill.addSubview(micIcon)

        NSLayoutConstraint.activate([
            pill.heightAnchor.constraint(equalToConstant: 48),
            glass.topAnchor.constraint(equalTo: pill.topAnchor),
            glass.leadingAnchor.constraint(equalTo: pill.leadingAnchor),
            glass.trailingAnchor.constraint(equalTo: pill.trailingAnchor),
            glass.bottomAnchor.constraint(equalTo: pill.bottomAnchor),
            searchIcon.leadingAnchor.constraint(equalTo: pill.leadingAnchor, constant: 16),
            searchIcon.centerYAnchor.constraint(equalTo: pill.centerYAnchor),
            searchIcon.widthAnchor.constraint(equalToConstant: 18),
            searchIcon.heightAnchor.constraint(equalToConstant: 18),
            placeholder.leadingAnchor.constraint(equalTo: searchIcon.trailingAnchor, constant: 10),
            placeholder.trailingAnchor.constraint(
                lessThanOrEqualTo: micIcon.leadingAnchor, constant: -10
            ),
            placeholder.centerYAnchor.constraint(equalTo: pill.centerYAnchor),
            micIcon.trailingAnchor.constraint(equalTo: pill.trailingAnchor, constant: -16),
            micIcon.centerYAnchor.constraint(equalTo: pill.centerYAnchor),
            micIcon.widthAnchor.constraint(equalToConstant: 18),
            micIcon.heightAnchor.constraint(equalToConstant: 18)
        ])
        return pill
    }

    @objc private func searchPillTapped() {
        onTapSearch?()
    }

    private func updateCollectionHeight() {
        guard bounds.width > 0 else { return }
        let count = SpeedDialManager.shared.items.count + 1
        let rows = Int(ceil(Double(count) / 4.0))
        let size = cellSize()
        collectionHeight?.constant = CGFloat(rows) * size.height
            + CGFloat(max(rows - 1, 0)) * 20
    }

    // MARK: - Continue watching

    private func rebuildContinueRow() {
        continueStack.arrangedSubviews.forEach { $0.removeFromSuperview() }
        let history = Array(WatchHistoryManager.shared.allItems().prefix(5))
        continueLabel.isHidden = history.isEmpty
        continueScroll.isHidden = history.isEmpty
        for item in history {
            continueStack.addArrangedSubview(makeContinueCard(item))
        }
    }

    private func makeContinueCard(_ item: WatchHistoryItem) -> UIView {
        let card = UIView()
        card.backgroundColor = UIColor(white: 1, alpha: 0.08)
        card.layer.cornerRadius = 18
        card.layer.borderWidth = 1
        card.layer.borderColor = UIColor(white: 1, alpha: 0.16).cgColor
        card.layer.shadowColor = UIColor.black.cgColor
        card.layer.shadowOpacity = 0.3
        card.layer.shadowRadius = 10
        card.layer.shadowOffset = CGSize(width: 0, height: 5)
        card.translatesAutoresizingMaskIntoConstraints = false

        let title = UILabel()
        title.text = item.title
        title.textColor = .white
        title.font = .systemFont(ofSize: 14, weight: .semibold)
        title.numberOfLines = 2
        title.translatesAutoresizingMaskIntoConstraints = false

        let time = UILabel()
        time.text = "\(Self.formatTime(item.currentTime)) / \(Self.formatTime(item.duration))"
        time.textColor = UIColor.white.withAlphaComponent(0.6)
        time.font = .systemFont(ofSize: 12)
        time.translatesAutoresizingMaskIntoConstraints = false

        let progress = UIProgressView(progressViewStyle: .bar)
        progress.progressTintColor = UIColor(
            red: 0xEF / 255, green: 0x44 / 255, blue: 0x44 / 255, alpha: 1
        )
        progress.trackTintColor = UIColor(white: 1, alpha: 0.18)
        progress.layer.cornerRadius = 1.5
        progress.clipsToBounds = true
        progress.progress = item.duration > 0
            ? Float(min(max(item.currentTime / item.duration, 0), 1))
            : 0
        progress.translatesAutoresizingMaskIntoConstraints = false

        // Small glass play badge, top-right, signalling resume.
        let playBadge = UIView()
        playBadge.backgroundColor = UIColor(white: 1, alpha: 0.14)
        playBadge.layer.cornerRadius = 15
        playBadge.layer.borderWidth = 1
        playBadge.layer.borderColor = UIColor(white: 1, alpha: 0.28).cgColor
        playBadge.isUserInteractionEnabled = false
        playBadge.translatesAutoresizingMaskIntoConstraints = false
        let playIcon = UIImageView(image: UIImage(
            systemName: "play.fill",
            withConfiguration: UIImage.SymbolConfiguration(
                pointSize: 11, weight: .semibold
            )
        ))
        playIcon.tintColor = .white
        playIcon.contentMode = .scaleAspectFit
        playIcon.isUserInteractionEnabled = false
        playIcon.translatesAutoresizingMaskIntoConstraints = false
        playBadge.addSubview(playIcon)

        card.addSubview(title)
        card.addSubview(time)
        card.addSubview(progress)
        card.addSubview(playBadge)
        NSLayoutConstraint.activate([
            card.widthAnchor.constraint(equalToConstant: 220),
            card.heightAnchor.constraint(equalToConstant: 96),
            title.topAnchor.constraint(equalTo: card.topAnchor, constant: 14),
            title.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 14),
            title.trailingAnchor.constraint(
                equalTo: playBadge.leadingAnchor, constant: -10
            ),
            time.topAnchor.constraint(equalTo: title.bottomAnchor, constant: 4),
            time.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 14),
            time.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -14),
            progress.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 14),
            progress.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -14),
            progress.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -14),
            progress.heightAnchor.constraint(equalToConstant: 3),
            playBadge.topAnchor.constraint(equalTo: card.topAnchor, constant: 14),
            playBadge.trailingAnchor.constraint(
                equalTo: card.trailingAnchor, constant: -14
            ),
            playBadge.widthAnchor.constraint(equalToConstant: 30),
            playBadge.heightAnchor.constraint(equalToConstant: 30),
            playIcon.centerXAnchor.constraint(
                equalTo: playBadge.centerXAnchor, constant: 1
            ),
            playIcon.centerYAnchor.constraint(equalTo: playBadge.centerYAnchor),
            playIcon.widthAnchor.constraint(equalToConstant: 12),
            playIcon.heightAnchor.constraint(equalToConstant: 12)
        ])

        let tap = UITapGestureRecognizer(target: self, action: #selector(continueCardTapped(_:)))
        card.addGestureRecognizer(tap)
        card.isUserInteractionEnabled = true
        objc_setAssociatedObject(
            card,
            &Self.historyKey,
            item.url,
            .OBJC_ASSOCIATION_RETAIN_NONATOMIC
        )
        return card
    }

    private static var historyKey: UInt8 = 0

    @objc private func continueCardTapped(_ recognizer: UITapGestureRecognizer) {
        guard let card = recognizer.view,
              let url = objc_getAssociatedObject(card, &Self.historyKey) as? String,
              let item = WatchHistoryManager.shared.allItems().first(where: { $0.url == url })
        else { return }
        onSelectHistory?(item)
    }

    // MARK: - Add / edit / unpin

    @objc private func handleLongPress(_ recognizer: UILongPressGestureRecognizer) {
        guard recognizer.state == .began else { return }
        let point = recognizer.location(in: collectionView)
        guard let indexPath = collectionView.indexPathForItem(at: point),
              indexPath.item < SpeedDialManager.shared.items.count else { return }
        let item = SpeedDialManager.shared.items[indexPath.item]
        let sheet = UIAlertController(title: item.title, message: nil, preferredStyle: .actionSheet)
        sheet.addAction(UIAlertAction(title: "Sửa", style: .default) { [weak self] _ in
            self?.presentEditAlert(item: item)
        })
        sheet.addAction(UIAlertAction(title: "Bỏ ghim", style: .destructive) { [weak self] _ in
            SpeedDialManager.shared.delete(id: item.id)
            self?.refresh()
        })
        sheet.addAction(UIAlertAction(title: "Hủy", style: .cancel))
        present(sheet, anchor: collectionView)
    }

    private func presentAddAlert() {
        presentEditAlert(item: nil)
    }

    private func presentEditAlert(item: SpeedDialItem?) {
        let alert = UIAlertController(
            title: item == nil ? "Thêm trang" : "Sửa trang",
            message: nil,
            preferredStyle: .alert
        )
        alert.addTextField { field in
            field.placeholder = "Tên trang"
            field.text = item?.title
            field.autocapitalizationType = .words
        }
        alert.addTextField { field in
            field.placeholder = "Địa chỉ (vd: youtube.com)"
            field.text = item?.url
            field.keyboardType = .URL
            field.autocapitalizationType = .none
            field.autocorrectionType = .no
        }
        alert.addAction(UIAlertAction(title: "Hủy", style: .cancel))
        alert.addAction(UIAlertAction(title: "Lưu", style: .default) { [weak self] _ in
            guard let self,
                  let title = alert.textFields?[0].text?
                    .trimmingCharacters(in: .whitespacesAndNewlines),
                  let url = alert.textFields?[1].text?
                    .trimmingCharacters(in: .whitespacesAndNewlines),
                  !title.isEmpty, !url.isEmpty else { return }
            if let item {
                var updated = item
                updated.title = title
                updated.url = url
                SpeedDialManager.shared.update(updated)
            } else {
                SpeedDialManager.shared.add(title: title, url: url)
            }
            self.refresh()
        })
        present(alert, anchor: self)
    }

    private func present(_ controller: UIViewController, anchor: UIView) {
        if let popover = controller.popoverPresentationController {
            popover.sourceView = anchor
            popover.sourceRect = anchor.bounds
        }
        var responder: UIResponder? = self
        while let current = responder {
            if let viewController = current as? UIViewController {
                viewController.present(controller, animated: true)
                return
            }
            responder = current.next
        }
    }

    private static func formatTime(_ seconds: Double) -> String {
        guard seconds.isFinite, seconds >= 0 else { return "0:00" }
        let total = Int(seconds.rounded())
        let hours = total / 3600
        let minutes = (total % 3600) / 60
        let secs = total % 60
        if hours > 0 {
            return String(format: "%d:%02d:%02d", hours, minutes, secs)
        }
        return String(format: "%d:%02d", minutes, secs)
    }
}

// MARK: - UICollectionViewDataSource / Delegate

extension SpeedDialView: UICollectionViewDataSource, UICollectionViewDelegateFlowLayout {

    func collectionView(
        _ collectionView: UICollectionView,
        numberOfItemsInSection section: Int
    ) -> Int {
        SpeedDialManager.shared.items.count + 1
    }

    func collectionView(
        _ collectionView: UICollectionView,
        cellForItemAt indexPath: IndexPath
    ) -> UICollectionViewCell {
        let cell = collectionView.dequeueReusableCell(
            withReuseIdentifier: "cell",
            for: indexPath
        ) as! SpeedDialCell
        let items = SpeedDialManager.shared.items
        if indexPath.item == items.count {
            cell.configureAdd()
            return cell
        }
        let item = items[indexPath.item]
        cell.configure(item: item, favicon: faviconCache[item.url])
        loadFavicon(for: item, cell: cell)
        return cell
    }

    func collectionView(
        _ collectionView: UICollectionView,
        didSelectItemAt indexPath: IndexPath
    ) {
        let items = SpeedDialManager.shared.items
        if indexPath.item == items.count {
            presentAddAlert()
        } else {
            onSelectItem?(items[indexPath.item])
        }
    }

    func collectionView(
        _ collectionView: UICollectionView,
        layout collectionViewLayout: UICollectionViewLayout,
        sizeForItemAt indexPath: IndexPath
    ) -> CGSize {
        cellSize()
    }

    private func loadFavicon(for item: SpeedDialItem, cell: SpeedDialCell) {
        guard faviconCache[item.url] == nil,
              let host = URL(string: item.url)?.host
                ?? URL(string: "https://\(item.url)")?.host,
              let faviconURL = URL(
                string: "https://www.google.com/s2/favicons?domain=\(host)&sz=128"
              ) else { return }
        let itemURL = item.url
        URLSession.shared.dataTask(with: faviconURL) { [weak self, weak cell] data, _, _ in
            guard let data, let image = UIImage(data: data) else { return }
            DispatchQueue.main.async {
                self?.faviconCache[itemURL] = image
                if cell?.representedURL == itemURL {
                    cell?.setFavicon(image)
                }
            }
        }.resume()
    }
}

// MARK: - Cell

private final class SpeedDialCell: UICollectionViewCell {

    private(set) var representedURL: String?
    private let tile = UIView()
    private let letterLabel = UILabel()
    private let plusImage = UIImageView()
    private let imageView = UIImageView()
    private let titleLabel = UILabel()
    private let dashLayer = CAShapeLayer()
    private let tileFillGradient = CAGradientLayer()
    private let tileBorderGradient = CAGradientLayer()
    private let tileBorderMask = CAShapeLayer()

    override init(frame: CGRect) {
        super.init(frame: frame)
        tile.backgroundColor = .clear
        tile.layer.cornerRadius = 18
        tile.layer.borderWidth = 0
        // Vertical glass fill, clipped to the rounded tile by the
        // layer's own corner radius; the tile itself stays
        // unclipped so its shadow can render.
        tileFillGradient.colors = [
            UIColor.white.withAlphaComponent(0.14).cgColor,
            UIColor.white.withAlphaComponent(0.05).cgColor
        ]
        tileFillGradient.startPoint = CGPoint(x: 0.5, y: 0)
        tileFillGradient.endPoint = CGPoint(x: 0.5, y: 1)
        tileFillGradient.cornerRadius = 18
        tileFillGradient.masksToBounds = true
        tile.layer.addSublayer(tileFillGradient)
        tile.layer.addSublayer(tileBorderGradient)
        tileBorderGradient.colors = [
            UIColor.white.withAlphaComponent(0.35).cgColor,
            UIColor.white.withAlphaComponent(0.06).cgColor
        ]
        tileBorderGradient.startPoint = CGPoint(x: 0.5, y: 0)
        tileBorderGradient.endPoint = CGPoint(x: 0.5, y: 1)
        tileBorderMask.fillColor = UIColor.clear.cgColor
        tileBorderMask.strokeColor = UIColor.black.cgColor
        tileBorderMask.lineWidth = 1
        tileBorderGradient.mask = tileBorderMask
        tile.layer.shadowColor = UIColor.black.cgColor
        tile.layer.shadowOpacity = 0.35
        tile.layer.shadowRadius = 10
        tile.layer.shadowOffset = CGSize(width: 0, height: 6)
        tile.translatesAutoresizingMaskIntoConstraints = false
        contentView.addSubview(tile)
        tile.layer.addSublayer(dashLayer)
        dashLayer.fillColor = UIColor.clear.cgColor
        dashLayer.lineWidth = 1
        dashLayer.lineDashPattern = [5, 4]
        dashLayer.isHidden = true

        letterLabel.textColor = ThemeManager.primaryText
        letterLabel.font = .systemFont(ofSize: 24, weight: .bold)
        letterLabel.textAlignment = .center
        letterLabel.translatesAutoresizingMaskIntoConstraints = false
        tile.addSubview(letterLabel)

        plusImage.image = UIImage(
            systemName: "plus",
            withConfiguration: UIImage.SymbolConfiguration(pointSize: 20, weight: .light)
        )
        plusImage.tintColor = ThemeManager.secondaryText
        plusImage.contentMode = .scaleAspectFit
        plusImage.isHidden = true
        plusImage.translatesAutoresizingMaskIntoConstraints = false
        tile.addSubview(plusImage)

        imageView.contentMode = .scaleAspectFit
        imageView.layer.cornerRadius = 8
        imageView.clipsToBounds = true
        imageView.isHidden = true
        imageView.translatesAutoresizingMaskIntoConstraints = false
        tile.addSubview(imageView)

        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 12)
        titleLabel.textAlignment = .center
        titleLabel.numberOfLines = 1
        titleLabel.lineBreakMode = .byTruncatingTail
        titleLabel.translatesAutoresizingMaskIntoConstraints = false
        contentView.addSubview(titleLabel)

        NSLayoutConstraint.activate([
            tile.topAnchor.constraint(equalTo: contentView.topAnchor),
            tile.centerXAnchor.constraint(equalTo: contentView.centerXAnchor),
            tile.widthAnchor.constraint(equalToConstant: 64),
            tile.heightAnchor.constraint(equalToConstant: 64),
            letterLabel.centerXAnchor.constraint(equalTo: tile.centerXAnchor),
            letterLabel.centerYAnchor.constraint(equalTo: tile.centerYAnchor),
            plusImage.centerXAnchor.constraint(equalTo: tile.centerXAnchor),
            plusImage.centerYAnchor.constraint(equalTo: tile.centerYAnchor),
            imageView.centerXAnchor.constraint(equalTo: tile.centerXAnchor),
            imageView.centerYAnchor.constraint(equalTo: tile.centerYAnchor),
            imageView.widthAnchor.constraint(equalToConstant: 34),
            imageView.heightAnchor.constraint(equalToConstant: 34),
            titleLabel.topAnchor.constraint(equalTo: tile.bottomAnchor, constant: 5),
            titleLabel.leadingAnchor.constraint(equalTo: contentView.leadingAnchor),
            titleLabel.trailingAnchor.constraint(equalTo: contentView.trailingAnchor),
            titleLabel.bottomAnchor.constraint(equalTo: contentView.bottomAnchor)
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        tileFillGradient.frame = tile.bounds
        tile.layer.shadowPath = UIBezierPath(
            roundedRect: tile.bounds, cornerRadius: 18
        ).cgPath
        tileBorderGradient.frame = tile.bounds
        tileBorderMask.frame = tile.bounds
        tileBorderMask.path = UIBezierPath(
            roundedRect: tile.bounds.insetBy(dx: 0.5, dy: 0.5),
            cornerRadius: 17.5
        ).cgPath
        dashLayer.frame = tile.bounds
        dashLayer.path = UIBezierPath(
            roundedRect: tile.bounds.insetBy(dx: 0.5, dy: 0.5),
            cornerRadius: 18
        ).cgPath
        dashLayer.strokeColor = ThemeManager.secondaryText
            .resolvedColor(with: traitCollection).cgColor
    }

    override func traitCollectionDidChange(_ previousTraitCollection: UITraitCollection?) {
        super.traitCollectionDidChange(previousTraitCollection)
        setNeedsLayout()
    }

    func configure(item: SpeedDialItem, favicon: UIImage?) {
        representedURL = item.url
        dashLayer.isHidden = true
        tileBorderGradient.isHidden = false
        plusImage.isHidden = true
        letterLabel.text = String(item.title.prefix(1)).uppercased()
        titleLabel.text = Self.shortName(item.title)
        if let favicon {
            setFavicon(favicon)
        } else {
            imageView.image = nil
            imageView.isHidden = true
            letterLabel.isHidden = false
        }
    }

    /// Shortcut captions show only the short name: long titles
    /// like "YanHH3D | H..." collapse to "YanHH3D". Display only;
    /// the stored item title is untouched.
    private static func shortName(_ title: String) -> String {
        guard title.count > 14 else { return title }
        for separator in [" | ", "|", " - "] {
            if let range = title.range(of: separator) {
                let head = String(title[..<range.lowerBound])
                    .trimmingCharacters(in: .whitespaces)
                if !head.isEmpty { return head }
            }
        }
        return title
    }

    func configureAdd() {
        representedURL = nil
        dashLayer.isHidden = false
        tileBorderGradient.isHidden = true
        letterLabel.isHidden = true
        plusImage.isHidden = false
        titleLabel.text = "Thêm"
        imageView.image = nil
        imageView.isHidden = true
    }

    func setFavicon(_ image: UIImage) {
        imageView.image = image
        imageView.isHidden = false
        letterLabel.isHidden = true
    }
}
