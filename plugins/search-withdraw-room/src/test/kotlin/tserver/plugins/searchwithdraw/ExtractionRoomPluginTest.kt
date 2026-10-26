package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.CommandActor
import tserver.api.CommandCall
import tserver.api.CommandResponse
import tserver.api.MessageTarget
import tserver.api.MessageScope
import tserver.api.PluginCommand
import tserver.api.PluginCommandHandler
import tserver.api.PluginCommands
import tserver.api.PluginContext
import tserver.api.PluginEvents
import tserver.api.PluginMessageReport
import tserver.api.PluginMessageStatus
import tserver.api.PluginMessageSubmission
import tserver.api.PluginMessages
import tserver.api.Registration
import tserver.api.ReplyStatus
import tserver.api.ResultParticipant
import tserver.api.RoomActions
import tserver.api.RoomEvent
import tserver.api.RoomEventListener
import tserver.api.RoomMember
import tserver.api.RoomMessage
import tserver.api.RoomPhase
import tserver.api.RoomResultSource
import tserver.plugins.extraction.room.ExtractionRoomPlugin
import tserver.plugins.extraction.shared.AccountStore
import tserver.plugins.extraction.shared.ExtractionConfig
import tserver.plugins.extraction.shared.RegisterResult
import tserver.api.gameplay.GameplayContext
import tserver.api.gameplay.PluginGameplay
import tserver.api.gameplay.UnitActionSubmission
import tserver.api.gameplay.UnitQuery
import tserver.api.gameplay.UnitQueryResult
import tserver.api.gameplay.UnitRef
import tserver.api.gameplay.UnitSnapshot
import tserver.api.gameplay.UnitView
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.logging.Logger

class ExtractionRoomPluginTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `bind spend deploy and mine settlement update the shared account`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        assertTrue(store.register("uuid-tester", "Tester", "password1") is RegisterResult.Created)
        store.grant("tester", 7)
        assertEquals(10L, store.account("tester")?.coins)
        store.setSpend("tester", 3)
        val code = requireNotNull(store.issueBindingCode("tester"))

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            val bind = fixture.command("sw bind").execute(call(mapOf("绑定码" to code), actor(fixture.scope)))
            assertEquals(ReplyStatus.ACCEPTED, bind.status, bind.text)
            val spend = fixture.command("sw spend").execute(call(mapOf("金币" to "3"), actor(fixture.scope)))
            assertEquals(ReplyStatus.SUCCESS, spend.status, spend.text)

            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(RoomMember(
                    target = MessageTarget(fixture.scope.sessionId, fixture.scope.instanceId, "player-1"),
                    name = "Tester",
                    slot = 1,
                    team = 1,
                    controller = false,
                    participantId = "participant-1",
                )),
            ))
            assertEquals(listOf("csw3"), fixture.fakeGameplay.submitted.map { it.second })
            assertTrue(fixture.fakeMessages.playerTexts.any { "已请求部署 3 辆小坦克" in it })
            assertEquals(7L, store.account("tester")?.coins)

            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-1", "Tester", 1, 1)),
                losers = emptyList(),
            ))
            assertEquals(9L, store.account("tester")?.coins)
            assertTrue(fixture.fakeMessages.roomTexts.any { "2 个矿井" in it || "2 座" in it })

            // 重复终局事件不会二次入队或二次发奖。
            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-1", "Tester", 1, 1)),
                losers = emptyList(),
            ))
            assertEquals(1, fixture.fakeGameplay.submitted.size)
            assertEquals(9L, store.account("tester")?.coins)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `spend above balance is rejected and a stale spend starts with zero deployment`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 0)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        assertTrue(store.register("uuid-poor", "PoorPlayer", "password1") is RegisterResult.Created)
        val code = requireNotNull(store.issueBindingCode("poorplayer"))

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            assertTrue(fixture.command("sw bind").execute(
                call(mapOf("绑定码" to code), actor(fixture.scope)),
            ).status == ReplyStatus.ACCEPTED)
            val rejectedSpend = fixture.command("sw spend").execute(
                call(mapOf("金币" to "2"), actor(fixture.scope)),
            )
            assertEquals(ReplyStatus.REJECTED, rejectedSpend.status, rejectedSpend.text)
            assertTrue(rejectedSpend.text.contains("余额不足"), rejectedSpend.text)

            // 余额在「设投入」和「开局」之间被别处花掉时，开局仍要按 0 投入并明确告知。
            store.setSpend("poorplayer", 2)
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(RoomMember(
                    target = MessageTarget(fixture.scope.sessionId, fixture.scope.instanceId, "player-1"),
                    name = "Tester",
                    slot = 1,
                    team = 1,
                    controller = false,
                    participantId = "participant-1",
                )),
            ))
            assertTrue(fixture.fakeGameplay.submitted.isEmpty())
            assertTrue(fixture.fakeMessages.playerTexts.any { "金币不足" in it && "按 0 投入" in it })
            assertEquals(0L, store.account("poorplayer")?.coins)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `join greets with rank and register promotes the guest to soldier`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10)
        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.PlayerJoined(fixture.scope, member("player-1", "Tester", "uuid-guest")))
            assertTrue(
                fixture.fakeMessages.playerTexts.any { it == "欢迎 游民 Tester 介入战局!" },
                fixture.fakeMessages.playerTexts.toString(),
            )
            assertTrue(fixture.fakeMessages.playerTexts.any { "sw register" in it })

            val registered = fixture.command("sw register").execute(
                call(mapOf("密码" to "password1"), actor(fixture.scope, "uuid-guest")),
            )
            assertEquals(ReplyStatus.ACCEPTED, registered.status, registered.text)
            val account = requireNotNull(AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("t"))).accountByUuid("uuid-guest"))
            assertEquals("士兵", account.rank)
            assertEquals(10L, account.capacity)
            assertEquals(3L, account.coins)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `registered account must log in before spending`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10)
        val store = AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("test")))
        assertTrue(store.register("uuid-member", "Member", "password1") is RegisterResult.Created)

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.PlayerJoined(fixture.scope, member("player-1", "Member", "uuid-member")))
            assertTrue(
                fixture.fakeMessages.playerTexts.any { it == "欢迎 士兵 Member 介入战局!" },
                fixture.fakeMessages.playerTexts.toString(),
            )
            assertTrue(fixture.fakeMessages.playerTexts.any { "sw login" in it })

            val blocked = fixture.command("sw spend").execute(
                call(mapOf("金币" to "2"), actor(fixture.scope, "uuid-member")),
            )
            assertEquals(ReplyStatus.REJECTED, blocked.status, blocked.text)
            assertTrue(blocked.text.contains("sw login"), blocked.text)

            val wrong = fixture.command("sw login").execute(
                call(mapOf("密码" to "wrong-password"), actor(fixture.scope, "uuid-member")),
            )
            assertEquals(ReplyStatus.REJECTED, wrong.status, wrong.text)

            val ok = fixture.command("sw login").execute(
                call(mapOf("密码" to "password1"), actor(fixture.scope, "uuid-member")),
            )
            assertEquals(ReplyStatus.ACCEPTED, ok.status, ok.text)

            val spend = fixture.command("sw spend").execute(
                call(mapOf("金币" to "3"), actor(fixture.scope, "uuid-member")),
            )
            assertEquals(ReplyStatus.SUCCESS, spend.status, spend.text)
            assertEquals(3, store.account("member")?.matchSpend)
        } finally {
            plugin.onDisable()
        }
    }

    private fun writeConfig(data: Path, startingCoins: Int) {
        val shared = ExtractionConfig.sharedDirectory(data)
        Files.createDirectories(shared)
        Files.writeString(shared.resolve("search-withdraw.properties"), """
            startingCoins=$startingCoins
            maxSpend=10
            mineRewardCoins=1
            extractorTypes=extractor,extractorT1,extractorT2
            deployTypeKey=swDeployPad
            actionPrefix=csw
            bindingCodeMinutes=10
            sessionMinutes=60
            maxAccounts=100
            passwordIterations=1000
        """.trimIndent() + "\n", Charsets.UTF_8)
    }

    private fun member(playerId: String, name: String, fingerprint: String?): RoomMember = RoomMember(
        target = MessageTarget("session-1", "instance-1", playerId),
        name = name,
        slot = 1,
        team = 1,
        controller = false,
        participantId = "participant-1",
        clientFingerprint = fingerprint,
    )

    private fun actor(scope: MessageScope, fingerprint: String? = null): CommandActor = CommandActor(
        playerId = "player-1",
        name = "Tester",
        slot = 1,
        team = 1,
        controller = false,
        target = MessageTarget(scope.sessionId, scope.instanceId, "player-1"),
        participantId = "participant-1",
        clientFingerprint = fingerprint,
    )

    private fun call(arguments: Map<String, String>, actor: CommandActor): CommandCall =
        object : CommandCall {
            override fun argument(name: String): String? = arguments[name]
            override val room: RoomActions = object : RoomActions {
                override fun requestReturnToLobby(delaySeconds: Int) =
                    tserver.api.RoomReturnResult.UNAVAILABLE
            }
            override val actor: CommandActor = actor
        }

    private class Fixture(data: Path) {
        val scope = MessageScope("session-1", "instance-1", 1, RoomPhase.IN_MATCH)
        private val handlers = LinkedHashMap<String, PluginCommandHandler>()
        val fakeMessages = FakeMessages()
        val fakeGameplay = FakeGameplay(scope)
        var listener: RoomEventListener = RoomEventListener { }

        val context: PluginContext = object : PluginContext {
            override val dataDirectory: Path = data
            override val logger: Logger = Logger.getLogger("test.searchwithdraw")
            override val commands: PluginCommands = object : PluginCommands {
                override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration {
                    handlers[command.name] = handler
                    return Registration { handlers.remove(command.name) }
                }
            }
            override val messages: PluginMessages get() = fakeMessages
            override val events: PluginEvents = object : PluginEvents {
                override fun subscribe(registered: RoomEventListener): Registration {
                    listener = registered
                    return Registration { }
                }
            }
            override val gameplay: PluginGameplay get() = fakeGameplay
        }

        fun command(name: String): PluginCommandHandler = requireNotNull(handlers[name])
    }

    private class FakeGameplay(scope: MessageScope) : PluginGameplay {
        private val context = GameplayContext(scope.sessionId, scope.generation, 0)
        val submitted = mutableListOf<Pair<Long, String>>()

        override fun readUnits(query: UnitQuery): UnitQueryResult {
            val deploy = UnitView(
                UnitRef(context, 10),
                "swDeployPad",
                1,
                1,
                100.0,
                100.0,
                10.0,
                10.0,
                false,
                actionIds = listOf("csw1", "csw2", "csw3"),
            )
            if (query.typeKey == "swDeployPad") {
                return UnitQueryResult.Available(UnitSnapshot(context, 200, listOf(deploy.copy(ownerSlot = 1))))
            }
            val mines = listOf(
                // 原版基础采矿建筑的 [core] name 是 extractorT1，typeKey 按它上报。
                UnitView(UnitRef(context, 20), "extractorT1", 1, 1, 50.0, 50.0, 20.0, 20.0, false),
                UnitView(UnitRef(context, 21), "extractorT2", 1, 1, 50.0, 50.0, 30.0, 30.0, false),
                UnitView(UnitRef(context, 22), "tank", 0, 1, 10.0, 10.0, 5.0, 5.0, false),
            )
            return UnitQueryResult.Available(UnitSnapshot(context, 300, mines))
        }

        override fun submit(operationId: String, target: UnitRef, actionId: String): UnitActionSubmission {
            submitted += target.id to actionId
            return UnitActionSubmission.Queued(context, 300)
        }
    }

    private class FakeMessages : PluginMessages {
        val playerTexts = mutableListOf<String>()
        val roomTexts = mutableListOf<String>()

        override fun toPlayer(target: MessageTarget, message: RoomMessage): PluginMessageSubmission {
            playerTexts += message.text
            return accepted()
        }

        override fun toRoom(message: RoomMessage): PluginMessageSubmission {
            roomTexts += message.text
            return accepted()
        }

        private fun accepted(): PluginMessageSubmission.Accepted =
            PluginMessageSubmission.Accepted(1, CompletableFuture.completedFuture(
                PluginMessageReport(1, PluginMessageStatus.SUBMITTED, emptyList()),
            ))
    }
}
