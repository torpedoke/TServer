package tserver.launcher.deployment

import tserver.launcher.bootstrap.WebApplicationRuntime
import java.time.Duration
import java.util.concurrent.ExecutionException

/**
 * Runs deployment finalizers on the calling thread, deferring failures and interruption until [finish].
 * Call [finish] once, after every finalizer, passing any failure from the outer shutdown body.
 */
internal class DeploymentCleanup(
    private val nanoTime: () -> Long = System::nanoTime,
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    private val failures = mutableListOf<Throwable>()
    private var interrupted = false

    /** Even an interrupted or failed finalizer must not prevent the remaining resources from closing. */
    fun release(action: () -> Unit) {
        captureInterrupt()
        try {
            action()
        } catch (error: Throwable) {
            if (error is InterruptedException) interrupted = true
            failures += error
        } finally {
            captureInterrupt()
        }
    }

    /** After Web revocation and room shutdown, verify physical completion before retrying retained loaders. */
    fun finishApplicationClose(native: tserver.runtime.io.PluginNativeServices, web: WebApplicationRuntime) {
        release { native.close() }
        release {
            check(native.finishClose()) { "Native cleanup not confirmed" }
            web.close()
        }
    }

    /**
     * Polls cleanup on the owning thread until complete, timed out, interrupted, or a callback fails.
     * Callbacks must themselves return promptly; a timeout leaves the caller's final close attempt intact.
     */
    fun retry(pending: () -> Boolean, step: () -> Unit, maxWait: Duration) {
        release {
            require(!maxWait.isNegative) { "Cleanup wait must not be negative" }
            if (interrupted) return@release
            val budget = maxWait.toNanos()
            val started = nanoTime()
            while (pending()) {
                captureInterrupt()
                if (interrupted || nanoTime() - started >= budget) break
                step()
                captureInterrupt()
                if (interrupted) break
                val stillPending = pending()
                captureInterrupt()
                if (interrupted || !stillPending) break
                val remaining = budget - (nanoTime() - started)
                if (remaining <= 0) break
                // Round the last fractional millisecond up; never spin while waiting for cleanup.
                pause(minOf(10L, 1L + (remaining - 1L) / 1_000_000L))
                captureInterrupt()
                if (interrupted) break
            }
        }
    }

    /** Restores interruption, then throws the primary failure with the remaining failures suppressed. */
    fun finish(primary: Throwable? = null) {
        captureInterrupt()
        if (primary is InterruptedException) interrupted = true
        try {
            val all = (listOfNotNull(primary) + failures).map { error ->
                // Worker futures wrap failures; do not hide a fatal cause behind catch (Exception).
                if (error is ExecutionException) error.cause?.takeIf(::isFatal) ?: error else error
            }
            val failure = all.firstOrNull(::isFatal) ?: all.firstOrNull() ?: return
            all.forEach { other ->
                if (other !== failure) {
                    try {
                        if (failure.suppressed.none { it === other }) failure.addSuppressed(other)
                    } catch (_: Throwable) {
                        // Recording a suppressed failure must not replace the original fatal error.
                    }
                }
            }
            throw failure
        } finally {
            captureInterrupt()
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun captureInterrupt() {
        if (Thread.interrupted()) interrupted = true
    }

    @Suppress("DEPRECATION")
    private fun isFatal(error: Throwable): Boolean = error is VirtualMachineError || error is ThreadDeath
}
