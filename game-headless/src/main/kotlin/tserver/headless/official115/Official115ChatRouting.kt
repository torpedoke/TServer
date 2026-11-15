package tserver.headless.official115

/** Pure chat/native command routing; supplied prefixes are already validated and sorted by the adapter. */
internal object Official115ChatRouting {
    sealed interface Route {
        data object Chat : Route
        data class HostCommand(val text: String) : Route
        data class NativeCommand(val command: String, val argument: String) : Route
    }

    private val NATIVE_WRITE_COMMANDS = setOf("start", "move", "team", "self_move", "self_team", "addai", "kick", "map")

    fun route(raw: String?, prefixes: List<String>): Route {
        val command = Official115CommandText.name(raw)
        val nativeWrite = command in NATIVE_WRITE_COMMANDS || command in Official115LobbySettings.RULE_COMMANDS
        val prefix = raw?.let { text -> prefixes.firstOrNull { text.startsWith(it) } }
        // Only explicit map list/set syntax under a configured dot prefix overrides native aliases.
        val mapSubcommand = command == "map" && prefix != null && prefix.startsWith(".") &&
            Official115CommandText.isMapSubcommand(raw.substring(prefix.length))
        if (prefix != null && (!nativeWrite || mapSubcommand))
            return Route.HostCommand(raw.substring(prefix.length).trim())
        if (command.isEmpty()) return Route.Chat
        return Route.NativeCommand(command, Official115CommandText.argument(raw))
    }
}
