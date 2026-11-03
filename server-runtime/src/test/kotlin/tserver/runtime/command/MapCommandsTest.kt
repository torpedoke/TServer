package tserver.runtime.command

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.operationRejectionText

class MapCommandsTest {
    @Test
    fun `map list and set preserve nested Chinese paths with and without quotes`() {
        val selections = listOf("中文/峡谷.tmx", "中文/峡谷 空格.tmx").map {
            LobbyMapSelection(LobbyMapType.CUSTOM, LobbyMapId(it))
        }
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            catalog = LobbyCatalog(generation, selections.map { LobbyMapOption(it, it.id.value.removeSuffix(".tmx")) }, emptyList())
        }
        SessionCommands(GameSession(game.ports())).use { commands ->
            val replies = mutableListOf<CommandMessage>()
            val invocation = CommandInvocation(CommandSource.Console,
                CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it })
            fun execute(text: String): CommandMessage {
                assertEquals(CommandStatus.ACCEPTED, commands.dispatcher.submit(text, invocation).status, text)
                commands.dispatcher.drain()
                return replies.last()
            }
            for (text in listOf("map list custom", "map list \"custom\"")) {
                val response = execute(text)
                assertEquals(CommandStatus.SUCCESS, response.status, text)
                selections.forEach { assertTrue(response.text.contains(it.id.value), response.text) }
            }
            for ((argument, expected) in listOf(
                "中文/峡谷.tmx" to selections[0], "\"中文/峡谷.tmx\"" to selections[0],
                "\"中文/峡谷 空格.tmx\"" to selections[1], "'中文/峡谷 空格.tmx'" to selections[1],
            )) {
                val response = execute("map set custom $argument")
                assertEquals(CommandStatus.SUCCESS, response.status, argument)
                assertEquals(expected, (game.lobbyActions.last().action as LobbyAction.UpdateSettings).patch.map)
            }
        }
    }

    @Test
    fun `map source configuration failure retains its safe detail instead of only the reason enum`() {
        val rejection = OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION,
            OperationRejectionDetail(OperationFailureCode.MAP_SOURCE_UNAVAILABLE, "map",
                mapOf("mapId" to "中文/峡谷\n.tmx", "sourcePath" to "private-path-must-not-be-returned")))
        val response = rejectedMapSelection(rejection)
        assertEquals(CommandStatus.FAILED, response.status)
        assertEquals("选图失败：${operationRejectionText(rejection)}", response.text)
        assertTrue(response.text.contains("选中的地图文件不可用"), response.text)
        assertTrue(response.text.contains("mapId=中文/峡谷 .tmx"), response.text)
        assertFalse(response.text.contains("INVALID_CONFIGURATION"), response.text)
        assertFalse(response.text.contains("private-path-must-not-be-returned"), response.text)
        assertFalse(response.text.any(Char::isISOControl), response.text)
    }

    @Test
    fun `all map rejection reasons use the existing diagnostic translation with and without detail`() {
        for (reason in RejectReason.entries) {
            for (detail in listOf(null, OperationRejectionDetail(OperationFailureCode.MAP_SOURCE_UNAVAILABLE,
                "map", mapOf("mapId" to "中文/峡谷.tmx")))) {
                val rejection = OperationResult.Rejected(reason, detail)
                val response = rejectedMapSelection(rejection)
                assertEquals(CommandStatus.FAILED, response.status, "$reason detail=$detail")
                assertEquals("选图失败：${operationRejectionText(rejection)}", response.text, "$reason detail=$detail")
            }
        }
    }

    private fun rejectedMapSelection(rejection: OperationResult.Rejected): CommandMessage {
        val selected = LobbyMapSelection(LobbyMapType.CUSTOM, LobbyMapId("中文/峡谷.tmx"))
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            catalog = LobbyCatalog(generation, listOf(LobbyMapOption(selected, "峡谷")), emptyList())
        }
        var calls = 0
        val room = object : RoomControl by game {
            override fun applyLobbyAction(request: LobbyRequest): OperationResult {
                calls++
                assertEquals(RoomActor.Server, request.actor)
                assertEquals(game.generation, request.generation)
                assertEquals(LobbyAction.UpdateSettings(LobbySettingsPatch(map = selected)), request.action)
                return rejection
            }
        }
        return SessionCommands(GameSession(game.ports().copy(room = room))).use { commands ->
            val replies = mutableListOf<CommandMessage>()
            val invocation = CommandInvocation(CommandSource.Console,
                CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it })
            assertEquals(CommandStatus.ACCEPTED,
                commands.dispatcher.submit("map set custom \"中文/峡谷.tmx\"", invocation).status)
            commands.dispatcher.drain()
            assertEquals(1, calls)
            replies.single()
        }
    }
}
