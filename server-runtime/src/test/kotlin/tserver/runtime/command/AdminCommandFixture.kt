package tserver.runtime.command

import org.junit.jupiter.api.Assertions.assertEquals
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.game.*
import tserver.room.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.message.*
import tserver.runtime.policy.RoomPolicyRuntime
import tserver.runtime.room.LobbyFactsProjector

/** Real SessionCommands/SessionMessages/managed GameSession; only the final engine port is fake. */
internal class AdminCommandFixture(messageLimits: MessageLimits = MessageLimits()) : AutoCloseable {
    val host = PlayerId("host")
    val guest = PlayerId("guest")
    val ai = PlayerId("ai")
    val game = FakeGame().apply {
        phase = EnginePhase.LOBBY
        controller = host
        players = listOf(
            PlayerView(host, generation, 0, true, true, 1, name = "房主", team = LobbyTeam.Fixed(0), ai = false, spectator = false),
            PlayerView(guest, generation, 1, true, true, 2, name = "访客", team = LobbyTeam.Fixed(1), ai = false, spectator = false),
            PlayerView(ai, generation, 2, true, false, 3, name = "电脑", team = LobbyTeam.Fixed(0), ai = true, spectator = false),
        )
        catalog = LobbyCatalog(generation, emptyList(), listOf(StartingUnitsOption(StartingUnitsId("1"), "默认"),
            StartingUnitsOption(StartingUnitsId("mod army"), "自定义军队")), startingUnitsAvailable = true)
    }
    var settings: LobbySettings? = LobbySettings(LobbyMapSelection(LobbyMapType.CUSTOM, LobbyMapId("中文地图.tmx")),
        AiDifficulty.NORMAL, StartingUnitsId("1"), FogMode.BASIC, StartingCredits.Default, 1f, false, false)
    var rules: LobbyRulesObservation? = LobbyRulesObservation(false, true, 10, false, false, 500)
    var teamsLocked: Boolean? = false
    var startAttempt: MatchStartAttempt? = null
    var support = LobbyOperationKind.entries.toSet()
    var messageAvailable = true
    var snapshotFailure = false
    var beforeCommit: (() -> Unit)? = null
    var onCall: ((Int, LobbyRequest) -> OperationResult?)? = null
    val calls = mutableListOf<LobbyRequest>()
    val guarded = mutableListOf<LobbyWritePrecondition>()
    val replies = mutableListOf<CommandMessage>()
    private var sequence = 10L
    val policy = RoomPolicyRuntime(RoomRef(ServerRef(ClusterId("local"), ServerId("test")), RoomInstanceId("commands")))
    val scope get() = CommandScope(game.report().sessionId, game.generation)
    val messageScope get() = MessageScope(scope.sessionId.value, game.messageInstanceId, scope.generation.value,
        if (game.phase == EnginePhase.IN_MATCH) RoomPhase.IN_MATCH else RoomPhase.LOBBY)
    private val lifecycle = object : HostLifecycle by game {
        override fun report() = game.report().copy(startAttempt = startAttempt)
    }
    private val observation = object : MatchObservation {
        override fun snapshot(): MatchSnapshot {
            if (snapshotFailure) error("test snapshot failure")
            return raw()
        }
        override fun lobbyCatalog() = game.catalog
    }
    val control = object : RoomControl by game {
        override fun supportsNativeLobbyGate() = true
        override fun lobbyOperationSupport() = support
        override fun messageSnapshot() = if (messageAvailable) game.messageSnapshot() else null
        override fun applyLobbyAction(request: LobbyRequest): OperationResult = apply(request)
        override fun applyGuardedLobbyAction(request: LobbyRequest, expected: LobbyWritePrecondition): OperationResult {
            guarded += expected
            beforeCommit?.invoke()
            if (expected != LobbyFactsProjector.precondition(messageScope, raw())) return stale()
            return apply(request)
        }
    }
    val session = GameSession(GamePorts(lifecycle, observation, game, control, game), policyRuntime = policy)
    val messages = SessionMessages(SessionMessageTransport(session), messageLimits)
    val commands = SessionCommands(session, messages)

    init { policy.observeScope(messageScope) }
    fun raw() = game.snapshot().copy(lobbySettings = settings, lobbyRules = rules, teamsLocked = teamsLocked, startAttempt = startAttempt)
    fun invocation(source: CommandSource = CommandSource.Console, capturedScope: CommandScope = scope) =
        CommandInvocation(source, capturedScope, CommandReply { replies += it })
    fun execute(text: String, source: CommandSource = CommandSource.Console): CommandMessage {
        val before = replies.size
        val accepted = commands.dispatcher.submit(text, invocation(source))
        if (accepted.status == CommandStatus.ACCEPTED) commands.dispatcher.drain()
        assertEquals(before + 1, replies.size, text)
        return replies.last()
    }
    fun select(gate: LobbyActionGatePolicy) {
        policy.forOwner("test") { true }.registerLobbyActionGate("gate", gate)
        policy.selectLobbyActions(setOf(PolicyId("test", "gate")))
    }
    fun addAi(slot: Int, join: Long, id: PlayerId = PlayerId("ai-" + join)) {
        game.players = game.players + PlayerView(id, game.generation, slot, true, false, join, ai = true,
            spectator = false, team = LobbyTeam.Fixed(slot % 2))
    }
    fun replace(player: PlayerId, transform: (PlayerView) -> PlayerView) {
        game.players = game.players.map { if (it.id == player) transform(it) else it }
    }

    private fun stale() = OperationResult.Rejected(RejectReason.INVALID_STATE,
        OperationRejectionDetail(OperationFailureCode.STALE_FACTS, "test-engine", mapOf(EXECUTION_NOT_STARTED to "true")))

    private fun apply(request: LobbyRequest): OperationResult {
        calls += request
        onCall?.invoke(calls.size, request)?.let { return it }
        val action = request.action
        fun exact(ref: LobbyMemberReference) = game.players.singleOrNull {
            it.id == ref.player && it.joinSequence == ref.joinSequence && it.slot == ref.slot && it.connected
        }
        when (action) {
            is LobbyAction.SetTeam -> {
                val player = game.players.singleOrNull { it.id == action.player && it.connected } ?: return stale()
                if (action.expectedSlot != player.slot || action.expectedJoinSequence != player.joinSequence) return stale()
                replace(player.id) { it.copy(team = action.team) }
            }
            is LobbyAction.MovePlayer -> {
                val player = game.players.singleOrNull { it.id == action.player && it.connected } ?: return stale()
                if (action.expectedSlot != player.slot || action.expectedJoinSequence != player.joinSequence) return stale()
                val destination = (action.position as? LobbyPosition.Slot)?.index
                if (destination != null && game.players.any { it.connected && it.id != player.id && it.slot == destination } && !action.allowSwap) return stale()
                replace(player.id) { it.copy(slot = destination ?: it.slot, spectator = action.position == LobbyPosition.Spectator) }
            }
            is LobbyAction.SwapPlayers -> {
                val a = exact(action.first) ?: return stale()
                val b = exact(action.second) ?: return stale()
                replace(a.id) { it.copy(slot = b.slot) }
                replace(b.id) { it.copy(slot = a.slot) }
            }
            is LobbyAction.RemoveAi -> {
                val ai = exact(action.target)?.takeIf { it.ai == true && !it.remoteHuman } ?: return stale()
                game.players = game.players.filterNot { it.id == ai.id }
            }
            LobbyAction.AddAi -> {
                val slot = (0 until (rules?.capacity ?: 10)).firstOrNull { free -> game.players.none { it.connected && it.slot == free } }
                    ?: return OperationResult.Rejected(RejectReason.INVALID_STATE,
                        OperationRejectionDetail(OperationFailureCode.NO_FREE_SLOTS, "test-engine", mapOf(EXECUTION_NOT_STARTED to "true")))
                addAi(slot, sequence++)
            }
            is LobbyAction.UpdateSettings -> {
                val patch = action.patch
                settings = settings?.let { old -> old.copy(map = patch.map ?: old.map,
                    aiDifficulty = patch.aiDifficulty ?: old.aiDifficulty,
                    startingUnits = patch.startingUnits ?: old.startingUnits,
                    fog = patch.fog ?: old.fog, startingCredits = patch.startingCredits ?: old.startingCredits,
                    incomeMultiplier = patch.incomeMultiplier ?: old.incomeMultiplier,
                    noNukes = patch.noNukes ?: old.noNukes, sharedControl = patch.sharedControl ?: old.sharedControl) }
                teamsLocked = patch.teamsLocked ?: teamsLocked
                rules = (rules ?: LobbyRulesObservation()).let { old -> old.copy(fixedTeams = patch.fixedTeams ?: old.fixedTeams,
                    allowSpectators = patch.allowSpectators ?: old.allowSpectators,
                    revealedMap = patch.revealedMap ?: old.revealedMap,
                    roomLocked = patch.roomLocked ?: old.roomLocked, unitCap = patch.unitCap ?: old.unitCap) }
            }
            is LobbyAction.RemovePlayer -> error("New admin commands must use precise RemoveAi, never generic removal")
        }
        return OperationResult.Accepted
    }

    override fun close() {
        commands.close()
        messages.close()
    }
}
