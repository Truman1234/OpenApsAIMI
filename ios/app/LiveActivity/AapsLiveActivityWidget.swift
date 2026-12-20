import ActivityKit
import Charts
import SwiftUI
import WidgetKit

/// The Live Activity: lock screen, Dynamic Island (expanded, compact, minimal) and the Apple Watch
/// Smart Stack (`.small`).
///
/// Safety: the app may be frozen (force quit, Bluetooth off), and then nothing updates this view.
/// So the age is judged here, at the time of drawing: `context.isStale` (iOS sets it at `staleDate`,
/// which is the reading's `staleAt`) or `ContentState.isStale(at:)`. A stale value is struck out,
/// grey and has no arrow and no delta. The age is always shown with `Text(date, style: .relative)`,
/// which keeps counting without the app.
///
/// Every text comes from Kotlin, already translated. Nothing here is joined into a sentence.
struct AapsLiveActivityWidget: Widget {

    var body: some WidgetConfiguration {
        ActivityConfiguration(for: AapsActivityAttributes.self) { context in
            LockScreenView(state: context.state, stale: isStale(context))
                .activityBackgroundTint(Color.black.opacity(0.65))
                .activitySystemActionForegroundColor(.white)
        } dynamicIsland: { context in
            let state = context.state
            let stale = isStale(context)
            return DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    GlucoseView(state: state, stale: stale, font: .title)
                }
                DynamicIslandExpandedRegion(.trailing) {
                    DeltaAndAgeView(state: state, stale: stale, alignment: .trailing)
                }
                DynamicIslandExpandedRegion(.bottom) {
                    DetailsView(state: state, stale: stale)
                }
            } compactLeading: {
                GlucoseView(state: state, stale: stale, font: .body)
            } compactTrailing: {
                if stale {
                    Image(systemName: "exclamationmark.triangle")
                        .foregroundStyle(.gray)
                        .accessibilityLabel(Text(state.staleText))
                } else {
                    Text(state.deltaText).font(.caption2).foregroundStyle(.secondary)
                }
            } minimal: {
                GlucoseView(state: state, stale: stale, font: .caption2, showArrow: false)
            }
        }
        .supplementalActivityFamilies([.small])
    }

    private func isStale(_ context: ActivityViewContext<AapsActivityAttributes>) -> Bool {
        context.isStale || context.state.isStale(at: Date())
    }
}

// MARK: - Views

private struct LockScreenView: View {

    let state: AapsActivityAttributes.ContentState
    let stale: Bool
    @Environment(\.activityFamily) private var family

    var body: some View {
        switch family {
        case .small:
            // Apple Watch Smart Stack and CarPlay: only what fits.
            HStack(spacing: 6) {
                GlucoseView(state: state, stale: stale, font: .title3)
                AgeView(state: state)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
            .padding(8)
        default:
            // iOS cuts the lock screen view at about 160 pt. The delta and the age sit beside the
            // reading, not under it, so the larger reading and the taller chart still fit.
            VStack(spacing: 4) {
                HStack(alignment: .center, spacing: 8) {
                    // The arrows are smaller than the reading: two or three arrows at 48 pt took the
                    // width the reading needs, and iOS cut the reading to "1(".
                    GlucoseView(state: state, stale: stale, font: .system(size: 48, weight: .bold, design: .rounded),
                                arrowFont: .system(size: 24, weight: .bold))
                    DeltaAndAgeView(state: state, stale: stale, alignment: .leading)
                    Spacer(minLength: 6)
                    InfoColumn(state: state, stale: stale)
                }
                if !stale, let extras = state.extras, !extras.isEmpty {
                    ExtrasRow(extras: extras)
                }
                if state.showChart && !state.chart.isEmpty {
                    MiniChart(state: state, stale: stale)
                        .frame(height: 54)
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
        }
    }
}

/// The reading. Struck out and grey, without an arrow, when stale.
private struct GlucoseView: View {

    let state: AapsActivityAttributes.ContentState
    let stale: Bool
    let font: Font
    var showArrow = true
    /// The arrow size; nil uses [font].
    var arrowFont: Font? = nil

    var body: some View {
        let color = (stale ? AapsActivityAttributes.BgColorClass.stale : state.colorClass(at: Date())).color
        HStack(spacing: 2) {
            Text(state.bgText)
                .font(font)
                .fontWeight(.bold)
                .strikethrough(stale)
                .foregroundStyle(color)
                .lineLimit(1)
                .minimumScaleFactor(0.6)
                // The reading is never cut: the views beside it give way first.
                .layoutPriority(2)
            if showArrow && !stale {
                TrendArrowView(trend: state.trend)
                    .font(arrowFont ?? font)
                    .foregroundStyle(color)
                    .fixedSize()
                    .layoutPriority(1)
            }
        }
        .layoutPriority(2)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(state.bgText))
        .accessibilityValue(Text(stale ? state.staleText : (state.trendText ?? "")))
    }
}

/// Delta (only for a fresh reading) and the age of the reading, which counts by itself.
private struct DeltaAndAgeView: View {

    let state: AapsActivityAttributes.ContentState
    let stale: Bool
    let alignment: HorizontalAlignment

    var body: some View {
        VStack(alignment: alignment, spacing: 1) {
            if !stale {
                Text(state.deltaText)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(state.colorClass(at: Date()).color)
            }
            AgeView(state: state)
                .font(.caption)
                .foregroundStyle(stale ? Color.gray : Color.secondary)
        }
        .lineLimit(1)
        .minimumScaleFactor(0.7)
    }
}

private struct AgeView: View {

    let state: AapsActivityAttributes.ContentState

    var body: some View {
        if let date = state.bgDate {
            Text(date, style: .relative)
                .monospacedDigit()
                .lineLimit(1)
        }
    }
}

/// IOB, COB, carbs required and the loop, each only when the user asked for it.
/// When the reading is stale these values are just as old (the app did not run since), so IOB and
/// COB are struck out and grey, and "carbs required" and the running mode are not shown at all.
private struct InfoColumn: View {

    let state: AapsActivityAttributes.ContentState
    let stale: Bool

    var body: some View {
        VStack(alignment: .trailing, spacing: 2) {
            if state.showIobCob {
                LabeledValue(label: state.iobLabel, value: state.iobText, stale: stale,
                             color: (state.iob ?? 0) > 0.001 ? .cyan : .primary)
                LabeledValue(label: state.cobLabel, value: state.cobText, stale: stale,
                             color: (state.cob ?? 0) > 0 ? .orange : .primary)
                if !stale, let carbsReq = state.carbsReqText {
                    Text(carbsReq).font(.caption).foregroundStyle(.orange)
                }
            }
            if state.showLoop {
                HStack(spacing: 4) {
                    Text(state.loopLabel).foregroundStyle(.secondary)
                    if let loop = state.lastLoopDate {
                        Text(loop, style: .relative).monospacedDigit()
                    }
                }
                .font(.caption)
                .lineLimit(1)
                if !stale && state.modeActive {
                    Text(state.modeText).font(.caption).foregroundStyle(.orange)
                }
            }
        }
    }
}

private struct LabeledValue: View {

    let label: String
    let value: String
    let stale: Bool
    var color: Color = .primary

    var body: some View {
        HStack(spacing: 4) {
            Text(label).foregroundStyle(.secondary)
            Text(value)
                .strikethrough(stale)
                .fontWeight(.semibold)
                .foregroundStyle(stale ? Color.gray : color)
        }
        .font(.caption)
        .lineLimit(1)
        .minimumScaleFactor(0.7)
    }
}

/// The extra values the user switched on, in one row: label grey, value white, the DKA risk in its
/// colour. Only drawn while the reading is fresh (the caller checks): they are as old as the reading,
/// and an old eventual glucose or DKA risk must never look current.
/// Also used by the home widgets (AapsHomeWidget.swift, same targets).
struct ExtrasRow: View {

    let extras: [AapsActivityAttributes.ContentState.Extra]
    var font: Font = .caption

    var body: some View {
        HStack(spacing: 12) {
            ForEach(extras, id: \.kind) { extra in
                HStack(spacing: 3) {
                    if extra.kind == "DKA" {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .foregroundStyle(Self.dkaColor(extra.level))
                    }
                    Text(extra.label).foregroundStyle(.secondary)
                    Text(extra.text)
                        .fontWeight(.semibold)
                        .foregroundStyle(Self.color(extra))
                }
                .accessibilityElement(children: .combine)
            }
            Spacer(minLength: 0)
        }
        .font(font)
        .lineLimit(1)
        .minimumScaleFactor(0.7)
    }

    /// DKA by risk, TIR by Kotlin's grade (`GOOD`, `FAIR`, `POOR`), TDD blue, eventual by its range.
    private static func color(_ extra: AapsActivityAttributes.ContentState.Extra) -> Color {
        switch extra.kind {
        case "DKA": return dkaColor(extra.level)
        case "TIR":
            switch extra.level {
            case "GOOD": return .green
            case "FAIR": return .yellow
            case "POOR": return .red
            default: return .primary
            }
        case "TDD": return .cyan
        case "EVENTUAL":
            switch extra.level {
            case "LOW": return .red
            case "HIGH": return .yellow
            case "IN_RANGE": return .green
            default: return .primary
            }
        default: return .primary
        }
    }

    private static func dkaColor(_ level: String?) -> Color {
        switch level {
        case "CRITICAL": return .red
        case "WARNING": return .orange
        default: return .yellow
        }
    }
}

/// The expanded Dynamic Island: the same rows as the lock screen, then the chart.
private struct DetailsView: View {

    let state: AapsActivityAttributes.ContentState
    let stale: Bool

    var body: some View {
        VStack(spacing: 4) {
            HStack {
                InfoColumn(state: state, stale: stale)
                Spacer()
            }
            if !stale, let extras = state.extras, !extras.isEmpty {
                ExtrasRow(extras: extras)
            }
            if state.showChart && !state.chart.isEmpty {
                MiniChart(state: state, stale: stale)
                    .frame(height: 36)
            }
        }
    }
}

/// The readings of the last 3 hours. Real readings only (Kotlin leaves gaps empty).
/// Each point has the colour of its range (low red, in range green, high yellow) against the range
/// Kotlin sends (`chartLowMgdl`, `chartHighMgdl`), drawn as a faint green band. Grey when stale.
/// Also used by the home widgets, which can show only the last [hours] (counted back from the newest
/// reading); nil shows all Kotlin sent.
struct MiniChart: View {

    let state: AapsActivityAttributes.ContentState
    let stale: Bool
    var hours: Double? = nil
    var symbolSize: CGFloat = 16

    /// The readings to draw: all, or the last [hours] counted back from the newest.
    private func visiblePoints() -> [(Date, Double)] {
        let all = state.chart.compactMap { pair -> (Date, Double)? in
            guard pair.count == 2 else { return nil }
            return (Date(timeIntervalSince1970: pair[0] / 1000), pair[1])
        }
        guard let hours, let newest = all.map(\.0).max() else { return all }
        let from = newest.addingTimeInterval(-hours * 3600)
        return all.filter { $0.0 >= from }
    }

    var body: some View {
        let points = visiblePoints()
        let low = state.chartLowMgdl
        let high = state.chartHighMgdl
        Chart {
            if let low, let high, let first = points.first?.0, let last = points.last?.0 {
                RectangleMark(
                    xStart: .value("from", first),
                    xEnd: .value("to", last),
                    yStart: .value("low", low),
                    yEnd: .value("high", high)
                )
                .foregroundStyle(Color.green.opacity(stale ? 0.05 : 0.15))
            }
            ForEach(points.indices, id: \.self) { index in
                PointMark(
                    x: .value("time", points[index].0),
                    y: .value("glucose", points[index].1)
                )
                .symbolSize(symbolSize)
                .foregroundStyle(stale ? Color.gray : Self.color(points[index].1, low: low, high: high))
            }
        }
        .chartXAxis(.hidden)
        .chartYAxis(.hidden)
        .accessibilityHidden(true)
    }

    private static func color(_ mgdl: Double, low: Double?, high: Double?) -> Color {
        guard let low, let high else { return Color.white.opacity(0.85) }
        if mgdl < low { return .red }
        if mgdl > high { return .yellow }
        return .green
    }
}
