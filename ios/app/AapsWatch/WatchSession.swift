import Foundation
import WatchConnectivity
import WatchKit
import WidgetKit
import os

/// The watch side of WatchConnectivity, and everything the watch knows.
///
/// The iPhone (`SwiftAppleWatchCompanion` in `ios/app/Shared/AppleWatchBridge.swift`) sends:
/// - the application context: the newest JSON of each kind of data, one key per kind
///   (`SingleBg`, `Status`, `GraphData`, `Preferences`, ...);
/// - messages under the key `event`: confirmations, errors, bolus progress, the running mode list,
///   and the phone's alarms (`CgmAlarm`, `AlarmRinging` and their end). These come only while the watch
///   app is reachable; otherwise iOS forwards the phone's notification to the watch by itself.
/// - the widget state for the complications, under the key `widgetState`, in the application context
///   and, a few times an hour, as a complication transfer (`transferCurrentComplicationUserInfo`). It is
///   written to the App Group file and the complications are reloaded.
///
/// The watch sends commands as messages under the same key. Only while the iPhone is reachable: a
/// command that cannot be sent now is never queued, the user gets an error instead.
///
/// The watch decides nothing about therapy. Every check and every confirmation text comes from the phone.
@MainActor
final class WatchSession: NSObject, ObservableObject {

    nonisolated static let log = Logger(subsystem: "app.aaps.watch", category: "Session")
    nonisolated static let eventKey = "event"
    /// The key of the widget state, on both sides (`SwiftAppleWatchCompanion.widgetStateKey`).
    nonisolated static let widgetStateKey = "widgetState"
    /// The `kind` of the complication (`AapsWatchComplication.kind`, in the other target).
    nonisolated static let complicationKind = "AapsWatchComplication"

    /// One session for the whole app. It is made when the app starts, also when watchOS starts it in
    /// the background to deliver a complication update, before any screen exists.
    static let shared = WatchSession()

    @Published private(set) var bg: SingleBg?
    @Published private(set) var graph: [SingleBg] = []
    @Published private(set) var status: Status?
    /// When the status came. Its temp target time left is counted from here.
    @Published private(set) var statusReceivedAt = Date()
    @Published private(set) var preferences: WatchPreferences?
    @Published private(set) var runningModes: RunningModeList?
    @Published private(set) var bolusProgress: BolusProgress?
    /// The numbers of the statistics page. Kept by iOS in the application context, so the last ones
    /// show at once; new ones are asked for when the page opens (`requestStats`).
    @Published private(set) var stats: StatsData?
    private var lastStatsRequest = Date.distantPast
    /// The phone walks 7 days of data for the statistics, so it is asked at most once a minute.
    nonisolated private static let statsRequestInterval: TimeInterval = 60
    /// When the last bolus progress came. The phone sends progress only while the watch app is
    /// reachable, so the final 100 % can be lost; the progress screen then closes by itself.
    private var lastProgressAt = Date.distantPast
    /// No progress for this long: the bolus is over or its messages are lost.
    nonisolated private static let progressTimeout: TimeInterval = 20
    @Published var confirm: ConfirmRequest?
    /// The phone's alarms, shown over every page until answered here or ended on the phone.
    @Published private(set) var alarms = WatchAlarmList()
    private var hapticTask: Task<Void, Never>?
    private var phoneAlarmRepeat: Task<Void, Never>?
    @Published private(set) var reachable = false
    /// When the last command was sent and its answer has not come yet.
    @Published private(set) var waitingSince: Date?
    /// True for 2 seconds after the phone said it stored a confirmed command.
    @Published private(set) var showDone = false

    private let session: WCSession? = WCSession.isSupported() ? WCSession.default : nil

    override init() {
        super.init()
        session?.delegate = self
        session?.activate()
    }

    // MARK: Commands

    /// Asks the phone for everything again. Done when the app comes to the front.
    func requestData() {
        // Back from sleep: a progress screen whose messages stopped is closed at once.
        if bolusProgress != nil, Date().timeIntervalSince(lastProgressAt) >= Self.progressTimeout { bolusProgress = nil }
        // An alarm whose end was sent while the app was not reachable goes away after a while.
        alarms.removeExpired(now: Date())
        if alarms.current == nil { stopHaptics() }
        send(Command.json("ActionResendData", ["from": "AppleWatch"]), expectsAnswer: false, showError: false)
    }

    /// Asks the phone for new statistics. Silent: the page shows the last numbers and their time.
    func requestStats() {
        guard Date().timeIntervalSince(lastStatsRequest) >= Self.statsRequestInterval else { return }
        guard let session, session.activationState == .activated, session.isReachable else { return }
        lastStatsRequest = Date()
        send(Command.json("ActionStatsRequest", ["timeStamp": Command.nowMs]), expectsAnswer: false, showError: false)
    }

    func bolus(insulin: Double, carbs: Int) {
        send(Command.json("ActionBolusPreCheck", ["insulin": insulin, "carbs": carbs]))
    }

    /// Carbs without a bolus, now or later, at once or spread (eCarbs). The phone checks and confirms.
    func carbs(_ carbs: Int, startMinutes: Int, durationHours: Int) {
        send(Command.json("ActionECarbsPreCheck", ["carbs": carbs, "carbsTimeShift": startMinutes, "duration": durationHours]))
    }

    /// A blood ketone value for the AIMI DKA guard, in mg/dL when `mgdl`, else in mmol/L. The phone
    /// checks and confirms; nothing is stored before Confirm.
    func ketones(_ value: Double, mgdl: Bool) {
        send(Command.json("ActionKetonePreCheck", ["value": value, "mgdl": mgdl]))
    }

    func wizard(carbs: Int, percentage: Int) {
        send(Command.json("ActionWizardPreCheck", ["carbs": carbs, "percentage": percentage]))
    }

    /// `command` is a Kotlin `TempTargetCommand` name: PRESET_ACTIVITY, PRESET_EATING, PRESET_HYPO or CANCEL.
    func tempTarget(_ command: String) {
        send(Command.json("ActionTempTargetPreCheck", ["command": command]))
    }

    /// A temp target the user set: one value for low and high, in the phone's unit.
    func tempTarget(target: Double, isMgdl: Bool, minutes: Int) {
        send(Command.json("ActionTempTargetPreCheck", [
            "command": "MANUAL", "isMgdl": isMgdl, "low": target, "high": target, "duration": minutes,
        ]))
    }

    /// `modeId` is a `ModePreset.id` of the phone, for example "lunch" or "stop".
    /// `minutes` 0 means the phone uses the preset's own duration.
    func aimiMode(_ modeId: String, minutes: Int = 0) {
        var fields: [String: Any] = ["modeId": modeId]
        if minutes > 0 { fields["durationMinutes"] = minutes }
        send(Command.json("ActionAimiModePreCheck", fields))
    }

    func requestRunningModes() {
        runningModes = nil
        send(Command.json("RunningModeRequest", ["timeStamp": Command.nowMs]))
    }

    func selectRunningMode(list: RunningModeList, index: Int, duration: Int?) {
        var fields: [String: Any] = ["timeStamp": list.timeStamp, "index": index]
        if let duration { fields["duration"] = duration }
        send(Command.json("RunningModeSelected", fields))
    }

    func cancelBolus() {
        send(Command.json("CancelBolus", ["timeStamp": Command.nowMs]), expectsAnswer: false)
    }

    /// The user confirmed: the phone gets back exactly the request it prepared.
    func confirmed(_ request: ConfirmRequest) {
        confirm = nil
        guard !request.isInfoOnly, let raw = request.returnCommand else { return }
        // The phone answers with "delivered" when the command is stored, or with an error.
        send(Command.json(raw: raw), expectsAnswer: true)
        if (raw["type"] as? String)?.hasSuffix(".RunningModeConfirmed") == true { refreshRunningModesLater() }
    }

    /// The phone needs a moment to switch the mode. Then the list is fetched again,
    /// silently, so the open list shows the modes that are allowed now.
    private func refreshRunningModesLater() {
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(4))
            send(Command.json("RunningModeRequest", ["timeStamp": Command.nowMs]), expectsAnswer: false, showError: false)
        }
    }

    // MARK: Alarms

    /// Acknowledge for a CGM alarm, Silence for another alarm: it stops on the phone too. Not gated by
    /// "Wear control" on the phone, it only answers an alarm. If the phone is out of reach the alarm
    /// stays here, with an error, and the phone keeps ringing.
    func acknowledge(_ alarm: WatchAlarm) {
        switch alarm.kind {
        case .cgm(let id):
            answer(alarm, Command.json("CgmAlarmAcknowledge", ["id": id]))
        case .phone:
            answer(alarm, Command.json("DismissAlert", ["timeStamp": Command.nowMs]))
        }
    }

    /// Mute 5 min: the phone silences the alarm and rings it again after 5 minutes. Only when it can.
    func mute(_ alarm: WatchAlarm) {
        guard case .phone(canMute: true) = alarm.kind else { return }
        answer(alarm, Command.json("MuteAlert", ["timeStamp": Command.nowMs, "minutes": Self.muteMinutes]))
    }

    /// Hides the alarm here only. The phone goes on ringing until it is answered there.
    func hide(_ alarm: WatchAlarm) {
        remove(alarmId: alarm.id)
    }

    /// Kotlin `UiInteraction.MUTE_MINUTES`.
    nonisolated static let muteMinutes = 5

    private func answer(_ alarm: WatchAlarm, _ json: String?) {
        if send(json, expectsAnswer: false) { remove(alarmId: alarm.id) }
    }

    private func show(_ alarm: WatchAlarm, vibrationSeconds: Int) {
        alarms.removeExpired(now: Date())
        alarms.add(alarm)
        Self.log.info("Alarm \(alarm.id, privacy: .public) shown, vibrate \(vibrationSeconds) s")
        vibrate(seconds: vibrationSeconds, urgent: alarm.urgent)
    }

    private func remove(alarmId: String) {
        alarms.remove(id: alarmId)
        if alarmId == WatchAlarm.phoneId {
            phoneAlarmRepeat?.cancel()
            phoneAlarmRepeat = nil
        }
        if alarms.current == nil { stopHaptics() }
    }

    /// Taps on the wrist for `seconds`: short and strong when urgent, softer otherwise. A newer alarm
    /// takes over. Haptics play only while the app is in front, which is exactly when this is needed;
    /// in the background iOS forwards the phone's notification instead.
    private func vibrate(seconds: Int, urgent: Bool) {
        hapticTask?.cancel()
        guard seconds > 0 else { return } // the alarm sound "none": shown, silent
        hapticTask = Task { @MainActor in
            let end = Date().addingTimeInterval(TimeInterval(seconds))
            while !Task.isCancelled, Date() < end, self.alarms.current != nil {
                WKInterfaceDevice.current().play(urgent ? .failure : .notification)
                try? await Task.sleep(for: urgent ? .milliseconds(900) : .milliseconds(1500))
            }
        }
    }

    private func stopHaptics() {
        hapticTask?.cancel()
        hapticTask = nil
    }

    /// The phone sends another alarm once. Like the Wear OS watch, it vibrates again every 30 seconds
    /// for 5 minutes, as long as it is shown.
    private func repeatPhoneAlarm() {
        phoneAlarmRepeat?.cancel()
        let since = Date()
        phoneAlarmRepeat = Task { @MainActor in
            while Date().timeIntervalSince(since) < Self.phoneAlarmRepeatFor {
                try? await Task.sleep(for: .seconds(Self.phoneAlarmRepeatEvery))
                guard !Task.isCancelled, self.alarms.alarms.contains(where: { $0.id == WatchAlarm.phoneId }) else { return }
                self.vibrate(seconds: Self.phoneAlarmVibration, urgent: true)
            }
        }
    }

    nonisolated private static let phoneAlarmVibration = 3
    nonisolated private static let phoneAlarmRepeatEvery: TimeInterval = 30
    nonisolated private static let phoneAlarmRepeatFor: TimeInterval = 5 * 60

    /// [expectsAnswer]: the phone answers with a screen (a confirmation or an error), so a spinner shows until then.
    /// Returns false when nothing was sent because the iPhone is not reachable.
    @discardableResult
    private func send(_ json: String?, expectsAnswer: Bool = true, showError: Bool = true) -> Bool {
        guard let json else { return false }
        guard let session, session.activationState == .activated, session.isReachable else {
            if showError { showLocalError(String(localized: "iPhone not reachable. Nothing was sent.")) }
            return false
        }
        if expectsAnswer { waitingSince = Date() }
        session.sendMessage([Self.eventKey: json], replyHandler: nil) { error in
            Task { @MainActor in
                self.waitingSince = nil
                if showError { self.showLocalError(String(localized: "Not sent: \(error.localizedDescription)")) }
            }
        }
        return true
    }

    private func showLocalError(_ text: String) {
        // The action sheet that sent the command is closing right now, and SwiftUI does not show a
        // second sheet during that. Wait until it is gone.
        Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(600))
            confirm = ConfirmRequest(json: ["title": String(localized: "Error"), "message": text])
        }
    }

    // MARK: Incoming

    fileprivate func apply(context: [String: Any]) {
        for (key, value) in context {
            guard let json = value as? String else { continue }
            if key == Self.widgetStateKey { saveWidgetState(json) } else { handle(json) }
        }
    }

    /// Writes the widget state for the complications. An older reading never replaces a newer one,
    /// because the context and the complication transfer can arrive in any order. WidgetKit is asked to
    /// reload only for a new reading; a new loop result alone is only written.
    fileprivate func saveWidgetState(_ json: String) {
        let newTime = Self.bgTime(of: json)
        let oldTime = AapsWidgetStore.readData().flatMap { String(data: $0, encoding: .utf8) }.flatMap(Self.bgTime(of:))
        if let newTime, let oldTime, newTime < oldTime { return }
        guard AapsWidgetStore.write(json) else {
            Self.log.info("No App Group container, the complications are not updated")
            return
        }
        if newTime != oldTime { WidgetCenter.shared.reloadTimelines(ofKind: Self.complicationKind) }
    }

    nonisolated private static func bgTime(of json: String) -> Double? {
        guard let data = json.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        return object["bgTime"] as? Double
    }

    /// Waits while the iPhone still has data on the way, at most 10 seconds. watchOS starts the app in
    /// the background for a complication transfer and ends it when this returns.
    func waitForPendingContent() async {
        let end = Date().addingTimeInterval(10)
        while let session, session.hasContentPending, Date() < end {
            try? await Task.sleep(for: .milliseconds(200))
        }
    }

    fileprivate func handle(_ json: String) {
        guard let data = json.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let type = object["type"] as? String else {
            Self.log.error("Message could not be read")
            return
        }
        let decoder = JSONDecoder()
        switch EventType.shortName(type) {
        case "SingleBg":
            if let value = try? decoder.decode(SingleBg.self, from: data) { bg = value }
        case "GraphData":
            if let value = try? decoder.decode(GraphData.self, from: data) { graph = value.entries.sorted { $0.timeStamp < $1.timeStamp } }
        case "Status":
            if let value = try? decoder.decode(Status.self, from: data) {
                status = value
                statusReceivedAt = Date()
            }
        case "Preferences":
            if let value = try? decoder.decode(WatchPreferences.self, from: data) { preferences = value }
        case "StatsData":
            if let value = try? decoder.decode(StatsData.self, from: data) { stats = value }
        case "RunningModeList":
            waitingSince = nil
            if let value = try? decoder.decode(RunningModeList.self, from: data) { runningModes = value }
        case "BolusProgress":
            if let value = try? decoder.decode(BolusProgress.self, from: data) {
                bolusProgress = value.percent >= 100 && value.status.isEmpty ? nil : value
                lastProgressAt = Date()
                if value.percent >= 100 { clearProgressLater() } else { closeProgressWhenSilent() }
            }
        case "ConfirmAction", "OpenLoopRequest":
            waitingSince = nil
            confirm = ConfirmRequest(json: object)
        case "CancelNotification":
            confirm = nil
        case "RemoteDelivered":
            waitingSince = nil
            showDoneBriefly()
        case "ContactingMaster":
            waitingSince = Date()
        case "CgmAlarm":
            if let value = try? decoder.decode(CgmAlarm.self, from: data) {
                show(WatchAlarm(cgm: value, at: Date()), vibrationSeconds: value.vibrationSeconds)
            }
        case "CgmAlarmCancel":
            if let id = object["id"] as? String { remove(alarmId: WatchAlarm.cgmId(id)) }
        case "AlarmRinging":
            if let value = try? decoder.decode(PhoneAlarm.self, from: data) {
                show(WatchAlarm(phone: value, at: Date()), vibrationSeconds: Self.phoneAlarmVibration)
                repeatPhoneAlarm()
            }
        case "AlarmStopped":
            remove(alarmId: WatchAlarm.phoneId)
        default:
            break // Data the Apple Watch does not use (tiles, scenes, watch faces of Wear OS)
        }
    }

    /// "Done" with a tap on the wrist, then it goes away by itself.
    private func showDoneBriefly() {
        showDone = true
        WKInterfaceDevice.current().play(.success)
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(2))
            showDone = false
        }
    }

    /// Hides the progress screen. The bolus itself goes on; only "Stop bolus" stops it.
    func hideBolusProgress() {
        bolusProgress = nil
    }

    /// Closes the progress screen when no progress came for `progressTimeout` seconds.
    private func closeProgressWhenSilent() {
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(Self.progressTimeout))
            if bolusProgress != nil, Date().timeIntervalSince(lastProgressAt) >= Self.progressTimeout {
                Self.log.info("No bolus progress for \(Self.progressTimeout) s, the progress screen is closed")
                bolusProgress = nil
            }
        }
    }

    private func clearProgressLater() {
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(5))
            if (bolusProgress?.percent ?? 0) >= 100 { bolusProgress = nil }
        }
    }

    fileprivate func setReachable(_ value: Bool) {
        reachable = value
    }
}

extension WatchSession: WCSessionDelegate {

    nonisolated func session(_ session: WCSession, activationDidCompleteWith activationState: WCSessionActivationState, error: Error?) {
        if let error {
            Self.log.error("Activation failed: \(error.localizedDescription, privacy: .public)")
            return
        }
        let context = session.receivedApplicationContext
        let reachable = session.isReachable
        Task { @MainActor in
            self.apply(context: context)
            self.setReachable(reachable)
            if reachable { self.requestData() }
        }
    }

    nonisolated func session(_ session: WCSession, didReceiveApplicationContext applicationContext: [String: Any]) {
        Task { @MainActor in self.apply(context: applicationContext) }
    }

    /// A complication transfer from the iPhone. It carries only the widget state.
    nonisolated func session(_ session: WCSession, didReceiveUserInfo userInfo: [String: Any]) {
        guard let json = userInfo[Self.widgetStateKey] as? String else { return }
        Task { @MainActor in self.saveWidgetState(json) }
    }

    nonisolated func session(_ session: WCSession, didReceiveMessage message: [String: Any]) {
        guard let json = message[Self.eventKey] as? String else { return }
        Task { @MainActor in self.handle(json) }
    }

    nonisolated func sessionReachabilityDidChange(_ session: WCSession) {
        let reachable = session.isReachable
        Task { @MainActor in
            self.setReachable(reachable)
            if reachable { self.requestData() }
        }
    }
}
