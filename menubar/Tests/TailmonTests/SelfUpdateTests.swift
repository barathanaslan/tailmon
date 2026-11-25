// One-click update: which archive a release offers, which copies may replace
// themselves, and the path from an archive to a replaced app, run for real on
// a stand-in app in a temporary folder (ditto, codesign and the swap are the
// real ones; only GitHub is a local file).
import XCTest

@testable import Tailmon

final class SelfUpdateTests: XCTestCase {
    private let bundleID = "com.bosphorify.tailmon.menubar"
    private let hex = String(repeating: "ab", count: 32)

    // MARK: - The release's archive

    private func release(tag: String = "v0.4.4", name: String = "Tailmon-0.4.4.zip",
                         url: String = "https://github.com/barathanaslan/tailmon/releases/download/v0.4.4/Tailmon-0.4.4.zip",
                         digest: String? = nil) -> Data {
        let d = digest.map { #","digest":"\#($0)""# } ?? ""
        return Data(#"""
        {"tag_name":"\#(tag)","html_url":"https://github.com/barathanaslan/tailmon/releases/tag/\#(tag)","assets":[
          {"name":"checksums.txt","browser_download_url":"https://github.com/barathanaslan/tailmon/releases/download/\#(tag)/checksums.txt","digest":"sha256:\#(hex)"},
          {"name":"\#(name)","browser_download_url":"\#(url)"\#(d)}]}
        """#.utf8)
    }

    func testParseArchive() throws {
        let a = try XCTUnwrap(SelfUpdate.parseArchive(release(digest: "sha256:" + hex.uppercased())))
        XCTAssertEqual(a.version, "0.4.4")
        XCTAssertEqual(a.url.absoluteString, "https://github.com/barathanaslan/tailmon/releases/download/v0.4.4/Tailmon-0.4.4.zip")
        XCTAssertEqual(a.sha256, hex) // lowercased

        XCTAssertNil(SelfUpdate.parseArchive(release()), "no digest: nothing to check the download against")
        XCTAssertNil(SelfUpdate.parseArchive(release(digest: "sha256:abc")), "digest too short")
        XCTAssertNil(SelfUpdate.parseArchive(release(digest: "md5:" + hex)), "not a SHA-256")
        XCTAssertNil(SelfUpdate.parseArchive(release(name: "Tailmon-0.4.3.zip", digest: "sha256:" + hex)),
                     "archive of another version")
        XCTAssertNil(SelfUpdate.parseArchive(
            release(url: "https://example.com/Tailmon-0.4.4.zip", digest: "sha256:" + hex)), "not this repository's release")
        XCTAssertNil(SelfUpdate.parseArchive(Data(#"{"tag_name":"v0.4.4","html_url":"https://x"}"#.utf8)), "no assets")
        XCTAssertNil(SelfUpdate.parseArchive(Data(#"{"message":"API rate limit exceeded"}"#.utf8)))
    }

    // MARK: - Which copies replace themselves

    func testCanReplace() {
        let app = URL(fileURLWithPath: "/Applications/Tailmon.app")
        let own = ["/Applications/Tailmon.app/Contents/Resources/tailmon", "agent"]
        let yes: (String) -> Bool = { _ in true }
        XCTAssertTrue(SelfUpdate.canReplace(bundle: app, service: own, isWritable: yes), "cask copy: its own agent")
        XCTAssertTrue(SelfUpdate.canReplace(bundle: app, service: nil, isWritable: yes), "no agent registered yet")
        XCTAssertFalse(SelfUpdate.canReplace(bundle: app, service: ["/Users/x/bin/tailmon", "agent"], isWritable: yes),
                       "agent installed another way: app and agent would part versions")
        XCTAssertFalse(SelfUpdate.canReplace(
            bundle: app, service: ["/Applications/Tailmon.app.old/Contents/Resources/tailmon"], isWritable: yes),
            "a path that only starts like the bundle")
        XCTAssertFalse(SelfUpdate.canReplace(bundle: app, service: own, isWritable: { $0 != "/Applications" }),
                       "folder not writable")
        XCTAssertFalse(SelfUpdate.canReplace(bundle: app, service: own, isWritable: { $0 == "/Applications" }),
                       "bundle not writable")
        XCTAssertFalse(SelfUpdate.canReplace(
            bundle: URL(fileURLWithPath: "/private/var/folders/x/AppTranslocation/1234/d/Tailmon.app"),
            service: nil, isWritable: yes), "translocated")
        XCTAssertFalse(SelfUpdate.canReplace(
            bundle: URL(fileURLWithPath: "/x/.build/debug/Tailmon"), service: nil, isWritable: yes), "not an app bundle")
    }

    func testAgentServiceAndReinstallArguments() throws {
        let dir = try scratchFolder()
        let plist = dir.appendingPathComponent("agent.plist")
        XCTAssertNil(SelfUpdate.agentService(plist: plist), "no service registered")
        let args = ["/Applications/Tailmon.app/Contents/Resources/tailmon", "agent", "--port", "7044"]
        try PropertyListSerialization.data(
            fromPropertyList: ["Label": "com.bosphorify.tailmon", "ProgramArguments": args], format: .xml, options: 0
        ).write(to: plist)
        XCTAssertEqual(SelfUpdate.agentService(plist: plist), args)
        XCTAssertEqual(SelfUpdate.reinstallArguments(service: args),
                       ["service", "install", "--bin", args[0], "--port", "7044"])
        XCTAssertEqual(SelfUpdate.reinstallArguments(service: [args[0], "agent"]),
                       ["service", "install", "--bin", args[0]])
    }

    // MARK: - From an archive to a replaced app

    private func scratchFolder() throws -> URL {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("tailmon-selfupdate-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        return dir
    }

    /// A small real app bundle (a copy of /usr/bin/true, signed ad hoc like
    /// Tailmon.app), in `folder`.
    private func makeApp(in folder: URL, version: String, id: String? = nil, marker: String) throws -> URL {
        let app = folder.appendingPathComponent("Tailmon.app")
        let macos = app.appendingPathComponent("Contents/MacOS")
        let fm = FileManager.default
        try fm.createDirectory(at: macos, withIntermediateDirectories: true)
        try fm.createDirectory(at: app.appendingPathComponent("Contents/Resources"), withIntermediateDirectories: true)
        try fm.copyItem(at: URL(fileURLWithPath: "/usr/bin/true"), to: macos.appendingPathComponent("Tailmon"))
        try Data(marker.utf8).write(to: app.appendingPathComponent("Contents/Resources/marker"))
        let info: [String: Any] = [
            "CFBundleIdentifier": id ?? bundleID, "CFBundleShortVersionString": version,
            "CFBundleExecutable": "Tailmon", "CFBundlePackageType": "APPL",
        ]
        try PropertyListSerialization.data(fromPropertyList: info, format: .xml, options: 0)
            .write(to: app.appendingPathComponent("Contents/Info.plist"))
        let sign = SelfUpdate.run("/usr/bin/codesign", ["--force", "--sign", "-", app.path], timeout: 60)
        XCTAssertEqual(sign.status, 0, sign.output)
        return app
    }

    /// The "release": a zip of a stand-in app, the way scripts/release.sh
    /// makes Tailmon-X.zip, and the archive record a release would give.
    private func makeRelease(version: String, appVersion: String? = nil, id: String? = nil) throws -> ReleaseArchive {
        let dir = try scratchFolder()
        let app = try makeApp(in: dir, version: appVersion ?? version, id: id, marker: "new")
        let zip = dir.appendingPathComponent("Tailmon-\(version).zip")
        let ditto = SelfUpdate.run("/usr/bin/ditto", ["-c", "-k", "--keepParent", app.path, zip.path], timeout: 60)
        XCTAssertEqual(ditto.status, 0, ditto.output)
        return ReleaseArchive(version: version, url: zip, sha256: try SelfUpdate.sha256(of: zip))
    }

    private func version(of app: URL) -> String? {
        NSDictionary(contentsOf: app.appendingPathComponent("Contents/Info.plist"))?["CFBundleShortVersionString"] as? String
    }

    private func marker(of app: URL) -> String? {
        try? String(contentsOf: app.appendingPathComponent("Contents/Resources/marker"), encoding: .utf8)
    }

    func testArchiveReplacesTheInstalledCopy() async throws {
        let installed = try makeApp(in: try scratchFolder(), version: "0.4.3", marker: "old")
        let archive = try makeRelease(version: "0.4.4")
        let work = try SelfUpdate.workFolder(for: installed)
        defer { try? FileManager.default.removeItem(at: work) }

        let app = try await SelfUpdate.prepare(
            archive, bundleID: bundleID, current: "0.4.3", work: work, session: .shared)
        XCTAssertTrue(app.resolvingSymlinksInPath().path.hasPrefix(work.resolvingSymlinksInPath().path),
                      "the new app waits in the work folder")
        XCTAssertEqual(version(of: installed), "0.4.3", "nothing outside the work folder is touched before the swap")

        try SelfUpdate.replace(bundle: installed, with: app)
        XCTAssertEqual(version(of: installed), "0.4.4")
        XCTAssertEqual(marker(of: installed), "new", "the old bundle's files are gone, not merged")
        XCTAssertEqual(SelfUpdate.run("/usr/bin/codesign", ["--verify", "--strict", installed.path], timeout: 60).status, 0)
        XCTAssertEqual(SelfUpdate.run(installed.appendingPathComponent("Contents/MacOS/Tailmon").path, [], timeout: 10).status, 0,
                       "the replaced app still runs")
    }

    func testABadArchiveChangesNothing() async throws {
        let installed = try makeApp(in: try scratchFolder(), version: "0.4.3", marker: "old")
        func attempt(_ archive: ReleaseArchive, current: String = "0.4.3") async -> SelfUpdateError? {
            guard let work = try? SelfUpdate.workFolder(for: installed) else { return nil }
            defer { try? FileManager.default.removeItem(at: work) }
            do {
                _ = try await SelfUpdate.prepare(archive, bundleID: bundleID, current: current, work: work, session: .shared)
                return nil
            } catch {
                return error as? SelfUpdateError
            }
        }

        var tampered = try makeRelease(version: "0.4.4")
        tampered.sha256 = hex
        let digest = await attempt(tampered)
        XCTAssertEqual(digest, .digest, "the download is not the file the release names")

        let other = await attempt(try makeRelease(version: "0.4.4", id: "com.example.other"))
        XCTAssertEqual(other, .wrongApp("başka bir uygulama"))

        let mislabeled = await attempt(try makeRelease(version: "0.4.4", appVersion: "0.4.2"))
        XCTAssertEqual(mislabeled, .wrongApp("sürüm 0.4.2, beklenen 0.4.4"))

        let same = await attempt(try makeRelease(version: "0.4.3"))
        XCTAssertEqual(same, .notNewer("0.4.3"))

        var missing = try makeRelease(version: "0.4.4")
        missing.url = missing.url.deletingLastPathComponent().appendingPathComponent("gone.zip")
        if case .download = await attempt(missing) {} else { XCTFail("a missing archive is a download failure") }

        XCTAssertEqual(version(of: installed), "0.4.3")
        XCTAssertEqual(marker(of: installed), "old")
    }

    /// The new copy is opened only after the old process has ended.
    func testRelaunchWaitsForTheOldProcess() throws {
        let dir = try scratchFolder()
        let opened = dir.appendingPathComponent("opened")
        let old = Process()
        old.executableURL = URL(fileURLWithPath: "/bin/sleep")
        old.arguments = ["1.2"]
        try old.run()
        // The opener gets its own arguments first, the bundle last ("open -n <bundle>").
        try SelfUpdate.relaunch(bundle: opened, afterExitOf: old.processIdentifier, opener: ["/usr/bin/touch", "-a"])
        Thread.sleep(forTimeInterval: 0.6)
        XCTAssertFalse(FileManager.default.fileExists(atPath: opened.path), "opened while the old process still ran")
        old.waitUntilExit()
        let deadline = Date().addingTimeInterval(10)
        while !FileManager.default.fileExists(atPath: opened.path), Date() < deadline {
            Thread.sleep(forTimeInterval: 0.1)
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: opened.path), "never opened after the old process ended")
    }

    @MainActor
    func testModelStatusStartsIdle() {
        let model = FleetModel(preview: true)
        XCTAssertNil(model.updateStatus)
        XCTAssertFalse(model.updating)
        XCTAssertFalse(model.updateFailed)
        model.installUpdate() // a preview model never installs anything
        XCTAssertNil(model.updateStatus)
    }
}
