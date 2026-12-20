package app.aaps.pump.danars.services

import app.aaps.pump.danars.comm.DanaRSPacket

/**
 * The connection that [DanaRsStatusReader], [DanaRsTempBasalCommands] and [DanaRsBolusCommands] send their packets over.
 *
 * Android gives `BLEComm`, iOS gives `DanaRsSession`. Both send one packet, wait for the reply and
 * mark the packet as received or not received.
 */
interface DanaRsLink {

    val isConnected: Boolean

    /** Sends [message] and returns when the reply is there or the wait timed out */
    suspend fun sendMessage(message: DanaRSPacket)

    /** Ends the connection, used when the pump stopped answering during a bolus */
    suspend fun disconnect(reason: String)
}
