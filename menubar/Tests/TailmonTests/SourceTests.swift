import XCTest

@testable import Tailmon

/// Machines read by a local command (the agent's sources.json).
final class SourceTests: XCTestCase {
    private let start = Date(timeIntervalSince1970: 1_820_000_000)

    @MainActor
    func testLastReadingStaysUntilTheNextOne() throws {
        let model = FleetModel(preview: true)
        let iso = ISO8601DateFormatter()
        func report(_ status: String, stale: Bool, readAt: Double, stats: Bool = true) throws -> Report {
            let gpus = #"[{"name":"G","util_pct":100},{"name":"G","util_pct":50}]"#
            let body = stats ? #"{"schema":1,"host":"far","os":"linux","cpu":{"percent":7,"cores":4},"mem":{"total_mb":100,"used_mb":40},"gpu":\#(gpus)}"# : "null"
            let json = #"""
            {"schema":1,"hosts":[{"host":"far","status":"\#(status)","source":"command","refresh_sec":60,
              "stats_stale":\#(stale),"stats_received_at":"\#(iso.string(from: start.addingTimeInterval(readAt)))","stats":\#(body)}]}
            """#
            return try tailmonJSONDecoder().decode(Report.self, from: Data(json.utf8))
        }
        func shown(_ line: UInt = #line) throws -> HostResult {
            let h = try XCTUnwrap(model.shownHosts.first, line: line)
            XCTAssertTrue(model.isCard(h), "the card stays", line: line)
            XCTAssertEqual(h.stats?.cpu.percent, 7, line: line)
            return h
        }

        model.apply(try report("live", stale: false, readAt: 0), now: start)
        var h = try shown()
        XCTAssertFalse(h.muteMetrics(at: start.addingTimeInterval(50)), "a minute-old reading is current here")
        XCTAssertEqual(h.readingNote(at: start.addingTimeInterval(12)), "12 sn önce")
        XCTAssertEqual(h.stats?.gpuPct, 75)

        // Opened an hour later: old numbers, dimmed, until the new reading.
        let later = start.addingTimeInterval(3600)
        model.apply(try report("pending", stale: true, readAt: 0), now: later)
        h = try shown()
        XCTAssertFalse(h.isLive)
        XCTAssertTrue(h.muteMetrics(at: later))
        XCTAssertEqual(h.readingNote(at: later), "1 sa önce")
        model.apply(try report("live", stale: false, readAt: 3602), now: start.addingTimeInterval(3603))
        XCTAssertTrue(try shown().isLive)

        // A restarted agent has no reading yet: the app still has the last one.
        model.apply(try report("pending", stale: false, readAt: 3602, stats: false), now: start.addingTimeInterval(3610))
        XCTAssertTrue(try shown().hasStaleStats)

        // Out of reach: said in words, the numbers stay.
        model.apply(try report("unreachable", stale: true, readAt: 3602), now: start.addingTimeInterval(3722))
        XCTAssertEqual(try shown().readingNote(at: start.addingTimeInterval(3722)), "ulaşılamıyor · 2 dk önce")
        model.setNetworkAvailable(false, now: start.addingTimeInterval(3723))
        XCTAssertFalse(try shown().isLive)

        // A relaunched app shows the saved report the same way, and no letter
        // in the menu bar: nothing asks these machines while it is closed.
        model.restore(try report("live", stale: false, readAt: 3602), saved: start)
        XCTAssertFalse(try shown().isLive)
        XCTAssertTrue(model.currentBadges(now: start).isEmpty)
    }
}
