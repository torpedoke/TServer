package tserver.plugins.extraction.listing

/**
 * Platform boundary for the 24-hour room-list lease. Implementations are blocking and run only inside host
 * PluginIo work, never on a host callback thread.
 *
 * HTTP wire contract:
 * `POST {openPlatformUrl}/api/v1/rooms/{encoded(roomId)}/heartbeat`, headers `X-App-Key: <appKey>`,
 * `Authorization: Bearer <appSecret>`, `Content-Type: application/json`, `Cache-Control: no-store`,
 * body exactly `{}` (no PATCH, no `rooms:write`), no redirects, 3 s connect / 5 s read, response <= 64 KiB,
 * strict UTF-8, envelope `code == "ok"` with an object `data`. Only `heartbeat_interval_seconds` in 1..120 is
 * read, and only when present; no other response field is required because the platform has not documented them.
 * 429 honours `Retry-After` only as delta-seconds (an HTTP-date falls back to the default interval).
 */
interface ListingTransport {
    fun heartbeat(): ListingOutcome
    fun close() {}
}

/** Transport result. Nothing here may be interpreted as a lease unless it is [Ok]. */
sealed interface ListingOutcome {
    /** Lease renewed; [intervalSeconds] is null when the platform did not return a usable interval. */
    data class Ok(val intervalSeconds: Long?) : ListingOutcome

    /** Non-2xx answer; [retryAfterSeconds] is only set for a delta-seconds `Retry-After`. */
    data class HttpStatus(val status: Int, val retryAfterSeconds: Long?) : ListingOutcome

    /** IO failure, rejection, cancellation or a malformed envelope: never a lease. */
    data object Unavailable : ListingOutcome
}
