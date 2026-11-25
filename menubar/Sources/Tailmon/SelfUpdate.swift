// One-click update (owner, 2026-11-25): the ⋯ menu's "Yeni sürüm X: güncelle"
// replaces this copy with the release's Tailmon-X.zip and opens it again. No
// Terminal, no Homebrew.
//
// What is trusted: GitHub over HTTPS, twice. The release's description
// (api.github.com) names the app archive and its SHA-256; the archive
// (github.com/…/releases/download/) has to match that digest, unpack to an
// app with this bundle identifier and exactly the announced, newer version,
// and pass codesign's check. The signature is ad hoc, so that check says
// "complete and unmodified", not "from the owner"; who it is from rests on
// GitHub, as it does for the Homebrew cask.
//
// Cost: nothing until the click. Then one API request, one download (a few
// MB), ditto + codesign + xattr, one `tailmon service install` when the agent
// runs from this bundle, and one /bin/sh that waits for this process to end
// and opens the new copy.
import CryptoKit
import Foundation

/// The app archive of a release.
struct ReleaseArchive: Equatable {
    var version: String // "0.4.4", no leading v
    var url: URL
    var sha256: String // lowercase hex
}

enum SelfUpdateError: Error, Equatable {
    case noArchive // the release has no usable Tailmon-X.zip
    case notNewer(String)
    case download(String)
    case digest
    case unpack(String)
    case wrongApp(String)
    case replace(String)

    /// One short line for the header.
    var text: String {
        switch self {
        case .noArchive: "sürümde uygulama arşivi yok"
        case .notNewer(let v): "\(v) bu kopyadan yeni değil"
        case .download(let why): "indirilemedi (\(why))"
        case .digest: "indirilen dosya sürümdekiyle aynı değil"
        case .unpack(let why): "arşiv açılamadı (\(why))"
        case .wrongApp(let why): "arşivdeki uygulama uymuyor (\(why))"
        case .replace(let why): "yerine konamadı (\(why))"
        }
    }
}

enum SelfUpdate {
    /// Archives are taken from this repository's releases only.
    static let downloadPrefix = "https://github.com/barathanaslan/tailmon/releases/download/"

    // MARK: - The release's app archive

    /// GitHub's "latest release" answer: the asset named Tailmon-<version>.zip,
    /// with its download address and digest ("sha256:<hex>").
    static func parseArchive(_ data: Data, downloadPrefix: String = downloadPrefix) -> ReleaseArchive? {
        struct Release: Decodable {
            var tagName: String
            var assets: [Asset]?
        }
        struct Asset: Decodable {
            var name: String
            var browserDownloadUrl: String
            var digest: String?
        }
        guard let r = try? tailmonJSONDecoder().decode(Release.self, from: data) else { return nil }
        let version = r.tagName.hasPrefix("v") ? String(r.tagName.dropFirst()) : r.tagName
        guard let asset = r.assets?.first(where: { $0.name == "Tailmon-\(version).zip" }),
              asset.browserDownloadUrl.hasPrefix(downloadPrefix),
              let url = URL(string: asset.browserDownloadUrl),
              let digest = asset.digest, digest.hasPrefix("sha256:") else { return nil }
        let hex = digest.dropFirst("sha256:".count).lowercased()
        guard hex.count == 64, hex.allSatisfy(\.isHexDigit) else { return nil }
        return ReleaseArchive(version: version, url: url, sha256: hex)
    }

    static func fetchArchive(_ session: URLSession) async -> ReleaseArchive? {
        var req = URLRequest(url: UpdateCheck.latestURL)
        req.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        req.timeoutInterval = 15
        guard let (data, resp) = try? await session.data(for: req),
              (resp as? HTTPURLResponse)?.statusCode == 200 else { return nil }
        return parseArchive(data)
    }

    // MARK: - Whether this copy may replace itself

    /// The agent service's program arguments (the binary first), read from
    /// its LaunchAgent; nil when no service is registered.
    static func agentService(
        plist: URL = FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Library/LaunchAgents/com.bosphorify.tailmon.plist")
    ) -> [String]? {
        guard let data = try? Data(contentsOf: plist),
              let dict = try? PropertyListSerialization.propertyList(from: data, format: nil) as? [String: Any],
              let args = dict["ProgramArguments"] as? [String], !args.isEmpty else { return nil }
        return args
    }

    /// True when the agent service runs the binary inside `bundle`: then a
    /// new bundle also means a new agent, and the service is restarted.
    static func agentIsInside(_ bundle: URL, service: [String]?) -> Bool {
        guard let bin = service?.first else { return false }
        return bin.hasPrefix(bundle.standardizedFileURL.path + "/")
    }

    /// A copy replaces itself when it is an app bundle the user may write,
    /// in a folder the user may write, not running from Gatekeeper's
    /// read-only translocation, and its agent is its own or not there yet.
    /// A copy whose agent was installed some other way (~/bin, a brew
    /// service) is left alone: replacing only the app would leave the two on
    /// different versions.
    static func canReplace(
        bundle: URL, service: [String]?,
        isWritable: (String) -> Bool = FileManager.default.isWritableFile
    ) -> Bool {
        let path = bundle.standardizedFileURL.path
        guard bundle.pathExtension == "app", !path.contains("/AppTranslocation/"),
              isWritable(path), isWritable(bundle.deletingLastPathComponent().path) else { return false }
        return service == nil || agentIsInside(bundle, service: service)
    }

    // MARK: - Download, check, unpack

    static func sha256(of file: URL) throws -> String {
        let data = try Data(contentsOf: file, options: .mappedIfSafe)
        return SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    /// A folder on the bundle's volume, so the final swap is a rename.
    static func workFolder(for bundle: URL) throws -> URL {
        try FileManager.default.url(
            for: .itemReplacementDirectory, in: .userDomainMask, appropriateFor: bundle, create: true)
    }

    /// Downloads the archive into `work`, checks it and unpacks it. Returns
    /// the new app, still inside `work`. Nothing outside `work` is touched.
    static func prepare(
        _ archive: ReleaseArchive, bundleID: String, current: String, work: URL, session: URLSession
    ) async throws -> URL {
        guard UpdateCheck.isNewer(archive.version, than: current) else { throw SelfUpdateError.notNewer(archive.version) }
        let zip = work.appendingPathComponent("Tailmon.zip")
        do {
            let (tmp, resp) = try await session.download(from: archive.url)
            if let http = resp as? HTTPURLResponse, http.statusCode != 200 {
                throw SelfUpdateError.download("HTTP \(http.statusCode)")
            }
            try FileManager.default.moveItem(at: tmp, to: zip)
        } catch let e as SelfUpdateError {
            throw e
        } catch {
            throw SelfUpdateError.download(error.localizedDescription)
        }
        guard (try? sha256(of: zip)) == archive.sha256 else { throw SelfUpdateError.digest }
        return try await Task.detached { try unpack(zip, version: archive.version, bundleID: bundleID, work: work) }.value
    }

    /// Unpacks a checked archive and makes sure it holds the expected app.
    static func unpack(_ zip: URL, version: String, bundleID: String, work: URL) throws -> URL {
        let out = work.appendingPathComponent("unpacked")
        let ditto = run("/usr/bin/ditto", ["-x", "-k", zip.path, out.path], timeout: 120)
        guard ditto.status == 0 else { throw SelfUpdateError.unpack(ditto.firstLine) }
        let apps = ((try? FileManager.default.contentsOfDirectory(at: out, includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.pathExtension == "app" }
        guard apps.count == 1, let app = apps.first else { throw SelfUpdateError.wrongApp("uygulama yok") }

        let info = NSDictionary(contentsOf: app.appendingPathComponent("Contents/Info.plist"))
        guard info?["CFBundleIdentifier"] as? String == bundleID else { throw SelfUpdateError.wrongApp("başka bir uygulama") }
        let found = info?["CFBundleShortVersionString"] as? String ?? "?"
        guard found == version else { throw SelfUpdateError.wrongApp("sürüm \(found), beklenen \(version)") }
        guard let exe = info?["CFBundleExecutable"] as? String,
              FileManager.default.isExecutableFile(atPath: app.appendingPathComponent("Contents/MacOS/\(exe)").path)
        else { throw SelfUpdateError.wrongApp("çalıştırılabilir dosya yok") }
        let sign = run("/usr/bin/codesign", ["--verify", "--deep", "--strict", app.path], timeout: 60)
        guard sign.status == 0 else { throw SelfUpdateError.wrongApp("imza: \(sign.firstLine)") }
        // A download made by this process is not quarantined; make sure, as
        // Gatekeeper would refuse the ad-hoc signed app otherwise.
        _ = run("/usr/bin/xattr", ["-dr", "com.apple.quarantine", app.path], timeout: 30)
        return app
    }

    // MARK: - Swap, agent, relaunch

    /// Puts `newApp` where `bundle` is. The running process keeps the old
    /// files it has open; it is expected to quit right after.
    static func replace(bundle: URL, with newApp: URL) throws {
        do {
            _ = try FileManager.default.replaceItemAt(bundle, withItemAt: newApp)
        } catch {
            throw SelfUpdateError.replace(error.localizedDescription)
        }
    }

    /// The arguments that register the agent service again with the binary
    /// and port it had: `tailmon service install --bin <bin> [--port N]`.
    static func reinstallArguments(service: [String]) -> [String] {
        var args = ["service", "install", "--bin", service[0]]
        if let i = service.firstIndex(where: { $0 == "--port" || $0 == "-port" }), i + 1 < service.count {
            args += ["--port", service[i + 1]]
        }
        return args
    }

    /// Restarts the agent service from the (new) binary at its old path.
    /// Returns a log line.
    static func restartAgent(service: [String]) -> String {
        let r = run(service[0], reinstallArguments(service: service), timeout: 30)
        return r.status == 0
            ? "agent service restarted from the new bundle: \(r.firstLine)"
            : "agent restart exited \(r.status): \(r.output)"
    }

    /// Starts a shell that waits for `pid` to end and then opens `bundle`.
    /// It outlives this process (a child is not ended with its parent).
    ///
    /// `open -n`, not `open`: for some tens of milliseconds after a process
    /// is gone, LaunchServices still lists its app as running, and a plain
    /// `open` in that window "activates" the dead instance and starts nothing
    /// (seen 2026-11-25: open ran 26 ms after the exit, the app's death
    /// reached LaunchServices 58 ms later, "launch 0 items"). -n starts a new
    /// instance whatever that list says; the old one is gone by then, so
    /// there is still exactly one. `opener` is replaced in tests.
    static func relaunch(
        bundle: URL, afterExitOf pid: Int32, opener: [String] = ["/usr/bin/open", "-n"]
    ) throws {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/bin/sh")
        p.arguments = [
            "-c", #"pid="$1"; shift; while /bin/kill -0 "$pid" 2>/dev/null; do /bin/sleep 0.2; done; exec "$@""#,
            "tailmon-relaunch", String(pid),
        ] + opener + [bundle.path]
        p.standardInput = FileHandle.nullDevice
        p.standardOutput = FileHandle.nullDevice
        p.standardError = FileHandle.nullDevice
        try p.run()
    }

    // MARK: - One subprocess, bounded

    struct RunResult {
        var status: Int32
        var output: String
        var firstLine: String { output.split(separator: "\n").first.map(String.init) ?? "" }
    }

    static func run(_ executable: String, _ arguments: [String], timeout: TimeInterval) -> RunResult {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: executable)
        p.arguments = arguments
        p.standardInput = FileHandle.nullDevice
        let out = Pipe()
        p.standardOutput = out
        p.standardError = out
        let killer = DispatchWorkItem { p.terminate() }
        DispatchQueue.global().asyncAfter(deadline: .now() + timeout, execute: killer)
        defer { killer.cancel() }
        do {
            try p.run()
        } catch {
            return RunResult(status: -1, output: error.localizedDescription)
        }
        let text = String(decoding: out.fileHandleForReading.readDataToEndOfFile(), as: UTF8.self)
        p.waitUntilExit()
        return RunResult(status: p.terminationStatus, output: text.trimmingCharacters(in: .whitespacesAndNewlines))
    }
}
