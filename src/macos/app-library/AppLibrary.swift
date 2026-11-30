import AppKit
import UniformTypeIdentifiers

private let usesChinese = Locale.preferredLanguages.first?.split(separator: "-").first == "zh"

func text(_ chinese: String, _ english: String) -> String {
    usesChinese ? chinese : english
}

@main
private struct StoneApp {
    @MainActor
    static func main() {
        let arguments = CommandLine.arguments
        let root: URL
        if let index = arguments.firstIndex(of: "--library-root") {
            guard arguments.indices.contains(index + 1), arguments[index + 1].hasPrefix("/") else {
                let message = text("--library-root 需要绝对路径。", "--library-root requires an absolute path.")
                FileHandle.standardError.write(Data((message + "\n").utf8))
                exit(EXIT_FAILURE)
            }
            root = URL(fileURLWithPath: arguments[index + 1], isDirectory: true).standardizedFileURL
        } else {
            root = FileManager.default.homeDirectoryForCurrentUser
                .appendingPathComponent("Library/Application Support/Stone/App Library", isDirectory: true)
        }

        let application = NSApplication.shared
        let controller = AppLibraryController(store: AppLibraryStore(root: root))
        application.setActivationPolicy(.regular)
        application.delegate = controller
        withExtendedLifetime(controller) {
            application.run()
        }
    }
}

@MainActor
private final class AppLibraryController: NSObject, NSApplicationDelegate, NSTableViewDataSource, NSTableViewDelegate {
    private enum LaunchState {
        case starting(UUID)
        case running(UUID, Process)
        case failed(String, URL)

        var runID: UUID? {
            switch self {
            case let .starting(id), let .running(id, _): return id
            case .failed: return nil
            }
        }
    }

    private let store: AppLibraryStore
    private let storageQueue = DispatchQueue(label: "stone.app-library.storage", qos: .userInitiated)
    private let launchQueue = DispatchQueue(label: "stone.app-library.launch", qos: .userInitiated)
    private var apps: [LibraryApp] = []
    private var runtime: AppLibraryRuntime?
    private var launches: [String: LaunchState] = [:]
    private var isLoading = false
    private var isImporting = false
    private var isChoosingAPK = false
    private var loadError: String?
    private var didRequestMarket = false
    private var marketDownload: String?

    private let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 660, height: 470),
                                  styleMask: [.titled, .closable, .miniaturizable, .resizable],
                                  backing: .buffered, defer: false)
    private let navigation = NSSegmentedControl()
    private let libraryView = NSView()
    private let marketView = AppMarketView()
    private let table = NSTableView()
    private let scroller = NSScrollView()
    private let countLabel = NSTextField(labelWithString: "")
    private let emptyLabel = NSTextField(labelWithString: "")
    private let noticeLabel = NSTextField(wrappingLabelWithString: "")
    private let noticeRow = NSStackView()
    private let importProgress = NSProgressIndicator()
    private let importButton = NSButton()
    private let importMenuItem = NSMenuItem()
    private var importTitle: String { text("导入 APK", "Import APK") }
    private var marketSelected: Bool { navigation.selectedSegment == 1 }
    private var canImport: Bool {
        !isLoading && !isImporting && !isChoosingAPK && marketDownload == nil && runtime != nil
    }

    init(store: AppLibraryStore) {
        self.store = store
        super.init()
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        installMenu()
        installWindow()
        loadLibrary()
        window.center()
        window.makeKeyAndOrderFront(nil)
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        true
    }

    private func installMenu() {
        let menu = NSMenu()
        let appMenuEntry = menu.addItem(withTitle: "Stone", action: nil, keyEquivalent: "")
        let appMenu = NSMenu(title: "Stone")
        appMenuEntry.submenu = appMenu
        appMenu.addItem(withTitle: text("退出 Stone", "Quit Stone"),
                        action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")

        let fileTitle = text("文件", "File")
        let fileMenuEntry = menu.addItem(withTitle: fileTitle, action: nil, keyEquivalent: "")
        let fileMenu = NSMenu(title: fileTitle)
        fileMenuEntry.submenu = fileMenu
        fileMenu.autoenablesItems = false
        importMenuItem.title = importTitle
        importMenuItem.action = #selector(chooseAPK)
        importMenuItem.keyEquivalent = "o"
        importMenuItem.target = self
        fileMenu.addItem(importMenuItem)
        fileMenu.addItem(withTitle: text("关闭", "Close"),
                         action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")
        NSApplication.shared.mainMenu = menu
    }

    private func installWindow() {
        window.title = "Stone"
        window.contentMinSize = NSSize(width: 480, height: 310)
        window.isReleasedWhenClosed = false
        let content = NSView()
        window.contentView = content

        navigation.segmentCount = 2
        navigation.setLabel(text("应用库", "Library"), forSegment: 0)
        navigation.setLabel(text("应用市场", "App Market"), forSegment: 1)
        navigation.selectedSegment = 0
        navigation.target = self
        navigation.action = #selector(selectSection)
        navigation.translatesAutoresizingMaskIntoConstraints = false
        content.addSubview(navigation)

        let divider = NSBox()
        divider.boxType = .separator
        divider.translatesAutoresizingMaskIntoConstraints = false
        content.addSubview(divider)

        marketView.isHidden = true
        marketView.refreshCatalog = { [weak self] in self?.loadMarket(refresh: true) }
        marketView.actionsForApp = { [weak self] app in self?.marketActions(for: app) ?? [] }
        for view in [libraryView, marketView] {
            view.translatesAutoresizingMaskIntoConstraints = false
            content.addSubview(view)
            NSLayoutConstraint.activate([
                view.leadingAnchor.constraint(equalTo: content.leadingAnchor, constant: 24),
                view.trailingAnchor.constraint(equalTo: content.trailingAnchor, constant: -24),
                view.topAnchor.constraint(equalTo: divider.bottomAnchor, constant: 15),
                view.bottomAnchor.constraint(equalTo: content.bottomAnchor, constant: -20),
            ])
        }
        NSLayoutConstraint.activate([
            navigation.centerXAnchor.constraint(equalTo: content.centerXAnchor),
            navigation.topAnchor.constraint(equalTo: content.topAnchor, constant: 12),
            divider.topAnchor.constraint(equalTo: navigation.bottomAnchor, constant: 10),
            divider.leadingAnchor.constraint(equalTo: content.leadingAnchor),
            divider.trailingAnchor.constraint(equalTo: content.trailingAnchor),
        ])

        countLabel.font = .systemFont(ofSize: 22, weight: .semibold)
        countLabel.setContentHuggingPriority(.defaultHigh, for: .horizontal)
        importButton.title = importTitle
        importButton.bezelStyle = .rounded
        importButton.target = self
        importButton.action = #selector(chooseAPK)
        importButton.setContentHuggingPriority(.required, for: .horizontal)
        importProgress.style = .spinning
        importProgress.controlSize = .small
        importProgress.isDisplayedWhenStopped = false
        let header = NSStackView(views: [countLabel, NSView(), importProgress, importButton])
        header.spacing = 9
        header.alignment = .centerY

        let column = NSTableColumn(identifier: NSUserInterfaceItemIdentifier("app"))
        column.resizingMask = .autoresizingMask
        table.addTableColumn(column)
        table.headerView = nil
        table.style = .plain
        table.autoresizingMask = [.width]
        table.columnAutoresizingStyle = .lastColumnOnlyAutoresizingStyle
        table.rowHeight = 57
        table.intercellSpacing = NSSize(width: 0, height: 1)
        table.selectionHighlightStyle = .none
        table.dataSource = self
        table.delegate = self
        table.setAccessibilityLabel(text("应用", "Apps"))
        scroller.documentView = table
        scroller.hasVerticalScroller = true
        scroller.autohidesScrollers = true

        let body = NSView()
        emptyLabel.textColor = .secondaryLabelColor
        emptyLabel.alignment = .center
        for view in [scroller, emptyLabel] {
            view.translatesAutoresizingMaskIntoConstraints = false
            body.addSubview(view)
        }
        NSLayoutConstraint.activate([
            scroller.leadingAnchor.constraint(equalTo: body.leadingAnchor),
            scroller.trailingAnchor.constraint(equalTo: body.trailingAnchor),
            scroller.topAnchor.constraint(equalTo: body.topAnchor),
            scroller.bottomAnchor.constraint(equalTo: body.bottomAnchor),
            emptyLabel.centerXAnchor.constraint(equalTo: body.centerXAnchor),
            emptyLabel.centerYAnchor.constraint(equalTo: body.centerYAnchor),
        ])

        let retry = NSButton(title: text("重试", "Retry"), target: self, action: #selector(loadLibrary))
        retry.setContentHuggingPriority(.required, for: .horizontal)
        retry.setContentCompressionResistancePriority(.required, for: .horizontal)
        noticeLabel.textColor = .secondaryLabelColor
        noticeLabel.maximumNumberOfLines = 3
        noticeLabel.lineBreakMode = .byTruncatingTail
        noticeRow.alignment = .firstBaseline
        noticeRow.addArrangedSubview(noticeLabel)
        noticeRow.addArrangedSubview(retry)

        let layout = NSStackView(views: [header, body, noticeRow])
        layout.orientation = .vertical
        layout.alignment = .leading
        layout.spacing = 14
        layout.translatesAutoresizingMaskIntoConstraints = false
        libraryView.addSubview(layout)
        NSLayoutConstraint.activate([
            layout.leadingAnchor.constraint(equalTo: libraryView.leadingAnchor),
            layout.trailingAnchor.constraint(equalTo: libraryView.trailingAnchor),
            layout.topAnchor.constraint(equalTo: libraryView.topAnchor),
            layout.bottomAnchor.constraint(equalTo: libraryView.bottomAnchor),
            header.widthAnchor.constraint(equalTo: layout.widthAnchor),
            body.widthAnchor.constraint(equalTo: layout.widthAnchor),
            noticeRow.widthAnchor.constraint(equalTo: layout.widthAnchor),
        ])
    }

    @objc private func selectSection() {
        libraryView.isHidden = marketSelected
        marketView.isHidden = !marketSelected
        if marketSelected && !didRequestMarket && !isLoading { loadMarket() }
    }

    private func loadMarket(refresh: Bool = false) {
        guard !marketView.isLoading else { return }
        guard let runtime else {
            if let loadError { marketView.showFailure(loadError) }
            if refresh { loadLibrary() }
            return
        }
        didRequestMarket = true
        marketView.beginLoading(featured: (try? AppMarket.featured()) ?? [])
        let locale = (Locale.preferredLanguages.first ?? "en").replacingOccurrences(of: "_", with: "-")
        let cacheKey = locale.replacingOccurrences(of: "[^A-Za-z0-9-]", with: "-", options: .regularExpression)
        let cache = store.root.appendingPathComponent("Market", isDirectory: true)
            .appendingPathComponent("catalog-\(cacheKey).json")
        let market = AppMarket(python: runtime.python)
        Task { [weak self] in
            do {
                let result = try await market.load(cache: cache, locale: locale, refresh: refresh)
                self?.marketView.showCatalog(result)
            } catch {
                self?.marketView.showFailure(error.localizedDescription)
            }
        }
    }

    @objc private func loadLibrary() {
        guard !isLoading, !isImporting, marketDownload == nil else { return }
        isLoading = true
        loadError = nil
        updateWindow()
        let store = self.store
        storageQueue.async { [weak self] in
            let saved = Result { try store.apps() }
            let configuration = Result { try AppLibraryRuntime.load() }
            DispatchQueue.main.async {
                guard let self else { return }
                self.isLoading = false
                switch saved {
                case let .success(apps): self.apps = apps
                case let .failure(error): self.loadError = error.localizedDescription
                }
                switch configuration {
                case let .success(runtime): self.runtime = runtime
                case let .failure(error):
                    self.runtime = nil
                    if self.loadError == nil { self.loadError = error.localizedDescription }
                }
                self.updateWindow()
                if self.marketSelected && !self.didRequestMarket { self.loadMarket() }
            }
        }
    }

    private func updateWindow() {
        let count = apps.count
        countLabel.stringValue = text("\(count) 个应用", count == 1 ? "1 app" : "\(count) apps")
        emptyLabel.stringValue = isLoading ? text("正在读取应用…", "Loading apps…") :
            loadError == nil ? text("暂无应用", "No apps") : ""
        emptyLabel.isHidden = !apps.isEmpty
        scroller.isHidden = apps.isEmpty
        noticeLabel.stringValue = loadError ?? ""
        noticeLabel.toolTip = loadError
        noticeRow.isHidden = loadError == nil
        setImportControls()
        table.reloadData()
    }

    private func setImportControls() {
        importButton.isEnabled = canImport
        importMenuItem.isEnabled = canImport
        importButton.title = isImporting ? text("正在导入…", "Importing…") : importTitle
        importProgress.isHidden = !isImporting
        if isImporting {
            importProgress.startAnimation(nil)
        } else {
            importProgress.stopAnimation(nil)
        }
        marketView.reloadActions()
    }

    @objc private func chooseAPK() {
        guard canImport, let runtime else { return }
        let panel = NSOpenPanel()
        panel.title = importTitle
        panel.prompt = text("导入", "Import")
        panel.canChooseDirectories = false
        panel.canChooseFiles = true
        panel.allowsMultipleSelection = false
        if let apk = UTType(filenameExtension: "apk") { panel.allowedContentTypes = [apk] }
        isChoosingAPK = true
        setImportControls()
        panel.beginSheetModal(for: window) { [weak self] response in
            guard let self else { return }
            self.isChoosingAPK = false
            if response == .OK, let source = panel.url {
                self.importAPK(source, aapt2: runtime.aapt2)
            } else {
                self.setImportControls()
            }
        }
    }

    private func importAPK(_ source: URL, aapt2: URL) {
        isImporting = true
        setImportControls()
        let store = self.store
        storageQueue.async { [weak self] in
            let imported = Result {
                let app = try store.importAPK(source, aapt2: aapt2)
                return (app, Result { try store.apps() })
            }
            DispatchQueue.main.async {
                guard let self else { return }
                self.isImporting = false
                switch imported {
                case let .success((app, refreshed)):
                    self.showImportedApp(app, refreshed: refreshed)
                case let .failure(error):
                    self.setImportControls()
                    self.showAlert(text("导入失败", "Import failed"), detail: error.localizedDescription)
                }
            }
        }
    }

    private func showImportedApp(_ app: LibraryApp, refreshed: Result<[LibraryApp], Error>) {
        switch refreshed {
        case .success(let apps):
            self.apps = apps
            loadError = nil
        case .failure(let error):
            apps.append(app)
            loadError = error.localizedDescription
        }
        updateWindow()
    }

    @objc private func downloadMarketApp(_ sender: NSButton) {
        guard canImport, let runtime, let id = sender.identifier?.rawValue,
              let app = marketView.app(withID: id), !apps.contains(where: { $0.id == id }) else { return }
        marketDownload = id
        setImportControls()
        let store = self.store
        let market = AppMarket(python: runtime.python)
        Task { [weak self] in
            do {
                let imported = try await market.downloadAndImport(app, into: store, aapt2: runtime.aapt2)
                let refreshed = await Task.detached(priority: .userInitiated) {
                    Result { try store.apps() }
                }.value
                guard let self else { return }
                self.marketDownload = nil
                self.showImportedApp(imported, refreshed: refreshed)
            } catch {
                guard let self else { return }
                self.marketDownload = nil
                self.setImportControls()
                self.showAlert(text("下载失败", "Download failed"), detail: error.localizedDescription)
            }
        }
    }

    private func marketActions(for app: MarketApp) -> [NSView] {
        if let installed = apps.first(where: { $0.id == app.id }) {
            return launchControls(for: installed)
        }
        let title = marketDownload == app.id ? text("正在下载…", "Downloading…") : text("下载并导入", "Download & Import")
        let button = rowButton(title, action: #selector(downloadMarketApp), id: app.id)
        button.setAccessibilityLabel("\(title) \(app.name)")
        button.isEnabled = canImport
        return [button]
    }

    func numberOfRows(in tableView: NSTableView) -> Int {
        apps.count
    }

    func tableView(_ tableView: NSTableView, shouldSelectRow row: Int) -> Bool {
        false
    }

    func tableView(_ tableView: NSTableView, viewFor tableColumn: NSTableColumn?, row: Int) -> NSView? {
        let app = apps[row]
        let icon = NSImageView()
        icon.image = NSImage(systemSymbolName: "square.grid.2x2.fill", accessibilityDescription: nil)
        icon.symbolConfiguration = NSImage.SymbolConfiguration(pointSize: 22, weight: .regular)
        icon.contentTintColor = .secondaryLabelColor

        let name = NSTextField(labelWithString: app.name)
        name.font = .systemFont(ofSize: 13, weight: .semibold)
        let details = [app.packageName, app.versionName].compactMap { $0 }.joined(separator: "  ·  ")
        let metadata = NSTextField(labelWithString: details)
        metadata.font = .systemFont(ofSize: 11)
        metadata.textColor = .secondaryLabelColor
        for label in [name, metadata] {
            label.lineBreakMode = .byTruncatingTail
            label.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        }
        let identity = NSStackView(views: [name, metadata])
        identity.orientation = .vertical
        identity.alignment = .leading
        identity.spacing = 3

        let cell = NSView()
        let layout = NSStackView(views: [icon, identity, NSView()] + launchControls(for: app))
        layout.alignment = .centerY
        layout.spacing = 10
        layout.translatesAutoresizingMaskIntoConstraints = false
        let separator = NSBox()
        separator.boxType = .separator
        separator.translatesAutoresizingMaskIntoConstraints = false
        cell.addSubview(layout)
        cell.addSubview(separator)
        NSLayoutConstraint.activate([
            icon.widthAnchor.constraint(equalToConstant: 27),
            layout.leadingAnchor.constraint(equalTo: cell.leadingAnchor, constant: 8),
            layout.trailingAnchor.constraint(equalTo: cell.trailingAnchor, constant: -8),
            layout.centerYAnchor.constraint(equalTo: cell.centerYAnchor),
            separator.leadingAnchor.constraint(equalTo: cell.leadingAnchor),
            separator.trailingAnchor.constraint(equalTo: cell.trailingAnchor),
            separator.bottomAnchor.constraint(equalTo: cell.bottomAnchor),
        ])
        return cell
    }

    private func launchControls(for app: LibraryApp) -> [NSView] {
        let open = rowButton(text("打开", "Open"), action: #selector(openAPK), id: app.id)
        open.setAccessibilityLabel(text("打开 \(app.name)", "Open \(app.name)"))
        open.isEnabled = runtime != nil && !isLoading
        switch launches[app.id] {
        case .starting?:
            open.title = text("正在启动…", "Starting…")
            open.setAccessibilityLabel(open.title)
            open.isEnabled = false
        case .running?:
            open.title = text("运行中", "Running")
            open.setAccessibilityLabel(open.title)
            open.isEnabled = false
        case .failed?:
            let failure = rowButton(text("启动失败", "Launch failed"), action: #selector(showLaunchFailure), id: app.id)
            failure.bezelStyle = .inline
            return [failure, open]
        case nil:
            break
        }
        return [open]
    }

    private func rowButton(_ title: String, action: Selector, id: String) -> NSButton {
        let button = NSButton(title: title, target: self, action: action)
        button.identifier = NSUserInterfaceItemIdentifier(id)
        button.setContentHuggingPriority(.required, for: .horizontal)
        button.setContentCompressionResistancePriority(.required, for: .horizontal)
        return button
    }

    @objc private func openAPK(_ sender: NSButton) {
        guard let id = sender.identifier?.rawValue, let app = apps.first(where: { $0.id == id }),
              !isLoading, let runtime, launches[id]?.runID == nil else { return }
        let runID = UUID()
        launches[id] = .starting(runID)
        reloadRow(id)
        let store = self.store
        launchQueue.async { [weak self] in
            let log = runtime.logURL(for: app, store: store)
            do {
                let process = try runtime.launch(app, store: store) { [weak self] status in
                    DispatchQueue.main.async {
                        guard let self, self.launches[id]?.runID == runID else { return }
                        self.launches[id] = status == 0 ? nil : .failed(
                            text("应用退出，状态码 \(status)。", "The app exited with status \(status)."), log)
                        self.reloadRow(id)
                    }
                }
                DispatchQueue.main.async {
                    // A fast exit can arrive before the spawn result reaches the main queue.
                    guard let self, self.launches[id]?.runID == runID else { return }
                    self.launches[id] = .running(runID, process)
                    self.reloadRow(id)
                }
            } catch {
                DispatchQueue.main.async {
                    guard let self, self.launches[id]?.runID == runID else { return }
                    self.launches[id] = .failed(error.localizedDescription, log)
                    self.reloadRow(id)
                }
            }
        }
    }

    private func reloadRow(_ id: String) {
        guard let row = apps.firstIndex(where: { $0.id == id }) else { return }
        table.reloadData(forRowIndexes: IndexSet(integer: row), columnIndexes: IndexSet(integer: 0))
        marketView.reloadActions(for: id)
    }

    @objc private func showLaunchFailure(_ sender: NSButton) {
        guard let id = sender.identifier?.rawValue, case let .failed(detail, log)? = launches[id] else { return }
        showAlert(text("启动失败", "Launch failed"), detail: detail, log: log)
    }

    private func showAlert(_ title: String, detail: String, log: URL? = nil) {
        let alert = NSAlert()
        alert.alertStyle = .warning
        alert.messageText = title
        alert.informativeText = detail
        alert.addButton(withTitle: text("好", "OK"))
        let availableLog = log.flatMap { FileManager.default.isReadableFile(atPath: $0.path) ? $0 : nil }
        if availableLog != nil { alert.addButton(withTitle: text("打开日志", "Open Log")) }
        alert.beginSheetModal(for: window) { response in
            if response == .alertSecondButtonReturn, let availableLog {
                NSWorkspace.shared.open(availableLog)
            }
        }
    }
}
