import UIKit

/// Offline downloads list: progress, swipe to delete, tap to play
/// in the native glass player without network.
final class DownloadsViewController: UIViewController {
    var onPlay: ((DownloadItem, URL) -> Void)?

    private let tableView = UITableView(frame: .zero, style: .insetGrouped)
    private let emptyLabel = UILabel()

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = ThemeManager.background
        title = "Đã tải"
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            title: "Xong", style: .done, target: self, action: #selector(doneTapped)
        )
        tableView.dataSource = self
        tableView.delegate = self
        tableView.register(UITableViewCell.self, forCellReuseIdentifier: "download")
        tableView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(tableView)
        emptyLabel.text = "Chưa có phim nào được tải.\nMở trình phát, bấm ⋯ → Tải phim về máy."
        emptyLabel.numberOfLines = 0
        emptyLabel.textAlignment = .center
        emptyLabel.textColor = ThemeManager.secondaryText
        emptyLabel.font = .systemFont(ofSize: 15)
        emptyLabel.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(emptyLabel)
        NSLayoutConstraint.activate([
            tableView.topAnchor.constraint(equalTo: view.topAnchor),
            tableView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            tableView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            tableView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            emptyLabel.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            emptyLabel.centerYAnchor.constraint(equalTo: view.centerYAnchor),
            emptyLabel.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 32),
            emptyLabel.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -32)
        ])
        DownloadManager.shared.onChange = { [weak self] in
            DispatchQueue.main.async { self?.refresh() }
        }
        refresh()
    }

    private func refresh() {
        emptyLabel.isHidden = !DownloadManager.shared.items.isEmpty
        tableView.reloadData()
    }

    @objc private func doneTapped() { dismiss(animated: true) }
}

extension DownloadsViewController: UITableViewDataSource, UITableViewDelegate {
    func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
        DownloadManager.shared.items.count
    }

    func tableView(
        _ tableView: UITableView,
        cellForRowAt indexPath: IndexPath
    ) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(
            withIdentifier: "download", for: indexPath
        )
        let item = DownloadManager.shared.items[indexPath.row]
        var content = cell.defaultContentConfiguration()
        content.text = item.title.isEmpty ? "Phim đã tải" : item.title
        if let progress = DownloadManager.shared.progress[item.id], progress < 1 {
            content.secondaryText = "Đang tải \(Int(progress * 100))%"
            cell.accessoryView = nil
        } else {
            let size = ByteCountFormatter.string(
                fromByteCount: item.sizeBytes, countStyle: .file
            )
            let date = DateFormatter.localizedString(
                from: item.date, dateStyle: .short, timeStyle: .none
            )
            content.secondaryText = "\(size) · \(date)"
            cell.accessoryType = .disclosureIndicator
        }
        content.image = UIImage(systemName: "arrow.down.circle.fill")
        cell.contentConfiguration = content
        return cell
    }

    func tableView(
        _ tableView: UITableView,
        didSelectRowAt indexPath: IndexPath
    ) {
        tableView.deselectRow(at: indexPath, animated: true)
        let item = DownloadManager.shared.items[indexPath.row]
        guard let localURL = DownloadManager.shared.localURL(for: item) else { return }
        dismiss(animated: true) { [weak self] in
            self?.onPlay?(item, localURL)
        }
    }

    func tableView(
        _ tableView: UITableView,
        commit editingStyle: UITableViewCell.EditingStyle,
        forRowAt indexPath: IndexPath
    ) {
        guard editingStyle == .delete else { return }
        DownloadManager.shared.delete(DownloadManager.shared.items[indexPath.row])
        refresh()
    }
}
