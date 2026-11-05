package tserver.runtime.room

/** Frozen room configuration, not a plugin-provided claim of authority. Null disables plugin writes. */
data class RoomWriteSelection(
    val teams: String? = null,
    val settings: String? = null,
    val members: String? = null,
    val moderation: String? = null,
) {
    init {
        listOfNotNull(teams, settings, members, moderation).forEach {
            require(it.matches(Regex("[a-z][a-z0-9_-]{0,63}"))) { "Invalid lobby writer ID" }
        }
    }
    val owners: Set<String> get() = listOfNotNull(teams, settings, members, moderation).toSet()
}
