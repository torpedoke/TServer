package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Official115ChatRoutingTest {
    private val prefixes = listOf("..", ".", "/")
    @Test fun nativeAliasesAndRuleCommandsNeverFallThroughToHostCommands() {
        for (command in listOf("start", "move", "team", "self_move", "self_team", "addai", "kick", "map", "unitcap", "credits"))
            for (alias in listOf("-$command", "_$command", ".$command", "-qc -$command", "[COMMAND] $command"))
                assertEquals(Official115ChatRouting.Route.NativeCommand(command, "1"), Official115ChatRouting.route("$alias 1", prefixes))
    }
    @Test fun onlyExplicitDotMapSubcommandsOverrideNativeMapRouting() {
        for (text in listOf(".map list", "..map set chosen"))
            assertTrue(Official115ChatRouting.route(text, prefixes) is Official115ChatRouting.Route.HostCommand)
        for (text in listOf("_map list", "-qc -map set chosen", ".map 'list'", ".map \"set\""))
            assertTrue(Official115ChatRouting.route(text, prefixes) is Official115ChatRouting.Route.NativeCommand)
    }
    @Test fun hostPrefixesAreLongestFirstAndOrdinaryChatIsUntouched() {
        assertEquals(Official115ChatRouting.Route.HostCommand("status"), Official115ChatRouting.route("..status", prefixes))
        assertEquals(Official115ChatRouting.Route.HostCommand("start"), Official115ChatRouting.route("/start", prefixes))
        assertEquals(Official115ChatRouting.Route.Chat, Official115ChatRouting.route("hello", prefixes))
        assertEquals(Official115ChatRouting.Route.Chat, Official115ChatRouting.route(null, prefixes))
        assertEquals(Official115ChatRouting.Route.HostCommand(""), Official115ChatRouting.route(".", prefixes))
    }
}
