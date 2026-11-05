package tserver.headless.official115

/** A scoped bridge for the stock loader's swallowed map exception; never parses global stdout. */
internal object Official115MapLoadErrors {
    private class Capture(var first: Throwable? = null)
    private val active = ThreadLocal<Capture>()

    /** ASM keeps the stock print/catch/return intact; no capture exists for unrelated engine calls. */
    @JvmStatic fun record(error: Throwable) {
        val capture = active.get() ?: return
        if (capture.first == null) capture.first = error
    }

    fun <T> capture(action: () -> T): T {
        check(active.get() == null) { "Nested map loading is unsupported" }
        val capture = Capture()
        active.set(capture)
        try {
            val result = action()
            capture.first?.let { throw it }
            return result
        } finally { active.remove() }
    }
}
