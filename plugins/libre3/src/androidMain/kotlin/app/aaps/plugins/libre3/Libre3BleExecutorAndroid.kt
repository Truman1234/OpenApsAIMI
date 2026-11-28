package app.aaps.plugins.libre3

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal actual fun libre3BleExecutor(name: String): Libre3BleExecutor = Libre3AndroidBleExecutor(name)

/**
 * The single-threaded executor the driver has always used, behind [Libre3BleExecutor].
 *
 * Daemon, so a stuck session cannot keep the process alive, and named so a thread dump says which
 * thread is blocked in the handshake.
 */
private class Libre3AndroidBleExecutor(name: String) : Libre3BleExecutor {

    private val delegate: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, name).apply { isDaemon = true }
    }

    /** Throws `RejectedExecutionException` after [shutdownNow], exactly as before. */
    override fun execute(block: () -> Unit) {
        delegate.execute(block)
    }

    /** Also interrupts the running cycle, which is what cuts `libre3Sleep` short. */
    override fun shutdownNow() {
        delegate.shutdownNow()
    }
}
