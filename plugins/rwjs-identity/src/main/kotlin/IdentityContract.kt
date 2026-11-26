package tserver.plugins.extraction.contracts

import tserver.api.io.IoValue
import tserver.api.service.PluginServiceId

/** Versioned, read-only room identity boundary. No implementation objects cross this contract. */
object IdentityContract {
    const val IDENTITY_ID = "the-extraction-identity"
    const val GAMESIDE_ID = "the-extraction-gameside"
    const val VERSION = 2
    const val DESCRIBE = "describe"
    const val RESOLVE = "resolve"
    const val VERIFIED = "VERIFIED"
    const val UNVERIFIED = "UNVERIFIED"
    const val UNAVAILABLE = "UNAVAILABLE"

    val ROOM_IDENTITY = PluginServiceId("$IDENTITY_ID.room-identity", VERSION)
    private val ACCOUNT_ID = Regex("[1-9][0-9]{0,18}")
    private val EXPIRY = Regex("[1-9][0-9]{0,17}")

    fun emptyRequest(): IoValue = IoValue.Record(emptyMap())
    fun error(code: String): IoValue = IoValue.Record(mapOf("code" to IoValue.Text(code)))

    fun description(ready: Boolean, unavailableReason: String? = null): IoValue {
        require(unavailableReason == null || unavailableReason.length <= 64)
        return IoValue.Record(buildMap {
            put("protocolVersion", IoValue.Number(VERSION.toDouble()))
            put("state", IoValue.Text(if (ready) "READY" else "UNAVAILABLE"))
            put("verifiedIdentityReady", IoValue.Bool(ready))
            put("implementedMethods", IoValue.Array(listOf(IoValue.Text(DESCRIBE), IoValue.Text(RESOLVE))))
            if (unavailableReason != null) put("unavailableReason", IoValue.Text(unavailableReason))
        })
    }

    fun verified(connectionId: String, gameAppId: String, accountId: String, expiresAt: Long): IoValue {
        require(validConnectionId(connectionId) && validUuid(gameAppId) && ACCOUNT_ID.matches(accountId) && EXPIRY.matches(expiresAt.toString()))
        return IoValue.Record(mapOf(
            "protocolVersion" to IoValue.Number(VERSION.toDouble()),
            "status" to IoValue.Text(VERIFIED),
            "connectionId" to IoValue.Text(connectionId),
            "gameAppId" to IoValue.Text(gameAppId),
            "accountId" to IoValue.Text(accountId),
            "expiresAt" to IoValue.Text(expiresAt.toString()),
        ))
    }

    fun unverified(): IoValue = IoValue.Record(mapOf(
        "protocolVersion" to IoValue.Number(VERSION.toDouble()),
        "status" to IoValue.Text(UNVERIFIED),
    ))

    fun unavailable(): IoValue = IoValue.Record(mapOf(
        "protocolVersion" to IoValue.Number(VERSION.toDouble()),
        "status" to IoValue.Text(UNAVAILABLE),
    ))

    fun resolveRequest(connectionId: String): IoValue {
        require(validConnectionId(connectionId)) { "Invalid host connection ID" }
        return IoValue.Record(mapOf("connectionId" to IoValue.Text(connectionId)))
    }

    fun validConnectionId(value: String): Boolean =
        value.isNotBlank() && value.length <= 128 && value.none(Char::isISOControl)

    fun validUuid(value: String): Boolean =
        value.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))

    fun parseConnectionId(payload: IoValue): String? {
        val record = payload as? IoValue.Record ?: return null
        if (record.values.keys != setOf("connectionId")) return null
        val value = record.values["connectionId"] as? IoValue.Text ?: return null
        return value.value.takeIf(::validConnectionId)
    }

    fun parseDescription(payload: IoValue): Boolean? {
        val record = payload as? IoValue.Record ?: return null
        val keys = record.values.keys
        if (keys != setOf("protocolVersion", "state", "verifiedIdentityReady", "implementedMethods") &&
            keys != setOf("protocolVersion", "state", "verifiedIdentityReady", "implementedMethods", "unavailableReason")) return null
        if (!version(record, "protocolVersion")) return null
        val ready = record.values["verifiedIdentityReady"] as? IoValue.Bool ?: return null
        if (record.values["state"] != IoValue.Text(if (ready.value) "READY" else "UNAVAILABLE")) return null
        if (ready.value && "unavailableReason" in keys) return null
        val reason = record.values["unavailableReason"]
        if (reason != null && (reason !is IoValue.Text || reason.value.length !in 1..64)) return null
        val methods = record.values["implementedMethods"] as? IoValue.Array ?: return null
        return if (methods.values == listOf(IoValue.Text(DESCRIBE), IoValue.Text(RESOLVE))) ready.value else null
    }

    fun parseResolution(payload: IoValue): IdentityResolution? {
        val record = payload as? IoValue.Record ?: return null
        if (!version(record, "protocolVersion")) return null
        return when (record.values["status"]) {
            IoValue.Text(UNVERIFIED) -> if (record.values.keys == setOf("protocolVersion", "status")) IdentityResolution.Unverified else null
            IoValue.Text(UNAVAILABLE) -> if (record.values.keys == setOf("protocolVersion", "status")) IdentityResolution.Unavailable else null
            IoValue.Text(VERIFIED) -> parseVerified(record)
            else -> null
        }
    }

    private fun parseVerified(record: IoValue.Record): IdentityResolution.Verified? {
        if (record.values.keys != setOf("protocolVersion", "status", "connectionId", "gameAppId", "accountId", "expiresAt")) return null
        val connection = record.values["connectionId"] as? IoValue.Text ?: return null
        val app = record.values["gameAppId"] as? IoValue.Text ?: return null
        val account = record.values["accountId"] as? IoValue.Text ?: return null
        val expiry = record.values["expiresAt"] as? IoValue.Text ?: return null
        if (!validConnectionId(connection.value) || !validUuid(app.value) || !ACCOUNT_ID.matches(account.value) || !EXPIRY.matches(expiry.value)) return null
        val seconds = expiry.value.toLongOrNull() ?: return null
        return IdentityResolution.Verified(connection.value, app.value, account.value, seconds)
    }

    private fun version(record: IoValue.Record, key: String): Boolean {
        val value = record.values[key] as? IoValue.Number ?: return false
        return value.value.isFinite() && value.value == VERSION.toDouble()
    }
}

sealed interface IdentityResolution {
    data class Verified(val connectionId: String, val gameAppId: String, val accountId: String, val expiresAt: Long) : IdentityResolution
    data object Unverified : IdentityResolution
    data object Unavailable : IdentityResolution
}
