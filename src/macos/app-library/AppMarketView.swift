import AppKit

@MainActor
final class AppMarketView: NSView, NSTableViewDataSource, NSTableViewDelegate {
    private enum State {
        case idle
        case loading
        case available(stale: Bool)
        case failed(String)
    }

    private enum Row {
        case heading(String)
        case app(MarketApp)
    }

    var refreshCatalog: (() -> Void)?
    var actionsForApp: ((MarketApp) -> [NSView])?

    private let search = NSSearchField()
    private let refresh = NSButton()
    private let table = NSTableView()
    private let scroll = NSScrollView()
    private let progress = NSProgressIndicator()
    private let status = NSTextField(wrappingLabelWithString: "")
    private let notice = NSStackView()
    private let empty = NSTextField(labelWithString: "")
    private var state = State.idle
    private var featured: [MarketApp] = []
    private var catalog: [MarketApp] = []
    private var rows: [Row] = []

    var isLoading: Bool {
        if case .loading = state { return true }
        return false
    }

    init() {
        super.init(frame: .zero)
        search.placeholderString = text("搜索应用", "Search apps")
        search.sendsSearchStringImmediately = true
        search.target = self
        search.action = #selector(searchChanged)
        search.setAccessibilityLabel(text("搜索应用市场", "Search app market"))

        refresh.title = text("刷新", "Refresh")
        refresh.bezelStyle = .rounded
        refresh.target = self
        refresh.action = #selector(refreshClicked)
        refresh.setContentHuggingPriority(.required, for: .horizontal)
        refresh.setContentCompressionResistancePriority(.required, for: .horizontal)
        let controls = NSStackView(views: [search, refresh])
        controls.alignment = .centerY
        controls.spacing = 9

        progress.style = .spinning
        progress.controlSize = .small
        progress.isDisplayedWhenStopped = false
        status.font = .systemFont(ofSize: 12)
        status.textColor = .secondaryLabelColor
        status.maximumNumberOfLines = 2
        status.lineBreakMode = .byTruncatingTail
        notice.addArrangedSubview(progress)
        notice.addArrangedSubview(status)
        notice.alignment = .centerY
        notice.spacing = 8

        let column = NSTableColumn(identifier: NSUserInterfaceItemIdentifier("market-app"))
        column.resizingMask = .autoresizingMask
        table.addTableColumn(column)
        table.headerView = nil
        table.style = .plain
        table.autoresizingMask = [.width]
        table.columnAutoresizingStyle = .lastColumnOnlyAutoresizingStyle
        table.rowHeight = 66
        table.intercellSpacing = NSSize(width: 0, height: 1)
        table.selectionHighlightStyle = .none
        table.dataSource = self
        table.delegate = self
        table.setAccessibilityLabel(text("市场应用", "Market apps"))
        scroll.documentView = table
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true

        empty.textColor = .secondaryLabelColor
        empty.alignment = .center
        let body = NSView()
        for view in [scroll, empty] {
            view.translatesAutoresizingMaskIntoConstraints = false
            body.addSubview(view)
        }
        let layout = NSStackView(views: [controls, notice, body])
        layout.orientation = .vertical
        layout.alignment = .leading
        layout.spacing = 12
        layout.translatesAutoresizingMaskIntoConstraints = false
        addSubview(layout)
        NSLayoutConstraint.activate([
            layout.leadingAnchor.constraint(equalTo: leadingAnchor),
            layout.trailingAnchor.constraint(equalTo: trailingAnchor),
            layout.topAnchor.constraint(equalTo: topAnchor),
            layout.bottomAnchor.constraint(equalTo: bottomAnchor),
            controls.widthAnchor.constraint(equalTo: layout.widthAnchor),
            notice.widthAnchor.constraint(equalTo: layout.widthAnchor),
            body.widthAnchor.constraint(equalTo: layout.widthAnchor),
            scroll.leadingAnchor.constraint(equalTo: body.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: body.trailingAnchor),
            scroll.topAnchor.constraint(equalTo: body.topAnchor),
            scroll.bottomAnchor.constraint(equalTo: body.bottomAnchor),
            empty.centerXAnchor.constraint(equalTo: body.centerXAnchor),
            empty.centerYAnchor.constraint(equalTo: body.centerYAnchor),
        ])
        updateStatus()
    }

    required init?(coder: NSCoder) { nil }

    func beginLoading(featured: [MarketApp]) {
        self.featured = featured
        state = .loading
        updateRows()
    }

    func showCatalog(_ result: MarketCatalog) {
        catalog = result.apps
        state = .available(stale: result.stale)
        updateRows()
    }

    func showFailure(_ detail: String) {
        state = .failed(detail)
        updateStatus()
    }

    func app(withID id: String) -> MarketApp? {
        featured.first { $0.id == id } ?? catalog.first { $0.id == id }
    }

    func reloadActions() {
        table.reloadData()
    }

    func reloadActions(for id: String) {
        guard let row = rows.firstIndex(where: {
            if case let .app(app) = $0 { return app.id == id }
            return false
        }) else { return }
        table.reloadData(forRowIndexes: IndexSet(integer: row), columnIndexes: IndexSet(integer: 0))
    }

    @objc private func searchChanged() {
        updateRows()
        if !rows.isEmpty { table.scrollRowToVisible(0) }
    }

    @objc private func refreshClicked() {
        refreshCatalog?()
    }

    private func updateRows() {
        let query = search.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
        func matches(_ app: MarketApp) -> Bool {
            query.isEmpty || [app.name, app.packageName, app.summary].contains { $0.localizedStandardContains(query) }
        }
        let featuredIDs = Set(featured.map(\.id))
        let sections = [
            (text("精选", "Featured"), featured.filter(matches)),
            ("F-Droid", catalog.filter { !featuredIDs.contains($0.id) && matches($0) }),
        ]
        rows = sections.flatMap { title, apps in
            apps.isEmpty ? [] : [.heading(title)] + apps.map(Row.app)
        }
        table.reloadData()
        updateStatus()
    }

    private func updateStatus() {
        let message: String
        switch state {
        case .idle, .available(stale: false):
            message = ""
        case .loading:
            message = text("正在读取 F-Droid 目录…", "Loading F-Droid catalog…")
        case .available(stale: true):
            message = text("刷新失败，正在显示上次保存的目录。", "Showing the saved catalog because refresh failed.")
        case .failed(let detail):
            message = text("无法读取应用目录。\(detail)", "Could not load the app catalog. \(detail)")
        }
        status.stringValue = message
        status.toolTip = message.isEmpty ? nil : message
        notice.isHidden = message.isEmpty
        progress.isHidden = !isLoading
        if isLoading { progress.startAnimation(nil) } else { progress.stopAnimation(nil) }
        refresh.isEnabled = !isLoading
        if case .failed = state {
            refresh.title = text("重试", "Retry")
        } else {
            refresh.title = text("刷新", "Refresh")
        }

        scroll.isHidden = rows.isEmpty
        let hasSearchableCatalog: Bool
        switch state {
        case .available: hasSearchableCatalog = true
        case .failed: hasSearchableCatalog = !catalog.isEmpty
        default: hasSearchableCatalog = false
        }
        empty.stringValue = search.stringValue.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? text("暂无应用", "No apps")
            : text("没有匹配的应用", "No matching apps")
        empty.isHidden = !rows.isEmpty || !hasSearchableCatalog
    }

    func numberOfRows(in tableView: NSTableView) -> Int { rows.count }

    func tableView(_ tableView: NSTableView, shouldSelectRow row: Int) -> Bool { false }

    func tableView(_ tableView: NSTableView, heightOfRow row: Int) -> CGFloat {
        if case .heading = rows[row] { return 30 }
        return tableView.rowHeight
    }

    func tableView(_ tableView: NSTableView, viewFor tableColumn: NSTableColumn?, row: Int) -> NSView? {
        switch rows[row] {
        case .heading(let title):
            let label = NSTextField(labelWithString: title)
            label.font = .systemFont(ofSize: 14, weight: .semibold)
            return label
        case .app(let app):
            let name = NSTextField(labelWithString: app.name)
            name.font = .systemFont(ofSize: 13, weight: .semibold)
            let summary = NSTextField(labelWithString: app.summary)
            summary.font = .systemFont(ofSize: 12)
            let details = [app.packageName, app.versionName].filter { !$0.isEmpty }.joined(separator: "  ·  ")
            let metadata = NSTextField(labelWithString: details)
            metadata.font = .systemFont(ofSize: 11)
            for label in [name, summary, metadata] {
                label.lineBreakMode = .byTruncatingTail
                label.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
                label.toolTip = label.stringValue
            }
            summary.textColor = .secondaryLabelColor
            metadata.textColor = .secondaryLabelColor
            let labels = app.summary.isEmpty ? [name, metadata] : [name, summary, metadata]
            let identity = NSStackView(views: labels)
            identity.orientation = .vertical
            identity.alignment = .leading
            identity.spacing = 2
            return appRow(identity: identity, actions: actionsForApp?(app) ?? [])
        }
    }

    private func appRow(identity: NSStackView, actions: [NSView]) -> NSView {
        let cell = NSView()
        let layout = NSStackView(views: [identity, NSView()] + actions)
        layout.alignment = .centerY
        layout.spacing = 10
        layout.translatesAutoresizingMaskIntoConstraints = false
        let separator = NSBox()
        separator.boxType = .separator
        separator.translatesAutoresizingMaskIntoConstraints = false
        cell.addSubview(layout)
        cell.addSubview(separator)
        NSLayoutConstraint.activate([
            layout.leadingAnchor.constraint(equalTo: cell.leadingAnchor, constant: 8),
            layout.trailingAnchor.constraint(equalTo: cell.trailingAnchor, constant: -8),
            layout.centerYAnchor.constraint(equalTo: cell.centerYAnchor),
            separator.leadingAnchor.constraint(equalTo: cell.leadingAnchor),
            separator.trailingAnchor.constraint(equalTo: cell.trailingAnchor),
            separator.bottomAnchor.constraint(equalTo: cell.bottomAnchor),
        ])
        return cell
    }
}
