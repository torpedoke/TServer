package tserver.headless.official115

/** Read-only decoding of direct client action carriers; never traverse Mod chains or execute actions. */
internal object Official115ClientCommandActions {
    data class Action(val registered: Any, val id: String, val requiresUnit: Boolean)
    private class CommandBinding(type: Class<*>) {
        val action = type.getField("k")
        val waypoint = type.getField("j")
    }
    private class WaypointBinding(type: Class<*>) {
        val kind = type.getDeclaredField("a").apply { check(trySetAccessible()) }
        val action = type.getDeclaredField("c").apply { check(trySetAccessible()) }
        val triggers = setOf(kind.type.getField("o").get(null), kind.type.getField("p").get(null))
    }
    private class IdBinding(type: Class<*>) {
        val read = type.getMethod("a")
        // Original map-ping actions deliberately have no selected unit; they are not Mod actions.
        val globalPing = if (type.name == "com.corrodinggames.rts.game.units.a.c") {
            Class.forName("com.corrodinggames.rts.game.units.a.j", false, type.classLoader).getMethod("a", type)
        } else null
    }
    private val ids = object : ClassValue<IdBinding>() {
        override fun computeValue(type: Class<*>) = IdBinding(type)
    }
    private val commands = object : ClassValue<CommandBinding>() {
        override fun computeValue(type: Class<*>) = CommandBinding(type)
    }
    private val waypoints = object : ClassValue<WaypointBinding>() {
        override fun computeValue(type: Class<*>) = WaypointBinding(type)
    }

    fun read(command: Any, budget: Official115QueryBudget): List<Action> {
        val binding = commands.get(command.javaClass)
        val result = arrayListOf<Action>()
        fun add(registered: Any?, required: Boolean = false) {
            if (registered == null) { check(!required) { "Missing waypoint action" }; return }
            budget.action()
            val idBinding = ids.get(registered.javaClass)
            val id = idBinding.read.invoke(registered) as String
            budget.text(id)
            check(id.length in 1..129 && id.none(Character::isISOControl)) { "Invalid inbound action ID" }
            if (id == "-1") { check(!required) { "Missing waypoint action ID" }; return }
            val requiresUnit = required || idBinding.globalPing?.invoke(null, registered) == null
            val previous = result.indexOfFirst { it.id == id }
            if (previous < 0) result += Action(registered, id, requiresUnit)
            else if (requiresUnit && !result[previous].requiresUnit) result[previous] = Action(registered, id, true)
        }
        // The cancel flag does not exempt an action: clients must not cancel server-only queues either.
        add(binding.action.get(command))
        binding.waypoint.get(command)?.let { waypoint ->
            val embedded = waypoints.get(waypoint.javaClass)
            if (embedded.kind.get(waypoint) in embedded.triggers) add(embedded.action.get(waypoint), required = true)
        }
        budget.checkpoint()
        return result
    }
}
