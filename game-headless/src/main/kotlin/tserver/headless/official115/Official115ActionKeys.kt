package tserver.headless.official115

/** Immutable keys only; engine objects never enter plugin DTOs. */
internal data class Official115ActionKey(val id: String, val sourceName: String?)

/** Read the loaded action's actual ID and section suffix; do not duplicate its generator. */
internal object Official115ActionKeys {
    private const val CUSTOM_ACTION = "com.corrodinggames.rts.game.units.custom.a.g"
    private class Binding(type: Class<*>) {
        val registered = type.getMethod("N")
        private val customType = generateSequence(type) { it.superclass }.firstOrNull { it.name == CUSTOM_ACTION }
        val definition = customType?.getField("a")
        val sourceName = definition?.type?.getField("c")
    }
    private val bindings = object : ClassValue<Binding>() {
        override fun computeValue(type: Class<*>) = Binding(type)
    }

    fun read(action: Any): Official115ActionKey {
        val binding = bindings.get(action.javaClass)
        val registered = binding.registered.invoke(action)
        val id = registered.javaClass.getMethod("a").invoke(registered) as String
        val name = binding.definition?.get(action)?.let { binding.sourceName!!.get(it) as String? }
        return Official115ActionKey(id, name)
    }
}
