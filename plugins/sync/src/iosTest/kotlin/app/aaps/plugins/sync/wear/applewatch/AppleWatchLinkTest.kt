package app.aaps.plugins.sync.wear.applewatch

import app.aaps.core.interfaces.rx.weardata.EventData
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AppleWatchLinkTest {

    private val companion = FakeCompanion()
    private val toPhone = mutableListOf<EventData>()
    private var enabled = true
    private val link = AppleWatchLink(companion, isEnabled = { enabled }, toPhone = { toPhone.add(it) }, log = {})

    @AfterTest
    fun cleanUp() {
        AppleWatchRegistry.companion = null
    }

    @Test
    fun statusGoesOutAsStateUnderItsOwnKey() {
        val status = EventData.Status(
            dataset = 0, externalStatus = "", iobSum = "1.20", iobDetail = "", cob = "10g", currentBasal = "0.8U/h",
            battery = "", rigBattery = "", openApsStatus = 0L, bgi = "", batteryLevel = 1, patientName = "",
            tempTarget = "", tempTargetLevel = 0, reservoirString = "", reservoir = 0.0, reservoirLevel = 0,
            dkaRisk = "WARNING", dkaReason = "ketones"
        )

        link.toWatch(status)

        assertEquals(listOf("Status" to status.serialize()), companion.states)
        assertTrue(companion.live.isEmpty())
        assertTrue(companion.states.single().second.contains("WARNING"))
    }

    @Test
    fun statisticsGoOutAsState() {
        val stats = EventData.StatsData(timeStamp = 1L, lowMgdl = 70.0, highMgdl = 180.0)

        link.toWatch(stats)

        assertEquals(listOf("StatsData" to stats.serialize()), companion.states)
        assertTrue(companion.live.isEmpty())
    }

    @Test
    fun aConfirmationGoesOutLive() {
        val confirm = EventData.ConfirmAction("Bolus", "1.00 U", returnCommand = null)

        link.toWatch(confirm)

        assertEquals(listOf(confirm.serialize()), companion.live)
        assertTrue(companion.states.isEmpty())
    }

    /** The open watch app shows these itself (`WatchSession`). Kept as state they would ring again hours later. */
    @Test
    fun alarmsGoOutLive() {
        val alarms = listOf(
            EventData.CgmAlarm(id = "urgent_low", title = "Urgent low", message = "52 mg/dL", vibrationSeconds = 10, urgent = true),
            EventData.CgmAlarmCancel("urgent_low"),
            EventData.AlarmRinging(1L, title = "Urgent alarm", status = "Pump unreachable", canMute = false),
            EventData.AlarmStopped(2L),
        )

        alarms.forEach(link::toWatch)

        assertEquals(alarms.map { it.serialize() }, companion.live)
        assertTrue(companion.states.isEmpty())
    }

    /** The answers from the watch's alarm screen reach the phone, also with "Wear control" off (not checked here). */
    @Test
    fun alarmAnswersFromTheWatchGoToThePhone() {
        link.fromWatch(EventData.CgmAlarmAcknowledge("urgent_low").serialize())
        link.fromWatch(EventData.DismissAlert(1L).serialize())
        link.fromWatch(EventData.MuteAlert(1L, minutes = 5).serialize())

        assertEquals(listOf(EventData.CgmAlarmAcknowledge("urgent_low"), EventData.DismissAlert(1L), EventData.MuteAlert(1L, 5)), toPhone)
    }

    @Test
    fun customWatchfaceDataIsNotSent() {
        link.toWatch(EventData.ActionrequestCustomWatchface(exportFile = false))

        assertTrue(companion.states.isEmpty())
        assertTrue(companion.live.isEmpty())
    }

    @Test
    fun aCommandFromTheWatchGoesToThePhoneWithItsSender() {
        val json = EventData.ActionBolusPreCheck(insulin = 1.0, carbs = 0).serialize()

        link.fromWatch(json)

        val event = assertIs<EventData.ActionBolusPreCheck>(toPhone.single())
        assertEquals(1.0, event.insulin)
        assertEquals(AppleWatchLink.SOURCE_NODE_ID, event.sourceNodeId)
    }

    @Test
    fun nothingReachesThePhoneWhileThePluginIsOff() {
        enabled = false

        link.fromWatch(EventData.ActionBolusPreCheck(insulin = 1.0, carbs = 0).serialize())

        assertTrue(toPhone.isEmpty())
    }

    @Test
    fun unreadableTextIsDropped() {
        link.fromWatch("not json")

        assertTrue(toPhone.isEmpty())
    }

    @Test
    fun heartRateAndStepsFromTheHealthQueueGoToThePhone() {
        val heartRate = EventData.ActionHeartRate(duration = 300_000L, timestamp = 1_000L, beatsPerMinute = 72.0, device = "Apple Watch")
        val steps = EventData.ActionStepsRate(
            duration = 300_000L, timestamp = 1_000L, steps5min = 10, steps10min = 20, steps15min = 30,
            steps30min = 40, steps60min = 50, steps180min = 60, device = "Apple Watch"
        )

        link.healthFromWatch(heartRate.serialize())
        link.healthFromWatch(steps.serialize())

        assertEquals(72.0, assertIs<EventData.ActionHeartRate>(toPhone[0]).beatsPerMinute)
        assertEquals(10, assertIs<EventData.ActionStepsRate>(toPhone[1]).steps5min)
        assertEquals(AppleWatchLink.SOURCE_NODE_ID, toPhone[1].sourceNodeId)
    }

    @Test
    fun aCommandFromTheHealthQueueIsDropped() {
        // The queue can deliver hours later. A bolus must never come this way.
        link.healthFromWatch(EventData.ActionBolusPreCheck(insulin = 1.0, carbs = 0).serialize())

        assertTrue(toPhone.isEmpty())
    }

    @Test
    fun healthDataIsDroppedWhileThePluginIsOff() {
        enabled = false

        link.healthFromWatch(EventData.ActionHeartRate(300_000L, 1_000L, 72.0, "Apple Watch").serialize())

        assertTrue(toPhone.isEmpty())
    }

    @Test
    fun theInstalledCompanionIsTheOneThePluginWillUse() {
        installAppleWatchCompanion(companion)

        assertEquals(companion, AppleWatchRegistry.companion)
    }

    private class FakeCompanion : AppleWatchCompanion {

        val states = mutableListOf<Pair<String, String>>()
        val live = mutableListOf<String>()

        override fun start(watchCallback: AppleWatchCallback) = Unit

        override fun sendState(key: String, json: String) {
            states.add(key to json)
        }

        override fun sendLive(json: String) {
            live.add(json)
        }

        override fun stop() = Unit
    }
}
