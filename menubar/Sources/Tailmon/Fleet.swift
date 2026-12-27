// FleetModel drives the whole app. Efficiency contract (owner requirement):
//
// Menu CLOSED: the label is read natively every 5s (a few Mach/sysctl calls
// and one IORegistry read — LocalSampler), and known peers get a tiny /health
// probe every 60s for their letters. Zero subprocesses, zero HTTP to the
// local agent, zero process scans.
//
// Menu OPEN: one local /fleet?mode=menu request every 2s, at most one in
// flight. The report reads completed peer samples and asks for processes
// only on cards whose process lists are visible.
//
// No history: latest report, one previous counter snapshot per host (rates)
// and a small persisted last-known disk map (HostMemory).
//
// NO power controls anywhere in this app — owner rule (2026-07-10).
import AppKit
import Foundation
import Network
import ServiceManagement
import SwiftUI

@MainActor
final class FleetModel: ObservableObject {
    @Published var iconImage: NSImage?
    @Published private(set) var report: Report?
    /// Hosts to show: report.hosts minus nodes that never ran an agent.
    @Published private(set) var hosts: [HostResult] = [] {
        didSet { noteSilent(hosts) }
    }
    /// Devices whose last confirmed state was silence: the list's lower group.
    private var silent: Set<String> = []
    @Published private(set) var fleetError: String?
    @Published private(set) var receivedAt: Date?
    @Published private(set) var rates: [String: Rates] = [:]
    @Published private(set) var memory = HostMemory()
    /// Per-host override of the processes disclosure (default: open only for
    /// the local host). Kept here so it survives refreshes and menu reopen.
    @Published private(set) var procsExpanded: [String: Bool] = [:]
    @Published private(set) var loginItemEnabled = false
    /// The user's device order, hidden devices and pinned cards.
    @Published private(set) var arrangement = Arrangement()
    /// The dropdown shows the device list for ordering and hiding.
    @Published var editing = false
    /// Room for the dropdown's content on the screen it opens on. Estimated
    /// from the screen when the menu opens, then set exactly by the window
    /// fitter, which knows where the window hangs. Previews have no screen:
    /// everything fits.
    @Published private(set) var room: CGFloat = 100_000
    private var roomScreenHeight: CGFloat?
    /// A release newer than this copy, if the last check found one: the dot
    /// on the ⋯ (UpdateCheck.swift).
    @Published private(set) var update: UpdateNotice?
    /// One line shown in the header for a few seconds after an action.
    @Published private(set) var flash: String?
    /// The one-click update while it runs or after it failed (SelfUpdate.swift).
    @Published private(set) var updateStatus: UpdateStatus?
    /// Whether this copy can replace itself; looked up when the menu opens.
    @Published private(set) var canSelfUpdate = false
    private var updateTask: Task<Void, Never>?
    private var installTask: Task<Void, Never>?
    private var lastUpdateAttempt: Date?
    /// Tests and snapshots: nothing is saved, fetched or timed.
    private let isPreview: Bool
    @Published var menuOpen = false {
        didSet { if menuOpen != oldValue { menuOpenChanged() } }
    }

    private var labelTimer: Timer?
    private var fleetTimer: Timer?
    private var fleetTask: Task<Void, Never>?
    private var probeTask: Task<Void, Never>?
    private let sampler = LocalSampler()
    /// The latest native reading of this Mac (label path). Also overlays
    /// CPU/RAM/GPU on the local host card so it is never stale.
    @Published private(set) var lastLocal = LocalSample()
    private var lastReportData: Data?
    private var lastPersistedAt: Date?
    private var lastIconInfo: IconInfo?
    private let probeSession: URLSession
    private let fleetSession: URLSession
    private let log = CappedLog(name: "tailmon-menubar")
    private var rateTracker = RateTracker()

    // Peers learned from the last successful fleet fetch, persisted so the
    // label can show device status from the very first (menu-closed) tick.
    private var knownPeers: [(name: String, ip: String)] = []
    private var observations = PeerObservations()
    private let pathMonitor = NWPathMonitor()
    @Published private(set) var networkAvailable = true
    // A menu probe may take 15s of backoff, 5s of requests and two polling ticks.
    static let menuEvidenceLifetime: TimeInterval = 25
    // Allow for a 60s timer, its tolerance and a health retry.
    static let badgeEvidenceLifetime: TimeInterval = 75
    private var agents = AgentRegistry()

    static let labelInterval: TimeInterval = 5
    static let probeInterval: TimeInterval = 60
    static let fleetInterval: TimeInterval = 2
    static let fleetURL = URL(string: "http://127.0.0.1:7020/fleet?top=10")!
    private static let peersKey = "knownPeers"
    private static let agentsKey = "agentHosts"
    private static let autoLoginKey = "didAutoRegisterLoginItem"

    /// preview: no timers, no network, no login-item side effects (tests and
    /// snapshot rendering).
    init(preview: Bool = false) {
        let probe = URLSessionConfiguration.ephemeral
        probe.timeoutIntervalForRequest = 2
        probe.timeoutIntervalForResource = 3
        probe.httpMaximumConnectionsPerHost = 1
        probeSession = URLSession(configuration: probe)
        // Allow for cold discovery and for an older agent's synchronous
        // /fleet response when the app launches before its agent is updated.
        let fleet = URLSessionConfiguration.ephemeral
        fleet.timeoutIntervalForRequest = 9
        fleet.timeoutIntervalForResource = 10
        fleet.httpMaximumConnectionsPerHost = 1
        fleetSession = URLSession(configuration: fleet)
        isPreview = preview
        if preview { return }

        arrangement = Arrangement.load()
        estimateRoom()
        // The last check's answer, so the dot is there without a request.
        update = UpdateCheck.notice(latest: UpdateCheck.loadLatest(), current: Self.currentVersion)
        loadPeers()
        agents = AgentRegistry(
            keys: Set(UserDefaults.standard.stringArray(forKey: Self.agentsKey) ?? []))
        memory = HostMemory.load()
        memory.normalizeKeys()
        memory.prune()
        registerLoginItemOnce()
        refreshLoginItemState()
        let v = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String
        log.line("launch \(v ?? "?")")

        pathMonitor.pathUpdateHandler = { [weak self] path in
            Task { @MainActor in self?.setNetworkAvailable(path.status == .satisfied) }
        }
        pathMonitor.start(queue: DispatchQueue(label: "tailmon.network-path"))
        restoreLastReport() // the first open shows the last view instantly
        NotificationCenter.default.addObserver(
            forName: NSApplication.willTerminateNotification, object: nil, queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated { self?.persistLastReport(force: true) }
        }

        _ = sampler.sample() // prime CPU tick deltas
        labelTimer = makeTimer(Self.labelInterval) { $0.refreshLabel() }
        // First real label after 1s (CPU% needs two tick readings), then one
        // probe so the letters are colored right away.
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) { [weak self] in
            self?.refreshLabel()
            self?.refreshFleet(force: true) // one warm-up fetch: fresh data for the first open
        }
        // No local agent (fresh cask install): register it from the bundled binary.
        let session = probeSession
        Task { [weak self] in
            guard let msg = await AgentSetup.ensureAgent(session: session) else { return }
            self?.log.line(msg)
            self?.refreshFleet(force: true)
        }
        updateNowIfAsked()
    }

    deinit { pathMonitor.cancel() }

    private func makeTimer(_ interval: TimeInterval, _ body: @escaping @MainActor (FleetModel) -> Void) -> Timer {
        let t = Timer(timeInterval: interval, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated {
                if let self { body(self) }
            }
        }
        t.tolerance = interval * 0.1 // let the system coalesce wakeups
        RunLoop.main.add(t, forMode: .common) // keep ticking while menus track
        return t
    }

    private func menuOpenChanged() {
        if !menuOpen { editing = false }
        guard !isPreview else { return }
        log.line(menuOpen ? "menu opened" : "menu closed")
        fleetTimer?.invalidate()
        fleetTimer = nil
        if menuOpen {
            probeTask?.cancel()
            refreshPresence(now: Date())
            estimateRoom()
            checkForUpdate()
            refreshCanSelfUpdate()
            refreshLoginItemState()
            refreshLabel() // fresh native numbers for the local card right away
            refreshFleet()
            fleetTimer = makeTimer(Self.fleetInterval) { $0.refreshFleet() }
        } else {
            // Nobody is looking: drop an in-flight request.
            fleetTask?.cancel()
            fleetTask = nil
            if case .failed = updateStatus { updateStatus = nil } // read; the log keeps it
        }
    }

    // MARK: - Room on the screen

    /// The window hangs a few points under the menu bar and keeps clear of
    /// the screen's bottom edge.
    static let windowGap: CGFloat = 14
    static let minRoom: CGFloat = 240

    /// A first figure from the screen the pointer is on (the menu was just
    /// clicked there). Kept as is while the menu reopens on the same screen,
    /// so the fitter's exact figure is not thrown away on every open.
    private func estimateRoom() {
        let mouse = NSEvent.mouseLocation
        let screen = NSScreen.screens.first { NSMouseInRect(mouse, $0.frame, false) } ?? NSScreen.main
        guard let visible = screen?.visibleFrame.height, visible != roomScreenHeight else { return }
        roomScreenHeight = visible
        room = max(visible - Self.windowGap, Self.minRoom)
    }

    /// The exact room, from the window fitter (also what tests set).
    func setRoom(_ r: CGFloat) {
        let v = max(r, Self.minRoom)
        if abs(v - room) >= 1 { room = v }
    }

    // MARK: - Newer release (the dot on the ⋯)

    static var currentVersion: String? {
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String
    }

    /// Menu just opened: ask GitHub for the latest release if the last answer
    /// is older than an hour. One request, nothing while the menu is closed.
    private func checkForUpdate(now: Date = Date()) {
        guard updateTask == nil, let current = Self.currentVersion,
              UpdateCheck.isDue(now: now, lastChecked: UpdateCheck.lastChecked(), lastAttempt: lastUpdateAttempt)
        else { return }
        lastUpdateAttempt = now
        let session = fleetSession
        updateTask = Task { [weak self] in
            let latest = await UpdateCheck.fetch(session)
            guard let self else { return }
            self.updateTask = nil
            guard let latest else { return } // no answer: tried again in an hour at the earliest
            UpdateCheck.save(latest, at: now)
            self.setLatest(latest, current: current)
        }
    }

    /// Applies a "latest release" answer (internal for tests).
    func setLatest(_ latest: UpdateNotice?, current: String?) {
        let next = UpdateCheck.notice(latest: latest, current: current)
        if next != update { update = next }
        refreshCanSelfUpdate() // the answer may arrive after the menu opened
    }

    // MARK: - One-click update

    enum UpdateStatus: Equatable {
        case working(String) // header line while it runs
        case failed(String) // header line until the menu closes
    }

    var updating: Bool {
        if case .working = updateStatus { return true }
        return false
    }

    var updateFailed: Bool {
        if case .failed = updateStatus { return true }
        return false
    }

    private func refreshCanSelfUpdate() {
        // One small file read, only when there is something to install.
        guard !isPreview, update != nil else { return }
        let can = SelfUpdate.canReplace(bundle: Bundle.main.bundleURL, service: SelfUpdate.agentService())
        if can != canSelfUpdate { canSelfUpdate = can }
    }

    /// The click on "Yeni sürüm X: güncelle": fetch the release's app, check
    /// it, put it in this copy's place, restart the agent when it is this
    /// bundle's, and open the new copy. A failure before the swap leaves
    /// everything as it was and is shown in the header.
    func installUpdate() {
        guard installTask == nil, !isPreview, let notice = update, let current = Self.currentVersion,
              let bundleID = Bundle.main.bundleIdentifier else { return }
        let bundle = Bundle.main.bundleURL
        let service = SelfUpdate.agentService()
        guard SelfUpdate.canReplace(bundle: bundle, service: service) else { return }
        updateStatus = .working("\(notice.version) indiriliyor…")
        log.line("update: installing \(notice.version) over \(current)")
        let download = URLSessionConfiguration.ephemeral
        download.timeoutIntervalForRequest = 30
        download.timeoutIntervalForResource = 300
        let session = URLSession(configuration: download)
        installTask = Task { [weak self] in
            defer { session.invalidateAndCancel() }
            var work: URL?
            defer { if let work { try? FileManager.default.removeItem(at: work) } }
            do {
                guard let archive = await SelfUpdate.fetchArchive(session) else { throw SelfUpdateError.noArchive }
                let folder = try SelfUpdate.workFolder(for: bundle)
                work = folder
                let app = try await SelfUpdate.prepare(
                    archive, bundleID: bundleID, current: current, work: folder, session: session)
                self?.updateStatus = .working("\(archive.version) kuruluyor…")
                try SelfUpdate.replace(bundle: bundle, with: app)
                self?.log.line("update: \(archive.version) is in place at \(bundle.path)")
                if let service, SelfUpdate.agentIsInside(bundle, service: service) {
                    let line = await Task.detached { SelfUpdate.restartAgent(service: service) }.value
                    self?.log.line("update: \(line)")
                }
                try SelfUpdate.relaunch(bundle: bundle, afterExitOf: ProcessInfo.processInfo.processIdentifier)
                self?.log.line("update: quitting; the new copy opens next")
                NSApplication.shared.terminate(nil)
            } catch {
                let why = (error as? SelfUpdateError)?.text ?? error.localizedDescription
                self?.log.line("update: failed: \(why)")
                self?.updateStatus = .failed("güncellenemedi: \(why)")
                self?.installTask = nil
            }
        }
    }

    /// `TAILMON_UPDATE_NOW=1` in the environment: install a newer release at
    /// launch without the click. This is how the whole path is exercised from
    /// a shell (the menu cannot be clicked from one).
    private func updateNowIfAsked() {
        guard ProcessInfo.processInfo.environment["TAILMON_UPDATE_NOW"] == "1",
              let current = Self.currentVersion else { return }
        let session = fleetSession
        Task { [weak self] in
            let latest = await UpdateCheck.fetch(session)
            guard let self else { return }
            self.setLatest(latest, current: current)
            self.log.line("update: TAILMON_UPDATE_NOW, latest \(latest?.version ?? "unknown"), this copy \(current)")
            if self.update != nil, !self.canSelfUpdate {
                self.log.line("update: this copy does not replace itself (its agent is installed elsewhere, or the bundle is not writable)")
            }
            self.installUpdate()
        }
    }

    var upgradeCommand: String? { UpdateCheck.upgradeCommand() }

    func copyUpgradeCommand() {
        guard let cmd = upgradeCommand else { return }
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(cmd, forType: .string)
        showFlash("komut kopyalandı, Terminal'e yapıştır")
    }

    func openReleasePage() {
        if let page = update?.page { NSWorkspace.shared.open(page) }
    }

    private func showFlash(_ text: String) {
        flash = text
        DispatchQueue.main.asyncAfter(deadline: .now() + 5) { [weak self] in
            if self?.flash == text { self?.flash = nil }
        }
    }

    // MARK: - Login item

    // Launch at login is the DEFAULT (owner: the fleet contains machines that
    // boot unattended — monitoring must survive reboots). Registered once; a
    // later opt-out (menu toggle or System Settings) is never re-forced.
    private func registerLoginItemOnce() {
        let d = UserDefaults.standard
        guard !d.bool(forKey: Self.autoLoginKey) else { return }
        d.set(true, forKey: Self.autoLoginKey)
        do {
            try SMAppService.mainApp.register()
            log.line("registered as login item (first-launch default)")
        } catch {
            log.line("login item registration failed: \(error.localizedDescription)")
        }
    }

    private func refreshLoginItemState() {
        loginItemEnabled = SMAppService.mainApp.status == .enabled
    }

    func setLoginItem(_ on: Bool) {
        do {
            if on {
                try SMAppService.mainApp.register()
            } else {
                try SMAppService.mainApp.unregister()
            }
        } catch {
            log.line("login item \(on ? "register" : "unregister") failed: \(error.localizedDescription)")
        }
        refreshLoginItemState()
    }

    func showLog() {
        NSWorkspace.shared.open(log.url)
    }

    // MARK: - Label (native local numbers + peer letters)

    private func refreshLabel() {
        let s = sampler.sample()
        var next = s
        next.cpuPct = s.cpuPct ?? lastLocal.cpuPct // keep the last good CPU reading
        if next != lastLocal { lastLocal = next }
        refreshPresence(now: Date())
        renderIcon()
        if !menuOpen { probePeers() }
    }

    private func renderIcon() {
        let info = IconInfo.make(local: lastLocal, peers: currentBadges())
        // Unchanged label: no new image, no menu bar redraw.
        guard info != lastIconInfo || iconImage == nil else { return }
        lastIconInfo = info
        iconImage = IconRenderer.render(info)
    }

    // MARK: - Peer probes (menu closed; letters only)

    private func probePeers() {
        // While the menu is open the fleet report carries the statuses.
        guard !menuOpen, probeTask == nil, !knownPeers.isEmpty else { return }
        guard networkAvailable else { return }
        let started = Date()
        let due = started.addingTimeInterval(Self.badgeEvidenceLifetime - Self.probeInterval)
        let peers = knownPeers.filter { observations.needsProbe($0.ip, by: due) }
            .map { (ip: $0.ip, live: observations.status($0.ip, now: started) == .live) }
        guard !peers.isEmpty else { return }
        let session = probeSession
        probeTask = Task { [weak self] in
            let results = await withTaskGroup(of: (String, DevicePresence, Date).self) { group in
                for peer in peers {
                    group.addTask {
                        let status = await FleetModel.checkHealth(wasLive: peer.live) {
                            await FleetModel.probe(session, ip: peer.ip)
                        }
                        return (peer.ip, status, Date())
                    }
                }
                var out: [(String, DevicePresence, Date)] = []
                for await result in group { out.append(result) }
                return out
            }
            guard let self else { return }
            self.probeTask = nil
            guard !Task.isCancelled, !self.menuOpen, self.networkAvailable else { return }
            var learned = false
            for (ip, status, at) in results where self.knownPeers.contains(where: { $0.ip == ip }) {
                self.observations.record(status, key: ip, at: at, lifetime: Self.badgeEvidenceLifetime)
                if status == .live { learned = self.agents.recordLive(host: "", ip: ip) || learned }
            }
            if learned { self.saveAgents() }
            self.refreshPresence(now: Date())
            self.renderIcon()
        }
    }

    nonisolated static func checkHealth(wasLive: Bool, probe: () async -> DevicePresence) async -> DevicePresence {
        let first = await probe()
        guard wasLive, first != .live, !Task.isCancelled else { return first }
        do { try await Task.sleep(for: .seconds(1)) } catch { return .unknown }
        return await probe()
    }

    nonisolated private static func probe(_ session: URLSession, ip: String) async -> DevicePresence {
        guard let url = URL(string: "http://\(ip):7020/health") else { return .unknown }
        do {
            let (_, response) = try await session.data(from: url)
            return (response as? HTTPURLResponse)?.statusCode == 200 ? .live : .noAgent
        } catch {
            // A transport failure alone cannot tell whether the remote machine is off.
            return .unreachable
        }
    }

    func setNetworkAvailable(_ available: Bool, now: Date = Date()) {
        guard available != networkAvailable else { return }
        networkAvailable = available
        observations.invalidate(at: now)
        probeTask?.cancel()
        fleetTask?.cancel()
        fleetTask = nil
        refreshPresence(now: now)
        renderIcon()
        if available && !isPreview {
            if menuOpen { refreshFleet() } else { probePeers() }
        }
    }

    private func displayedPresence(_ key: String, now: Date) -> DevicePresence {
        let status = observations.status(key, now: now)
        if !networkAvailable { return .unknown }
        if report?.note != nil && status != .live { return .unknown }
        return status
    }

    private func refreshPresence(now: Date) {
        var next = hosts
        var changed = false
        for i in next.indices {
            if next[i].keepsLastReading {
                // The agent alone judges these; without a current report nobody does.
                let current = receivedAt.map { now.timeIntervalSince($0) <= Self.menuEvidenceLifetime } ?? false
                if !(networkAvailable && current), next[i].presence != .unknown {
                    next[i].status = DevicePresence.unknown.rawValue
                    changed = true
                }
            } else if next[i].source != "local" {
                let status = displayedPresence(HostKey.of(next[i]), now: now)
                if next[i].presence != status {
                    if status == .live { next[i].stats = nil } // wait for a new sample after recovery
                    next[i].status = status.rawValue
                    changed = true
                }
            }
            if next[i].stats != nil, next[i].statsStale != true,
               let at = receivedAt, now.timeIntervalSince(at) > 6 {
                next[i].statsStale = true
                changed = true
            }
        }
        if changed { hosts = next }
    }

    private func saveAgents() {
        if !isPreview {
            UserDefaults.standard.set(agents.keys.sorted(), forKey: Self.agentsKey)
        }
    }

    // Every peer is still probed (that is how a freshly installed agent gets
    // noticed), but only nodes that have run an agent get a letter.
    // Hidden devices get no letter, and the letters follow the user's order.
    func currentBadges(now: Date = Date()) -> [PeerBadge] {
        knownPeers
            .filter { agents.contains(host: $0.name, ip: $0.ip) }
            .map { (peer: $0, key: AgentRegistry.key(host: $0.name, ip: $0.ip)) }
            .filter { !arrangement.hidden.contains($0.key) }
            .enumerated()
            .sorted { a, b in
                let pa = arrangement.position(a.element.key) ?? Int.max
                let pb = arrangement.position(b.element.key) ?? Int.max
                return pa != pb ? pa < pb : a.offset < b.offset
            }
            .map {
                PeerBadge(
                    letter: IconInfo.badgeLetter(for: $0.element.peer.name),
                    status: displayedPresence($0.element.key, now: now))
            }
    }

    private func loadPeers() {
        let stored = UserDefaults.standard.array(forKey: Self.peersKey) as? [[String: String]] ?? []
        knownPeers = stored.compactMap { d in
            guard let n = d["name"], let ip = d["ip"], !ip.isEmpty else { return nil }
            return (n, ip)
        }.sorted { $0.name < $1.name }
    }

    private func updatePeers(from report: Report) {
        // A degraded report (tailscale CLI failed -> local only) must not
        // wipe the known peer list.
        guard report.note == nil else { return }
        knownPeers = report.hosts
            .filter { $0.source != "local" }
            .compactMap { h -> (name: String, ip: String)? in
                guard let ip = h.ip, !ip.isEmpty else { return nil }
                return (h.host, ip)
            }
            .sorted { $0.name < $1.name }
        observations.retain(Set(knownPeers.map(\.ip)))
        if !isPreview {
            UserDefaults.standard.set(
                knownPeers.map { ["name": $0.name, "ip": $0.ip] }, forKey: Self.peersKey)
        }
    }

    // MARK: - Fleet (menu open only)

    private func refreshFleet(force: Bool = false) {
        guard menuOpen || force, fleetTask == nil else { return }
        if menuOpen && !force { refreshLabel() } // local card: native numbers every 2s while open
        let session = fleetSession
        let url = fleetRequestURL()
        fleetTask = Task { [weak self] in
            let result = await FleetModel.fetchFleet(session, url: url)
            guard let self, !Task.isCancelled else { return }
            self.fleetTask = nil
            switch result {
            case .success(let (r, data)):
                if self.apply(r) {
                    self.lastReportData = data
                    self.persistLastReport(force: false)
                }
            case .failure(let e):
                let msg = FleetModel.describe(e)
                if self.fleetError != msg { self.log.line("fleet fetch failed: \(e)") }
                self.fleetError = msg
            }
        }
    }

    func fleetRequestURL() -> URL {
        var url = URLComponents(url: Self.fleetURL, resolvingAgainstBaseURL: false)!
        var query = url.queryItems ?? []
        query.append(URLQueryItem(name: "mode", value: "menu"))
        if menuOpen && !editing {
            let openCards = cardPlan.open
            for host in shownHosts where openCards.contains(HostKey.of(host)) && isExpanded(host) {
                let key = host.source == "local" ? "local" : HostKey.of(host)
                query.append(URLQueryItem(name: "procs", value: key))
            }
        }
        url.queryItems = query
        return url.url!
    }

    /// Applies a report and indicates whether it can replace the saved snapshot.
    @discardableResult
    func apply(_ r: Report, now: Date = Date()) -> Bool {
        if r.tailnetDisconnected == true { observations.invalidate(at: now) }
        report = r
        receivedAt = now
        fleetError = nil
        if agents.record(r.hosts) { saveAgents() }
        updatePeers(from: r)

        let previous = Dictionary(hosts.map { (HostKey.of($0), $0) }, uniquingKeysWith: { first, _ in first })
        let previousLocal = hosts.first { $0.source == "local" }
        var usedPreviousSample = false
        var merged = r.hosts.map { host in
            var next = host
            let old = previous[HostKey.of(host)] ?? (host.source == "local" ? previousLocal : nil)
            // The menu agent has its own cache. Bridge a cold restart or
            // the short interval where the app still talks to a legacy agent.
            if next.stats == nil, let old, old.stats != nil {
                usedPreviousSample = true
                next.stats = old.stats
                next.statsReceivedAt = old.statsReceivedAt
                next.statsStale = true
            }
            if host.keepsLastReading {
                if !networkAvailable { next.status = DevicePresence.unknown.rawValue }
            } else if host.source != "local" {
                let key = HostKey.of(host)
                // 0.4.5 has cached samples but no presence timestamp. Its stale
                // green cannot be renewed just because another report arrived.
                let legacyAt = host.isLive && host.statsStale == true
                    ? host.statsReceivedAt.flatMap(parseISODate) ?? .distantPast : now
                let at = host.presenceAt.flatMap(parseISODate) ?? legacyAt
                if networkAvailable && r.tailnetDisconnected != true && (r.note == nil || host.isLive) {
                    observations.record(host.presence, key: key, at: min(at, now), lifetime: Self.menuEvidenceLifetime)
                }
                next.status = displayedPresence(key, now: now).rawValue
                if next.isLive && next.hasStaleStats && (old?.isLive != true || old?.stats == nil) {
                    next.stats = nil
                }
            }
            return next
        }
        if r.note != nil {
            let reported = Set(merged.map(HostKey.of))
            merged.append(contentsOf: hosts.filter { $0.source != "local" && !reported.contains(HostKey.of($0)) }.map {
                var host = $0
                if host.stats != nil { usedPreviousSample = true }
                host.statsStale = true
                host.status = displayedPresence(HostKey.of(host), now: now).rawValue
                return host
            })
        }
        let visible = agents.visible(merged)
        var mem = memory
        var keys = Set<String>()
        for h in visible {
            let key = HostKey.of(h)
            keys.insert(key)
            if h.isLive, !h.hasStaleStats, let s = h.stats {
                mem.recordLive(host: key, disks: s.disks ?? [], now: now)
                rateTracker.update(host: key, stats: s)
            }
        }
        rateTracker.retain(hosts: Set(visible.filter(\.isLive).map(HostKey.of)))
        if mem != memory {
            memory = mem
            if !isPreview { memory.save() }
        }
        if rates != rateTracker.rates { rates = rateTracker.rates }
        hosts = visible
        if r.note == nil { // a degraded report does not know the fleet
            let expansions = procsExpanded.filter { keys.contains($0.key) }
            if expansions != procsExpanded { procsExpanded = expansions }
            var kept = arrangement
            kept.retain(agents.keys.union(keys))
            if kept != arrangement {
                arrangement = kept
                if !isPreview { arrangement.save() }
            }
        }
        renderIcon()
        return !usedPreviousSample && r.hosts.contains { $0.stats != nil }
    }

    nonisolated private static func fetchFleet(_ session: URLSession, url: URL) async -> Result<(Report, Data), Error> {
        do {
            let (data, resp) = try await session.data(from: url)
            if let http = resp as? HTTPURLResponse, http.statusCode != 200 {
                throw FleetError.status(http.statusCode)
            }
            return .success((try tailmonJSONDecoder().decode(Report.self, from: data), data))
        } catch {
            return .failure(error)
        }
    }

    nonisolated static func describe(_ e: Error) -> String {
        if case FleetError.status(let code) = e {
            return code == 404
                ? "Yerel tailmon ajanı eski (/fleet yok) — v0.3.0 ajanını kurun."
                : "Yerel tailmon ajanı hata döndürdü (HTTP \(code))."
        }
        if let u = e as? URLError {
            switch u.code {
            case .cannotConnectToHost, .networkConnectionLost:
                return "Yerel tailmon ajanı çalışmıyor (127.0.0.1:7020)."
            case .timedOut:
                return "Yerel tailmon ajanı yanıt vermedi."
            default: break
            }
        }
        if e is DecodingError { return "Ajan yanıtı okunamadı (sürüm uyuşmuyor olabilir)." }
        return "Filo bilgisi alınamadı: \(e.localizedDescription)"
    }

    // MARK: - Last report on disk (one file, bounded)

    static var lastReportURL: URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Tailmon/last-fleet.json")
    }

    /// Written at most every 30s while reports arrive, and on quit.
    private func persistLastReport(force: Bool) {
        guard let data = lastReportData else { return }
        if !force, let at = lastPersistedAt, Date().timeIntervalSince(at) < 30 { return }
        let url = Self.lastReportURL
        try? FileManager.default.createDirectory(
            at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        if (try? data.write(to: url, options: .atomic)) != nil { lastPersistedAt = Date() }
    }

    /// Shows the last saved report without touching rates or the disk memory
    /// (it is old data): the header shows its age until a fresh one arrives.
    private func restoreLastReport() {
        let url = Self.lastReportURL
        guard let data = try? Data(contentsOf: url),
              let r = try? tailmonJSONDecoder().decode(Report.self, from: data) else { return }
        let saved = (try? url.resourceValues(forKeys: [.contentModificationDateKey]))?
            .contentModificationDate ?? Date.distantPast
        restore(r, saved: saved)
    }

    func restore(_ r: Report, saved: Date) {
        report = r
        receivedAt = saved
        noteSilent(r.hosts) // the saved states, before they turn unknown
        hosts = agents.visible(r.hosts).map {
            var host = $0
            host.status = host.source == "local" ? "live" : DevicePresence.unknown.rawValue
            host.statsStale = host.stats != nil
            return host
        }
    }

    // MARK: - View helpers

    /// Stats as shown: the local host's CPU, RAM and GPU utilization come
    /// from the native reading (fresher than any report, never stale).
    func displayStats(_ h: HostResult) -> Stats? {
        guard var s = h.stats else { return nil }
        guard h.source == "local" else { return s }
        if let c = lastLocal.cpuPct { s.cpu.percent = c }
        if let used = lastLocal.ramUsedMb, let total = lastLocal.ramTotalMb {
            s.mem.usedMb = used
            s.mem.totalMb = total
        }
        if let p = lastLocal.pressure { s.mem.pressure = p }
        if let g = lastLocal.gpuPct, var gpus = s.gpu, !gpus.isEmpty {
            gpus[0].utilPct = g
            s.gpu = gpus
        }
        return s
    }

    func isExpanded(_ h: HostResult) -> Bool {
        procsExpanded[HostKey.of(h)] ?? (h.source == "local")
    }

    func toggleExpanded(_ h: HostResult) {
        procsExpanded[HostKey.of(h)] = !isExpanded(h)
        if !isPreview { refreshFleet() }
    }

    // MARK: - Arrangement (order, hidden devices, one-line cards)

    func isCard(_ h: HostResult) -> Bool { (h.isLive || h.keepsLastReading) && h.stats != nil }

    func isHidden(_ h: HostResult) -> Bool { arrangement.hidden.contains(HostKey.of(h)) }

    /// Every fleet device in the user's order: the edit list.
    var arrangedHosts: [HostResult] { arrangement.sorted(hosts) }

    /// What the dropdown lists: the devices that answer first, then the silent
    /// ones, each group in the user's order, hidden devices left out. A device
    /// not confirmed yet (the menu just opened) stays where it was, so the list
    /// does not reorder itself while the answers come in.
    var shownHosts: [HostResult] {
        let shown = arrangement.shown(hosts)
        func isLow(_ h: HostResult) -> Bool { !h.keepsLastReading && silent.contains(HostKey.of(h)) }
        return shown.filter { !isLow($0) } + shown.filter(isLow)
    }

    private func noteSilent(_ hosts: [HostResult]) {
        for h in hosts where h.presence != .unknown {
            if h.isLive { silent.remove(HostKey.of(h)) } else { silent.insert(HostKey.of(h)) }
        }
    }

    var hiddenCount: Int { hosts.filter(isHidden).count }

    var fleetNotice: String? {
        if !networkAvailable { return "Ağ bağlantısı yok" }
        if let fleetError, receivedAt.map({ Date().timeIntervalSince($0) > 6 }) ?? true { return fleetError }
        if report?.tailnetDisconnected == true { return "Tailscale bağlantısı yok" }
        if report?.note != nil { return "Tailscale cihaz listesi güncellenemiyor" }
        return nil
    }

    /// Room left under the header and the single fleet-wide notice.
    var listRoom: CGFloat {
        var chrome: CGFloat = 10 + 16 + CardLayout.spacing + 10
        if fleetNotice != nil { chrome += 12 + CardLayout.spacing }
        return room - chrome
    }

    /// Which cards are open for the room there is (CardLayout.plan).
    var cardPlan: CardPlan {
        let items = shownHosts.map { h -> CardLayout.Item in
            let key = HostKey.of(h)
            guard isCard(h), let s = displayStats(h) else {
                return CardLayout.Item(key: key, full: nil, pin: nil)
            }
            let count = min(s.topProcs?.count ?? 0, HostCard.maxProcs)
            let expanded = isExpanded(h)
            // Reserve the process rows through a fetch so the arrival of
            // processes cannot close the same card and stop its collection.
            let reserved = h.processesCollected != nil && expanded ? HostCard.maxProcs : count
            let full = CardLayout.fullHeight(
                gpus: s.gpu ?? [], disks: disks(for: h).count, hasRates: rates[key] != nil,
                procs: reserved, procsOpen: expanded, processControl: h.processesCollected != nil)
            return CardLayout.Item(key: key, full: full, pin: arrangement.pinned[key])
        }
        return CardLayout.plan(items, room: listRoom)
    }

    /// A click on a card's header: open becomes one line and back. It keeps
    /// the weakest pin that gets there, so a card the user closed and opened
    /// again is automatic again, not pinned open forever.
    func toggleCard(_ h: HostResult) {
        let key = HostKey.of(h)
        let wasOpen = cardPlan.open.contains(key)
        arrangement.pinned[key] = nil
        if cardPlan.open.contains(key) == wasOpen { arrangement.pinned[key] = !wasOpen }
        arrangementChanged()
    }

    func move(_ h: HostResult, by step: Int) {
        arrangement.move(HostKey.of(h), by: step, among: hosts)
        arrangementChanged()
    }

    func toggleHidden(_ h: HostResult) {
        arrangement.toggleHidden(HostKey.of(h))
        arrangementChanged()
    }

    private func arrangementChanged() {
        if !isPreview { arrangement.save() }
        renderIcon()
    }

    /// Tests/snapshots: start from a known agent registry.
    func preloadAgents(_ keys: [String]) { agents = AgentRegistry(keys: Set(keys)) }

    func disks(for h: HostResult) -> [Stats.Disk] {
        memory.merged(host: HostKey.of(h), live: h.stats?.disks ?? [])
    }
}

enum FleetError: Error { case status(Int) }

/// Stable per-node key (tailnet IP; name only as a fallback) — the same key
/// AgentRegistry uses.
enum HostKey {
    static func of(_ h: HostResult) -> String { AgentRegistry.key(host: h.host, ip: h.ip) }
}

// CappedLog: append-only line log, truncated to zero when it exceeds 1 MB at
// open time. No unbounded growth (owner had a leak incident with v1).
final class CappedLog {
    let url: URL
    private let handle: FileHandle?
    private let stamp = ISO8601DateFormatter()

    init(name: String) {
        let dir = FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Library/Logs")
        url = dir.appendingPathComponent("\(name).log")
        let fm = FileManager.default
        if let size = (try? fm.attributesOfItem(atPath: url.path)[.size]) as? UInt64,
           size > 1_000_000 {
            try? fm.removeItem(at: url)
        }
        if !fm.fileExists(atPath: url.path) {
            fm.createFile(atPath: url.path, contents: nil)
        }
        handle = try? FileHandle(forWritingTo: url)
        _ = try? handle?.seekToEnd()
    }

    deinit { try? handle?.close() }

    func line(_ s: String) {
        if let d = "\(stamp.string(from: Date())) \(s)\n".data(using: .utf8) {
            try? handle?.write(contentsOf: d)
        }
    }
}
