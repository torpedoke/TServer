package tserver.headless.official115

import java.lang.reflect.Modifier

/** Stock 1.15 resets ax from SettingsEngine and copies ax into aw; all three must agree. */
internal class Official115UnitCap(networkType: Class<*>, settingsType: Class<*>) {
    private val active = intField(networkType, "aw")
    private val hosted = intField(networkType, "ax")
    private val configured = intField(settingsType, "teamUnitCapHostedGame")

    fun read(network: Any, settings: Any): Int? {
        val value = hosted.getInt(network)
        return value.takeIf { it in 1..1_000_000 && active.getInt(network) == it && configured.getInt(settings) == it }
    }

    fun write(network: Any, settings: Any, value: Int): Boolean {
        if (value !in 1..1_000_000) return false
        // Validation is complete before the first write. A reflective failure remains unconfirmed, not rolled back.
        active.setInt(network, value)
        hosted.setInt(network, value)
        configured.setInt(settings, value)
        return read(network, settings) == value
    }

    private fun intField(type: Class<*>, name: String) = type.getField(name).also {
        require(it.type == Int::class.javaPrimitiveType && !Modifier.isStatic(it.modifiers) && !Modifier.isFinal(it.modifiers)) {
            "Unexpected official unit cap field: " + name
        }
    }
}
