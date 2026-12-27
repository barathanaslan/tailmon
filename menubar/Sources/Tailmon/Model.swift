// Codable mirror of tailmon's JSON (schema 1). Field names follow
// convertFromSnakeCase, so `used_mb` -> usedMb, `cpu_pct` -> cpuPct.
import Foundation

struct Report: Decodable {
    var schema: Int
    var generatedAt: String?
    var hosts: [HostResult]
    var note: String?
    var tailnetDisconnected: Bool?
}

enum DevicePresence: String {
    case live, offline, unreachable
    case noAgent = "no-agent"
    case unknown = "pending"

    var label: String {
        switch self {
        case .live: return "Ölçüm bekleniyor"
        case .offline: return "Çevrimdışı"
        case .noAgent: return "Ajan yanıt vermiyor"
        case .unreachable: return "Ulaşılamıyor"
        case .unknown: return "Durum bilinmiyor"
        }
    }
}

// Both the open menu and the closed-menu health check contribute observations.
// Replaying a cached report cannot renew or override a more recent observation.
struct PeerObservations {
    private struct Entry {
        let status: DevicePresence
        let at: Date
        let until: Date
    }

    private var entries: [String: Entry] = [:]
    private var validSince = Date.distantPast

    mutating func record(_ status: DevicePresence, key: String, at: Date, lifetime: TimeInterval) {
        guard status != .unknown, at >= validSince, at > (entries[key]?.at ?? .distantPast) else { return }
        entries[key] = Entry(status: status, at: at, until: at.addingTimeInterval(lifetime))
    }

    func status(_ key: String, now: Date) -> DevicePresence {
        guard let entry = entries[key], now < entry.until else { return .unknown }
        return entry.status
    }

    func needsProbe(_ key: String, by deadline: Date) -> Bool {
        (entries[key]?.until ?? .distantPast) <= deadline
    }

    mutating func invalidate(at now: Date) {
        validSince = now
        entries.removeAll()
    }

    mutating func retain(_ keys: Set<String>) {
        entries = entries.filter { keys.contains($0.key) }
    }
}

struct HostResult: Decodable, Identifiable {
    var host: String
    var ip: String?
    var os: String?
    var status: String // pending | live | no-agent | offline | unreachable
    var source: String?
    var error: String?
    var stats: Stats?
    var presenceAt: String?
    var statsReceivedAt: String?
    var statsStale: Bool?
    var processesCollected: Bool?
    /// Set for a machine read by a local command (the agent's sources.json):
    /// the seconds between two readings.
    var refreshSec: Int?

    /// Read once in a while, so the last reading stays on screen, dimmed and
    /// with its age, until the next one is in.
    var keepsLastReading: Bool { refreshSec != nil }

    var hasStaleStats: Bool { stats != nil && (statsStale == true || !isLive) }

    func muteMetrics(at now: Date) -> Bool {
        guard hasStaleStats else { return false }
        guard let received = statsReceivedAt.flatMap(parseISODate) ?? stats?.sampledDate else { return true }
        return now.timeIntervalSince(received) > 6
    }

    func sampleAge(at now: Date) -> String {
        let date = statsReceivedAt.flatMap(parseISODate) ?? stats?.sampledDate
        return date.map { "Son ölçüm " + Fmt.age(now.timeIntervalSince($0)) } ?? "Son ölçüm"
    }

    /// "12 sn önce", with "ulaşılamıyor" in front when the readings fail. Nil
    /// for devices whose numbers are always seconds old.
    func readingNote(at now: Date) -> String? {
        guard keepsLastReading, let date = statsReceivedAt.flatMap(parseISODate) ?? stats?.sampledDate else { return nil }
        let age = Fmt.age(now.timeIntervalSince(date))
        return presence == .unreachable ? "ulaşılamıyor · " + age : age
    }

    // Host names are not unique on a tailnet (a cloned machine can share its
    // original's hostname); a duplicate id makes ForEach draw both rows from
    // one entry. The tailnet IP is unique per node.
    var id: String { "\(ip ?? "")/\(host)" }
    var presence: DevicePresence { DevicePresence(rawValue: status) ?? .unknown }
    var isLive: Bool { presence == .live }
}

// AgentRegistry remembers every node that has ever answered with a live
// agent. "offline" and "no-agent" only mean something for those nodes; a node
// that never ran tailmon (someone else's machine, a phone) is not part of the
// fleet and stays out of the dropdown and the label. Keyed by tailnet IP,
// which is stable per node, unlike the OS hostname.
struct AgentRegistry {
    private(set) var keys: Set<String>

    init(keys: Set<String> = []) { self.keys = keys }

    static func key(host: String, ip: String?) -> String {
        if let ip, !ip.isEmpty { return ip }
        return "name:" + host
    }

    func contains(host: String, ip: String?) -> Bool {
        keys.contains(Self.key(host: host, ip: ip))
    }

    /// Returns true when a new node was learned.
    @discardableResult
    mutating func recordLive(host: String, ip: String?) -> Bool {
        keys.insert(Self.key(host: host, ip: ip)).inserted
    }

    @discardableResult
    mutating func record(_ hosts: [HostResult]) -> Bool {
        var learned = false
        for h in hosts where h.isLive { learned = recordLive(host: h.host, ip: h.ip) || learned }
        return learned
    }

    /// The local machine always shows: it is sampled in-process even without
    /// an agent.
    func visible(_ hosts: [HostResult]) -> [HostResult] {
        hosts.filter { $0.isLive || $0.source == "local" || contains(host: $0.host, ip: $0.ip) }
    }
}

struct Stats: Decodable {
    var schema: Int
    var host: String
    var os: String
    var arch: String?
    var sampledAt: String?
    var uptimeSec: UInt64?
    var cpu: CPU
    var mem: Mem
    var gpu: [GPU]?
    var disks: [Disk]?
    var net: Net?
    var diskIo: DiskIO?
    var topProcs: [Proc]?
    var agent: AgentSelf?

    struct CPU: Decodable {
        var percent: Double
        var cores: Int
        var load1: Double?
    }

    struct Mem: Decodable {
        var totalMb: UInt64
        var usedMb: UInt64
        var availableMb: UInt64?
        var pressure: String?
        var swapUsedMb: UInt64?
    }

    struct GPU: Decodable {
        var name: String
        var utilPct: Double?
        var vramUsedMb: UInt64?
        var vramTotalMb: UInt64?
        var tempC: Double?
        // 0.3.0 additions (absent from older agents).
        var unified: Bool?
        var powerW: Double?
        var powerLimitW: Double?
        var fanPct: Double?
    }

    struct Disk: Codable, Equatable {
        var mount: String
        var freeGb: Double
        var totalGb: Double
        // 0.3.0 additions (absent from older agents).
        var usedGb: Double?
        var label: String?
        var fstype: String?
        var kind: String?
        /// The agent's last reading of a volume that is absent now (asleep /
        /// disabled drive); shown in the same style as live disks.
        var stale: Bool?
        var seenAt: String?

        /// Older agents have no used_gb (and a relaying agent may have
        /// written it as 0): fall back to total - free.
        var used: Double {
            if let u = usedGb, u > 0 || totalGb - freeGb < 0.1 { return u }
            return max(0, totalGb - freeGb)
        }
    }

    struct Net: Decodable {
        var rxBytes: UInt64
        var txBytes: UInt64
    }

    struct DiskIO: Decodable {
        var readBytes: UInt64
        var writeBytes: UInt64
    }

    struct Proc: Decodable, Identifiable {
        var pid: Int
        var name: String
        var cpuPct: Double
        var memMb: Double
        var command: String?

        var id: Int { pid }
    }

    struct AgentSelf: Decodable {
        var version: String?
        var rssMb: Double?
        var goroutines: Int?
    }

    var sampledDate: Date? { sampledAt.flatMap(parseISODate) }

    /// One number for the one-line card: the average over the machine's GPUs.
    var gpuPct: Double? {
        let known = (gpu ?? []).compactMap(\.utilPct)
        return known.isEmpty ? nil : known.reduce(0, +) / Double(known.count)
    }
}

/// Parses the agent's RFC 3339 timestamps (with or without fractional seconds).
func parseISODate(_ s: String) -> Date? {
    let f = ISO8601DateFormatter()
    f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    if let d = f.date(from: s) { return d }
    f.formatOptions = [.withInternetDateTime]
    return f.date(from: s)
}

func tailmonJSONDecoder() -> JSONDecoder {
    let d = JSONDecoder()
    d.keyDecodingStrategy = .convertFromSnakeCase
    return d
}
