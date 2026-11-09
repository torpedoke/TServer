package tserver.headless.official115

/** Field translation only. Caller retains game-thread scheduling, final guard, batch order and broadcasts.
 * A field access error is still an unconfirmed write; this helper never retries or owns live engine state.
 */
internal class Official115RoomRuleFields(private val unitCapBindings: Official115UnitCap) {
    // 房间规则键名 → 官方字段。room 上的规则由 NetworkEngine.ay 指向；两项直接挂在 NetworkEngine。
    private val roomRuleFields = mapOf(
        "starting_credits" to "c",
        "fog" to "d",
        "revealed_map" to "e",
        "ai_difficulty" to "f",
        "starting_units" to "g",
        "income_multiplier" to "h",
        "no_nukes" to "i",
        "displayed_cost_as_resource_cost" to "k",
        "shared_control" to "l",
        "team_lock" to "m",
        "fixed_ally_teams" to "n",
        "allow_spectators" to "o",
        "room_lock" to "p",
        "random_seed" to "q",
    )
    private val networkRuleFields = mapOf("allow_join_in_progress" to "s", "unit_cap" to "ax")
    /** Validate the entire batch before the first field mutation. */
    fun valid(room: Any?, net: Any, settings: Any?, key: String, value: String): Boolean {
        if (key == "unit_cap") return settings != null && value.toIntOrNull()?.let { it in 1..1_000_000 } == true
        val target = if (roomRuleFields.containsKey(key)) room ?: return false else net
        val name = roomRuleFields[key] ?: networkRuleFields[key] ?: return false
        return try {
            when (target.javaClass.getField(name).type) {
                Boolean::class.javaPrimitiveType -> value.toBooleanStrictOrNull() != null
                Int::class.javaPrimitiveType -> value.toIntOrNull() != null
                Float::class.javaPrimitiveType -> value.toFloatOrNull()?.isFinite() == true
                else -> false
            }
        } catch (_: Exception) { false }
    }

    fun write(room: Any?, net: Any, settings: Any?, key: String, value: String): Boolean {
        if (key == "unit_cap") {
            val parsed = value.toIntOrNull()?.takeIf { it in 1..1_000_000 } ?: return false
            return runCatching { unitCapBindings.write(net, requireNotNull(settings), parsed) }.getOrDefault(false)
        }
        val roomFieldName = roomRuleFields[key]
        val netFieldName = networkRuleFields[key]
        val target: Any
        val fieldName: String
        when {
            roomFieldName != null && room != null -> { target = room; fieldName = roomFieldName }
            netFieldName != null -> { target = net; fieldName = netFieldName }
            else -> return false
        }
        // 写后回读：不接受"设置没报错"这种自证。
        return try {
            val field = target.javaClass.getField(fieldName)
            when (field.type) {
                Boolean::class.javaPrimitiveType -> {
                    val parsed = value.toBooleanStrictOrNull() ?: return false
                    field.setBoolean(target, parsed)
                    field.getBoolean(target) == parsed
                }
                Int::class.javaPrimitiveType -> {
                    val parsed = value.toIntOrNull() ?: return false
                    field.setInt(target, parsed)
                    field.getInt(target) == parsed
                }
                Float::class.javaPrimitiveType -> {
                    val parsed = value.toFloatOrNull() ?: return false
                    field.setFloat(target, parsed)
                    field.getFloat(target) == parsed
                }
                else -> false
            }
        } catch (error: Exception) {
            false
        }
    }

}
