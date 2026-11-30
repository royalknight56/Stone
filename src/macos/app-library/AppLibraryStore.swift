import CryptoKit
import Darwin
import Foundation

struct LibraryApp: Codable, Identifiable, Sendable {
    let packageName: String
    let name: String
    let versionName: String?

    var id: String { packageName }
}

struct AppLibraryStore: Sendable {
    let root: URL

    init(root: URL) {
        self.root = root
    }

    var appData: URL { root.appendingPathComponent("profiles", isDirectory: true) }

    func apps() throws -> [LibraryApp] {
        let files = FileManager.default
        let directories: [URL]
        do {
            try requireDirectory(packages)
            directories = try files.contentsOfDirectory(at: packages, includingPropertiesForKeys: nil,
                                                        options: [.skipsHiddenFiles])
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
            return []
        }
        return try directories.map { directory in
            try requireDirectory(directory)
            let metadata = directory.appendingPathComponent("app.json")
            guard try isRegularFile(metadata) else { throw StoreError.invalidLibrary }
            let app = try JSONDecoder().decode(LibraryApp.self, from: Data(contentsOf: metadata))
            guard Self.validPackageName(app.packageName),
                  directory.lastPathComponent == packageDirectory(app.packageName).lastPathComponent,
                  try isRegularFile(apkURL(for: app)) else { throw StoreError.invalidLibrary }
            return app
        }.sorted { first, second in
            let order = first.name.localizedStandardCompare(second.name)
            return order == .orderedSame ? first.packageName < second.packageName : order == .orderedAscending
        }
    }

    func importAPK(_ source: URL, aapt2: URL) throws -> LibraryApp {
        let scoped = source.startAccessingSecurityScopedResource()
        defer { if scoped { source.stopAccessingSecurityScopedResource() } }
        guard source.isFileURL, try isRegularFile(source) else { throw StoreError.invalidSource }

        let files = FileManager.default
        try files.createDirectory(at: packages, withIntermediateDirectories: true,
                                  attributes: [.posixPermissions: 0o700])
        try requireDirectory(packages)
        let staging = packages.appendingPathComponent(".import-\(UUID().uuidString)", isDirectory: true)
        try files.createDirectory(at: staging, withIntermediateDirectories: false,
                                  attributes: [.posixPermissions: 0o700])
        defer { try? files.removeItem(at: staging) }

        let stagedAPK = staging.appendingPathComponent("base.apk")
        try files.copyItem(at: source, to: stagedAPK)
        guard try isRegularFile(stagedAPK) else { throw StoreError.invalidSource }
        try files.setAttributes([.posixPermissions: 0o400], ofItemAtPath: stagedAPK.path)
        let app = try Self.inspect(stagedAPK, aapt2: aapt2)
        let metadata = try JSONEncoder().encode(app)
        try metadata.write(to: staging.appendingPathComponent("app.json"), options: .atomic)

        // Publish the APK and its metadata together and keep any existing import in place.
        let target = packageDirectory(app.packageName)
        let failure = staging.withUnsafeFileSystemRepresentation { sourcePath in
            target.withUnsafeFileSystemRepresentation { destinationPath -> Int32 in
                guard let sourcePath, let destinationPath else { return EINVAL }
                return renamex_np(sourcePath, destinationPath, UInt32(RENAME_EXCL)) == 0 ? 0 : errno
            }
        }
        if failure == EEXIST { throw StoreError.alreadyImported(app.packageName) }
        if failure != 0 { throw NSError(domain: NSPOSIXErrorDomain, code: Int(failure)) }
        return app
    }

    func apkURL(for app: LibraryApp) -> URL {
        packageDirectory(app.packageName).appendingPathComponent("base.apk")
    }

    private var packages: URL { root.appendingPathComponent("packages", isDirectory: true) }

    private func packageDirectory(_ name: String) -> URL {
        // Android package names are case-sensitive even when the host volume is not.
        let key = SHA256.hash(data: Data(name.utf8)).map { String(format: "%02x", $0) }.joined()
        return packages.appendingPathComponent(key, isDirectory: true)
    }

    private func requireDirectory(_ url: URL) throws {
        let values = try url.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey])
        guard values.isDirectory == true, values.isSymbolicLink != true else { throw StoreError.invalidLibrary }
    }

    private func isRegularFile(_ url: URL) throws -> Bool {
        let values = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
        return values.isRegularFile == true && values.isSymbolicLink != true
    }

    private static func inspect(_ apk: URL, aapt2: URL) throws -> LibraryApp {
        let process = Process()
        let output = Pipe()
        process.executableURL = aapt2
        process.arguments = ["dump", "badging", apk.path]
        process.standardOutput = output
        process.standardError = FileHandle.nullDevice
        do { try process.run() }
        catch { throw StoreError.toolUnavailable }

        // Drain before waiting so a large resources table cannot fill the subprocess pipe.
        var badging = Data()
        let maximum = 1024 * 1024
        while let chunk = try output.fileHandleForReading.read(upToCount: 64 * 1024), !chunk.isEmpty {
            badging.append(contentsOf: chunk.prefix(maximum - badging.count))
        }
        process.waitUntilExit()
        guard process.terminationStatus == 0 else { throw StoreError.invalidAPK }

        let lines = badging.split(separator: 10).map { String(decoding: $0, as: UTF8.self) }
        let packagePrefix = "package: name='"
        guard let package = lines.first, package.hasPrefix(packagePrefix),
              let end = package.dropFirst(packagePrefix.count).firstIndex(of: "'") else {
            throw StoreError.invalidAPK
        }
        let packageName = String(package.dropFirst(packagePrefix.count)[..<end])
        guard validPackageName(packageName) else { throw StoreError.invalidAPK }
        guard package.range(of: #"' split='[^']+'"#, options: .regularExpression) == nil else {
            throw StoreError.splitAPK
        }
        guard lines.contains(where: { $0.hasPrefix("launchable-activity: name='") }) else {
            throw StoreError.missingLauncher
        }

        let version = package.range(of: " versionName='").flatMap { start -> String? in
            let tail = package[start.upperBound...]
            guard let end = tail.range(of: "'(?= [A-Za-z][A-Za-z0-9]*='|$)", options: .regularExpression) else {
                return nil
            }
            return cleaned(tail[..<end.lowerBound])
        }
        let labelPrefix = "application-label:'"
        let label = lines.first(where: { $0.hasPrefix(labelPrefix) && $0.hasSuffix("'") })
            .flatMap { cleaned($0.dropFirst(labelPrefix.count).dropLast()) }
        let fallbackPrefix = "application: label='"
        let defaultLabel = lines.first(where: { $0.hasPrefix(fallbackPrefix) }).flatMap { line -> String? in
            let tail = line.dropFirst(fallbackPrefix.count)
            guard let end = tail.range(of: "' icon='", options: .backwards) else { return nil }
            return cleaned(tail[..<end.lowerBound])
        }
        return LibraryApp(packageName: packageName, name: label ?? defaultLabel ?? packageName, versionName: version)
    }

    private static func cleaned(_ field: Substring) -> String? {
        let text = field.trimmingCharacters(in: .whitespacesAndNewlines)
        return text.isEmpty ? nil : text
    }

    private static func validPackageName(_ name: String) -> Bool {
        let match = name.range(of: #"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+"#,
                               options: .regularExpression)
        return match == name.startIndex..<name.endIndex
    }

    private enum StoreError: LocalizedError {
        case invalidSource, invalidAPK, splitAPK, missingLauncher, invalidLibrary, toolUnavailable, alreadyImported(String)

        var errorDescription: String? {
            switch self {
            case .invalidSource: return "Choose an APK file to import."
            case .invalidAPK: return "Could not read a valid Android package from this APK."
            case .splitAPK: return "Choose a standalone APK. The selected file is one part of a split Android app."
            case .missingLauncher: return "This APK does not provide a launcher activity."
            case .invalidLibrary: return "An entry in the Stone app library is invalid."
            case .toolUnavailable: return "Could not start aapt2 to read the APK."
            case .alreadyImported(let name): return "\(name) is already in the app library."
            }
        }
    }
}
