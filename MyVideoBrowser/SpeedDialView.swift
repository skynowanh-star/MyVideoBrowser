import UIKit

/// Glass speed-dial home screen shown over the web view frame:
/// 4-column shortcut grid (+ add / long-press edit-delete) and a
/// horizontal "Đang xem dở" row from watch history.
final class SpeedDialView: UIView {

    var onSelectItem: ((SpeedDialItem) -> Void)?
    var onSelectHistory: ((WatchHistoryItem) -> Void)?

    private let accentCyan = UIColor(red: 56 / 255, green: 189 / 255, blue: 248 / 255, alpha: 1)
    private let scrollView = UIScrollView()
    private let stack = UIStackView()
    private let titleLabel = UILabel()
    private let collectionView: UICollectionView
    private var collectionHeight: NSLayoutConstraint?
    private let continueLabel = UILabel()
    private let continueScroll = UIScrollView()
    private let continueStack = UIStackView()
    private var faviconCache: [String: UIImage] = [:]

    override init(frame: CGRect) {
        let layout = UICollectionViewFlowLayout()
        layout.minimumInteritemSpacing = 12
        layout.minimumLineSpacing = 12
        collectionView = UICollectionView(frame: .zero, collectionViewLayout: layout)
        super.init(frame: frame)
        backgroundColor = UIColor(red: 11 / 255, green: 15 / 255, blue: 23 / 255, alpha: 1)
        setupSubviews()
        refresh()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        updateCollectionHeight()
    }

    /// Reload shortcuts + continue-watching row.
    func refresh() {
        collectionView.reloadData()
        rebuildContinueRow()
        setNeedsLayout()
    }

    // MARK: - Setup

    private func setupSubviews() {
        scrollView.translatesAutoresizingMaskIntoConstraints = false
        addSubview(scrollView)

        stack.axis = .vertical
        stack.spacing = 18
        stack.translatesAutoresizingMaskIntoConstraints = false
        scrollView.addSubview(stack)

        titleLabel.text = "KinoX"
        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 30, weight: .bold)
        stack.addArrangedSubview(titleLabel)

        collectionView.backgroundColor = .clear
        collectionView.isScrollEnabled = false
        collectionView.dataSource = self
        collectionView.delegate = self
        collectionView.register(SpeedDialCell.self, forCellWithReuseIdentifier: "cell")
        collectionView.translatesAutoresizingMaskIntoConstraints = false
        stack.addArrangedSubview(collectionView)
        collectionHeight = collectionView.heightAnchor.constraint(equalToConstant: 120)
        collectionHeight?.isActive = true

        continueLabel.text = "Đang xem dở"
        continueLabel.textColor = .white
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
                equalTo: scrollView.contentLayoutGuide.topAnchor, constant: 22
            ),
            stack.leadingAnchor.constraint(
                equalTo: safeAreaLayoutGuide.leadingAnchor, constant: 18
            ),
            stack.trailingAnchor.constraint(
                equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -18
            ),
            stack.bottomAnchor.constraint(
                equalTo: scrollView.contentLayoutGuide.bottomAnchor, constant: -28
            ),
            continueScroll.heightAnchor.constraint(equalToConstant: 92),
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

    private func cellSize() -> CGSize {
        let width = max(bounds.width - 36, 200)
        let side = floor((width - 36) / 4)
        return CGSize(width: side, height: side + 22)
    }

    private func updateCollectionHeight() {
        guard bounds.width > 0 else { return }
        let count = SpeedDialManager.shared.items.count + 1
        let rows = Int(ceil(Double(count) / 4.0))
        let size = cellSize()
        collectionHeight?.constant = CGFloat(rows) * size.height
            + CGFloat(max(rows - 1, 0)) * 12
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
        card.backgroundColor = UIColor.white.withAlphaComponent(0.08)
        card.layer.cornerRadius = 16
        card.layer.borderWidth = 0.8
        card.layer.borderColor = UIColor.white.withAlphaComponent(0.15).cgColor
        card.translatesAutoresizingMaskIntoConstraints = false

        let title = UILabel()
        title.text = item.title
        title.textColor = .white
        title.font = .systemFont(ofSize: 14, weight: .medium)
        title.numberOfLines = 2
        title.translatesAutoresizingMaskIntoConstraints = false

        let time = UILabel()
        time.text = "\(Self.formatTime(item.currentTime)) / \(Self.formatTime(item.duration))"
        time.textColor = UIColor.white.withAlphaComponent(0.55)
        time.font = .systemFont(ofSize: 12)
        time.translatesAutoresizingMaskIntoConstraints = false

        let progress = UIProgressView(progressViewStyle: .bar)
        progress.progressTintColor = accentCyan
        progress.trackTintColor = UIColor.white.withAlphaComponent(0.15)
        progress.progress = item.duration > 0
            ? Float(min(max(item.currentTime / item.duration, 0), 1))
            : 0
        progress.translatesAutoresizingMaskIntoConstraints = false

        card.addSubview(title)
        card.addSubview(time)
        card.addSubview(progress)
        NSLayoutConstraint.activate([
            card.widthAnchor.constraint(equalToConstant: 220),
            title.topAnchor.constraint(equalTo: card.topAnchor, constant: 12),
            title.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 14),
            title.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -14),
            time.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 14),
            time.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -14),
            time.bottomAnchor.constraint(equalTo: progress.topAnchor, constant: -8),
            progress.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 14),
            progress.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -14),
            progress.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -12),
            progress.heightAnchor.constraint(equalToConstant: 3)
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

    // MARK: - Add / edit / delete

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
        sheet.addAction(UIAlertAction(title: "Xóa", style: .destructive) { [weak self] _ in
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
                string: "https://www.google.com/s2/favicons?domain=\(host)&sz=64"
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
    private let imageView = UIImageView()
    private let titleLabel = UILabel()

    override init(frame: CGRect) {
        super.init(frame: frame)
        tile.backgroundColor = UIColor.white.withAlphaComponent(0.08)
        tile.layer.cornerRadius = 16
        tile.layer.borderWidth = 0.8
        tile.layer.borderColor = UIColor.white.withAlphaComponent(0.15).cgColor
        tile.translatesAutoresizingMaskIntoConstraints = false
        contentView.addSubview(tile)

        letterLabel.textColor = .white
        letterLabel.font = .systemFont(ofSize: 26, weight: .bold)
        letterLabel.textAlignment = .center
        letterLabel.translatesAutoresizingMaskIntoConstraints = false
        tile.addSubview(letterLabel)

        imageView.contentMode = .scaleAspectFit
        imageView.isHidden = true
        imageView.translatesAutoresizingMaskIntoConstraints = false
        tile.addSubview(imageView)

        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 12, weight: .medium)
        titleLabel.textAlignment = .center
        titleLabel.lineBreakMode = .byTruncatingTail
        titleLabel.translatesAutoresizingMaskIntoConstraints = false
        contentView.addSubview(titleLabel)

        NSLayoutConstraint.activate([
            tile.topAnchor.constraint(equalTo: contentView.topAnchor),
            tile.leadingAnchor.constraint(equalTo: contentView.leadingAnchor),
            tile.trailingAnchor.constraint(equalTo: contentView.trailingAnchor),
            tile.heightAnchor.constraint(equalTo: tile.widthAnchor),
            letterLabel.centerXAnchor.constraint(equalTo: tile.centerXAnchor),
            letterLabel.centerYAnchor.constraint(equalTo: tile.centerYAnchor),
            imageView.centerXAnchor.constraint(equalTo: tile.centerXAnchor),
            imageView.centerYAnchor.constraint(equalTo: tile.centerYAnchor),
            imageView.widthAnchor.constraint(equalToConstant: 36),
            imageView.heightAnchor.constraint(equalToConstant: 36),
            titleLabel.topAnchor.constraint(equalTo: tile.bottomAnchor, constant: 4),
            titleLabel.leadingAnchor.constraint(equalTo: contentView.leadingAnchor),
            titleLabel.trailingAnchor.constraint(equalTo: contentView.trailingAnchor),
            titleLabel.bottomAnchor.constraint(equalTo: contentView.bottomAnchor)
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configure(item: SpeedDialItem, favicon: UIImage?) {
        representedURL = item.url
        letterLabel.text = String(item.title.prefix(1)).uppercased()
        titleLabel.text = item.title
        if let favicon {
            setFavicon(favicon)
        } else {
            imageView.image = nil
            imageView.isHidden = true
            letterLabel.isHidden = false
        }
    }

    func configureAdd() {
        representedURL = nil
        letterLabel.text = "+"
        titleLabel.text = "Thêm"
        imageView.image = nil
        imageView.isHidden = true
        letterLabel.isHidden = false
    }

    func setFavicon(_ image: UIImage) {
        imageView.image = image
        imageView.isHidden = false
        letterLabel.isHidden = true
    }
}
