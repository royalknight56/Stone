import Foundation

struct AppLibraryRuntime: Decodable, Sendable {
    let aapt2: URL
    var python: URL { configuration.python.url }
    private let configuration: Configuration

    init(from decoder: any Decoder) throws {
        configuration = try Configuration(from: decoder)
        aapt2 = configuration.aapt2.url
    }

    static func load() throws -> Self {
        guard let resource = Bundle.main.url(forResource: "StoneRuntime", withExtension: "json") else {
            throw RuntimeError.missingConfiguration
        }
        do {
            return try JSONDecoder().decode(Self.self, from: Data(contentsOf: resource))
        } catch {
            throw RuntimeError.invalidConfiguration(error)
        }
    }

    func logURL(for app: LibraryApp, store: AppLibraryStore) -> URL {
        store.apkURL(for: app).deletingLastPathComponent()
            .appendingPathComponent("launch.log", isDirectory: false)
    }

    func launch(
        _ app: LibraryApp,
        store: AppLibraryStore,
        onExit: (@Sendable (Int32) -> Void)? = nil
    ) throws -> Process {
        let files = FileManager.default
        let runner = configuration.runner.url
        guard files.isExecutableFile(atPath: python.path) else {
            throw RuntimeError.unavailable(python)
        }
        guard files.isReadableFile(atPath: runner.path) else {
            throw RuntimeError.unavailable(runner)
        }

        let helper = Bundle.main.bundleURL
            .appendingPathComponent("Contents/Helpers/StoneMacApkWindow.app", isDirectory: true)
        guard let window = Bundle(url: helper)?.executableURL, files.isExecutableFile(atPath: window.path) else {
            throw RuntimeError.unavailable(helper)
        }

        // The Python runner owns a separate TemporaryDirectory per launch and reaps its guests.
        let scratch = store.root.appendingPathComponent("Sessions", isDirectory: true)
        let log = logURL(for: app, store: store)
        try files.createDirectory(at: scratch, withIntermediateDirectories: true,
                                  attributes: [.posixPermissions: 0o700])
        try Data().write(to: log, options: .atomic)
        try files.setAttributes([.posixPermissions: 0o600], ofItemAtPath: log.path)
        let output = try FileHandle(forWritingTo: log)
        defer { try? output.close() }

        var arguments = [
            "-E", "-s", "-u", runner.path,
            "--loader", configuration.loader.url.path,
            "--image", configuration.image.url.path,
            "--art", configuration.art.url.path,
            "--guest", configuration.guest.url.path,
            "--bootstrap-dex", configuration.bootstrapDex.url.path,
            "--window", window.path,
            "--apk", store.apkURL(for: app).path,
            "--app-data", store.appData.path,
            "--scratch", scratch.path,
            "--title=\(app.name)",
        ]
        for (option, path) in [
            ("--guest-gles", configuration.guestGles),
            ("--guest-gralloc-mapper", configuration.guestGrallocMapper),
            ("--angle-dir", configuration.angleDir),
        ] {
            if let path {
                arguments += [option, path.url.path]
            }
        }
        if let provider = configuration.webviewProvider {
            arguments += ["--webview-provider", provider]
        }
        for package in configuration.imagePackages ?? [] {
            arguments += ["--image-package", package]
        }

        let process = Process()
        process.executableURL = python
        process.arguments = arguments
        process.currentDirectoryURL = store.root
        process.environment = [
            "HOME": NSHomeDirectory(),
            "PATH": "/usr/bin:/bin:/usr/sbin:/sbin",
            "TMPDIR": files.temporaryDirectory.path,
            "LC_CTYPE": "UTF-8",
        ]
        process.standardInput = FileHandle.nullDevice
        process.standardOutput = output
        process.standardError = output
        if let onExit {
            process.terminationHandler = { child in
                let status = child.terminationStatus
                onExit(child.terminationReason == .uncaughtSignal ? 128 + status : status)
            }
        }
        try process.run()
        return process
    }

    private struct Configuration: Decodable, Sendable {
        let python: AbsolutePath
        let runner: AbsolutePath
        let aapt2: AbsolutePath
        let loader: AbsolutePath
        let image: AbsolutePath
        let art: AbsolutePath
        let guest: AbsolutePath
        let bootstrapDex: AbsolutePath
        let guestGles: AbsolutePath?
        let guestGrallocMapper: AbsolutePath?
        let angleDir: AbsolutePath?
        let webviewProvider: String?
        let imagePackages: [String]?
    }

    private struct AbsolutePath: Decodable, Sendable {
        let url: URL

        init(from decoder: any Decoder) throws {
            let container = try decoder.singleValueContainer()
            let path = try container.decode(String.self)
            guard path.hasPrefix("/"), !path.utf8.contains(0) else {
                throw DecodingError.dataCorruptedError(in: container, debugDescription: "Expected an absolute path.")
            }
            url = URL(fileURLWithPath: path)
        }
    }

    private enum RuntimeError: LocalizedError {
        case missingConfiguration
        case invalidConfiguration(Error)
        case unavailable(URL)

        var errorDescription: String? {
            switch self {
            case .missingConfiguration:
                return "The Stone runtime configuration is missing."
            case .invalidConfiguration(let error):
                return "The Stone runtime configuration could not be read. \(error)"
            case .unavailable(let url):
                return "The Stone runtime item is unavailable at \(url.path)."
            }
        }
    }
}
