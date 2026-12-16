package app.aaps.plugins.dexcomg6

import app.aaps.plugins.dexcomg6.parse.G6Crc16

/** A session start before every reading of the shared fixtures (5 730 698), so their backfill is in the session. */
internal const val G6_FIXTURE_SESSION_START: Long = 5_700_000L

/** The transmitter time of the shared time fixture. */
internal const val G6_FIXTURE_TRANSMITTER_TIME: Long = 7_471_687L

private fun MutableList<Byte>.u32(value: Long) {
    for (shift in listOf(0, 8, 16, 24)) add(((value shr shift) and 0xff).toByte())
}

/** A transmitter time answer (0x25) with a valid CRC. */
internal fun g6TimeRx(current: Long = G6_FIXTURE_TRANSMITTER_TIME, sessionStart: Long = G6_FIXTURE_SESSION_START): ByteArray {
    val body = mutableListOf<Byte>(0x25, 0x00)
    body.u32(current)
    body.u32(sessionStart)
    body.u32(1L)
    return G6Crc16.append(body.toByteArray())
}

/** One 8-byte backfill record: time, 204 mg/dL, state 6 (ok), trend -1. */
internal fun g6Record(time: Long): ByteArray {
    val body = mutableListOf<Byte>()
    body.u32(time)
    return body.toByteArray() + "cc0006ff".g6Hex()
}

/** One backfill frame (index 1, identifier 0, four bytes of header) with these records. */
internal fun g6BackfillFrame(vararg times: Long): ByteArray {
    var frame = byteArrayOf(1, 0, 0, 0, 0, 0)
    for (time in times) frame += g6Record(time)
    return frame
}

/** The backfill answer (0x51) for a buffer of [length] bytes with [bufferCrc], from [start] to [end]. */
internal fun g6BackfillAck(length: Int, bufferCrc: Int, start: Long, end: Long): ByteArray {
    val body = mutableListOf<Byte>(0x51, 0, 0, 0)
    body.u32(start)
    body.u32(end)
    body.u32(length.toLong())
    body.add((bufferCrc and 0xff).toByte())
    body.add(((bufferCrc shr 8) and 0xff).toByte())
    return G6Crc16.append(body.toByteArray())
}
