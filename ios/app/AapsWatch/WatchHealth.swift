import Foundation
import HealthKit
import WatchConnectivity
import WatchKit
import os

/// Heart rate and steps from the watch to AAPS on the iPhone, every 5 minutes.
///
/// The same data a Wear OS watch sends (`ActionHeartRate`, `ActionStepsRate`), so the iPhone handles
/// it with the shared `DataHandlerMobile` and AIMI reads it from the AAPS tables like Wear OS data.
/// Plan: `docs/kmp-migration/apple-watch-app.md`, phase 6.1.
///
/// Why from the watch and not from Health on the iPhone: the iPhone reads Health heart rate only every
/// 4 hours, gets the watch's steps only in bursts, and cannot read Health at all while it is locked.
///
/// The 5 minute grid is the one of `IosStepBuckets` on the iPhone: bucket `k` covers
/// `k * 5 min - 2.5 min` up to `k * 5 min + 2.5 min`. A package describes one finished bucket and
/// carries its end as time stamp. Per finished bucket:
/// - one `ActionHeartRate`: the mean of the heart rate samples in the bucket, duration 5 minutes.
///   None when the watch took no sample then.
/// - six `ActionStepsRate` with the same values, one per window (5 ... 180 minutes in `duration`),
///   as Wear OS sends them, so an automation rule finds the row of its window. 5, 10 and 15 minutes
///   are the last 1, 2 and 3 finished buckets; 30, 60 and 180 minutes the last 6, 12 and 36.
///   Only when the watch was worn: some heart rate sample in the 30 minutes up to the bucket's end.
///   A watch on the charger counts no steps, and a 0 would read as "sat still".
///
/// Sent with `transferUserInfo`: iOS queues it and delivers it also when the iPhone is not reachable
/// now. The data has its own time stamps, so a late package is still right. Missed buckets are sent
/// later, at most 3 hours back.
///
/// When it runs: when the app comes to the front, on a background refresh (asked for every 5 minutes;
/// watchOS decides how often it really comes), and when HealthKit reports a new heart rate sample in
/// the background. Each run sends only buckets that were not sent yet.
/// What the glucose page shows of heart rate and steps. Read from the watch's own HealthKit, not
/// from the iPhone, by `WatchHealth.refreshDisplay`.
@MainActor
final class HealthDisplay: ObservableObject {

    static let shared = HealthDisplay()

    /// The newest heart rate sample, or nil when there is none in the last 24 hours.
    @Published var heartRate: (bpm: Int, date: Date)?
    /// Steps since midnight. nil until the first read, or without HealthKit access.
    @Published var stepsToday: Int?
    /// Steps in the last 60 minutes.
    @Published var stepsLastHour: Int?
}

actor WatchHealth {

    static let shared = WatchHealth()

    nonisolated static let log = Logger(subsystem: "app.aaps.watch", category: "Health")

    /// The key of the list, on both sides (`SwiftAppleWatchCompanion.healthKey`).
    nonisolated static let healthKey = "health"
    /// `UnifiedActivityProviderMTR.APPLE_WATCH_DEVICE` on the iPhone. Keep the two the same.
    nonisolated static let device = "Apple Watch"

    nonisolated static let bucketMs: Int64 = 5 * 60 * 1000
    nonisolated static let halfBucketMs: Int64 = bucketMs / 2
    /// The longest step window, 180 minutes.
    nonisolated static let longestWindow: Int64 = 36
    /// Missed buckets are sent at most this far back: 3 hours.
    nonisolated static let maxCatchUp: Int64 = 36
    /// The first run after install sends only this many buckets.
    nonisolated static let firstRunBuckets: Int64 = 3
    nonisolated static let wornWindowMs: Int64 = 30 * 60 * 1000
    nonisolated static let refreshInterval: TimeInterval = 5 * 60

    private static let lastSentKey = "healthLastSentBucket"

    private let store = HKHealthStore()
    private let heartRate = HKQuantityType(.heartRate)
    private let steps = HKQuantityType(.stepCount)
    private var observerStarted = false
    /// A run is going on. The actor lets another call in while a run waits for HealthKit, and both
    /// read the same last sent bucket: the log of 2026-12-03 had every bucket up to four times.
    private var running = false
    /// A trigger came during a run: one more run after it, so nothing new waits for the next trigger.
    private var runAgain = false

    // MARK: Bucket grid, the same as IosStepBuckets

    nonisolated static func keyOf(_ ms: Int64) -> Int64 { (ms + halfBucketMs) / bucketMs }
    nonisolated static func startOf(_ key: Int64) -> Int64 { key * bucketMs - halfBucketMs }
    nonisolated static func endOf(_ key: Int64) -> Int64 { startOf(key) + bucketMs }
    nonisolated static func ms(_ date: Date) -> Int64 { Int64(date.timeIntervalSince1970 * 1000) }
    nonisolated static func date(_ ms: Int64) -> Date { Date(timeIntervalSince1970: TimeInterval(ms) / 1000) }

    // MARK: Start

    /// Asks for read access once (watchOS shows the question only the first time), and starts the
    /// background delivery of new heart rate samples. Call it when the app is in front.
    func start() async {
        guard HKHealthStore.isHealthDataAvailable() else {
            Self.log.info("No HealthKit on this device")
            return
        }
        do {
            try await store.requestAuthorization(toShare: [], read: [heartRate, steps])
        } catch {
            Self.log.error("HealthKit access not asked: \(error.localizedDescription, privacy: .public)")
            return
        }
        startObserver()
        await collectAndSend()
        await Self.scheduleRefresh()
    }

    /// For a launch in the background (after a restart of the watch, or for a refresh): starts the
    /// heart rate observer without asking anything. Without access it just gets no samples.
    func resume() {
        guard HKHealthStore.isHealthDataAvailable() else { return }
        startObserver()
    }

    private func startObserver() {
        guard !observerStarted else { return }
        observerStarted = true
        let query = HKObserverQuery(sampleType: heartRate, predicate: nil) { _, completion, error in
            if let error {
                WatchHealth.log.error("Heart rate observer: \(error.localizedDescription, privacy: .public)")
                completion()
                return
            }
            Task {
                await WatchHealth.shared.collectAndSend()
                completion()
            }
        }
        store.execute(query)
        store.enableBackgroundDelivery(for: heartRate, frequency: .immediate) { ok, error in
            if !ok { WatchHealth.log.error("No background delivery: \(error?.localizedDescription ?? "-", privacy: .public)") }
        }
    }

    /// Asks watchOS for the next background refresh in 5 minutes. watchOS may come later.
    @MainActor static func scheduleRefresh() {
        WKApplication.shared().scheduleBackgroundRefresh(
            withPreferredDate: Date().addingTimeInterval(refreshInterval), userInfo: nil
        ) { error in
            if let error { WatchHealth.log.error("No background refresh: \(error.localizedDescription, privacy: .public)") }
        }
    }

    // MARK: Collect and send

    /// Sends every finished bucket that was not sent yet, and updates what the glucose page shows.
    /// Safe to call often: only one run at a time.
    func collectAndSend() async {
        if running {
            runAgain = true
            return
        }
        running = true
        repeat {
            runAgain = false
            await collectOnce()
        } while runAgain
        running = false
    }

    private func collectOnce() async {
        guard HKHealthStore.isHealthDataAvailable() else { return }
        await refreshDisplay()
        guard WCSession.isSupported(), WCSession.default.activationState == .activated else {
            Self.log.info("Session not active, health data waits")
            return
        }
        let nowMs = Self.ms(Date())
        let lastFinished = Self.keyOf(nowMs) - 1
        let defaults = UserDefaults.standard
        let stored = defaults.object(forKey: Self.lastSentKey) as? Int64
        let lastSent = max(stored ?? (lastFinished - Self.firstRunBuckets), lastFinished - Self.maxCatchUp)
        guard lastSent < lastFinished else { return }
        let firstNew = lastSent + 1

        let heartRates: [(ms: Int64, bpm: Double)]
        let stepBuckets: [Int64: Int]
        do {
            heartRates = try await readHeartRates(
                from: Self.startOf(firstNew) - Self.wornWindowMs, to: Self.endOf(lastFinished)
            )
            stepBuckets = try await readStepBuckets(
                from: Self.startOf(firstNew - Self.longestWindow + 1), to: Self.endOf(lastFinished)
            )
        } catch {
            // Nothing is marked as sent, so the next run tries the same buckets again.
            Self.log.error("HealthKit read failed: \(error.localizedDescription, privacy: .public)")
            return
        }

        var list: [String] = []
        for key in firstNew...lastFinished {
            list.append(contentsOf: Self.package(for: key, heartRates: heartRates, stepBuckets: stepBuckets))
        }
        if !list.isEmpty {
            WCSession.default.transferUserInfo([Self.healthKey: list])
        }
        defaults.set(lastFinished, forKey: Self.lastSentKey)
        Self.log.info("Buckets \(firstNew)...\(lastFinished): \(list.count) rows queued for the iPhone")
    }

    /// The rows of one finished bucket. Kept free of HealthKit, so it is easy to follow.
    nonisolated static func package(for key: Int64, heartRates: [(ms: Int64, bpm: Double)], stepBuckets: [Int64: Int]) -> [String] {
        var rows: [String] = []
        let start = startOf(key)
        let end = endOf(key)

        let inBucket = heartRates.filter { $0.ms >= start && $0.ms < end }
        if !inBucket.isEmpty {
            let mean = inBucket.map(\.bpm).reduce(0, +) / Double(inBucket.count)
            if let json = Command.json("ActionHeartRate", [
                "duration": bucketMs, "timestamp": end, "beatsPerMinute": mean, "device": device,
            ]) { rows.append(json) }
        }

        let worn = heartRates.contains { $0.ms >= end - wornWindowMs && $0.ms < end }
        guard worn else { return rows }
        func sum(_ count: Int64) -> Int { (0..<count).reduce(0) { $0 + (stepBuckets[key - $1] ?? 0) } }
        let windows: [Int64] = [5, 10, 15, 30, 60, 180]
        for minutes in windows {
            if let json = Command.json("ActionStepsRate", [
                "duration": minutes * 60 * 1000, "timestamp": end,
                "steps5min": sum(1), "steps10min": sum(2), "steps15min": sum(3),
                "steps30min": sum(6), "steps60min": sum(12), "steps180min": sum(36),
                "device": device,
            ]) { rows.append(json) }
        }
        return rows
    }

    // MARK: Display

    /// Reads the newest heart rate, the steps of today and of the last hour for the glucose page.
    /// A failed read keeps the old values.
    func refreshDisplay() async {
        let now = Date()
        do {
            let dayAgo = now.addingTimeInterval(-24 * 60 * 60)
            let latest = HKSampleQueryDescriptor(
                predicates: [.quantitySample(type: heartRate, predicate: HKQuery.predicateForSamples(withStart: dayAgo, end: now))],
                sortDescriptors: [SortDescriptor(\.endDate, order: .reverse)],
                limit: 1
            )
            let unit = HKUnit.count().unitDivided(by: .minute())
            let sample = try await latest.result(for: store).first
            let today = try await stepSum(from: Calendar.current.startOfDay(for: now), to: now)
            let lastHour = try await stepSum(from: now.addingTimeInterval(-60 * 60), to: now)
            await MainActor.run {
                let display = HealthDisplay.shared
                display.heartRate = sample.map { (bpm: Int($0.quantity.doubleValue(for: unit).rounded()), date: $0.endDate) }
                display.stepsToday = today
                display.stepsLastHour = lastHour
            }
        } catch {
            Self.log.error("HealthKit read for the display failed: \(error.localizedDescription, privacy: .public)")
        }
    }

    /// The steps from `from` to `to`. HealthKit removes double counts of watch and iPhone here.
    private func stepSum(from: Date, to: Date) async throws -> Int {
        let descriptor = HKStatisticsQueryDescriptor(
            predicate: .quantitySample(type: steps, predicate: HKQuery.predicateForSamples(withStart: from, end: to)),
            options: .cumulativeSum
        )
        let value = try await descriptor.result(for: store)?.sumQuantity()?.doubleValue(for: .count()) ?? 0
        return Int(value.rounded())
    }

    private func readHeartRates(from: Int64, to: Int64) async throws -> [(ms: Int64, bpm: Double)] {
        let predicate = HKQuery.predicateForSamples(withStart: Self.date(from), end: Self.date(to))
        let descriptor = HKSampleQueryDescriptor(
            predicates: [.quantitySample(type: heartRate, predicate: predicate)],
            sortDescriptors: [SortDescriptor(\.endDate)]
        )
        let unit = HKUnit.count().unitDivided(by: .minute())
        return try await descriptor.result(for: store).map { sample in
            (ms: Self.ms(sample.endDate), bpm: sample.quantity.doubleValue(for: unit))
        }
    }

    /// Steps per bucket, keyed like `IosStepBuckets`. Buckets without steps are left out.
    private func readStepBuckets(from: Int64, to: Int64) async throws -> [Int64: Int] {
        let predicate = HKQuery.predicateForSamples(withStart: Self.date(from), end: Self.date(to))
        let descriptor = HKStatisticsCollectionQueryDescriptor(
            predicate: .quantitySample(type: steps, predicate: predicate),
            options: .cumulativeSum,
            anchorDate: Self.date(Self.startOf(0)),
            intervalComponents: DateComponents(minute: 5)
        )
        var buckets: [Int64: Int] = [:]
        for statistics in try await descriptor.result(for: store).statistics() {
            guard let value = statistics.sumQuantity()?.doubleValue(for: .count()), value > 0 else { continue }
            buckets[Self.keyOf(Self.ms(statistics.startDate))] = Int(value.rounded())
        }
        return buckets
    }
}
