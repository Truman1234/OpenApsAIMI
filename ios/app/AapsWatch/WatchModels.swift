import Foundation

/// The messages of the AAPS phone, as the watch reads them.
///
/// The phone sends one Kotlin `EventData` as JSON. The JSON field `type` is the full Kotlin class name,
/// for example `app.aaps.core.interfaces.rx.weardata.EventData.SingleBg`. Kotlin leaves out a field that
/// has its default value, so every field with a Kotlin default is optional here.
///
/// Only the fields the watch shows are read. Unknown fields are ignored.
enum EventType {

    static let prefix = "app.aaps.core.interfaces.rx.weardata.EventData."

    /// "SingleBg" for "app.aaps.core.interfaces.rx.weardata.EventData.SingleBg".
    static func shortName(_ type: String) -> String {
        type.hasPrefix(prefix) ? String(type.dropFirst(prefix.count)) : type
    }
}

struct SingleBg: Decodable {
    let timeStamp: Int64
    let sgvString: String?
    let glucoseUnits: String?
    let slopeArrow: String?
    let delta: String?
    let sgvLevel: Int64?
    let sgv: Double
    let high: Double
    let low: Double

    var date: Date { Date(timeIntervalSince1970: Double(timeStamp) / 1000) }
}

struct GraphData: Decodable {
    let entries: [SingleBg]
}

struct Status: Decodable {
    let iobSum: String
    let iobDetail: String
    let cob: String
    let currentBasal: String
    let battery: String
    let openApsStatus: Int64
    let bgi: String
    let tempTarget: String
    let tempTargetLevel: Int
    let tempTargetDuration: Int64?
    let reservoirString: String
    let loopMode: String?
    let modeEndTime: Int64?
    let dkaRisk: String?
    let dkaReason: String?
    /// The ketone value the DKA guard uses now, in the user's unit ("3 mg/dL"), and when it was
    /// entered (epoch ms). Nil when there is none in the last 4 hours, or from an older phone.
    let ketoneText: String?
    let ketoneAt: Int64?
    /// The running AIMI mode, already translated on the phone, or nil when none runs.
    let aimiMode: String?
    /// When the running AIMI mode ends, in ms since 1970.
    let aimiModeEndsAt: Int64?
    let sensorAge: DeviceAge?
    let cannulaAge: DeviceAge?
    let reservoirAge: DeviceAge?
    let batteryAge: DeviceAge?
    /// The temp basal that runs now in U/h (a percent one already converted), nil when none runs.
    let tempBasalRate: Double?
    /// The profile basal rate now in U/h. Both are nil from an older phone.
    let profileBasalRate: Double?
    /// The pump battery in percent ("battery" is the phone's), nil when unknown or from an older phone.
    let pumpBattery: Int?

    /// The time of the last loop run, or nil when there was none.
    var lastLoop: Date? { openApsStatus > 0 ? Date(timeIntervalSince1970: Double(openApsStatus) / 1000) : nil }

    /// True when the DKA guard sees a risk. "NONE" or no value means no risk.
    var dkaRaised: Bool { (dkaRisk ?? "NONE") != "NONE" }

    /// The running temp target with the minutes left, or nil when none runs at `now`.
    /// `tempTargetDuration` is the time left in ms when the phone sent the status (`receivedAt`);
    /// level 2 is a real temp target, level 1 only a target the profile adjusted.
    func tempTargetText(now: Date, receivedAt: Date) -> String? {
        guard tempTargetLevel == 2, let left = tempTargetDuration, left > 0, !tempTarget.isEmpty else { return nil }
        let minutes = Int((receivedAt.timeIntervalSince1970 + Double(left) / 1000 - now.timeIntervalSince1970) / 60)
        return minutes > 0 ? String(localized: "TT \(tempTarget) · \(minutes) min") : nil
    }

    /// The running AIMI mode with the minutes left, or nil when none runs at [now].
    func aimiModeText(now: Date) -> String? {
        guard let aimiMode, let aimiModeEndsAt else { return nil }
        let left = Int((Double(aimiModeEndsAt) / 1000 - now.timeIntervalSince1970) / 60)
        return left > 0 ? String(localized: "\(aimiMode) · \(left) min") : nil
    }
}

/// The last change of a device part (Kotlin `EventData.DeviceAge`), with the user's limits in hours.
struct DeviceAge: Decodable {
    let changedAt: Int64
    let warningHours: Int
    let criticalHours: Int

    enum Level { case normal, warning, critical }

    func age(now: Date) -> TimeInterval { max(0, now.timeIntervalSince1970 - Double(changedAt) / 1000) }

    /// The same test as the phone's status lights: whole hours against the limits.
    func level(now: Date) -> Level {
        let hours = Int(age(now: now) / 3600)
        if hours >= criticalHours { return .critical }
        if hours >= warningHours { return .warning }
        return .normal
    }

    /// The two largest units: "5d 3h", "3h 20m" or "45m".
    func text(now: Date) -> String {
        let minutes = Int(age(now: now) / 60)
        let days = minutes / 1440, hours = minutes % 1440 / 60, rest = minutes % 60
        if days > 0 { return String(localized: "\(days)d \(hours)h") }
        if hours > 0 { return String(localized: "\(hours)h \(rest)m") }
        return String(localized: "\(rest)m")
    }
}

/// The numbers of the statistics page (Kotlin `EventData.StatsData`). The phone uses the range and
/// the calculators of its own statistics screen. Glucose is in mg/dL; the watch converts it.
/// `today` is from midnight until now, `week` the 7 full days before today.
struct StatsData: Decodable {
    let timeStamp: Int64
    let lowMgdl: Double
    let highMgdl: Double
    let today: StatsGlucose?
    let week: StatsGlucose?
    /// Oldest first. Missing when the phone has no TDD.
    let tddDays: [StatsTdd]?
    let tddToday: StatsTdd?
    let tddAverage: StatsTdd?

    var date: Date { Date(timeIntervalSince1970: Double(timeStamp) / 1000) }
}

/// Readings of one period: how many were below, in and above the range, mean and SD in mg/dL.
struct StatsGlucose: Decodable {
    let below: Int
    let inRange: Int
    let above: Int
    let meanMgdl: Double
    let sdMgdl: Double

    var count: Int { below + inRange + above }

    /// Share of all readings, 0 to 100.
    func percent(_ part: Int) -> Double { count > 0 ? Double(part) * 100 / Double(count) : 0 }

    /// Coefficient of variation in %, as on the phone (SD / mean).
    var cv: Double { meanMgdl > 0 ? sdMgdl / meanMgdl * 100 : 0 }
}

/// The insulin of one day. `date` is the day's midnight in ms.
struct StatsTdd: Decodable, Identifiable {
    let date: Int64
    let basal: Double
    let bolus: Double
    let total: Double

    var id: Int64 { date }
    var day: Date { Date(timeIntervalSince1970: Double(date) / 1000) }
}

struct WatchPreferences: Decodable {
    let wearControl: Bool
    let unitsMgdl: Bool
    let bolusPercentage: Int
    let maxCarbs: Int
    let maxBolus: Double
    let insulinButtonIncrement1: Double
    let insulinButtonIncrement2: Double
    let carbsButtonIncrement1: Int
    let carbsButtonIncrement2: Int
    /// The AIMI ketone unit. Missing from an older phone, then mmol/L.
    let ketoneUnitMgdl: Bool?
}

struct ConfirmLine: Decodable, Hashable {
    let role: String
    let text: String
}

/// A screen the phone asks the watch to show: a confirmation, a result or an error.
///
/// [returnCommand] is kept as the raw JSON object. The watch sends it back unchanged when the user
/// confirms, so the phone gets exactly the request it prepared (with its one-time id).
struct ConfirmRequest: Identifiable {
    let id = UUID()
    let title: String
    let message: String
    let lines: [ConfirmLine]
    let returnCommand: [String: Any]?

    /// Only an OK button: an error, or a message with nothing to confirm.
    var isInfoOnly: Bool {
        guard let type = returnCommand?["type"] as? String else { return true }
        return EventType.shortName(type) == "Error"
    }

    /// Reads a `ConfirmAction` or an `OpenLoopRequest`.
    init?(json: [String: Any]) {
        guard let title = json["title"] as? String else { return nil }
        self.title = title
        message = json["message"] as? String ?? ""
        returnCommand = json["returnCommand"] as? [String: Any]
        lines = (json["lines"] as? [[String: Any]] ?? []).compactMap { line in
            guard let role = line["role"] as? String, let text = line["text"] as? String else { return nil }
            return ConfirmLine(role: role, text: text)
        }
    }
}

struct RunningModeList: Decodable {
    let timeStamp: Int64
    let states: [AvailableRunningMode]
}

struct AvailableRunningMode: Decodable, Hashable {
    let state: String
    let durations: [Int]?
    let title: String?
}

struct BolusProgress: Decodable {
    let percent: Int
    let status: String
}

/// Builds the JSON of a command for the phone.
///
/// The field `type` is written first. kotlinx.serialization finds the class from it, and the first
/// position is the one it reads fastest and most surely.
enum Command {

    static func json(_ name: String, _ fields: [String: Any] = [:]) -> String? {
        json(type: EventType.prefix + name, fields: fields)
    }

    /// A command the phone sent earlier (the return command of a confirmation), sent back as it was.
    static func json(raw: [String: Any]) -> String? {
        guard let type = raw["type"] as? String else { return nil }
        var fields = raw
        fields.removeValue(forKey: "type")
        return json(type: type, fields: fields)
    }

    private static func json(type: String, fields: [String: Any]) -> String? {
        guard let typeData = try? JSONSerialization.data(withJSONObject: [type], options: .fragmentsAllowed),
              let typeArray = String(data: typeData, encoding: .utf8) else { return nil }
        // "[\"app....\"]" -> "\"app....\""
        let quotedType = String(typeArray.dropFirst().dropLast())
        if fields.isEmpty { return "{\"type\":\(quotedType)}" }
        guard let body = try? JSONSerialization.data(withJSONObject: fields, options: [.sortedKeys]),
              let text = String(data: body, encoding: .utf8) else { return nil }
        // "{...}" -> "{\"type\":...,...}"
        return "{\"type\":\(quotedType)," + text.dropFirst()
    }

    static var nowMs: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
}

// MARK: Alarms

/// A CGM alarm of the phone (Kotlin `EventData.CgmAlarm`). Sent again for each reminder.
struct CgmAlarm: Decodable {
    let id: String
    let title: String
    let message: String
    /// How long the watch vibrates; 0 for an alarm with the sound "none".
    let vibrationSeconds: Int
    let urgent: Bool
}

/// Another alarm that rings on the phone (Kotlin `EventData.AlarmRinging`), for example a failed bolus
/// or "Pump unreachable". `canMute`: the phone can mute it for 5 minutes, otherwise only silence it.
struct PhoneAlarm: Decodable {
    let timeStamp: Int64
    let title: String
    let status: String
    let canMute: Bool
}

/// An alarm the open watch app shows. iOS forwards the phone's notification only while the watch app is
/// not in front, so the app shows the phone's alarms itself while it is open.
struct WatchAlarm: Identifiable, Equatable {

    enum Kind: Equatable {
        /// Answered with Acknowledge; `id` is the phone's `CgmAlarmType.id`.
        case cgm(id: String)
        /// Answered with Silence, and Mute 5 min when the phone allows it.
        case phone(canMute: Bool)
    }

    let kind: Kind
    let title: String
    let message: String
    let urgent: Bool
    /// When it came (again). An alarm whose cancel was lost goes away by itself after `maxAge`.
    let receivedAt: Date

    /// The phone's CGM alarm id, or "phone" for the one other alarm the phone shows at a time.
    var id: String {
        switch kind {
        case .cgm(let id): return Self.cgmId(id)
        case .phone: return Self.phoneId
        }
    }

    static func cgmId(_ phoneId: String) -> String { "cgm." + phoneId }
    static let phoneId = "phone"

    /// The phone repeats a CGM alarm with each reminder, and Android watches repeat a phone alarm for
    /// 5 minutes. Nothing new for this long: the cancel was lost (the app was not reachable then).
    static let maxAge: TimeInterval = 20 * 60

    func isExpired(now: Date) -> Bool { now.timeIntervalSince(receivedAt) > Self.maxAge }

    init(cgm: CgmAlarm, at date: Date) {
        kind = .cgm(id: cgm.id)
        title = cgm.title
        message = cgm.message
        urgent = cgm.urgent
        receivedAt = date
    }

    init(phone: PhoneAlarm, at date: Date) {
        kind = .phone(canMute: phone.canMute)
        title = phone.title
        message = phone.status
        // The phone sends these for its urgent alarms only (a failed bolus, the pump out of reach).
        urgent = true
        receivedAt = date
    }
}

/// The alarms shown, newest first. A new alarm of the same id takes the place of the old one.
struct WatchAlarmList: Equatable {

    private(set) var alarms: [WatchAlarm] = []

    var current: WatchAlarm? { alarms.first }

    mutating func add(_ alarm: WatchAlarm) {
        alarms.removeAll { $0.id == alarm.id }
        alarms.insert(alarm, at: 0)
    }

    mutating func remove(id: String) {
        alarms.removeAll { $0.id == id }
    }

    mutating func removeExpired(now: Date) {
        alarms.removeAll { $0.isExpired(now: now) }
    }
}
