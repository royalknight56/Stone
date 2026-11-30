import Foundation

struct MarketApp: Decodable, Identifiable, Sendable {
    let packageName: String
    let name: String
    let summary: String
    let versionName: String
    let versionCode: Int
    let downloadURL: URL
    let sha256: String
    let size: Int
    let sourceURL: URL

    var id: String { packageName }
}

struct MarketCatalog: Decodable, Sendable {
    let apps: [MarketApp]
    let stale: Bool
}

struct AppMarket: Sendable {
    let python: URL

    static func featured() throws -> [MarketApp] {
        guard let url = Bundle.main.url(forResource: "FeaturedMarketApps", withExtension: "json") else {
            throw MarketError.missingResource
        }
        return try JSONDecoder().decode([MarketApp].self, from: Data(contentsOf: url))
    }

    func load(cache: URL, locale: String, refresh: Bool = false) async throws -> MarketCatalog {
        guard let script = Bundle.main.url(forResource: "market_catalog", withExtension: "py") else {
            throw MarketError.missingResource
        }
        let python = self.python
        return try await Task.detached(priority: .userInitiated) {
            let files = FileManager.default
            let diagnostic = files.temporaryDirectory.appendingPathComponent("stone-market-\(UUID().uuidString).log")
            defer { try? files.removeItem(at: diagnostic) }
            guard files.createFile(atPath: diagnostic.path, contents: nil, attributes: [.posixPermissions: 0o600]) else {
                throw MarketError.catalogUnavailable
            }
            let stderr = try FileHandle(forUpdating: diagnostic)
            defer { try? stderr.close() }

            let output = Pipe()
            let process = Process()
            process.executableURL = python
            process.arguments = ["-E", "-s", script.path, "--cache", cache.path, "--locale", locale]
                + (refresh ? ["--refresh"] : [])
            process.standardInput = FileHandle.nullDevice
            process.standardOutput = output
            process.standardError = stderr
            try process.run()
            let data = try output.fileHandleForReading.readToEnd() ?? Data()
            process.waitUntilExit()
            if process.terminationStatus != 0 {
                try stderr.seek(toOffset: 0)
                let diagnostic = try stderr.read(upToCount: 1_200) ?? Data()
                let detail = String(decoding: diagnostic, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
                throw detail.isEmpty ? MarketError.catalogUnavailable : MarketError.catalogFailed(detail)
            }
            return try JSONDecoder().decode(MarketCatalog.self, from: data)
        }.value
    }

    func downloadAndImport(_ app: MarketApp, into store: AppLibraryStore, aapt2: URL) async throws -> LibraryApp {
        guard app.downloadURL.scheme == "https", app.sourceURL.scheme == "https", app.size > 0 else {
            throw MarketError.invalidDownload
        }
        var request = URLRequest(url: app.downloadURL)
        request.timeoutInterval = 45
        request.setValue(app.sourceURL.absoluteString, forHTTPHeaderField: "Referer")
        // Some publisher CDNs expect a browser-compatible user agent for public APK downloads.
        request.setValue(
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) "
                + "Chrome/131.0.0.0 Safari/537.36 Stone",
            forHTTPHeaderField: "User-Agent"
        )
        let (file, response) = try await URLSession.shared.download(for: request)
        defer { try? FileManager.default.removeItem(at: file) }
        guard let http = response as? HTTPURLResponse, http.statusCode == 200, http.url?.scheme == "https" else {
            throw MarketError.invalidDownload
        }
        return try await Task.detached(priority: .userInitiated) {
            try store.importAPK(file, aapt2: aapt2, expecting: .init(
                packageName: app.packageName, versionCode: app.versionCode, sha256: app.sha256, size: app.size
            ))
        }.value
    }

    private enum MarketError: LocalizedError {
        case missingResource, catalogUnavailable, catalogFailed(String), invalidDownload

        var errorDescription: String? {
            switch self {
            case .missingResource: return "The Stone market resources are missing."
            case .catalogUnavailable: return "Could not load the F-Droid catalog."
            case .catalogFailed(let detail): return detail
            case .invalidDownload: return "The publisher did not return an APK download over HTTPS."
            }
        }
    }
}
