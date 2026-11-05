package tserver.headless.official115

import tserver.game.*
import java.lang.reflect.Modifier

/** Reads existing official rule fields on the game thread; no filesystem scan or writable engine exposure. */
internal class Official115LobbyObservation(roomType: Class<*>) {
    private val kind = roomType.getField("a").also { require(it.type.isEnum && !Modifier.isStatic(it.modifiers)) }
    private val map = field(roomType, "b", String::class.java)
    private val credits = field(roomType, "c", Int::class.javaPrimitiveType!!)
    private val fog = field(roomType, "d", Int::class.javaPrimitiveType!!)
    private val ai = field(roomType, "f", Int::class.javaPrimitiveType!!)
    private val units = field(roomType, "g", Int::class.javaPrimitiveType!!)
    private val income = field(roomType, "h", Float::class.javaPrimitiveType!!)
    private val noNukes = field(roomType, "i", Boolean::class.javaPrimitiveType!!)
    private val shared = field(roomType, "l", Boolean::class.javaPrimitiveType!!)
    private val fixedTeams = runCatching { field(roomType, "n", Boolean::class.javaPrimitiveType!!) }.getOrNull()
    private val allowSpectators = runCatching { field(roomType, "o", Boolean::class.javaPrimitiveType!!) }.getOrNull()
    private val revealedMap = runCatching { field(roomType, "e", Boolean::class.javaPrimitiveType!!) }.getOrNull()
    private val roomLocked = runCatching { field(roomType, "p", Boolean::class.javaPrimitiveType!!) }.getOrNull()
    private val skirmish = kind.type.getField("a").get(null)
    private val custom = kind.type.getField("b").get(null)
    private val saved = kind.type.getField("c").get(null)

    fun read(room: Any): LobbySettings? {
        val selectedType = when (kind.get(room)) {
            skirmish -> LobbyMapType.SKIRMISH
            custom -> LobbyMapType.CUSTOM
            saved -> LobbyMapType.SAVED_GAME
            else -> return null
        }
        val name = (map.get(room) as? String)?.replace('\\', '/')?.takeIf { it.isNotBlank() } ?: return null
        val path = if (selectedType == LobbyMapType.SKIRMISH && !name.startsWith("maps/skirmish/")) "maps/skirmish/$name" else name
        val creditIndex = credits.getInt(room).takeIf { it in 0..8 } ?: return null
        val fogMode = when (fog.getInt(room)) { 0 -> FogMode.NONE; 1 -> FogMode.BASIC; 2 -> FogMode.LINE_OF_SIGHT; else -> return null }
        val aiValue = ai.getInt(room)
        val aiDifficulty = AiDifficulty.entries.singleOrNull { Official115LobbySettings.aiValue(it) == aiValue } ?: return null
        val unitId = units.getInt(room).takeIf { it >= 0 } ?: return null
        val multiplier = income.getFloat(room).takeIf { it.isFinite() && it > 0 } ?: return null
        return LobbySettings(LobbyMapSelection(selectedType, LobbyMapId(path)), aiDifficulty, StartingUnitsId(unitId.toString()),
            fogMode, StartingCredits.Preset(creditIndex), multiplier, noNukes.getBoolean(room), shared.getBoolean(room))
    }

    /** Unit cap is sampled by the engine from all authoritative network/host fields, never inferred from slots. */
    fun rules(room: Any, capacity: Int?, unitCap: Int? = null): LobbyRulesObservation = LobbyRulesObservation(
        fixedTeams = fixedTeams?.let { runCatching { it.getBoolean(room) }.getOrNull() },
        allowSpectators = allowSpectators?.let { runCatching { it.getBoolean(room) }.getOrNull() },
        capacity = capacity?.takeIf { it > 0 },
        revealedMap = revealedMap?.let { runCatching { it.getBoolean(room) }.getOrNull() },
        roomLocked = roomLocked?.let { runCatching { it.getBoolean(room) }.getOrNull() },
        unitCap = unitCap?.takeIf { it in 1..1_000_000 },
    )

    private fun field(type: Class<*>, name: String, expected: Class<*>) = type.getField(name).also {
        require(it.type == expected && !Modifier.isStatic(it.modifiers)) { "Unexpected official lobby field: $name" }
    }
}
