package tserver.launcher.cluster

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.security.MessageDigest

internal object ControlFingerprint {
    fun of(request: JsonObject): String {
        val semantic = request.deepCopy().apply { listOf("epoch","lease","_principal","requestId","version","path").forEach(::remove) }
        return MessageDigest.getInstance("SHA-256").digest(canonical(semantic).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
    private fun canonical(o: JsonElement): String = when {
        o.isJsonObject -> o.asJsonObject.keySet().sorted().joinToString(",","{","}") { RoomWire.gson.toJson(it) + ":" + canonical(o.asJsonObject.get(it)) }
        o.isJsonArray -> o.asJsonArray.joinToString(",","[","]") { canonical(it) }
        else -> o.toString()
    }
}
