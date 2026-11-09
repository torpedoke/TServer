package tserver.game

/**
 * Action keys are local to a unit type, not globally unique.
 * action:<name> selects the engine-loaded [action_name]/[hiddenAction_name] suffix.
 * This validates selectors; it never generates an engine ID or grants authorization.
 */
object UnitActionSelector {
    const val NAME_PREFIX = "action:"
    private val generated = Regex(".*_[0-9]+")
    private val typeKey = Regex("[A-Za-z0-9_][A-Za-z0-9_.:-]*")

    fun validId(value: String): Boolean = value.length in 1..129 && safe(value) &&
        value.none(Char::isWhitespace) && !value.startsWith(NAME_PREFIX) &&
        ((value.startsWith("c") && value.length > 1) || generated.matches(value))

    fun valid(value: String): Boolean = if (value.startsWith(NAME_PREFIX)) {
        val name = value.removePrefix(NAME_PREFIX)
        name.length in 1..128 && name.isNotBlank() && name == name.trim() && safe(name)
    } else validId(value)

    fun validQualified(value: String): Boolean {
        val separator = value.indexOf('/')
        if (separator <= 0 || separator != value.lastIndexOf('/')) return false
        val type = value.substring(0, separator)
        return type.length <= 128 && typeKey.matches(type) && valid(value.substring(separator + 1))
    }

    fun matches(selector: String, id: String, sourceName: String?): Boolean = valid(selector) &&
        if (selector.startsWith(NAME_PREFIX)) {
            sourceName != null && sourceName.equals(selector.removePrefix(NAME_PREFIX), ignoreCase = true)
        } else selector == id

    private fun safe(value: String): Boolean = value.none {
        Character.isISOControl(it) || it in ",/\\[]()*"
    }
}
