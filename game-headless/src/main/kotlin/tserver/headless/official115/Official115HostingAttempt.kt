package tserver.headless.official115

/**
 * Serialize native hosting with the decision to close its resources. Mod loading stays outside
 * this lock; once closing begins, a late completion of that loading cannot open listeners.
 */
internal class Official115HostingAttempt {
    private var closing = false
    private var attempted = false

    /** Even an unsuccessful or throwing native host call may already own sockets or timers. */
    @Synchronized
    fun open(action: () -> Boolean): Boolean {
        if (closing) return false
        attempted = true
        return action()
    }

    /** Return a stable cleanup obligation, releasing the monitor before waiting on the game thread. */
    @Synchronized
    fun beginClose(): Boolean {
        closing = true
        return attempted
    }

    /** Call only after the official disconnect has completed; closing remains irreversible. */
    @Synchronized
    fun disconnected() {
        attempted = false
    }
}
