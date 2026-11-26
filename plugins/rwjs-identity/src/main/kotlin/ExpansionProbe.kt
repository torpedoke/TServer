package tserver.plugins.extraction.identity

/**
 * Seam for the actually-loaded expansion digest reported with the node heartbeat.
 *
 * Implementations run only inside host PluginIo work, must stay bounded, and return a lowercase
 * 64-hex SHA-256 or null. Null means "unknown": the heartbeat then omits `loaded_expansion_sha256`
 * rather than guessing a digest from configuration or from the packaged ZIP.
 *
 * The wire implementation is DirectExpansionProbe. No port means no probe is constructed.
 */
fun interface ExpansionProbe {
    fun digest(sessionId: String, generation: Long): String?
}
