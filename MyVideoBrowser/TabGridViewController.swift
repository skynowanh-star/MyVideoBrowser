import UIKit

/// Safari-style glass tab grid: Thường | Ẩn danh, 2 columns,
/// thumbnail + favicon + title + close, "+" new tab and "Xong".
final class TabGridViewController: UIViewController {
    var onSelectTab: ((BrowserTab) -> Void)?
    var onCloseTab: ((BrowserTab) -> Void)?
    var onNewTab: ((Bool) -> Void)?

    private let segmented = UISegmentedControl(items: ["Tab thường", "Ẩn danh"])
    private var collectionView: UICollectionView!
    private var showingIncognito = false

    private var visibleTabs: [BrowserTab] {
        TabManager.shared.tabs.filter { $0.isIncognito == showingIncognito }
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = ThemeManager.background
        title = "Tab"
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            title: "Xong", style: .done, target: self, action: #selector(doneTapped)
        )
        segmented.selectedSegmentIndex = TabManager.shared.activeTab?.isIncognito == true ? 1 : 0
        showingIncognito = segmented.selectedSegmentIndex == 1
        segmented.addTarget(self, action: #selector(segmentChanged), for: .valueChanged)
        segmented.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(segmented)

        let layout = UICollectionViewFlowLayout()
        layout.minimumInteritemSpacing = 14
        layout.minimumLineSpacing = 14
        layout.sectionInset = UIEdgeInsets(top: 14, left: 16, bottom: 90, right: 16)
        collectionView = UICollectionView(frame: .zero, collectionViewLayout: layout)
        collectionView.backgroundColor = .clear
        collectionView.dataSource = self
        collectionView.delegate = self
        collectionView.register(TabCell.self, forCellWithReuseIdentifier: "tab")
        collectionView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(collectionView)

        let addButton = UIButton(type: .system)
        var config = UIButton.Configuration.filled()
        config.image = UIImage(systemName: "plus")
        config.cornerStyle = .capsule
        config.baseBackgroundColor = ThemeManager.accent
        config.baseForegroundColor = .white
        addButton.configuration = config
        addButton.addTarget(self, action: #selector(addTapped), for: .touchUpInside)
        addButton.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(addButton)

        NSLayoutConstraint.activate([
            segmented.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 12),
            segmented.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            segmented.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            collectionView.topAnchor.constraint(equalTo: segmented.bottomAnchor, constant: 6),
            collectionView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            collectionView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            collectionView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            addButton.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            addButton.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -16),
            addButton.widthAnchor.constraint(equalToConstant: 56),
            addButton.heightAnchor.constraint(equalToConstant: 44)
        ])
    }

    @objc private func doneTapped() { dismiss(animated: true) }
    @objc private func segmentChanged() {
        showingIncognito = segmented.selectedSegmentIndex == 1
        collectionView.reloadData()
    }
    @objc private func addTapped() {
        let incognito = showingIncognito
        dismiss(animated: true) { [weak self] in self?.onNewTab?(incognito) }
    }
}

extension TabGridViewController: UICollectionViewDataSource, UICollectionViewDelegateFlowLayout {
    func collectionView(_ collectionView: UICollectionView, numberOfItemsInSection section: Int) -> Int {
        visibleTabs.count
    }

    func collectionView(
        _ collectionView: UICollectionView,
        cellForItemAt indexPath: IndexPath
    ) -> UICollectionViewCell {
        let cell = collectionView.dequeueReusableCell(
            withReuseIdentifier: "tab", for: indexPath
        ) as! TabCell
        let tab = visibleTabs[indexPath.item]
        cell.configure(
            tab: tab,
            isActive: tab.id == TabManager.shared.activeTab?.id
        ) { [weak self] in
            self?.onCloseTab?(tab)
            self?.collectionView.reloadData()
        }
        return cell
    }

    func collectionView(
        _ collectionView: UICollectionView,
        didSelectItemAt indexPath: IndexPath
    ) {
        let tab = visibleTabs[indexPath.item]
        dismiss(animated: true) { [weak self] in self?.onSelectTab?(tab) }
    }

    func collectionView(
        _ collectionView: UICollectionView,
        layout collectionViewLayout: UICollectionViewLayout,
        sizeForItemAt indexPath: IndexPath
    ) -> CGSize {
        let width = (collectionView.bounds.width - 46) / 2
        return CGSize(width: width, height: width * 1.25)
    }
}

private final class TabCell: UICollectionViewCell {
    private let thumbView = UIImageView()
    private let faviconView = UIImageView()
    private let titleLabel = UILabel()
    private let closeButton = UIButton(type: .system)
    private var onClose: (() -> Void)?

    override init(frame: CGRect) {
        super.init(frame: frame)
        contentView.backgroundColor = ThemeManager.cardSurface
        contentView.layer.cornerRadius = 16
        contentView.layer.borderWidth = 0.5
        contentView.layer.borderColor = ThemeManager.cardBorder.cgColor
        contentView.clipsToBounds = true
        thumbView.contentMode = .scaleAspectFill
        thumbView.clipsToBounds = true
        thumbView.backgroundColor = ThemeManager.pillSurface
        thumbView.translatesAutoresizingMaskIntoConstraints = false
        faviconView.contentMode = .scaleAspectFit
        faviconView.translatesAutoresizingMaskIntoConstraints = false
        titleLabel.font = .systemFont(ofSize: 13, weight: .medium)
        titleLabel.textColor = ThemeManager.primaryText
        titleLabel.numberOfLines = 1
        titleLabel.translatesAutoresizingMaskIntoConstraints = false
        closeButton.setImage(UIImage(systemName: "xmark.circle.fill"), for: .normal)
        closeButton.tintColor = ThemeManager.secondaryText
        closeButton.addTarget(self, action: #selector(closeTapped), for: .touchUpInside)
        closeButton.translatesAutoresizingMaskIntoConstraints = false
        [thumbView, faviconView, titleLabel, closeButton].forEach(contentView.addSubview)
        NSLayoutConstraint.activate([
            thumbView.topAnchor.constraint(equalTo: contentView.topAnchor),
            thumbView.leadingAnchor.constraint(equalTo: contentView.leadingAnchor),
            thumbView.trailingAnchor.constraint(equalTo: contentView.trailingAnchor),
            thumbView.bottomAnchor.constraint(equalTo: titleLabel.topAnchor, constant: -8),
            faviconView.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 10),
            faviconView.centerYAnchor.constraint(equalTo: titleLabel.centerYAnchor),
            faviconView.widthAnchor.constraint(equalToConstant: 16),
            faviconView.heightAnchor.constraint(equalToConstant: 16),
            titleLabel.leadingAnchor.constraint(equalTo: faviconView.trailingAnchor, constant: 6),
            titleLabel.trailingAnchor.constraint(equalTo: closeButton.leadingAnchor, constant: -4),
            titleLabel.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -10),
            closeButton.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -6),
            closeButton.centerYAnchor.constraint(equalTo: titleLabel.centerYAnchor),
            closeButton.widthAnchor.constraint(equalToConstant: 28),
            closeButton.heightAnchor.constraint(equalToConstant: 28)
        ])
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    func configure(tab: BrowserTab, isActive: Bool, onClose: @escaping () -> Void) {
        self.onClose = onClose
        thumbView.image = tab.thumbnail
        titleLabel.text = tab.title.isEmpty ? "Tab mới" : tab.title
        contentView.layer.borderColor = isActive
            ? ThemeManager.accent.cgColor : ThemeManager.cardBorder.cgColor
        contentView.layer.borderWidth = isActive ? 1.5 : 0.5
        faviconView.image = UIImage(systemName: tab.isIncognito ? "eye.slash" : "globe")
        faviconView.tintColor = tab.isIncognito
            ? UIColor(red: 168 / 255, green: 85 / 255, blue: 247 / 255, alpha: 1)
            : ThemeManager.secondaryText
        if let host = tab.url?.host,
           let url = URL(string: "https://www.google.com/s2/favicons?domain=\(host)&sz=64") {
            URLSession.shared.dataTask(with: url) { [weak self] data, _, _ in
                guard let data, let image = UIImage(data: data) else { return }
                DispatchQueue.main.async { self?.faviconView.image = image }
            }.resume()
        }
    }

    @objc private func closeTapped() { onClose?() }
}
