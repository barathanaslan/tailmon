import XCTest

@testable import Tailmon

final class PresenceTests: XCTestCase {
    private let start = Date(timeIntervalSince1970: 1_820_000_000)

    @MainActor
    func testShutdownOutageAndRecoveryAcrossMenuSurfaces() throws {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "Fixtures/fleet-v3", withExtension: "json"))
        var report = try tailmonJSONDecoder().decode(Report.self, from: Data(contentsOf: url))
        let index = try XCTUnwrap(report.hosts.firstIndex { $0.os == "windows" && $0.isLive })
        let key = HostKey.of(report.hosts[index])
        report.hosts = [report.hosts[index]]
        let model = FleetModel(preview: true)
        model.preloadAgents([key])
        let formatter = ISO8601DateFormatter()
        func apply(_ status: DevicePresence, evidence: Double, received: Double, stale: Bool = false) {
            report.hosts[0].status = status.rawValue
            report.hosts[0].presenceAt = formatter.string(from: start.addingTimeInterval(evidence))
            report.hosts[0].statsStale = stale
            model.apply(report, now: start.addingTimeInterval(received))
        }
        func check(_ status: DevicePresence, at seconds: Double, card: Bool,
                   file: StaticString = #filePath, line: UInt = #line) throws {
            let host = try XCTUnwrap(model.shownHosts.first, file: file, line: line)
            XCTAssertEqual(host.presence, status, file: file, line: line)
            XCTAssertEqual(model.shownHosts.filter(\.isLive).count, status == .live ? 1 : 0, file: file, line: line)
            XCTAssertEqual(model.isCard(host), card, file: file, line: line)
            XCTAssertEqual(model.currentBadges(now: start.addingTimeInterval(seconds)).first?.status, status, file: file, line: line)
        }

        model.restore(report, saved: start.addingTimeInterval(-3600))
        XCTAssertEqual(model.shownHosts.first?.presence, .unknown)
        apply(.live, evidence: 0, received: 0)
        model.menuOpen = true
        model.toggleExpanded(model.shownHosts[0])
        try check(.live, at: 0, card: true)
        apply(.live, evidence: 1, received: 3, stale: true)
        try check(.live, at: 3, card: true)
        XCTAssertTrue(model.shownHosts[0].hasStaleStats)
        apply(.offline, evidence: 10, received: 10, stale: true)
        try check(.offline, at: 10, card: false)
        XCTAssertFalse(model.fleetRequestURL().absoluteString.contains("procs="))
        apply(.live, evidence: 3, received: 11, stale: true)
        try check(.offline, at: 11, card: false)
        apply(.live, evidence: 20, received: 20, stale: true)
        try check(.live, at: 20, card: false)
        apply(.live, evidence: 22, received: 22)
        try check(.live, at: 22, card: true)
        XCTAssertTrue(model.fleetRequestURL().absoluteString.contains("procs="))
        apply(.live, evidence: 22, received: 4000, stale: true)
        try check(.unknown, at: 4000, card: false)
        apply(.live, evidence: 4001, received: 4001)
        model.setNetworkAvailable(false, now: start.addingTimeInterval(4002))
        try check(.unknown, at: 4002, card: false)
        XCTAssertEqual(model.fleetNotice, "Ağ bağlantısı yok")
        model.setNetworkAvailable(true, now: start.addingTimeInterval(4003))
        apply(.offline, evidence: 4002, received: 4004, stale: true)
        try check(.unknown, at: 4004, card: false)
        apply(.live, evidence: 4005, received: 4005)
        try check(.live, at: 4005, card: true)
        report.tailnetDisconnected = true
        report.note = "disconnected"
        apply(.unknown, evidence: 4005, received: 4006)
        try check(.unknown, at: 4006, card: false)
        XCTAssertEqual(model.fleetNotice, "Tailscale bağlantısı yok")
    }

    func testClosedMenuRetryAndEvidenceExpiry() async {
        var replies: [DevicePresence] = [.unreachable, .live]
        let recovered = await FleetModel.checkHealth(wasLive: true) { replies.removeFirst() }
        XCTAssertEqual(recovered, .live)
        var observations = PeerObservations()
        observations.record(recovered, key: "peer", at: start, lifetime: 75)
        // An older asynchronous menu report must not overrule a closed-menu check.
        observations.record(.offline, key: "peer", at: start.addingTimeInterval(-1), lifetime: 25)
        XCTAssertEqual(observations.status("peer", now: start.addingTimeInterval(59)), .live)
        XCTAssertFalse(observations.needsProbe("peer", by: start.addingTimeInterval(74)))
        XCTAssertTrue(observations.needsProbe("peer", by: start.addingTimeInterval(75)))
        XCTAssertEqual(observations.status("peer", now: start.addingTimeInterval(76)), .unknown)
    }
}
