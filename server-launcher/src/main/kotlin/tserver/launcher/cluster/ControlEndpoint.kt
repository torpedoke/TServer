package tserver.launcher.cluster

import java.net.URI

/** URI retains IPv6 brackets; preserve the explicit loopback allowlist without DNS resolution. */
internal fun URI.hasControlLoopbackHost(): Boolean =
    when (host?.removeSurrounding("[", "]")) {
        "127.0.0.1", "localhost", "::1" -> true
        else -> false
    }
