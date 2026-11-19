package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.AiDifficulty
import tserver.game.FogMode
import tserver.game.LobbySettings
import tserver.game.LobbyRulesObservation
import tserver.game.LobbyWritePrecondition
import tserver.game.StartingCredits
import tserver.game.StartingUnitsId
import tserver.game.operationRejectionDetail
import tserver.game.ControllerStartRequest
import tserver.game.ConnectionEvent
import tserver.game.ChatColor
import tserver.game.ChatFrame
import tserver.game.ChatSendFailure
import tserver.game.ChatSendResult
import tserver.game.EnginePhase
import tserver.game.LobbyAction
import tserver.game.LobbyMapId
import tserver.game.LobbyMapSelection
import tserver.game.LobbyMapType
import tserver.game.LobbySettingsPatch
import tserver.game.LobbyRequest
import tserver.game.RoomActor
import tserver.game.RoomControllerAssignment
import tserver.game.LobbyTeam
import tserver.game.LockstepCommand
import tserver.game.PlayerId
import tserver.game.PlayerKickRequest
import tserver.game.MatchGeneration
import tserver.game.MatchTimeOrigin
import tserver.game.MessageAppearance
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.game.OperationFailureCode
import tserver.game.EXECUTION_NOT_STARTED
import tserver.game.Submission
import tserver.game.toRoomRequestResult
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.jar.JarOutputStream
import java.util.jar.JarEntry

class Official115AdapterTest {
    @Test fun `delayed return blocks resource reads at adapter even without session guard`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            val context = adapter.report().let { tserver.game.GameplayContext(it.sessionId, it.generation, it.epoch) }
            val player = tserver.game.PlayerResourceQuery(1, setOf("credits"))
            val unit = tserver.game.UnitResourceQuery(tserver.game.UnitRef(context, 10), setOf("l_cargo"))
            assertTrue(adapter.readPlayerResources(player) is tserver.game.PlayerResourceResult.Available)
            assertTrue(adapter.readUnitResources(unit) is tserver.game.UnitResourceResult.Available)
            assertEquals(OperationResult.Accepted, adapter.returnToLobby(15))
            assertEquals(EnginePhase.IN_MATCH, adapter.report().phase)
            engine.resourceFailure = IllegalStateException("must not invoke engine during return")
            assertEquals(tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.NOT_READY), adapter.readPlayerResources(player))
            assertEquals(tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.NOT_READY), adapter.readUnitResources(unit))
        } finally { adapter.destroy() }
    }

    @Test fun `resource adapter callbacks update epoch for current player samples and reject old unit refs`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            val session = tserver.runtime.GameSession(adapter.ports())
            val initial = adapter.report().let { tserver.game.GameplayContext(it.sessionId, it.generation, it.epoch) }
            engine.beforeResourceSample = { engine.resyncs++ }
            val player = session.readPlayerResources(tserver.game.PlayerResourceQuery(1, setOf("credits"))) as tserver.game.PlayerResourceResult.Available
            assertEquals(initial.epoch.value + 1, player.snapshot.context.epoch.value)
            assertEquals(adapter.report().epoch, player.snapshot.context.epoch)
            engine.beforeResourceSample = {}
            assertEquals(tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.STALE_CONTEXT),
                session.readUnitResources(tserver.game.UnitResourceQuery(tserver.game.UnitRef(initial, 10), setOf("l_cargo"))))
            val unit = session.readUnitResources(tserver.game.UnitResourceQuery(tserver.game.UnitRef(player.snapshot.context, 10), setOf("l_cargo"))) as tserver.game.UnitResourceResult.Available
            assertEquals(1, unit.snapshot.ownerSlot)
            assertEquals(3.0, unit.snapshot.resources.getValue("l_cargo").amount)
        } finally { adapter.destroy() }
    }
    @Test fun `resource adapter preserves interrupt and never substitutes failure with zero`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            val context = adapter.report().let { tserver.game.GameplayContext(it.sessionId, it.generation, it.epoch) }
            engine.resourceFailure = java.io.IOException("read failed")
            assertEquals(tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.ENGINE_FAILURE),
                adapter.readPlayerResources(tserver.game.PlayerResourceQuery(1, setOf("credits"))))
            engine.resourceFailure = java.util.concurrent.ExecutionException(InterruptedException("read cancelled"))
            assertEquals(tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.ENGINE_FAILURE),
                adapter.readUnitResources(tserver.game.UnitResourceQuery(tserver.game.UnitRef(context, 10), setOf("l_cargo"))))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted(); adapter.destroy() }
        assertEquals(tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.NOT_READY),
            adapter.readPlayerResources(tserver.game.PlayerResourceQuery(1, setOf("credits"))))
    }


    @Test fun `new native quick rules are queued with typed values and invalid input gets a concrete reply`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val cases = listOf("revealedmap true" to LobbySettingsPatch(revealedMap = true),
                "roomlock false" to LobbySettingsPatch(roomLocked = false),
                "unitcap 4321" to LobbySettingsPatch(unitCap = 4321),
                "unit_cap 1" to LobbySettingsPatch(unitCap = 1))
            for ((body, patch) in cases) {
                assertFalse(engine.callbacks.chat(engine.host, "host", "-qc -" + body))
                assertEquals(LobbyAction.UpdateSettings(patch), adapter.drainLobbyRequests().single().action)
            }
            val before = adapter.roomRequestReceiptStats().rejectionNoticeGaps
            assertFalse(engine.callbacks.chat(engine.host, "host", "-qc -unitcap 0"))
            assertTrue(adapter.drainLobbyRequests().isEmpty())
            // The invalid parameter is not offered as a mutation; owner-loop notices can still report its cause.
            adapter.dispatchRequestNotifications()
            assertEquals(before, adapter.roomRequestReceiptStats().rejectionNoticeGaps)
            assertSame(engine.host, engine.targetedMessages.single().first)
            assertTrue(engine.targetedMessages.single().second.contains("unitcap"))
            assertTrue(engine.targetedMessages.single().second.contains("1..1000000"))
        } finally { adapter.destroy() }
    }


    @Test fun `uncertain accepted native start advances once and preserves the original dispatched receipt`(@TempDir dir: Path) {
        val engine = KickEngine().apply { completeMatchOnStart = false }
        val adapter = kickAdapter(dir, engine)
        try {
            val before = adapter.report().generation
            engine.onStart = {
                engine.startAttempt = tserver.game.MatchStartAttempt(1, MatchGeneration(before.value + 1),
                    tserver.game.MatchStartState.FAILED, "map", OperationFailureCode.START_EXECUTION_UNCERTAIN,
                    "native timeout after dispatch")
            }
            engine.detailedStartResult = OperationResult.Rejected(RejectReason.LOAD_FAILED,
                tserver.game.OperationRejectionDetail(OperationFailureCode.START_EXECUTION_UNCERTAIN, "start-lifecycle"))
            assertFalse(engine.callbacks.chat(engine.host, "host", "-start"))
            val request = adapter.drainStartRequests().single()
            val receipt = adapter.roomRequestReceipts().single { it.kind == tserver.game.RoomRequestKind.START }
            assertEquals(tserver.game.RoomRequestState.DISPATCHED, receipt.state)
            val result = adapter.startMatchAsController(request)
            assertEquals(engine.detailedStartResult, result)
            assertEquals(MatchGeneration(before.value + 1), adapter.report().generation)
            adapter.completeStartRequest(request, result.toRoomRequestResult())
            assertEquals(tserver.game.RoomRequestState.UNKNOWN, adapter.roomRequestReceipt(receipt.id)!!.state)
            assertTrue(adapter.roomRequestReceipt(receipt.id)!!.history.none { it.state == tserver.game.RoomRequestState.REJECTED })
            val next = adapter.startMatch() as OperationResult.Rejected
            assertEquals(OperationFailureCode.START_FAILED_REBUILD_REQUIRED, next.detail?.code)
            assertTrue(next.toRoomRequestResult() is tserver.game.RoomRequestResult.Rejected)
            assertEquals(1, engine.trustedStartCalls)
        } finally { adapter.destroy() }
    }


    @Test
    fun `failed load stays diagnostic and rejects restart edits admission until a new adapter`(@TempDir dir: Path) {
        val engine = KickEngine().apply { completeMatchOnStart = false }
        val adapter = kickAdapter(dir, engine)
        try {
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            val generation = adapter.report().generation
            engine.startAttempt = tserver.game.MatchStartAttempt(1, generation, tserver.game.MatchStartState.FAILED,
                "bad-map.tmx", OperationFailureCode.START_LOAD_FAILED, "Only orthogonal maps supported")
            engine.callbacks.startFailed(requireNotNull(engine.startAttempt))
            assertEquals(EnginePhase.LOBBY, adapter.report().phase)
            assertEquals(engine.startAttempt, adapter.report().startAttempt)
            assertEquals(engine.startAttempt, adapter.snapshot().startAttempt)
            assertNull(adapter.report().matchTimeOrigin)
            repeat(3) {
                val rejected = adapter.startMatch() as OperationResult.Rejected
                assertEquals(OperationFailureCode.START_FAILED_REBUILD_REQUIRED, rejected.detail?.code)
                assertTrue(rejected.detail!!.context.getValue("reason").contains("orthogonal"))
                assertEquals(OperationFailureCode.START_FAILED_REBUILD_REQUIRED,
                    (adapter.applyLobbyAction(LobbyRequest(RoomActor.Server, generation, LobbyAction.AddAi)) as OperationResult.Rejected).detail?.code)
                adapter.pollLifecycle()
                assertFalse(adapter.acceptsPreJoinModSync())
                assertNotNull(engine.callbacks.beforeRegistration(Any(), null))
            }
            assertEquals(1, engine.trustedStartCalls)
            assertEquals(generation, adapter.report().generation)
            assertEquals(OperationResult.Accepted, adapter.destroy())
            assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.startMatch())
        } finally { adapter.destroy() }
        val replacement = kickAdapter(Files.createDirectory(dir.resolve("replacement")), KickEngine())
        try {
            assertNull(replacement.report().startAttempt)
            assertEquals(OperationResult.Accepted, replacement.startMatch())
        } finally { replacement.destroy() }
    }


    @Test
    fun `configured map subcommands enter text queue with unchanged Chinese arguments`(@TempDir dir: Path) {
        for ((index, prefix) in listOf(".", "/", "!", "..").withIndex()) {
            val engine = KickEngine()
            val adapter = mapRoutingAdapter(Files.createDirectory(dir.resolve("prefix-$index")), engine, listOf(prefix))
            try {
                val snapshot = adapter.snapshot()
                val actor = snapshot.players.single { it.slot == 1 }.id
                engine.rejectSampling = true
                for (body in listOf(
                    "map list", "map list custom", "map list \"custom\" 2", "map set",
                    "map set custom 中文/峡谷.tmx", "map set custom \"中文/峡谷 空格.tmx\"",
                    "map set custom '中文/峡谷 空格.tmx'", "MAP SET custom 中文/峡谷.tmx",
                )) {
                    val raw = prefix + body
                    assertFalse(engine.callbacks.chat(engine.guest, "untrusted-name", raw), raw)
                    val command = adapter.drainTextCommands().single()
                    assertEquals(body, command.text, raw)
                    assertEquals(actor, command.player, raw)
                    assertEquals(snapshot.sessionId, command.sessionId, raw)
                    assertEquals(snapshot.generation, command.generation, raw)
                    assertTrue(adapter.drainLobbyRequests().isEmpty(), raw)
                    assertTrue(adapter.drainTextCommands().isEmpty(), "one enqueue only: $raw")
                }
                assertFalse(engine.callbacks.chat(Any(), "unregistered", prefix + "map list custom"))
                assertTrue(adapter.drainTextCommands().isEmpty(), "unregistered sources must not acquire an actor")
            } finally { engine.rejectSampling = false; adapter.destroy() }
        }
    }

    @Test
    fun `native map aliases and quoted list or set titles stay on the gated lobby queue`(@TempDir dir: Path) {
        val engine = KickEngine()
        // Even an explicitly configured '_' must not divert a native alias into text commands.
        val adapter = mapRoutingAdapter(dir, engine, listOf(".", "/", "_"))
        try {
            val snapshot = adapter.snapshot()
            val actor = snapshot.players.single { it.slot == 1 }.id
            engine.rejectSampling = true
            val prefixes = listOf("-", "_", "-qc -", "-qc .", "-qc _", "-qc_", "-qc.", "-qc", "[COMMAND] -")
            val forms = prefixes.flatMap { prefix ->
                listOf("list", "set", "峡谷", "list custom", "set custom 中文图").map { title ->
                    (prefix + "map " + title) to title
                }
            } + prefixes.flatMap { prefix ->
                listOf("list", "set", "峡谷").map { title -> (prefix + "map '" + title + "'") to title }
            } + listOf("list", "set", "峡谷", "list custom", "set custom 中文图").flatMap { title ->
                listOf((".map '" + title + "'") to title, (".map \"" + title + "\"") to title)
            } + listOf(".map 峡谷" to "峡谷")
            for ((raw, title) in forms) {
                assertFalse(engine.callbacks.chat(engine.guest, "untrusted-name", raw), raw)
                val request = adapter.drainLobbyRequests().single()
                assertEquals(RoomActor.Player(actor), request.actor, raw)
                assertEquals(snapshot.generation, request.generation, raw)
                val selection = (request.action as LobbyAction.UpdateSettings).patch.map!!
                assertEquals(LobbyMapSelection(LobbyMapType.CUSTOM, LobbyMapId("$title.tmx")), selection, raw)
                assertTrue(adapter.drainTextCommands().isEmpty(), raw)
                // Withholding execution models a denied write gate: no direct native mutation/fallthrough.
                assertTrue(adapter.drainLobbyRequests().isEmpty(), raw)
            }
            engine.rejectSampling = false
            assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), adapter.applyLobbyAction(
                LobbyRequest(RoomActor.Player(actor), snapshot.generation,
                    LobbyAction.UpdateSettings(LobbySettingsPatch(map = LobbyMapSelection(LobbyMapType.CUSTOM, LobbyMapId("list.tmx")))))))
        } finally { engine.rejectSampling = false; adapter.destroy() }
    }

    @Test
    fun `dot map subcommands without a configured dot prefix remain native titles`(@TempDir dir: Path) {
        for ((index, prefixes) in listOf(emptyList<String>(), listOf("/")).withIndex()) {
            val engine = KickEngine()
            val adapter = mapRoutingAdapter(Files.createDirectory(dir.resolve("without-dot-$index")), engine, prefixes)
            try {
                adapter.snapshot()
                engine.rejectSampling = true
                for (title in listOf("list", "set", "list custom", "set custom 中文图")) {
                    val raw = ".map $title"
                    assertFalse(engine.callbacks.chat(engine.guest, "ignored", raw), raw)
                    val request = adapter.drainLobbyRequests().single()
                    assertEquals(LobbyMapId("$title.tmx"), (request.action as LobbyAction.UpdateSettings).patch.map!!.id, raw)
                    assertTrue(adapter.drainTextCommands().isEmpty(), raw)
                }
                assertFalse(engine.callbacks.chat(engine.guest, "ignored", ".map set custom \"中文/峡谷 空格.tmx\""))
                assertTrue(adapter.drainTextCommands().isEmpty(), "no configured prefix, no text override")
                assertTrue(adapter.drainLobbyRequests().isEmpty())
            } finally { engine.rejectSampling = false; adapter.destroy() }
        }
    }

    private fun mapRoutingAdapter(dir: Path, engine: KickEngine, prefixes: List<String>): Official115Adapter {
        prepareDirectory(dir)
        val maps = Files.createDirectory(dir.resolve("maps"))
        for (title in listOf("list", "set", "峡谷", "list custom", "set custom 中文图")) {
            val file = maps.resolve("$title.tmx")
            Files.createDirectories(file.parent)
            Files.writeString(file, "<map/>", Charsets.UTF_8)
        }
        val adapter = Official115Adapter(dir, customMapsDir = maps, commandPrefixes = prefixes) { _, _ -> engine }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val roster = adapter.snapshot()
            val host = roster.players.single { it.slot == 0 }.id
            assertEquals(OperationResult.Accepted, adapter.assignController(RoomControllerAssignment(host, roster.generation)))
            return adapter
        } catch (failure: Throwable) {
            adapter.destroy()
            throw failure
        }
    }


    @Test
    fun `official write prefix aliases route through actual callback once before custom dot commands`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            val actor = roster.players.single { it.slot == 1 }
            engine.rejectSampling = true
            for (prefix in listOf("-", ".", "_", "-qc -", "-qc .", "-qc _", "-qc_", "-qc.")) {
                for ((body, action) in listOf(
                    "self_move 3 -1" to LobbyAction.MovePlayer(actor.id, tserver.game.LobbyPosition.Slot(2),
                        LobbyTeam.Auto, actor.slot, expectedJoinSequence = actor.joinSequence, selfService = true),
                    "self_team 2" to LobbyAction.SetTeam(actor.id, LobbyTeam.Fixed(1), actor.slot, actor.joinSequence, true),
                    "teamlock false" to LobbyAction.UpdateSettings(LobbySettingsPatch(teamsLocked = false)),
                )) {
                    assertFalse(engine.callbacks.chat(engine.guest, "ignored", prefix + body), prefix + body)
                    val request = adapter.drainLobbyRequests().single()
                    assertEquals(RoomActor.Player(actor.id), request.actor)
                    assertEquals(action, request.action)
                    assertTrue(adapter.drainTextCommands().isEmpty(), "native alias cannot become plugin text")
                    // Not executing the queued request models a denied host gate: no native fallthrough.
                    assertTrue(adapter.drainLobbyRequests().isEmpty())
                }
                assertFalse(engine.callbacks.chat(engine.guest, "ignored", prefix + "self_move 0"))
                assertTrue(adapter.drainLobbyRequests().isEmpty())
                assertTrue(adapter.drainTextCommands().isEmpty())
            }
            assertFalse(engine.callbacks.chat(engine.guest, "ignored", ".echo still-plugin"))
            assertEquals("echo still-plugin", adapter.drainTextCommands().single().text)
            assertTrue(adapter.drainLobbyRequests().isEmpty())
            assertTrue(engine.callbacks.chat(engine.guest, "ignored", "ordinary chat"))
        } finally { engine.rejectSampling = false; adapter.destroy() }
    }


    @Test
    fun `default backend advertises neither guarded lobby nor native policy support`(@TempDir dir: Path) {
        val adapter = kickAdapter(dir, KickEngine())
        try {
            assertTrue(adapter.lobbyOperationSupport().isEmpty())
            assertFalse(adapter.supportsNativeLobbyGate())
            assertFalse(adapter.supportsTrackedSpawns())
            val snapshot = adapter.snapshot()
            val expected = tserver.game.LobbyWritePrecondition(snapshot.sessionId, "instance", snapshot.generation,
                snapshot.controller, emptyList(), null, null, null)
            assertEquals(OperationResult.Rejected(RejectReason.UNSUPPORTED), adapter.applyGuardedLobbyAction(
                LobbyRequest(RoomActor.Server, snapshot.generation, LobbyAction.AddAi), expected))
        } finally { adapter.destroy() }
    }

    @Test
    fun `native self commands bind actor incarnation and never fall through or sample on callback`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val snapshot = adapter.snapshot()
            val actor = snapshot.players.single { it.slot == 1 }
            engine.rejectSampling = true
            assertFalse(engine.callbacks.chat(engine.guest, "name", "-self_move 3 -1"))
            val move = adapter.drainLobbyRequests().single()
            assertEquals(RoomActor.Player(actor.id), move.actor)
            assertEquals(LobbyAction.MovePlayer(actor.id, tserver.game.LobbyPosition.Slot(2), LobbyTeam.Auto,
                expectedSlot = actor.slot, expectedJoinSequence = actor.joinSequence, selfService = true), move.action)
            assertFalse(engine.callbacks.chat(engine.guest, "name", "-self_team 2"))
            val team = adapter.drainLobbyRequests().single()
            assertEquals(LobbyAction.SetTeam(actor.id, LobbyTeam.Fixed(1), actor.slot, actor.joinSequence, true), team.action)
            for (text in listOf("-self_move 0", "-self_team 100", "-self_move 1 2 3")) {
                assertFalse(engine.callbacks.chat(engine.guest, "name", text))
                assertTrue(adapter.drainLobbyRequests().isEmpty())
            }
        } finally { engine.rejectSampling = false; adapter.destroy() }
    }


    @Test
    fun `atomic observation sees confirmed start not an earlier lobby report and never rebuilds roster`(@TempDir dir: Path) {
        val engine = KickEngine().apply { completeMatchOnStart = false }
        val adapter = kickAdapter(dir, engine)
        val origin = MatchTimeOrigin("atomic-start", Instant.EPOCH, 1)
        engine.captureRoster = { context, source -> listOf(
            tserver.game.PlayerView(PlayerId("ai-at-start"), context.generation, 2, false, false, 0,
                name = "AI at start", team = LobbyTeam.Fixed(1), ai = true, spectator = false,
                participantId = tserver.game.MatchParticipantId(source.matchId + "-ai"))) }
        try {
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            assertNull(adapter.snapshot().startParticipants)
            engine.beforeObserve = { engine.beforeObserve = null; engine.completeSimulation(origin); engine.resyncs++ }
            val initial = adapter.snapshot()
            assertEquals(origin, initial.startFacts!!.origin)
            assertEquals(initial.generation, initial.startFacts!!.generation)
            assertEquals("AI at start", initial.startParticipants!!.single().name)
            val frozen = initial.startParticipants
            engine.records = emptyList()
            engine.resyncs++
            val later = adapter.snapshot()
            assertSame(frozen, later.startParticipants)
            assertEquals(initial.participants.map { it.participantId }, later.participants.map { it.participantId })
            assertEquals(origin.matchId, adapter.report().matchTimeOrigin!!.matchId)
            assertEquals(OperationResult.Accepted, adapter.returnToLobby(0))
            engine.returnComplete = true; adapter.pollLifecycle()
            assertNull(adapter.snapshot().startFacts)
            assertNull(adapter.snapshot().startParticipants)
        } finally { adapter.destroy() }
    }

    @Test
    fun `synchronous start freezes next generation once and missing proof is never guessed`(@TempDir dir: Path) {
        val engine = KickEngine().apply { completeMatchOnStart = false }
        val adapter = kickAdapter(dir, engine)
        val origin = MatchTimeOrigin("synchronous-start", Instant.EPOCH, 2)
        try {
            val oldGeneration = adapter.report().generation
            engine.onStart = { engine.completeSimulation(origin); assertNull(adapter.snapshot().startFacts) }
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            val first = adapter.snapshot()
            assertEquals(MatchGeneration(oldGeneration.value + 1), first.startFacts!!.generation)
            assertNull(first.startParticipants)
            engine.completeSimulation(origin.copy(matchId = "duplicate"))
            assertEquals(first.startFacts, adapter.snapshot().startFacts)
            assertEquals(first.generation, adapter.report().generation)
            engine.observedMatchStart = engine.observedMatchStart!!.let { Official115MatchStart(it.origin,
                it.facts!!.copy(generation = oldGeneration), it.participants) }
            assertNull(adapter.snapshot().startFacts)
            assertNull(adapter.snapshot().startParticipants)
        } finally { adapter.destroy() }
    }

    @Test fun lobbyRulesAreReadFromBackendNotFabricatedByAdapter(@TempDir dir: Path) {
        prepareDirectory(dir)
        var settings: tserver.game.LobbySettings? = null
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            override fun start() {}
            override fun close() {}
            override val lobbySettings: tserver.game.LobbySettings? get() = settings
        } }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertNull(adapter.snapshot().lobbySettings)
            settings = tserver.game.LobbySettings(LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("map")),
                tserver.game.AiDifficulty.NORMAL, tserver.game.StartingUnitsId("1"), tserver.game.FogMode.BASIC,
                tserver.game.StartingCredits.Preset(0), 1f, false, true)
            assertEquals(settings, adapter.snapshot().lobbySettings)
        } finally { adapter.destroy() }
    }

    @Test
    fun `registration capacity is unavailable before load and after close and preserves backend ceiling`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var capacity: Int? = 24
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            override fun registrationCapacity() = capacity
            override fun start() {}
            override fun close() {}
        } }
        assertNull(adapter.registrationCapacity())
        assertNull(adapter.admissionCapacity())
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(24, adapter.registrationCapacity())
            assertEquals(24, adapter.admissionCapacity())
            capacity = 0
            assertNull(adapter.registrationCapacity())
            assertNull(adapter.admissionCapacity())
            capacity = -1
            assertNull(adapter.registrationCapacity())
            assertNull(adapter.admissionCapacity())
            capacity = null
            assertNull(adapter.registrationCapacity())
            assertNull(adapter.admissionCapacity())
        } finally { adapter.destroy() }
        capacity = 24
        assertNull(adapter.registrationCapacity())
        assertNull(adapter.admissionCapacity())
    }

    @Test
    fun `adapter refuses to start when backend never reached requested capacity`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val configured = object : Official115Engine {
            override fun registrationCapacity() = 10
            override fun start() {}
            override fun openLobby(): Boolean = true
            override fun ensureRegistrationCapacity(): OperationResult =
                OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION,
                    tserver.game.OperationRejectionDetail(OperationFailureCode.ENGINE_START_REJECTED, "capacity",
                        mapOf("requestedCapacity" to "16", "engineCapacity" to "10",
                            EXECUTION_NOT_STARTED to "true")))
            override fun close() {}
        }
        val factoryAdapter = Official115Adapter(dir) { _, _ -> configured }
        try {
            assertEquals(OperationResult.Accepted, factoryAdapter.load())
            val rejected = factoryAdapter.openLobby() as OperationResult.Rejected
            assertEquals(OperationFailureCode.ENGINE_START_REJECTED, rejected.detail?.code)
            assertEquals("16", rejected.detail?.context?.get("requestedCapacity"))
            assertEquals("10", rejected.detail?.context?.get("engineCapacity"))
        } finally { factoryAdapter.destroy() }
    }

    @Test
    fun `direct handler and shared deferred slot policy are installed before engine startup`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val events = mutableListOf<String>()
        val direct = Official115DirectModSyncHandler { error("No socket is expected during startup") }
        val sharedAdmission = object : tserver.game.DeferredRegistrationAdmission {
            override fun enqueue(attempt: tserver.game.RegistrationAttempt): tserver.game.DeferredRegistrationTicket =
                error("No registration is expected during startup")
            override fun beforeRegister(connection: tserver.room.ConnectionId, query: String?): String? = null
            override fun registered(connection: tserver.room.ConnectionId) = true
            override fun closed(connection: tserver.room.ConnectionId) {}
        }
        val runtime = object : Official115Engine {
            override fun setDirectModSync(handler: Official115DirectModSyncHandler?) {
                assertSame(direct, handler)
                events += "direct"
            }
            override fun setSlotAdmission(policy: tserver.game.RegistrationAdmission?) {
                assertSame(sharedAdmission, policy)
                events += "slots"
            }
            override fun supportsDeferredRegistration() = true
            override fun start() { events += "start" }
            override fun installDeferredRegistration(admission: tserver.game.DeferredRegistrationAdmission,
                identity: (Any) -> tserver.room.ConnectionId?, scope: () -> Long): Boolean {
                assertSame(sharedAdmission, admission)
                events += "deferred"
                return true
            }
            override fun close() {}
        }
        val adapter = Official115Adapter(dir) { loader, _ ->
            assertTrue(loader.registrationSuspensionEnabled)
            assertTrue(loader.retirementSerializationEnabled)
            runtime
        }
        adapter.setDirectModSync(direct)
        adapter.setRegistrationAdmission(sharedAdmission)
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(listOf("direct", "slots", "start", "deferred"), events)
            assertTrue(adapter.supportsDeferredRegistration())
            assertThrows(IllegalStateException::class.java) { adapter.setDirectModSync(direct) }
        } finally { adapter.destroy() }
    }

    @Test
    fun `extended hosting call retains capacity preflight and detailed API11 hosting result`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val events = mutableListOf<String>()
        val native = OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION,
            tserver.game.operationRejectionDetail(OperationFailureCode.ENGINE_START_REJECTED, "capacity",
                mapOf("stage" to "verify-after-host", "requestedCapacity" to "16", "engineCapacity" to "10")))
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            override fun start() { events += "start" }
            override fun ensureRegistrationCapacity(): OperationResult {
                events += "capacity"
                return OperationResult.Accepted
            }
            override fun openLobby(): Boolean = error("Adapter must use the detailed API11 entry")
            override fun openLobbyResult(): OperationResult {
                events += "open-result"
                return native
            }
            override fun close() {}
        } }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertSame(native, adapter.openLobby())
            assertEquals(listOf("start", "capacity", "open-result"), events)
            assertEquals(EnginePhase.READY, adapter.report().phase)
        } finally { adapter.destroy() }
    }

    @Test
    fun `unknown engine registration capacity is not an unlimited fallback`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            override fun start() {}
            override fun close() {}
        } }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertNull(adapter.registrationCapacity())
        } finally { adapter.destroy() }
    }

    @Test
    fun `deferred registration refuses unsupported backend before engine start`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var started = false
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            override fun start() { started = true }
            override fun close() {}
        } }
        adapter.setRegistrationAdmission(object : tserver.game.DeferredRegistrationAdmission {
            override fun enqueue(attempt: tserver.game.RegistrationAttempt): tserver.game.DeferredRegistrationTicket = error("must not enqueue")
            override fun beforeRegister(connection: tserver.room.ConnectionId, query: String?): String? = null
            override fun registered(connection: tserver.room.ConnectionId) = true
            override fun closed(connection: tserver.room.ConnectionId) {}
        })
        assertEquals(OperationResult.Rejected(RejectReason.UNSUPPORTED), adapter.load())
        assertFalse(started)
        assertFalse(adapter.supportsDeferredRegistration())
        assertEquals(0, adapter.pollDeferredRegistrations())
        adapter.destroy()
    }

    @Test
    fun `adapter deferred final guard blocks ledger admission and host pump delegates`(@TempDir dir: Path) {
        prepareDirectory(dir)
        lateinit var callbacks: Official115CallbackSink
        lateinit var identity: (Any) -> tserver.room.ConnectionId?
        var valid = true
        var polls = 0
        var admitted = 0
        var rejected = 0
        var invalidated = 0
        var closedIds = 0
        val engine = object : Official115Engine {
            override fun start() {}
            override fun supportsDeferredRegistration() = true
            override fun installDeferredRegistration(admission: tserver.game.DeferredRegistrationAdmission,
                identity: (Any) -> tserver.room.ConnectionId?, scope: () -> Long): Boolean {
                thisIdentity(identity)
                return true
            }
            private fun thisIdentity(value: (Any) -> tserver.room.ConnectionId?) { identity = value }
            override fun installCallbacks(sink: Official115CallbackSink) { callbacks = sink }
            override fun pollDeferredRegistrations(): Int { polls++; return 1 }
            override fun validateDeferredRegistration(connection: Any) = valid
            override fun deferredRegistrationSucceeded(connection: Any) = valid
            override fun rejectRegistration(connection: Any) { rejected++ }
            override fun invalidateDeferredRegistrations() { invalidated++ }
            override fun close() {}
        }
        val adapter = Official115Adapter(dir) { _, _ -> engine }
        adapter.setRegistrationAdmission(object : tserver.game.DeferredRegistrationAdmission {
            override fun enqueue(attempt: tserver.game.RegistrationAttempt): tserver.game.DeferredRegistrationTicket = error("fixture does not intercept packets")
            override fun beforeRegister(connection: tserver.room.ConnectionId, query: String?): String? = null
            override fun registered(connection: tserver.room.ConnectionId): Boolean { admitted++; return true }
            override fun closed(connection: tserver.room.ConnectionId) { closedIds++ }
        })
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertTrue(adapter.supportsDeferredRegistration())
            val connection = Any()
            assertNotNull(identity(connection))
            assertEquals(1, adapter.pollDeferredRegistrations())
            assertEquals(1, polls)
            valid = false
            assertNotNull(callbacks.beforeRegistration(connection, null))
            callbacks.playerRegistered(connection, "Alice", null)
            assertEquals(0, admitted)
            assertEquals(1, rejected)
            valid = true
            callbacks.playerRegistered(connection, "Alice", null)
            assertEquals(1, admitted)
            assertNotNull(identity(Any()))
        } finally { adapter.destroy() }
        assertTrue(invalidated > 0)
        assertEquals(2, closedIds)
        assertEquals(0, adapter.pollDeferredRegistrations())
    }

    @Test
    fun `unknown engine never invents a match time origin`(@TempDir dir: Path) {
        var hosting = false
        var matching = false
        // 不覆写默认原点：已进入比赛但未知开始时间的引擎也必须保持 null。
        val engine = object : Official115Engine {
            override val lobbyOpen get() = hosting
            override val inMatch get() = matching
            override fun start() {}
            override fun openLobby(): Boolean { hosting = true; return true }
            override fun startMatch(): Boolean { matching = true; return true }
            override fun close() { hosting = false; matching = false }
        }
        prepareDirectory(dir)
        val adapter = Official115Adapter(dir) { _, _ -> engine }
        try {
            assertNull(engine.matchTimeOrigin)
            assertNull(adapter.report().matchTimeOrigin)
            assertEquals(OperationResult.Accepted, adapter.load())
            assertNull(adapter.report().matchTimeOrigin)
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            assertNull(adapter.report().matchTimeOrigin)
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            repeat(3) {
                assertEquals(EnginePhase.IN_MATCH, adapter.report().phase)
                assertNull(adapter.report().matchTimeOrigin)
            }
        } finally { adapter.destroy() }
        assertNull(adapter.report().matchTimeOrigin)
    }

    @Test
    fun `simulation origin survives reports resync pending return and changes next match`(@TempDir dir: Path) {
        val engine = KickEngine().apply { completeMatchOnStart = false }
        val adapter = kickAdapter(dir, engine)
        val first = MatchTimeOrigin("first-simulation", Instant.parse("2026-11-02T12:00:00Z"), 123L)
        val second = MatchTimeOrigin("second-simulation", first.startedAt.plusSeconds(60), 456L)
        try {
            val generation = adapter.report().generation
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            assertEquals(MatchGeneration(generation.value + 1), adapter.report().generation)
            repeat(3) {
                assertEquals(EnginePhase.LOBBY, adapter.report().phase)
                assertNull(adapter.report().matchTimeOrigin)
            }
            // 显式模拟真实加载成功，不把 Accepted 或首次 report 当成开始。
            engine.completeSimulation(first)
            val started = adapter.report()
            assertEquals(EnginePhase.IN_MATCH, started.phase)
            assertSame(first, started.matchTimeOrigin)
            repeat(3) { assertSame(first, adapter.report().matchTimeOrigin) }
            engine.completeSimulation(second) // 同一模拟的重复成功通知。
            assertSame(first, adapter.report().matchTimeOrigin)
            engine.resyncs++ // quick resync / epoch 推进，不是新比赛。
            val resynced = adapter.report()
            assertEquals(started.epoch.value + 1, resynced.epoch.value)
            assertEquals(started.generation, resynced.generation)
            assertSame(first, resynced.matchTimeOrigin)
            assertEquals(OperationResult.Accepted, adapter.returnToLobby(5))
            adapter.pollLifecycle()
            assertSame(first, adapter.report().matchTimeOrigin)
            // 原版网络离开比赛、适配器尚待确认返厅时仍保留本局原点。
            engine.stopSimulationForPendingReturn()
            assertFalse(engine.inMatch)
            assertEquals(EnginePhase.IN_MATCH, adapter.report().phase)
            assertSame(first, adapter.report().matchTimeOrigin)
            engine.returnComplete = true
            adapter.pollLifecycle()
            assertNull(engine.matchTimeOrigin)
            assertEquals(EnginePhase.LOBBY, adapter.report().phase)
            assertNull(adapter.report().matchTimeOrigin)
            engine.returnComplete = false
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            assertNull(adapter.report().matchTimeOrigin)
            engine.completeSimulation(second)
            assertSame(second, adapter.report().matchTimeOrigin)
            assertFalse(first.matchId == requireNotNull(adapter.report().matchTimeOrigin).matchId)
        } finally { adapter.destroy() }
        assertNull(engine.matchTimeOrigin)
        assertNull(adapter.report().matchTimeOrigin)
    }

    @Test
    fun `success callback before generation advance publishes origin only in the new generation`(@TempDir dir: Path) {
        val engine = KickEngine().apply { completeMatchOnStart = false }
        val adapter = kickAdapter(dir, engine)
        val origin = MatchTimeOrigin("synchronous-simulation", Instant.parse("2026-11-02T12:00:00Z"), 789L)
        var duringStart: tserver.game.EngineReport? = null
        try {
            val lobby = adapter.snapshot()
            engine.onStart = {
                engine.completeSimulation(origin)
                duringStart = adapter.report() // 成功回调已到，beginMatch 尚未推进代次。
            }
            assertEquals(OperationResult.Accepted, adapter.startMatchAsController(
                ControllerStartRequest(requireNotNull(lobby.controller), lobby.generation)))
            assertEquals(lobby.generation, requireNotNull(duringStart).generation)
            assertEquals(EnginePhase.LOBBY, requireNotNull(duringStart).phase)
            assertNull(requireNotNull(duringStart).matchTimeOrigin)
            val started = adapter.report()
            assertEquals(MatchGeneration(lobby.generation.value + 1), started.generation)
            assertSame(origin, started.matchTimeOrigin)
            engine.completeSimulation(origin.copy(matchId = "duplicate-callback"))
            assertSame(origin, adapter.report().matchTimeOrigin)
            assertEquals(started.generation, adapter.report().generation)
        } finally { adapter.destroy() }
    }

    @Test
    fun `rejected request and failed simulation never start a clock`(@TempDir dir: Path) {
        val engine = KickEngine().apply { completeMatchOnStart = false; startResult = false }
        val adapter = kickAdapter(dir, engine)
        try {
            val generation = adapter.report().generation
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.startMatch())
            assertEquals(generation, adapter.report().generation)
            assertNull(engine.matchTimeOrigin)
            assertNull(adapter.report().matchTimeOrigin)
            engine.startResult = true
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            engine.failSimulation()
            repeat(3) {
                assertEquals(EnginePhase.LOBBY, adapter.report().phase)
                assertNull(engine.matchTimeOrigin)
                assertNull(adapter.report().matchTimeOrigin)
            }
        } finally { adapter.destroy() }
    }

    @Test
    fun `report filters engine origin outside match phase`(@TempDir dir: Path) {
        val engine = KickEngine()
        val origin = MatchTimeOrigin("engine-only", Instant.parse("2026-11-02T12:00:00Z"), 42L)
        engine.matchTimeOrigin = origin // 替身保留阶段外值，验证报告过滤。
        prepareDirectory(dir)
        val adapter = Official115Adapter(dir) { _, _ -> engine }
        try {
            assertNull(adapter.report().matchTimeOrigin)
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(EnginePhase.READY, adapter.report().phase)
            assertNull(adapter.report().matchTimeOrigin)
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            assertEquals(EnginePhase.LOBBY, adapter.report().phase)
            assertNull(adapter.report().matchTimeOrigin)
            assertSame(origin, engine.matchTimeOrigin)
        } finally { adapter.destroy() }
        engine.matchTimeOrigin = origin
        assertEquals(EnginePhase.DESTROYED, adapter.report().phase)
        assertNull(adapter.report().matchTimeOrigin)
    }

    @Test
    fun `report only consumes copied facts and drops queued reports after return and destroy`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val first = MatchTimeOrigin("first", Instant.EPOCH, 1)
        var facts = Official115ReportFacts(false, false, null, 8, null, null)
        var queued: ((Official115ReportFacts?) -> Unit)? = null
        lateinit var adapter: Official115Adapter
        val engine = object : Official115Engine {
            override var gameThreadAlive = true
            override val inMatch get(): Boolean = error("caller sampled native phase")
            override val lobbyOpen get(): Boolean = error("caller sampled native listener")
            override val tick get(): Long? = error("caller sampled native tick")
            override val matchTimeOrigin get(): MatchTimeOrigin? = error("caller sampled native origin")
            override fun start() {
                assertEquals(EnginePhase.ABSENT, adapter.report().phase)
                assertNull(queued)
            }
            override fun openLobby(): Boolean { facts = facts.copy(lobbyOpen = true); return true }
            override fun startMatch(): Boolean = true
            override fun returnToLobby(delaySeconds: Int) = true
            override fun pollReturnToLobby() = true
            override fun observeReport(await: Boolean, observer: (Official115ReportFacts?) -> Unit) {
                if (await) observer(facts) else if (queued == null) queued = observer
            }
            override fun close() = Unit
        }
        adapter = Official115Adapter(dir) { _, _ -> engine }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val lobby = adapter.report()
            assertEquals(EnginePhase.LOBBY, lobby.phase)
            val oldRequest = requireNotNull(queued)
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            queued = null
            val loading = adapter.report()
            assertEquals(lobby.generation.value + 1, loading.generation.value)
            assertNull(loading.matchTimeOrigin)
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE),
                adapter.assignController(RoomControllerAssignment(null, loading.generation)))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE),
                adapter.applyLobbyAction(LobbyRequest(RoomActor.Server, loading.generation, LobbyAction.AddAi)))
            facts = facts.copy(inMatch = true, tick = 42, resyncCount = 10, origin = first)
            oldRequest(facts)
            assertEquals(loading, adapter.report())
            // snapshot synchronously observes this same batch, even when the ordinary refresh is held.
            adapter.snapshot()
            val running = adapter.report()
            assertEquals(EnginePhase.IN_MATCH, running.phase)
            assertEquals(42L, running.tick)
            assertEquals(loading.epoch.value + 2, running.epoch.value)
            assertSame(first, running.matchTimeOrigin)
            assertEquals(OperationResult.Accepted, adapter.returnToLobby(0))
            val oldMatchRequest = requireNotNull(queued)
            queued = null
            adapter.pollLifecycle()
            val returned = adapter.report()
            assertEquals(EnginePhase.LOBBY, returned.phase)
            assertEquals(running.generation.value + 1, returned.generation.value)
            assertNull(returned.tick)
            assertNull(returned.matchTimeOrigin)
            oldMatchRequest(facts.copy(resyncCount = 20))
            assertEquals(returned, adapter.report())
            val failedSample = requireNotNull(queued)
            queued = null
            failedSample(null) // Failed sampling withdraws the advertised lobby until a successful refresh.
            assertEquals(EnginePhase.READY, adapter.report().phase)
            val retriedSample = requireNotNull(queued)
            queued = null
            retriedSample(facts.copy(inMatch = false, tick = null, origin = null))
            assertEquals(EnginePhase.LOBBY, adapter.report().phase)
            val lastRequest = requireNotNull(queued)
            engine.gameThreadAlive = false // The already queued refresh can never run.
            assertEquals(EnginePhase.READY, adapter.report().phase)
            assertFalse(adapter.acceptsPreJoinModSync())
            assertEquals(OperationResult.Accepted, adapter.destroy())
            lastRequest(facts)
            val closed = adapter.report()
            assertEquals(EnginePhase.DESTROYED, closed.phase)
            assertNull(closed.tick)
            assertNull(closed.matchTimeOrigin)
            assertEquals(returned.epoch, closed.epoch)
        } finally { adapter.destroy() }
    }

    @Test
    fun `entry adapter permanently rejects starting before engine opens`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val engine = KickEngine()
        val adapter = Official115Adapter(dir) { _, _ -> engine }
        adapter.disableMatchStart()
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val disabled = adapter.startMatch() as OperationResult.Rejected
            assertEquals(RejectReason.INVALID_STATE, disabled.reason)
            assertEquals(OperationFailureCode.POLICY_DENIED, disabled.detail?.code)
            assertEquals(EnginePhase.LOBBY, adapter.report().phase)
            assertThrows(IllegalStateException::class.java) { adapter.disableMatchStart() }
        } finally { adapter.destroy() }
    }
    @Test
    fun `connection close callback releases the exact checksum admission identity`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        val closed = mutableListOf<Any>()
        adapter.setChecksumAdmission(object : Official115ChecksumAdmissionPolicy {
            override fun allows(connection: Any, name: String?, ip: String?) = true
            override fun connectionClosed(connection: Any) { closed.add(connection) }
        })
        try {
            engine.callbacks.connectionClosed(engine.guest, "Alice")
            assertEquals(1, closed.size)
            assertSame(engine.guest, closed.single())
        } finally { adapter.destroy() }
    }

    @Test
    fun `unit counts preserve the sampled epoch and propagate engine failures`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val query = tserver.game.UnitCountQuery(setOf("extractor"))
            assertEquals(tserver.game.UnitCountResult.Rejected(tserver.game.UnitGameplayFailure.NOT_READY), adapter.countUnits(query))
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            val first = (adapter.countUnits(query) as tserver.game.UnitCountResult.Available).snapshot
            assertEquals(2L, first.counts.single().count)
            engine.deferAsyncResync = true
            engine.resyncs++
            val second = (adapter.countUnits(query) as tserver.game.UnitCountResult.Available).snapshot
            assertEquals(first.context.epoch.value + 1, second.context.epoch.value)
            assertEquals(tserver.game.UnitCountResult.Rejected(tserver.game.UnitGameplayFailure.INVALID_ARGUMENT),
                adapter.countUnits(tserver.game.UnitCountQuery(emptySet())))
        } finally { adapter.destroy() }
    }

    @Test
    fun `session accepts new count epoch before asynchronous report observation runs`(@TempDir dir: Path) {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val engine = KickEngine().apply { countExecutor = executor }
        val adapter = kickAdapter(dir, engine)
        try {
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            val session = tserver.runtime.GameSession(adapter.ports())
            val query = tserver.game.UnitCountQuery(setOf("extractor"))
            val first = (session.countUnits(query) as tserver.game.UnitCountResult.Available).snapshot
            engine.deferAsyncResync = true
            // 模拟会话前置 report 之后、游戏线程真正采样之前发生重同步。
            engine.beforeCount = { engine.resyncs++ }
            val second = (session.countUnits(query) as tserver.game.UnitCountResult.Available).snapshot
            assertEquals(first.context.epoch.value + 1, second.context.epoch.value)
            assertEquals(second.context.epoch, adapter.report().epoch)
            assertEquals(2L, second.counts.single().count)
        } finally {
            adapter.destroy()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS))
        }
    }

    @Test
    fun `session still rejects a count whose context changes after capture`(@TempDir dir: Path) {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val engine = KickEngine().apply { countExecutor = executor }
        val adapter = kickAdapter(dir, engine)
        try {
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            val session = tserver.runtime.GameSession(adapter.ports())
            val query = tserver.game.UnitCountQuery(setOf("extractor"))
            assertTrue(session.countUnits(query) is tserver.game.UnitCountResult.Available)
            engine.deferAsyncResync = true
            engine.afterCount = { context -> context(++engine.resyncs) }
            assertEquals(tserver.game.UnitCountResult.Rejected(tserver.game.UnitGameplayFailure.STALE_CONTEXT),
                session.countUnits(query))
        } finally {
            adapter.destroy()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS))
        }
    }

    @Test
    fun `unit API uses final game thread epoch and returns unknown on uncertain writes`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            assertEquals(tserver.game.UnitQueryResult.Rejected(tserver.game.UnitGameplayFailure.NOT_READY), adapter.readUnits())
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            val first = (adapter.readUnits() as tserver.game.UnitQueryResult.Available).snapshot
            val ref = tserver.game.UnitRef(first.context, 211)
            val request = tserver.game.UnitActionRequest(ref, "clab0001")
            assertTrue(adapter.submitUnitAction(request) is tserver.game.UnitActionSubmission.Queued)
            // 模拟排队期间发生resync：report异步刷新尚未执行，最终游戏线程回调仍须拒绝旧ref。
            engine.deferAsyncResync = true
            engine.resyncs++
            assertEquals(tserver.game.UnitActionSubmission.Rejected(tserver.game.UnitGameplayFailure.STALE_CONTEXT),
                adapter.submitUnitAction(request))
            val second = (adapter.readUnits() as tserver.game.UnitQueryResult.Available).snapshot
            assertEquals(first.context.epoch.value + 1, second.context.epoch.value)
            engine.failUnitSubmit = true
            assertEquals(tserver.game.UnitActionSubmission.Unknown(second.context),
                adapter.submitUnitAction(request.copy(target = ref.copy(context = second.context))))
            engine.failUnitSubmit = false
            engine.interruptUnitSubmit = true
            try {
                assertEquals(tserver.game.UnitActionSubmission.Unknown(second.context),
                    adapter.submitUnitAction(request.copy(target = ref.copy(context = second.context))))
                assertTrue(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
                engine.interruptUnitSubmit = false
            }
            engine.wrappedUnitFailure = java.lang.reflect.InvocationTargetException(AssertionError("test engine error"))
            assertThrows(AssertionError::class.java) {
                adapter.submitUnitAction(request.copy(target = ref.copy(context = second.context)))
            }
            engine.wrappedUnitFailure = java.lang.reflect.InvocationTargetException(InterruptedException("wrapped cancellation"))
            try {
                assertEquals(tserver.game.UnitActionSubmission.Unknown(second.context),
                    adapter.submitUnitAction(request.copy(target = ref.copy(context = second.context))))
                assertTrue(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
                engine.wrappedUnitFailure = null
            }
            assertEquals(tserver.game.UnitQueryResult.Rejected(tserver.game.UnitGameplayFailure.INVALID_ARGUMENT),
                adapter.readUnits(tserver.game.UnitQuery(limit = 0)))
            adapter.destroy()
            assertEquals(tserver.game.UnitQueryResult.Rejected(tserver.game.UnitGameplayFailure.NOT_READY), adapter.readUnits())
        } finally { adapter.destroy() }
    }

    @Test
    fun `spawn engine failure after acceptance remains unknown`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        val request = tserver.game.UnitSpawnRequest(1, "helper", 1.0, 2.0)
        try {
            assertEquals(tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_READY),
                adapter.spawnUnit(request))
            assertEquals(0, engine.spawned)
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            val context = (adapter.readUnits() as tserver.game.UnitQueryResult.Available).snapshot.context
            engine.failSpawn = true
            assertEquals(tserver.game.UnitSpawnSubmission.Unknown(context), adapter.spawnUnit(request))
            assertEquals(1, engine.spawned)
        } finally {
            adapter.destroy()
        }
    }

    @Test
    fun `resync advances epoch rejects stale submissions and retains participant state`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            assertEquals(Submission.Rejected(RejectReason.UNSUPPORTED),
                adapter.submit(LockstepCommand(adapter.report().generation, "probe", emptyMap(), null)))
            val lobby = adapter.snapshot()
            assertEquals(OperationResult.Accepted, adapter.startMatchAsController(
                ControllerStartRequest(requireNotNull(lobby.controller), lobby.generation)))
            engine.records = engine.records.map {
                it.copy(matchState = tserver.game.PlayerMatchState(false, true, false, sampledTick = 10))
            }
            val before = adapter.snapshot()
            val old = adapter.report()
            engine.deferAsyncResync = true
            engine.resyncs++
            // 状态查询只排队，尚未执行的异步观察允许暂时保留旧 epoch。
            assertEquals(old.epoch, adapter.report().epoch)
            // 提交边界必须同步刷新，即使还没有下一次名册采样也拒绝旧上下文。
            assertEquals(Submission.Rejected(RejectReason.STALE_GENERATION), adapter.submit(
                LockstepCommand(old.generation, "probe", emptyMap(), null, old.epoch)))
            assertEquals(old.epoch.value + 1, adapter.report().epoch.value)
            engine.deferAsyncResync = false
            engine.records = emptyList()
            val after = adapter.snapshot()
            assertEquals(before.participants.map { it.participantId }, after.participants.map { it.participantId })
            assertTrue(after.participants.all { it.matchState?.defeatedByTech == true })
            assertEquals(Submission.Rejected(RejectReason.STALE_GENERATION), adapter.submit(
                LockstepCommand(old.generation, "probe", emptyMap(), null, old.epoch)))
            assertEquals(Submission.Rejected(RejectReason.UNSUPPORTED), adapter.submit(
                LockstepCommand(old.generation, "probe", emptyMap(), null, adapter.report().epoch)))
            engine.resyncs = 0
            assertEquals(old.epoch.value + 2, adapter.report().epoch.value)
        } finally { adapter.destroy() }
    }

    @Test
    fun `kick rejects ordinary actors stale sessions invalid reasons and nonhuman targets`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            val host = roster.players.single { it.slot == 0 }.id
            val guest = roster.players.single { it.slot == 1 }.id
            val ai = roster.players.single { it.ai == true }.id
            val request = PlayerKickRequest(RoomActor.Player(host), roster.sessionId, roster.generation, guest)
            assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED),
                adapter.kickPlayer(request.copy(actor = RoomActor.Player(guest), target = host)))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.kickPlayer(request.copy(target = host)))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.kickPlayer(request.copy(target = ai)))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT),
                adapter.kickPlayer(request.copy(target = PlayerId("unknown"))))
            val samples = engine.samples
            assertEquals(OperationResult.Rejected(RejectReason.STALE_GENERATION),
                adapter.kickPlayer(request.copy(sessionId = tserver.game.SessionId("old-session"))))
            assertEquals(OperationResult.Rejected(RejectReason.STALE_GENERATION),
                adapter.kickPlayer(request.copy(generation = MatchGeneration(99))))
            listOf("", " ", "bad\nreason", "x".repeat(257)).forEach { reason ->
                assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.kickPlayer(request.copy(reason = reason)))
            }
            assertEquals(samples, engine.samples)
            engine.records = engine.records.map { if (it.connection === engine.guest) it.copy(connected = false) else it }
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.kickPlayer(request))
            engine.records = engine.records.map { if (it.connection === engine.host) it.copy(connected = false) else it }
            assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), adapter.kickPlayer(request))
            assertTrue(engine.kicks.isEmpty())
        } finally { adapter.destroy() }
    }

    @Test
    fun `native kick binds identities and only enqueues human kicks and ai removals`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            val host = roster.players.single { it.slot == 0 }.id
            val guest = roster.players.single { it.slot == 1 }.id
            val samples = engine.samples
            engine.rejectSampling = true
            assertEquals(false, engine.callbacks.chat(engine.host, "guest nickname", "-qc -kick 2"))
            val queued = adapter.drainKickRequests().single()
            assertEquals(PlayerKickRequest(RoomActor.Player(host), roster.sessionId, roster.generation, guest), queued)
            repeat(40) { assertEquals(false, engine.callbacks.chat(engine.guest, "host nickname", "-kick 1")) }
            assertEquals(false, engine.callbacks.chat(engine.guest, "host nickname", "-kick 3"))
            assertTrue(adapter.drainKickRequests().isEmpty())
            assertFalse(engine.callbacks.chat(engine.host, "ignored", "-qc -kick 3"))
            val aiRequest = adapter.drainLobbyRequests().single()
            assertEquals(LobbyAction.RemovePlayer(roster.players.single { it.ai == true }.id), aiRequest.action)
            listOf("-kick", "-kick 0", "-kick -1", "-kick nope", "-kick\t2", "-kick 2 extra", "-kick 2147483648", "-kick 9").forEach {
                assertEquals(false, engine.callbacks.chat(engine.host, "ignored", it))
            }
            assertEquals(false, engine.callbacks.chat(Any(), "host nickname", "-kick 2"))
            val unsampled = Any()
            engine.callbacks.playerRegistered(unsampled, "new", null)
            adapter.drainConnectionEvents()
            assertEquals(false, engine.callbacks.chat(engine.host, "ignored", "-kick 4"))
            assertTrue(adapter.drainKickRequests().isEmpty())
            assertEquals(samples, engine.samples)
            assertTrue(engine.kicks.isEmpty())
            engine.rejectSampling = false
            assertEquals(OperationResult.Accepted, adapter.kickPlayer(queued))
            assertTrue(engine.kicks.single().first === engine.guest)
            assertTrue(engine.kicks.single().second === engine.host)
            assertEquals(queued.reason, engine.kicks.single().third)
            assertEquals(OperationResult.Accepted, adapter.applyLobbyAction(aiRequest))
            assertEquals(1, engine.removals.size)
            assertTrue(engine.removals.single().first.ai)
            assertSame(engine.host, engine.removals.single().second)
            // 采样确认 AI 已离开后，旧缓存不能继续让同槽命令落入原版路径。
            engine.records = engine.records.filterNot { it.ai }
            adapter.snapshot()
            assertEquals(false, engine.callbacks.chat(engine.host, "ignored", "-kick 3"))
            val unknownType = Any()
            engine.callbacks.playerRegistered(unknownType, "unknown type", null)
            adapter.drainConnectionEvents()
            engine.records = engine.records + Official115Connection(unknownType, Any(), 2, true, false)
            adapter.snapshot()
            assertEquals(false, engine.callbacks.chat(engine.host, "ignored", "-kick 3"))
            assertTrue(adapter.drainKickRequests().isEmpty())
        } finally { adapter.destroy() }
    }

    @Test
    fun `kick follows bound player across slot moves but never a replacement in the old slot`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            engine.callbacks.chat(engine.host, "ignored", "-kick 2")
            val request = adapter.drainKickRequests().single()
            engine.records = engine.records.map { if (it.connection === engine.guest) it.copy(slot = 4) else it }
            assertEquals(OperationResult.Accepted, adapter.kickPlayer(request))
            assertTrue(engine.kicks.single().first === engine.guest)
            // 原身份离线、同槽新人上线；即使尚未 drain 关闭事件也不能误踢新人。
            val replacement = Any()
            engine.records = engine.records.filterNot { it.connection === engine.guest } +
                Official115Connection(replacement, Any(), 1, true, true, name = "same name")
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.kickPlayer(request))
            assertEquals(1, engine.kicks.size)
            engine.callbacks.connectionClosed(engine.guest, "same name")
            assertEquals(request.target, adapter.drainConnectionEvents().single().player)
            val current = adapter.snapshot().players.single { it.slot == 1 }
            assertTrue(current.id != request.target)
            assertEquals(OperationResult.Accepted, adapter.kickPlayer(request.copy(target = current.id)))
            assertTrue(engine.kicks.last().first === replacement)
            assertEquals(roster.generation, current.generation)
        } finally { adapter.destroy() }
    }

    @Test
    fun `kick rechecks current controller and restores match controller by slot after reconnect`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            val host = roster.players.single { it.slot == 0 }.id
            val guest = roster.players.single { it.slot == 1 }.id
            val request = PlayerKickRequest(RoomActor.Player(host), roster.sessionId, roster.generation, guest, "测试原因")
            assertEquals(OperationResult.Accepted, adapter.kickPlayer(request))
            adapter.assignController(RoomControllerAssignment(guest, roster.generation))
            assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), adapter.kickPlayer(request))
            assertEquals(false, engine.callbacks.chat(engine.host, "host", "-kick 2"))
            assertTrue(adapter.drainKickRequests().isEmpty())
            assertEquals(false, engine.callbacks.chat(engine.guest, "host", "-kick 1"))
            assertEquals(RoomActor.Player(guest), adapter.drainKickRequests().single().actor)
            adapter.assignController(RoomControllerAssignment(host, roster.generation))
            assertEquals(OperationResult.Accepted,
                adapter.startMatchAsController(ControllerStartRequest(host, roster.generation)))
            assertEquals(EnginePhase.IN_MATCH, adapter.report().phase)
            assertEquals(OperationResult.Rejected(RejectReason.STALE_GENERATION), adapter.kickPlayer(request))
            val inMatch = request.copy(generation = adapter.report().generation)
            assertEquals(OperationResult.Accepted, adapter.kickPlayer(inMatch))
            engine.callbacks.connectionClosed(engine.host, "host")
            adapter.drainConnectionEvents()
            val reconnectedHost = Any()
            engine.records = engine.records.filterNot { it.connection === engine.host } +
                Official115Connection(reconnectedHost, Any(), 0, true, true, name = "renamed host")
            val current = adapter.snapshot()
            val newHost = current.players.single { it.slot == 0 }.id
            assertEquals(newHost, current.controller)
            assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), adapter.kickPlayer(inMatch))
            val samples = engine.samples
            engine.rejectSampling = true
            assertEquals(false, engine.callbacks.chat(engine.guest, "host", "-kick 1"))
            assertTrue(adapter.drainKickRequests().isEmpty())
            assertEquals(false, engine.callbacks.chat(reconnectedHost, "renamed host", "-kick 2"))
            val nativeRequest = adapter.drainKickRequests().single()
            assertEquals(RoomActor.Player(newHost), nativeRequest.actor)
            assertEquals(guest, nativeRequest.target)
            assertEquals(samples, engine.samples)
            engine.rejectSampling = false
            assertEquals(OperationResult.Accepted, adapter.kickPlayer(nativeRequest.copy(reason = inMatch.reason)))
            assertTrue(engine.kicks.last().first === engine.guest)
            assertTrue(engine.kicks.last().second === reconnectedHost)
            assertEquals("测试原因", engine.kicks.last().third)
            assertTrue(adapter.drainConnectionEvents().isEmpty())
        } finally { adapter.destroy() }
    }

    @Test
    fun `kick failures are rejected and identities retire only on actual close callbacks`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            val host = roster.players.single { it.slot == 0 }.id
            val guest = roster.players.single { it.slot == 1 }.id
            val request = PlayerKickRequest(RoomActor.Player(host), roster.sessionId, roster.generation, guest)
            engine.kickError = IllegalStateException("fake engine failure")
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.kickPlayer(request))
            assertEquals(guest, adapter.snapshot().players.single { it.slot == 1 }.id)
            assertTrue(adapter.drainConnectionEvents().isEmpty())
            engine.kickError = null
            engine.rejectSampling = true
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.kickPlayer(request))
            engine.rejectSampling = false
            engine.kickResult = OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
            assertEquals(engine.kickResult, adapter.kickPlayer(request))
            engine.kickResult = OperationResult.Accepted
            // 引擎等待期间另一网络回调仍能取得 identities 锁并只入队。
            engine.onKick = {
                val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
                try {
                    val callback = executor.submit<Boolean> { engine.callbacks.chat(engine.host, "ignored", "-kick 2") }
                    assertEquals(false, callback.get(2, java.util.concurrent.TimeUnit.SECONDS))
                } finally { executor.shutdownNow() }
            }
            assertEquals(OperationResult.Accepted, adapter.kickPlayer(request))
            assertEquals(guest, adapter.snapshot().players.single { it.slot == 1 }.id)
            assertEquals(guest, adapter.drainKickRequests().single().target)
            assertTrue(adapter.drainConnectionEvents().isEmpty())
            engine.callbacks.connectionClosed(engine.guest, "guest")
            val closed = adapter.drainConnectionEvents().single()
            assertEquals(ConnectionEvent.Kind.CLOSED, closed.kind)
            assertEquals(guest, closed.player)
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.kickPlayer(request))
        } finally { adapter.destroy() }
    }

    @Test
    fun `kick queue is bounded and cleared on match return and destruction boundaries`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            val host = roster.players.single { it.slot == 0 }.id
            val guest = roster.players.single { it.slot == 1 }.id
            val request = PlayerKickRequest(RoomActor.Player(host), roster.sessionId, roster.generation, guest)
            repeat(40) { assertEquals(false, engine.callbacks.chat(engine.host, "ignored", "-kick 2")) }
            assertEquals(32, adapter.drainKickRequests().size)
            engine.callbacks.chat(engine.host, "ignored", "-kick 2")
            adapter.startMatchAsController(ControllerStartRequest(host, roster.generation))
            assertTrue(adapter.drainKickRequests().isEmpty())
            engine.callbacks.chat(engine.host, "ignored", "-kick 2")
            assertEquals(OperationResult.Accepted, adapter.returnToLobby())
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE),
                adapter.kickPlayer(request.copy(generation = adapter.report().generation)))
            assertEquals(false, engine.callbacks.chat(engine.host, "ignored", "-kick 2"))
            engine.returnComplete = true
            adapter.pollLifecycle()
            assertTrue(adapter.drainKickRequests().isEmpty())
            assertEquals(EnginePhase.LOBBY, adapter.report().phase)
            adapter.assignController(RoomControllerAssignment(host, adapter.report().generation))
            engine.callbacks.chat(engine.host, "ignored", "-kick 2")
            adapter.destroy()
            assertTrue(adapter.drainKickRequests().isEmpty())
            assertEquals(false, engine.callbacks.chat(engine.host, "ignored", "-kick 2"))
            assertTrue(adapter.drainKickRequests().isEmpty())
            assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.kickPlayer(request))
            assertTrue(engine.kicks.isEmpty())
        } finally { adapter.destroy() }
    }

    @Test
    fun `trusted server can start without a player controller and advances generation once`(@TempDir dir: Path) {
        val engine = KickEngine()
        prepareDirectory(dir)
        val adapter = Official115Adapter(dir) { _, _ -> engine }
        try {
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.startMatch())
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.startMatch())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val before = adapter.report().generation
            assertNull(adapter.snapshot().controller)
            engine.startResult = false
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.startMatch())
            assertEquals(before, adapter.report().generation)
            engine.startResult = true
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            assertEquals(MatchGeneration(before.value + 1), adapter.report().generation)
            assertEquals(EnginePhase.IN_MATCH, adapter.report().phase)
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.startMatch())
            assertEquals(MatchGeneration(before.value + 1), adapter.report().generation)
        } finally { adapter.destroy() }
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.startMatch())
    }

    @Test
    fun `prejoin sync remains closed while accepted start is still loading`(@TempDir dir: Path) {
        var hosting = false
        val engine = object : Official115Engine {
            override val lobbyOpen get() = hosting
            override fun start() {}
            override fun openLobby(): Boolean { hosting = true; return true }
            override fun startMatch(): Boolean = true // 官方只受理请求，尚未进入 IN_MATCH。
            override fun close() { hosting = false }
        }
        prepareDirectory(dir)
        val adapter = Official115Adapter(dir) { _, _ -> engine }
        try {
            assertFalse(adapter.acceptsPreJoinModSync())
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            assertTrue(adapter.acceptsPreJoinModSync())
            val generation = adapter.report().generation
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            assertEquals(MatchGeneration(generation.value + 1), adapter.report().generation)
            assertEquals(EnginePhase.LOBBY, adapter.report().phase)
            assertFalse(adapter.acceptsPreJoinModSync())
        } finally { adapter.destroy() }
        assertFalse(adapter.acceptsPreJoinModSync())
    }

    @Test
    fun `controller callback is published during native role broadcast and revocation`(@TempDir dir: Path) {
        val engine = KickEngine()
        prepareDirectory(dir)
        val adapter = Official115Adapter(dir) { _, _ -> engine }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val roster = adapter.snapshot()
            val host = roster.players.single { it.slot == 0 }.id
            val guest = roster.players.single { it.slot == 1 }.id
            for ((selectedId, connection) in listOf(host to engine.host, guest to engine.guest, null to null)) {
                engine.onAssignController = {
                    assertEquals(connection === engine.host, engine.callbacks.controller(engine.host))
                    assertEquals(connection === engine.guest, engine.callbacks.controller(engine.guest))
                }
                assertEquals(OperationResult.Accepted,
                    adapter.assignController(RoomControllerAssignment(selectedId, roster.generation)))
                assertEquals(selectedId, adapter.snapshot().controller)
            }
        } finally { adapter.destroy() }
    }

    @Test
    fun `controller start uses authenticated engine admission and rejection preserves generation`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            val host = requireNotNull(roster.controller)
            engine.controllerStartResult = false
            val directStartCalls = engine.trustedStartCalls
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE),
                adapter.startMatchAsController(ControllerStartRequest(host, roster.generation)))
            assertEquals(roster.generation, adapter.report().generation)
            assertEquals(EnginePhase.LOBBY, adapter.report().phase)
            assertEquals(directStartCalls, engine.trustedStartCalls)

            engine.controllerStartResult = true
            val callsBeforeAccepted = engine.controllerStartConnections.size
            assertEquals(OperationResult.Accepted,
                adapter.startMatchAsController(ControllerStartRequest(host, roster.generation)))
            assertEquals(callsBeforeAccepted + 1, engine.controllerStartConnections.size)
            assertTrue(engine.controllerStartConnections.last() === engine.host)
            assertEquals(directStartCalls + 1, engine.trustedStartCalls)
            assertEquals(roster.generation.value + 1, adapter.report().generation.value)
            assertEquals(EnginePhase.IN_MATCH, adapter.report().phase)
        } finally { adapter.destroy() }
    }

    @Test
    fun `server kick requires an online human and unopened adapter rejects kick`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            val guest = roster.players.single { it.slot == 1 }.id
            val request = PlayerKickRequest(RoomActor.Server, roster.sessionId, roster.generation, guest)
            assertEquals(OperationResult.Accepted, adapter.kickPlayer(request))
            assertTrue(engine.kicks.single().first === engine.guest)
            assertNull(engine.kicks.single().second)
            val unloaded = Official115Adapter()
            try {
                assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE),
                    unloaded.kickPlayer(request.copy(sessionId = unloaded.report().sessionId)))
            } finally { unloaded.destroy() }
        } finally { adapter.destroy() }
    }

    @Test
    fun `rejected controller assignment keeps previous state and native admission`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            val host = roster.players.single { it.slot == 0 }.id
            val guest = roster.players.single { it.slot == 1 }.id
            engine.assignControllerResult = false

            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE),
                adapter.assignController(RoomControllerAssignment(guest, roster.generation)))
            assertEquals(host, adapter.snapshot().controller)
            assertTrue(engine.callbacks.controller(engine.host))
            assertEquals(false, engine.callbacks.controller(engine.guest))
            assertCandidateRejectedAndHostAdmitted(engine, adapter, host, guest)
        } finally { adapter.destroy() }
    }

    @Test
    fun `throwing controller assignment keeps previous state and native admission`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            val host = roster.players.single { it.slot == 0 }.id
            val guest = roster.players.single { it.slot == 1 }.id
            engine.assignControllerError = IllegalStateException("fake assignment failure")

            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE),
                adapter.assignController(RoomControllerAssignment(guest, roster.generation)))
            assertEquals(host, adapter.snapshot().controller)
            assertTrue(engine.callbacks.controller(engine.host))
            assertEquals(false, engine.callbacks.controller(engine.guest))
            assertCandidateRejectedAndHostAdmitted(engine, adapter, host, guest)
        } finally { adapter.destroy() }
    }

    private fun assertCandidateRejectedAndHostAdmitted(
        engine: KickEngine,
        adapter: Official115Adapter,
        host: PlayerId,
        guest: PlayerId,
    ) {
        assertEquals(false, engine.callbacks.chat(engine.guest, "guest", "-kick 1"))
        assertTrue(adapter.drainKickRequests().isEmpty())
        assertEquals(false, engine.callbacks.chat(engine.host, "host", "-kick 2"))
        val admitted = adapter.drainKickRequests().single()
        assertEquals(RoomActor.Player(host), admitted.actor)
        assertEquals(guest, admitted.target)
    }

    @Test
    fun `ai removal rejects stale identities humans unauthorized actors and in match requests`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            val roster = adapter.snapshot()
            val ai = roster.players.single { it.ai == true }.id
            val guest = roster.players.single { it.slot == 1 }.id
            val host = roster.players.single { it.slot == 0 }.id
            val request = LobbyRequest(RoomActor.Server, roster.generation, LobbyAction.RemovePlayer(ai))
            assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED),
                adapter.applyLobbyAction(request.copy(actor = RoomActor.Player(guest))))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT),
                adapter.applyLobbyAction(request.copy(action = LobbyAction.RemovePlayer(host))))
            assertEquals(OperationResult.Rejected(RejectReason.STALE_GENERATION),
                adapter.applyLobbyAction(request.copy(generation = MatchGeneration(99))))
            // 目标换位仍绑定同一个 AI；若旧槽出现新 AI，旧请求不能移除替代者。
            val original = engine.records.single { it.ai }
            engine.records = engine.records.map { if (it.ai) it.copy(slot = 3) else it }
            val replacement = Official115Connection(Any(), Any(), 2, true, false, ai = true)
            engine.records = engine.records + replacement
            assertEquals(OperationResult.Accepted, adapter.applyLobbyAction(request))
            assertSame(original.connection, engine.removals.single().first.connection)
            assertEquals(3, engine.removals.single().first.slot)
            assertTrue(engine.records.any { it === replacement })
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.applyLobbyAction(request))
            val next = adapter.snapshot().players.single { it.ai == true }.id
            val nextRequest = request.copy(action = LobbyAction.RemovePlayer(next))
            engine.removalResult = OperationResult.Rejected(RejectReason.INVALID_STATE)
            assertEquals(engine.removalResult, adapter.applyLobbyAction(nextRequest))
            engine.removalError = IllegalStateException("official removal failed")
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.applyLobbyAction(nextRequest))
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.applyLobbyAction(nextRequest))
            assertTrue(engine.kicks.isEmpty())
        } finally { adapter.destroy() }
    }

    @Test fun `pause is match scoped and preserves request outcome`(@TempDir dir: Path) {
        val engine = KickEngine()
        val adapter = kickAdapter(dir, engine)
        try {
            var report = adapter.report()
            val lobby = tserver.game.GamePauseRequest(RoomActor.Server, report.sessionId, report.generation, true)
            assertEquals(tserver.game.GamePauseResult.WRONG_PHASE, adapter.setGamePaused(lobby))
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            report = adapter.report()
            val request = tserver.game.GamePauseRequest(RoomActor.Server, report.sessionId, report.generation, true)
            assertEquals(tserver.game.GamePauseResult.STALE, adapter.setGamePaused(request.copy(generation = MatchGeneration(report.generation.value + 1))))
            assertEquals(tserver.game.GamePauseResult.APPLIED, adapter.setGamePaused(request))
            assertEquals(tserver.game.GamePauseResult.APPLIED, adapter.setGamePaused(request.copy(paused = false)))
            assertEquals(listOf(true, false), engine.pauseRequests)
            engine.pauseResult = tserver.game.GamePauseResult.UNKNOWN
            assertEquals(tserver.game.GamePauseResult.UNKNOWN, adapter.setGamePaused(request))
        } finally { adapter.destroy() }
    }

    private fun kickAdapter(dir: Path, engine: KickEngine): Official115Adapter {
        prepareDirectory(dir)
        val adapter = Official115Adapter(dir) { _, _ -> engine }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val roster = adapter.snapshot()
            val host = roster.players.single { it.slot == 0 }.id
            assertEquals(OperationResult.Accepted, adapter.assignController(RoomControllerAssignment(host, roster.generation)))
            return adapter
        } catch (failure: Throwable) {
            adapter.destroy()
            throw failure
        }
    }

    private class KickEngine : Official115Engine {
        val pauseRequests = mutableListOf<Boolean>()
        var pauseResult = tserver.game.GamePauseResult.APPLIED
        override fun setGamePaused(paused: Boolean, actor: Any?): tserver.game.GamePauseResult {
            pauseRequests += paused
            return pauseResult
        }

        val targetedMessages = mutableListOf<Pair<Any, String>>()
        override fun sendTargetedChat(connection: Any, text: String, sender: String?, colorIndex: Int): Boolean {
            targetedMessages += connection to text
            return true
        }
        var detailedStartResult: OperationResult? = null
        override fun startMatchResult(observe: (Official115ReportFacts) -> Unit): OperationResult =
            super<Official115Engine>.startMatchResult(observe).let { detailedStartResult ?: it }
        override fun startMatchAsControllerResult(connection: Any?, observe: (Official115ReportFacts) -> Unit): OperationResult =
            super<Official115Engine>.startMatchAsControllerResult(connection, observe).let { detailedStartResult ?: it }
        override var startAttempt: tserver.game.MatchStartAttempt? = null
        var resourceFailure: Exception? = null
        var beforeResourceSample: () -> Unit = {}
        override fun readPlayerResources(query: tserver.game.PlayerResourceQuery, context: (Int) -> tserver.game.GameplayContext): tserver.game.PlayerResourceResult {
            resourceFailure?.let { throw it }
            beforeResourceSample()
            if (!inMatch) return tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.NOT_READY)
            val current = context(resyncs)
            if (query.expectedContext != null && query.expectedContext != current) return tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.STALE_CONTEXT)
            return tserver.game.PlayerResourceResult.Available(tserver.game.PlayerResourceSnapshot(current, 100, query.ownerSlot, 7,
                query.resourceKeys.associateWith { tserver.game.ResourceAmount(2.0, tserver.game.ResourceScope.PLAYER) }))
        }
        override fun readUnitResources(query: tserver.game.UnitResourceQuery, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitResourceResult {
            resourceFailure?.let { throw it }
            if (!inMatch) return tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.NOT_READY)
            val current = context(resyncs)
            if (query.target.context != current) return tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.STALE_CONTEXT)
            return tserver.game.UnitResourceResult.Available(tserver.game.UnitResourceSnapshot(query.target, 100, 1, 7, false,
                query.resourceKeys.associateWith { tserver.game.ResourceAmount(3.0, tserver.game.ResourceScope.UNIT) }))
        }
        var failSpawn = false
        var spawned = 0
        var capacity: Int? = null
        var lockedTeams: Boolean? = null
        override fun spawnUnit(request: tserver.game.UnitSpawnRequest, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitSpawnSubmission {
            if (!inMatch) return tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
            val current = context(resyncs)
            spawned++
            if (failSpawn) throw java.io.IOException("spawn receipt lost")
            return tserver.game.UnitSpawnSubmission.Queued(current, 42)
        }
        var failUnitSubmit = false
        var interruptUnitSubmit = false
        var wrappedUnitFailure: Exception? = null
        override fun readUnits(query: tserver.game.UnitQuery, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitQueryResult =
            if (!inMatch) tserver.game.UnitQueryResult.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
            else tserver.game.UnitQueryResult.Available(tserver.game.UnitSnapshot(context(resyncs), 100, emptyList()))
        var countExecutor: java.util.concurrent.ExecutorService? = null
        var beforeCount: () -> Unit = {}
        var afterCount: ((Int) -> tserver.game.GameplayContext) -> Unit = {}
        override fun countUnits(query: tserver.game.UnitCountQuery, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitCountResult {
            val sample = java.util.concurrent.Callable<tserver.game.UnitCountResult> {
                beforeCount()
                if (!inMatch) tserver.game.UnitCountResult.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
                else tserver.game.UnitCountResult.Available(tserver.game.UnitCountSnapshot(context(resyncs), 100,
                    listOf(tserver.game.UnitCount(0, "extractor", 2)))).also { afterCount(context) }
            }
            return countExecutor?.submit(sample)?.get(5, java.util.concurrent.TimeUnit.SECONDS) ?: sample.call()
        }
        override fun submitUnitAction(request: tserver.game.UnitActionRequest, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitActionSubmission {
            if (!inMatch) return tserver.game.UnitActionSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
            val current = context(resyncs)
            if (request.target.context != current) return tserver.game.UnitActionSubmission.Rejected(tserver.game.UnitGameplayFailure.STALE_CONTEXT)
            if (interruptUnitSubmit) throw InterruptedException("test cancellation")
            wrappedUnitFailure?.let { throw it }
            check(!failUnitSubmit) { "uncertain result" }
            return tserver.game.UnitActionSubmission.Queued(current, 101)
        }
        val host = Any()
        val guest = Any()
        private val ai = Any()
        var records = listOf(
            Official115Connection(host, Any(), 0, true, true, name = "host"),
            Official115Connection(guest, Any(), 1, true, true, name = "guest"),
            Official115Connection(ai, Any(), 2, true, false, ai = true),
        )
        lateinit var callbacks: Official115CallbackSink
        var samples = 0
        var preparedStartContext: Official115StartContext? = null
        var observedMatchStart: Official115MatchStart? = null
        var captureRoster: ((Official115StartContext, MatchTimeOrigin) -> List<tserver.game.PlayerView>?)? = null
        var beforeObserve: (() -> Unit)? = null
        override fun prepareMatchStart(context: Official115StartContext?) { preparedStartContext = context }
        override fun observe(reportObserver: (Official115ReportFacts) -> Unit): Official115Observation {
            beforeObserve?.invoke()
            return super<Official115Engine>.observe(reportObserver).copy(start = observedMatchStart)
        }
        var resyncs = 0
        var deferAsyncResync = false
        override fun observeReport(await: Boolean, observer: (Official115ReportFacts?) -> Unit) {
            if (await || !deferAsyncResync) observer(Official115ReportFacts(inMatch, lobbyOpen, tick,
                resyncs, matchTimeOrigin, startAttempt))
        }
        var rejectSampling = false
        var kickError: Exception? = null
        var kickResult: OperationResult = OperationResult.Accepted
        var assignControllerResult = true
        var assignControllerError: Exception? = null
        var startResult = true
        var completeMatchOnStart = true
        var onStart: (() -> Unit)? = null
        override var matchTimeOrigin: MatchTimeOrigin? = null
        var controllerStartResult = true
        var trustedStartCalls = 0
        val controllerStartConnections = mutableListOf<Any?>()
        var onAssignController: ((Any?) -> Unit)? = null
        var onKick: (() -> Unit)? = null
        val kicks = mutableListOf<Triple<Any, Any?, String>>()
        val removals = mutableListOf<Pair<Official115Connection, Any?>>()
        var removalResult: OperationResult = OperationResult.Accepted
        var removalError: Exception? = null
        var returnComplete = false
        private var hosting = false
        private var matching = false
        override val lobbyOpen get() = hosting
        override val inMatch get() = matching
        override fun start() {}
        override fun openLobby(): Boolean { hosting = true; return true }
        override fun installCallbacks(sink: Official115CallbackSink) { callbacks = sink }
        override fun assignController(connection: Any?): Boolean {
            onAssignController?.invoke(connection)
            assignControllerError?.let { throw it }
            return assignControllerResult
        }
        override fun registrationCapacity(): Int? = capacity
        override val teamsLocked: Boolean? get() = lockedTeams
        override fun connections(): List<Official115Connection> {
            check(!rejectSampling) { "network callback must not sample engine" }
            samples++
            return records
        }
        override fun startMatch(): Boolean {
            trustedStartCalls++
            if (startResult) {
                if (completeMatchOnStart) matching = true
                onStart?.invoke()
            }
            return startResult
        }
        override fun startMatchAsController(connection: Any?): Boolean {
            controllerStartConnections += connection
            return connection === host && records.any {
                it.connection === connection && it.connected && it.remoteHuman
            } && controllerStartResult && startMatch()
        }
        fun completeSimulation(origin: MatchTimeOrigin) {
            if (matchTimeOrigin == null) matchTimeOrigin = origin
            matching = true
            if (observedMatchStart == null) preparedStartContext?.let { context ->
                observedMatchStart = Official115MatchStart(requireNotNull(matchTimeOrigin),
                    tserver.game.MatchStartFacts(requireNotNull(matchTimeOrigin), context.generation, 0),
                    captureRoster?.invoke(context, requireNotNull(matchTimeOrigin)))
            }
            callbacks.startSucceeded()
        }
        fun failSimulation() { matching = false; matchTimeOrigin = null; observedMatchStart = null }
        fun stopSimulationForPendingReturn() { matching = false }
        override fun returnToLobby(delaySeconds: Int) = true
        override fun pollReturnToLobby(): Boolean {
            if (returnComplete) { matching = false; matchTimeOrigin = null; observedMatchStart = null }
            return returnComplete
        }
        override fun kickPlayer(target: Any, actor: Any?, reason: String): OperationResult {
            kickError?.let { throw it }
            onKick?.invoke()
            kicks += Triple(target, actor, reason)
            return kickResult
        }
        override fun removeAi(target: Official115Connection, actor: Any?): OperationResult {
            removalError?.let { throw it }
            removals += target to actor
            if (removalResult == OperationResult.Accepted) records = records.filterNot { it.connection === target.connection }
            return removalResult
        }
        override fun close() { hosting = false; matching = false; matchTimeOrigin = null; observedMatchStart = null }
    }

    @Test
    fun `stale close retires identity without reviving across match generation`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val connection = Any()
        var matching = false
        lateinit var callbacks: Official115CallbackSink
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            private var hosting = false
            override val lobbyOpen get() = hosting
            override val inMatch get() = matching
            override fun start() {}
            override fun openLobby(): Boolean { hosting = true; return true }
            override fun startMatch(): Boolean { matching = true; return true }
            override fun startMatchAsController(connection: Any?): Boolean = startMatch()
            override fun installCallbacks(sink: Official115CallbackSink) { callbacks = sink }
            override fun connections() = listOf(Official115Connection(connection, Any(), 0, true, true))
            override fun close() { hosting = false }
        } }
        try {
            adapter.load(); adapter.openLobby()
            val player = adapter.snapshot().players.single().id
            adapter.assignController(RoomControllerAssignment(player, adapter.report().generation))
            adapter.startMatchAsController(ControllerStartRequest(player, adapter.report().generation))
            callbacks.connectionClosed(connection, "Alice")
            // 注册回调在开局前未消费：过期注册不重建身份，当前代次的关闭仍可发布。
            val closed = adapter.drainConnectionEvents().single()
            assertEquals(ConnectionEvent.Kind.CLOSED, closed.kind)
            assertEquals(player, closed.player)
            assertEquals(adapter.report().generation, closed.generationAtCallback)
            // 对局内参赛者可离线保留，但连接身份和私信目标必须退役。
            assertTrue(adapter.messageSnapshot()!!.recipients.isEmpty())
            assertEquals(ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET),
                adapter.sendMessage(tserver.game.MessageConnectionRef(
                    adapter.report().sessionId, adapter.messageSnapshot()!!.instanceId, player), ChatFrame("old")))
            callbacks.connectionClosed(connection, "Alice")
            assertTrue(adapter.drainConnectionEvents().isEmpty())
        } finally { adapter.destroy() }
    }

    @Test
    fun `official registration and close own connection identity without polling side effects`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val connection = Any()
        lateinit var callbacks: Official115CallbackSink
        var records = emptyList<Official115Connection>()
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            private var hosting = false
            override val lobbyOpen get() = hosting
            override fun start() {}
            override fun openLobby(): Boolean { hosting = true; return true }
            override fun installCallbacks(sink: Official115CallbackSink) { callbacks = sink }
            override fun connections() = records
            override fun close() { hosting = false }
        } }
        try {
            adapter.load(); adapter.openLobby()
            callbacks.playerRegistered(connection, "Alice", null)
            val joined = adapter.drainConnectionEvents().single()
            assertEquals(ConnectionEvent.Kind.REGISTERED, joined.kind)
            records = listOf(Official115Connection(connection, Any(), 0, true, true, name = "Alice"))
            assertEquals(joined.player, adapter.snapshot().players.single().id)
            assertTrue(adapter.drainConnectionEvents().isEmpty())

            callbacks.connectionClosed(connection, "Alice")
            records = emptyList()
            assertEquals(ConnectionEvent.Kind.CLOSED, adapter.drainConnectionEvents().single().kind)
            assertTrue(adapter.drainConnectionEvents().isEmpty())
            // 已确认关闭的连接不能因后续陈旧采样重新获得身份。
            records = listOf(Official115Connection(connection, Any(), 0, false, false))
            assertTrue(adapter.snapshot().players.isEmpty())

            val reconnected = Any()
            callbacks.playerRegistered(reconnected, "Alice", "Alice")
            val reconnect = adapter.drainConnectionEvents().single()
            assertTrue(reconnect.previousName != null)
            assertTrue(reconnect.player != joined.player)
            records = listOf(Official115Connection(reconnected, Any(), 0, true, true, name = "Alice"))
            assertEquals(reconnect.player, adapter.messageSnapshot()!!.recipients.single().player)
        } finally { adapter.destroy() }
    }

    @Test
    fun `session id is unique per adapter and stable before loading`() {
        val first = Official115Adapter()
        val second = Official115Adapter()
        try {
            val sessionId = first.report().sessionId
            // 未加载的适配器也要有稳定且互不相同的会话标识。
            assertEquals(EnginePhase.ABSENT, first.report().phase)
            assertEquals(sessionId, first.report().sessionId)
            assertEquals(sessionId, first.snapshot().sessionId)
            assertTrue(sessionId.value.startsWith("official-115-"))
            assertTrue(sessionId.value != "official-115")
            assertTrue(sessionId != second.report().sessionId)
            assertTrue(sessionId != second.snapshot().sessionId)
        } finally {
            first.destroy()
            second.destroy()
        }
    }

    @Test
    fun `connection reference from a previous adapter is rejected after room rebuild`(@TempDir dir: Path) {
        prepareDirectory(dir)
        fun newAdapter() = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen get() = hosting
                override fun start() {}
                override fun openLobby(): Boolean { hosting = true; return true }
                override fun connections() = listOf(Official115Connection(Any(), null, 0, true, true, name = "Alice"))
                override fun close() { hosting = false }
            }
        }
        val previous = newAdapter()
        val reference = try {
            assertEquals(OperationResult.Accepted, previous.load())
            assertEquals(OperationResult.Accepted, previous.openLobby())
            previous.messageSnapshot()!!.recipients.single()
        } finally {
            previous.destroy()
        }
        // 关房重建（新适配器）后，旧会话的连接引用仍然必须被拒绝。
        val rebuilt = newAdapter()
        try {
            assertEquals(OperationResult.Accepted, rebuilt.load())
            assertEquals(OperationResult.Accepted, rebuilt.openLobby())
            assertEquals(
                ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET),
                rebuilt.sendMessage(reference, ChatFrame("old room")),
            )
        } finally {
            rebuilt.destroy()
        }
    }

    @Test
    fun `listen port outside the valid range is rejected before loading`() {
        assertThrows(IllegalArgumentException::class.java) { Official115Adapter(listenPort = 0) }
        assertThrows(IllegalArgumentException::class.java) { Official115Adapter(listenPort = -1) }
        assertThrows(IllegalArgumentException::class.java) { Official115Adapter(listenPort = 65536) }
        // 合法边界与常用值都可以构造；不加载即不触碰真实引擎。
        assertEquals(OperationResult.Accepted, Official115Adapter(listenPort = 1).destroy())
        assertEquals(OperationResult.Accepted, Official115Adapter(listenPort = 5124).destroy())
        assertEquals(OperationResult.Accepted, Official115Adapter(listenPort = 65535).destroy())
    }

    @Test
    fun `return waits for official completion advances generation and preserves connections`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var matching = false
        var complete = false
        var requests = 0
        var requestedDelay: Int? = null
        val connection = Any()
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            private var hosting = false
            override val lobbyOpen get() = hosting
            override val inMatch get() = matching
            override fun start() {}
            override fun openLobby(): Boolean { hosting = true; return true }
            override fun startMatch(): Boolean { matching = true; return true }
            override fun startMatchAsController(connection: Any?): Boolean = startMatch()
            override fun returnToLobby(delaySeconds: Int): Boolean { requests++; requestedDelay = delaySeconds; return true }
            override fun pollReturnToLobby(): Boolean { if (complete) matching = false; return complete }
            // 适配器只在官方 assignController 返回 true 时提交控制者，桩必须实现这段真实语义。
            override fun assignController(connection: Any?): Boolean = connection != null
            override fun connections() = listOf(Official115Connection(connection, Any(), 0, true, true))
            override fun close() { hosting = false }
        } }
        try {
            adapter.load(); adapter.openLobby()
            val controller = adapter.snapshot().players.single().id
            adapter.assignController(RoomControllerAssignment(controller, adapter.report().generation))
            adapter.startMatchAsController(ControllerStartRequest(controller, adapter.report().generation))
            val inGame = adapter.report().generation
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.returnToLobby(-1))
            assertEquals(OperationResult.Accepted, adapter.returnToLobby(5))
            assertEquals(OperationResult.Accepted, adapter.returnToLobby(5))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.returnToLobby(0))
            assertEquals(1, requests)
            assertEquals(5, requestedDelay)
            adapter.pollLifecycle()
            assertEquals(EnginePhase.IN_MATCH, adapter.report().phase)
            assertEquals(inGame, adapter.report().generation)
            complete = true
            adapter.pollLifecycle()
            assertEquals(EnginePhase.LOBBY, adapter.report().phase)
            assertEquals(inGame.value + 1, adapter.report().generation.value)
            val lobby = adapter.snapshot()
            assertEquals(1, lobby.players.size)
            assertEquals(lobby.generation, lobby.players.single().generation)
            adapter.pollLifecycle()
            assertEquals(lobby.generation, adapter.report().generation)
        } finally { adapter.destroy() }
    }

    @Test
    fun `match participants survive reconnect and player replacement while connection targets expire`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var matching = false
        var records = listOf(
            Official115Connection(Any(), Any(), 0, true, true, name = "Alice", teamIndex = 0),
            Official115Connection(Any(), Any(), 1, true, true, name = "Bob", teamIndex = 1),
        )
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen get() = hosting
                override val inMatch get() = matching
                override val matchRules get() = tserver.game.MatchRules(false)
                override fun start() {}
                override fun openLobby(): Boolean { hosting = true; return true }
                override fun startMatch(): Boolean { matching = true; return true }
                override fun startMatchAsController(connection: Any?): Boolean = startMatch()
                // 真实引擎在连接仍在线时返回 true；桩不实现就成了默认 false，控制者永远设不上。
                override fun assignController(connection: Any?): Boolean = connection != null
                override fun connections() = records
                override fun close() { hosting = false; matching = false }
            }
        }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val controller = adapter.snapshot().players.first().id
            adapter.assignController(RoomControllerAssignment(controller, adapter.report().generation))
            assertEquals(OperationResult.Accepted, adapter.startMatchAsController(ControllerStartRequest(controller, adapter.report().generation)))
            records = records.map { it.copy(matchState = tserver.game.PlayerMatchState(false, false, false, sampledTick = 0)) }
            val initial = adapter.snapshot()
            val targets = adapter.messageSnapshot()!!.recipients
            val participants = initial.participants.associate { it.slot to it.participantId }
            assertTrue(participants.values.all { it != null })
            records = records.map { it.copy(connected = false, remoteHuman = false) }
            assertEquals(2, adapter.snapshot().participants.size)
            repeat(3) { attempt ->
                // quick resync 会重建两个 Player，只有 Bob 重连；Alice 保持离线。
                records = records.map { it.copy(
                    connection = Any(), player = Any(), connected = it.slot == 1, remoteHuman = it.slot == 1,
                    matchState = tserver.game.PlayerMatchState(false, false, it.slot == 0,
                        surrendered = it.slot == 0, sampledTick = (attempt + 1) * 10L),
                ) }
                val reloaded = adapter.snapshot()
                assertEquals(2, reloaded.participants.size)
                assertEquals(participants, reloaded.participants.associate { it.slot to it.participantId })
                assertTrue(reloaded.players.single().id != initial.players.single { it.slot == 1 }.id)
                assertEquals(participants[1], reloaded.players.single().participantId)
                assertEquals(false, reloaded.participants.single { it.slot == 0 }.connected)
                assertTrue(reloaded.participants.single { it.slot == 0 }.matchState!!.wipedOut)
                assertEquals(tserver.game.MatchRules(false), reloaded.matchRules)
                targets.forEach { target -> assertEquals(ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET), adapter.sendMessage(target, ChatFrame("old"))) }
            }
            records = records.map { it.copy(connected = true, remoteHuman = true) }
            val restoredHost = adapter.snapshot()
            assertEquals(restoredHost.players.single { it.slot == 0 }.id, restoredHost.controller)
        } finally { adapter.destroy() }
    }

    @Test
    fun `member management captures targets checks controller and rejects moved or reconnected targets`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val host = Any()
        val guest = Any()
        var records = listOf(
            Official115Connection(host, Any(), 0, true, true),
            Official115Connection(guest, Any(), 1, true, true),
        )
        lateinit var callback: Official115CallbackSink
        val applied = mutableListOf<Official115Connection>()
        val actors = mutableListOf<Any?>()
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen get() = hosting
                override fun start() {}
                override fun openLobby(): Boolean { hosting = true; return true }
                override fun installCallbacks(sink: Official115CallbackSink) { callback = sink }
                override fun connections() = records
                override fun assignController(connection: Any?) = true
                override fun updateMember(target: Official115Connection, actor: Any?, position: tserver.game.LobbyPosition?,
                    team: LobbyTeam?, allowSwap: Boolean): OperationResult {
                    applied += target
                    actors += actor
                    return OperationResult.Accepted
                }
                override fun close() { hosting = false }
            }
        }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val roster = adapter.snapshot()
            val hostId = roster.players.single { it.slot == 0 }.id
            val guestId = roster.players.single { it.slot == 1 }.id
            assertEquals(OperationResult.Accepted, adapter.assignController(RoomControllerAssignment(hostId, roster.generation)))
            assertEquals(false, callback.chat(host, "ignored", "-qc -move 2 4 -1"))
            val move = adapter.drainLobbyRequests().single()
            assertEquals(LobbyAction.MovePlayer(guestId, tserver.game.LobbyPosition.Slot(3), LobbyTeam.Auto, 1), move.action)
            assertEquals(OperationResult.Accepted, adapter.applyLobbyAction(move))
            assertTrue(applied.single().connection === guest)
            assertTrue(actors.single() === host)

            // Self is now bound to the real actor and queued; never falls through to native writes.
            assertFalse(callback.chat(guest, "ignored", "-qc -self_move 3 -1"))
            val self = adapter.drainLobbyRequests().single()
            val guestView = roster.players.single { it.id == guestId }
            assertEquals(LobbyAction.MovePlayer(guestId, tserver.game.LobbyPosition.Slot(2), LobbyTeam.Auto,
                expectedSlot = 1, expectedJoinSequence = guestView.joinSequence, selfService = true), self.action)
            assertEquals(false, callback.chat(guest, "ignored", "-qc -team 1 4"))
            assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED),
                adapter.applyLobbyAction(adapter.drainLobbyRequests().single()))
            assertEquals(false, callback.chat(host, "ignored", "-qc -team 2 4"))
            val queuedTeam = adapter.drainLobbyRequests().single()
            records = records.map { if (it.connection === guest) it.copy(slot = 2) else it }
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.applyLobbyAction(queuedTeam))
            assertEquals(1, applied.size)

            // 原连接消失，新连接接管旧位置：旧请求不能改到新人。
            records = records.map { if (it.connection === guest) it.copy(slot = 1) else it }
            adapter.snapshot()
            callback.chat(host, "ignored", "-qc -team 2 3")
            val oldTarget = adapter.drainLobbyRequests().single()
            records = records.filterNot { it.connection === guest } + Official115Connection(Any(), Any(), 1, true, true)
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.applyLobbyAction(oldTarget))
            assertEquals(1, applied.size)
            assertEquals(false, callback.chat(host, "ignored", "-qc -move 1 nope -1"))
            assertTrue(adapter.drainLobbyRequests().isEmpty())
            assertEquals(OperationResult.Rejected(RejectReason.STALE_GENERATION),
                adapter.applyLobbyAction(move.copy(generation = MatchGeneration(99))))
        } finally {
            adapter.destroy()
        }
    }

    @Test
    fun `loaded catalog exposes scanned maps with current generation and retires on destroy`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val officialMaps = Files.createDirectories(dir.resolve("assets/maps/skirmish"))
        Files.writeString(officialMaps.resolve("[p2]Island.tmx"), "")
        val customMaps = Files.createDirectories(dir.resolve("user-maps/sub"))
        Files.writeString(customMaps.resolve("Trial.tmx"), "")
        val human = Any()
        val adapter = Official115Adapter(dir, customMapsDir = customMaps.parent) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen get() = hosting
                override fun start() {}
                override fun openLobby(): Boolean { hosting = true; return true }
                override fun connections() = listOf(Official115Connection(human, null, 0, true, true))
                override fun assignController(connection: Any?): Boolean = true
                override fun startMatch(): Boolean = true
                override fun startMatchAsController(connection: Any?): Boolean = startMatch()
                override fun close() { hosting = false }
            }
        }
        try {
            assertNull(adapter.ports().observation.lobbyCatalog())
            assertEquals(OperationResult.Accepted, adapter.load())
            val catalog = requireNotNull(adapter.ports().observation.lobbyCatalog())
            assertEquals(MatchGeneration(0), catalog.generation)
            assertEquals(setOf(
                LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("maps/skirmish/[p2]Island.tmx")),
                LobbyMapSelection(LobbyMapType.CUSTOM, LobbyMapId("sub/Trial.tmx")),
            ), catalog.maps.map { it.selection }.toSet())
            assertEquals("Trial", catalog.maps.single { it.selection.type == LobbyMapType.CUSTOM }.title)
            // 目录在加载时冻结；新增文件不在查询时偷偷重扫。
            Files.writeString(customMaps.resolve("Later.tmx"), "")
            assertEquals(catalog, adapter.lobbyCatalog())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val controller = adapter.snapshot().players.single().id
            assertEquals(OperationResult.Accepted,
                adapter.assignController(RoomControllerAssignment(controller, MatchGeneration(0))))
            assertEquals(OperationResult.Accepted,
                adapter.startMatchAsController(ControllerStartRequest(controller, MatchGeneration(0))))
            assertEquals(MatchGeneration(1), adapter.lobbyCatalog()!!.generation)
            assertEquals(MatchGeneration(0), catalog.generation)
            assertEquals(OperationResult.Accepted, adapter.destroy())
            assertNull(adapter.lobbyCatalog())
        } finally {
            adapter.destroy()
        }
    }

    @Test
    fun `disabled official maps stay out of the catalog and vanilla map requests`(@TempDir dir: Path) {
        prepareDirectory(dir)
        Files.createDirectories(dir.resolve("assets/maps/skirmish"))
        Files.writeString(dir.resolve("assets/maps/skirmish/[p2]Island.tmx"), "")
        val human = Any()
        lateinit var callbacks: Official115CallbackSink
        val adapter = Official115Adapter(dir, officialMapsEnabled = false) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen get() = hosting
                override fun start() {}
                override fun installCallbacks(sink: Official115CallbackSink) { callbacks = sink }
                override fun openLobby(): Boolean { hosting = true; return true }
                override fun connections() = listOf(Official115Connection(human, null, 0, true, true, name = "Alice"))
                override fun assignController(connection: Any?) = true
                override fun startMatch() = true
                override fun close() { hosting = false }
            }
        }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            val catalog = requireNotNull(adapter.lobbyCatalog())
            assertTrue(catalog.maps.isEmpty())
            assertEquals(setOf(LobbyMapType.SKIRMISH), catalog.disabledMapTypes)
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val controller = adapter.snapshot().players.single().id
            assertEquals(OperationResult.Accepted,
                adapter.assignController(RoomControllerAssignment(controller, MatchGeneration(0))))
            assertFalse(callbacks.chat(human, "Alice", "-qc -map 'Island'"))
            assertTrue(adapter.drainLobbyRequests().isEmpty())
            val bypass = LobbySettingsPatch(
                map = LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("maps/skirmish/[p2]Island.tmx")))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.applyLobbyAction(
                LobbyRequest(RoomActor.Player(controller), MatchGeneration(0), LobbyAction.UpdateSettings(bypass))))
        } finally {
            adapter.destroy()
        }
    }

    @Test
    fun `redirect targets the current connection and reports uncertain sends`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val original = Any()
        val replacement = Any()
        var records = listOf(Official115Connection(original, null, 0, true, true))
        var fail = false
        val sent = mutableListOf<Any>()
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            private var hosting = false
            override val lobbyOpen get() = hosting
            override fun start() {}
            override fun openLobby(): Boolean { hosting = true; return true }
            override fun connections() = records
            override fun supportsRedirect() = true
            override fun sendRedirect(connection: Any, endpoint: tserver.room.RedirectEndpoint): Boolean {
                if (fail) throw IllegalStateException("send uncertain")
                if (records.none { it.connection === connection && it.connected && it.remoteHuman }) return false
                sent += connection
                return true
            }
            override fun close() { hosting = false }
        } }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val first = adapter.messageSnapshot()!!.recipients.single()
            val endpoint = tserver.room.RedirectEndpoint("example.com", 5124)
            val request = tserver.game.ConnectionRedirectRequest(first, endpoint)
            assertEquals(tserver.room.RedirectSubmission.Submitted, adapter.redirectConnection(request))
            assertEquals(listOf(original), sent)
            fail = true
            assertEquals(tserver.room.RedirectSubmission.Unknown, adapter.redirectConnection(request))
            fail = false
            records = listOf(Official115Connection(replacement, null, 0, true, true))
            adapter.messageSnapshot()
            assertEquals(tserver.room.RedirectSubmission.Rejected(tserver.room.RoomFailure.STALE_CONNECTION),
                adapter.redirectConnection(request))
            assertEquals(listOf(original), sent)
        } finally { adapter.destroy() }
    }

    @Test
    fun `targeted message failures preserve interruption without interrupting ordinary failures`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val connection = Any()
        val records = listOf(Official115Connection(connection, null, 0, true, true))
        var failure: Exception = IllegalStateException("ordinary send failure")
        var attempts = 0
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            private var hosting = false
            override val lobbyOpen get() = hosting
            override fun start() {}
            override fun openLobby(): Boolean { hosting = true; return true }
            override fun connections() = records
            override fun sendTargetedChat(connection: Any, text: String, sender: String?, colorIndex: Int): Boolean {
                attempts++
                throw failure
            }
            override fun close() { hosting = false }
        } }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val target = adapter.messageSnapshot()!!.recipients.single()
            assertFalse(Thread.currentThread().isInterrupted)
            val rejected = ChatSendResult.Rejected(ChatSendFailure.ENGINE_FAILURE)
            assertEquals(rejected, adapter.sendMessage(target, ChatFrame("ordinary failure")))
            assertEquals(1, attempts)
            assertFalse(Thread.currentThread().isInterrupted, "An ordinary failure must not set the interruption flag")

            // Future.get throws this exception with the caller's interruption flag already cleared.
            failure = InterruptedException("game-thread wait interrupted")
            assertEquals(rejected, adapter.sendMessage(target, ChatFrame("interrupted send")))
            assertEquals(2, attempts)
            assertTrue(Thread.currentThread().isInterrupted, "Returning ENGINE_FAILURE must preserve cancellation")
        } finally {
            Thread.interrupted() // Clear the test thread before cleanup waits on the initialization executor.
            adapter.destroy()
        }
    }

    @Test
    fun `targeted messages map palette validate identity and survive match generation only`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val original = Any()
        val reconnected = Any()
        var records = listOf(Official115Connection(original, null, 0, true, true))
        var disconnectDuringSend = false
        var failDuringSend = false
        val sent = mutableListOf<Triple<Any, String?, Int>>()
        fun newAdapter() = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                private var matching = false
                override val lobbyOpen get() = hosting && !matching
                override val inMatch get() = matching
                override fun start() {}
                override fun openLobby(): Boolean { hosting = true; return true }
                override fun connections() = records
                override fun assignController(connection: Any?): Boolean = true
                override fun startMatch(): Boolean { matching = true; return true }
                override fun startMatchAsController(connection: Any?): Boolean = startMatch()
                override fun sendTargetedChat(connection: Any, text: String, sender: String?, colorIndex: Int): Boolean {
                    if (failDuringSend) {
                        failDuringSend = false
                        throw IllegalStateException("private engine error")
                    }
                    if (disconnectDuringSend) {
                        disconnectDuringSend = false
                        records = listOf(Official115Connection(connection, null, 0, false, false))
                    }
                    if (records.none { it.connection === connection && it.connected && it.remoteHuman }) return false
                    sent += Triple(connection, sender, colorIndex)
                    return true
                }
                override fun sendChat(text: String): Boolean = error("targeted message must never broadcast")
                override fun close() { hosting = false }
            }
        }

        val adapter = newAdapter()
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        val firstSnapshot = adapter.messageSnapshot()!!
        val originalRef = firstSnapshot.recipients.single()
        assertEquals(ChatSendResult.Submitted, adapter.sendMessage(originalRef, ChatFrame("plain", MessageAppearance.Plain)))
        assertEquals(Triple(original, null, -1), sent.last())
        failDuringSend = true
        assertEquals(ChatSendResult.Rejected(ChatSendFailure.ENGINE_FAILURE),
            adapter.sendMessage(originalRef, ChatFrame("failure must not be reported as disconnect")))

        val expected = listOf(
            ChatColor.DEFAULT to -1, ChatColor.GREEN to 0, ChatColor.RED to 1, ChatColor.BLUE to 2,
            ChatColor.YELLOW to 3, ChatColor.CYAN to 4, ChatColor.WHITE to 5, ChatColor.BLACK to 6,
            ChatColor.PINK to 7, ChatColor.ORANGE to 8, ChatColor.PURPLE to 9, ChatColor.GRAY to 10,
        )
        expected.forEach { (color, index) ->
            assertEquals(ChatSendResult.Submitted, adapter.sendMessage(
                originalRef, ChatFrame("label", MessageAppearance.ServerLabel(color)),
            ))
            assertEquals(Triple(original, "SERVER", index), sent.last())
        }
        assertEquals(ChatSendResult.Submitted, adapter.sendMessage(originalRef,
            ChatFrame("到账", MessageAppearance.ServerLabel(ChatColor.GREEN, "领取成功"))))
        assertEquals(Triple(original, "领取成功", 0), sent.last())
        assertEquals(ChatSendResult.Rejected(ChatSendFailure.INVALID_CONTENT), adapter.sendMessage(originalRef,
            ChatFrame("到账", MessageAppearance.ServerLabel(label = "bad\nname"))))
        assertEquals(ChatSendResult.Rejected(ChatSendFailure.INVALID_CONTENT),
            adapter.sendMessage(originalRef, ChatFrame("x".repeat(181))))
        assertEquals(ChatSendResult.Rejected(ChatSendFailure.INVALID_CONTENT),
            adapter.sendMessage(originalRef, ChatFrame("bad\uD800")))
        assertEquals(ChatSendResult.Rejected(ChatSendFailure.INVALID_CONTENT),
            adapter.sendMessage(originalRef, ChatFrame("bad\ntext")))

        val player = adapter.snapshot().players.single().id
        assertEquals(OperationResult.Accepted,
            adapter.assignController(tserver.game.RoomControllerAssignment(player, adapter.report().generation)))
        assertEquals(OperationResult.Accepted, adapter.startMatchAsController(ControllerStartRequest(player, adapter.report().generation)))
        assertEquals(EnginePhase.IN_MATCH, adapter.report().phase)
        // Connection refs intentionally survive the lobby -> match generation change.
        assertEquals(ChatSendResult.Submitted, adapter.sendMessage(originalRef, ChatFrame("after start")))

        disconnectDuringSend = true
        assertEquals(ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET),
            adapter.sendMessage(originalRef, ChatFrame("disconnect during send")))

        records = listOf(Official115Connection(original, null, 0, false, false))
        assertEquals(ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET),
            adapter.sendMessage(originalRef, ChatFrame("offline")))
        records = listOf(Official115Connection(reconnected, null, 0, true, true))
        val reconnectedRef = adapter.messageSnapshot()!!.recipients.single()
        assertEquals(false, reconnectedRef.player == originalRef.player)
        assertEquals(ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET),
            adapter.sendMessage(originalRef, ChatFrame("old connection")))
        assertEquals(ChatSendResult.Submitted, adapter.sendMessage(reconnectedRef, ChatFrame("new connection")))

        // A different adapter instance cannot use this reference, even with the same session/player labels.
        val other = newAdapter()
        assertEquals(OperationResult.Accepted, other.load())
        assertEquals(OperationResult.Accepted, other.openLobby())
        assertEquals(ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET), other.sendMessage(reconnectedRef, ChatFrame("cross instance")))
        adapter.destroy()
        other.destroy()
    }

    @Test
    fun `unloaded adapter rejects operations and returns an empty snapshot`() {
        val adapter = Official115Adapter()

        assertEquals(EnginePhase.ABSENT, adapter.report().phase)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION), adapter.load())
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.openLobby())
        assertTrue(adapter.snapshot().players.isEmpty())
        assertEquals(adapter.report().generation, adapter.snapshot().generation)
        assertEquals(
            Submission.Rejected(RejectReason.UNSUPPORTED),
            adapter.submit(LockstepCommand(MatchGeneration(0), "spawn", emptyMap(), null)),
        )
    }

    @Test
    fun `load checks entry and delegates startup to internal runtime`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val adapter = testAdapter(dir)

        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.load())
        // 使用测试运行对象，官方签名替身本身不会被初始化。
        assertEquals(EnginePhase.READY, adapter.report().phase)
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        assertEquals(EnginePhase.LOBBY, adapter.report().phase)
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.load())
    }

    @Test
    fun `load rejects a directory missing game-lib jar or assets`(@TempDir dir: Path) {
        val adapter = testAdapter(dir)

        assertEquals(OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION), adapter.load())
        assertEquals(EnginePhase.ABSENT, adapter.report().phase)

        // 只有 game-lib.jar，缺 assets/ 也拒绝。
        Files.write(dir.resolve("game-lib.jar"), byteArrayOf(1))
        val adapterWithoutAssets = testAdapter(dir)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION), adapterWithoutAssets.load())
        assertEquals(EnginePhase.ABSENT, adapterWithoutAssets.report().phase)
    }

    @Test
    fun `load rejects missing libs`(@TempDir dir: Path) {
        Files.createDirectory(dir.resolve("assets"))
        JarOutputStream(Files.newOutputStream(dir.resolve("game-lib.jar"))).use { }
        val adapter = testAdapter(dir)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION), adapter.load())
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    @Test
    fun `damaged jar is rejected and a corrected directory can be retried`(@TempDir dir: Path) {
        prepareDirectory(dir)
        Files.write(dir.resolve("game-lib.jar"), byteArrayOf(1))
        val adapter = testAdapter(dir)
        assertEquals(OperationResult.Rejected(RejectReason.LOAD_FAILED), adapter.load())
        assertEquals(EnginePhase.ABSENT, adapter.report().phase)
        writeEngineJar(dir)
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    @Test fun `configured server namespace reaches the loader before engine construction`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val namespace = "1483ed31-1ef4-4219-b5b4-70ce4c930e4a"
        val adapter = Official115Adapter(dir, serverNamespace = namespace) { loader, _ ->
            assertEquals(namespace, loader.serverNamespace)
            object : Official115Engine {
                override fun start() {}
                override fun close() {}
            }
        }
        try { assertEquals(OperationResult.Accepted, adapter.load()) }
        finally { adapter.destroy() }
    }

    class RegistrationPlayer(@JvmField var k: Int)
    class RegistrationConnection(@JvmField var z: RegistrationPlayer?)

    @Test fun `admission principal binds actual connection and survives only offline participant retention`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val account = tserver.game.AuthenticatedPlayerAccount("account-1", "host", "subject-1")
        val otherAccount = account.copy(accountId = "account-2", subject = "subject-2")
        val first = RegistrationConnection(RegistrationPlayer(2))
        var records = listOf(Official115Connection(first, first.z, 2, true, true, name = "claimed",
            ai = false, spectator = false, teamIndex = 0, fingerprint = "claimed-fingerprint"))
        lateinit var callbacks: Official115CallbackSink
        var matching = false
        var startContext: Official115StartContext? = null
        var reject = 0
        var succeed: (Any) -> Boolean = { true }
        val ids = mutableListOf<tserver.room.ConnectionId>()
        val accounts = mutableMapOf<tserver.room.ConnectionId, tserver.game.AuthenticatedPlayerAccount>()
        val admitted = mutableSetOf<tserver.room.ConnectionId>()
        var nextAccount: tserver.game.AuthenticatedPlayerAccount? = account
        var allow = true
        val existingSlots = mutableListOf<Int?>()
        val slots = mutableListOf<Int?>()
        val order = mutableListOf<String>()
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            override val lobbyOpen get() = !matching
            override val inMatch get() = matching
            override fun start() {}
            override fun installCallbacks(sink: Official115CallbackSink) { callbacks = sink }
            override fun existingPlayerSlot(player: Any): Int = (player as RegistrationPlayer).k
            override fun connections() = records
            override fun prepareMatchStart(context: Official115StartContext?) { startContext = context }
            override fun startMatch(): Boolean { matching = true; return true }
            override fun deferredRegistrationSucceeded(connection: Any) = succeed(connection)
            override fun rejectRegistration(connection: Any) { reject++ }
            override fun close() {}
        } }
        adapter.setRegistrationAdmission(object : tserver.game.RegistrationAdmission {
            override fun beforeRegisterExisting(connection: tserver.room.ConnectionId, query: String?, existingSlot: Int?): String? {
                existingSlots += existingSlot
                return beforeRegister(connection, query)
            }
            override fun beforeRegister(connection: tserver.room.ConnectionId, query: String?): String? {
                ids += connection
                nextAccount?.let { accounts[connection] = it }
                return null
            }
            override fun registered(connection: tserver.room.ConnectionId): Boolean = error("slot-aware callback required")
            override fun registeredSlot(connection: tserver.room.ConnectionId, slot: Int?): Boolean {
                order += "registered"
                slots += slot
                if (allow) admitted += connection
                return allow
            }
            override fun authenticatedAccount(connection: tserver.room.ConnectionId): tserver.game.AuthenticatedPlayerAccount? {
                assertTrue(connection in admitted)
                order += "account"
                return accounts[connection]
            }
            override fun closed(connection: tserver.room.ConnectionId) {
                order += "closed"
                admitted -= connection
                accounts.remove(connection)
            }
        })
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertNull(adapter.snapshot().players.single().authenticatedAccount)
            assertNull(callbacks.beforeRegistration(first, null))
            assertEquals(listOf<Int?>(null), existingSlots)
            assertNull(callbacks.beforeRegistrationExisting(first, "resume", RegistrationPlayer(7)))
            assertEquals(7, existingSlots.last())
            assertEquals("Admission unavailable", callbacks.beforeRegistrationExisting(first, "resume", Any()))
            assertNull(adapter.snapshot().players.single().authenticatedAccount, "pre-admission claims are not principals")
            assertNull(adapter.snapshot().players.single().registrationConnection)
            callbacks.playerRegistered(first, "claimed", null)
            assertEquals(listOf(2), slots)
            assertEquals(listOf("registered", "account"), order)
            assertEquals(account, adapter.snapshot().players.single().authenticatedAccount)
            assertEquals(ids.last(), adapter.snapshot().players.single().registrationConnection)
            assertEquals(OperationResult.Accepted, adapter.startMatch())
            assertEquals(account, startContext!!.identities.single().authenticatedAccount)
            assertEquals(ids.last(), startContext!!.identities.single().registrationConnection)
            records = records.map { it.copy(matchState = tserver.game.PlayerMatchState(false, false, false, sampledTick = 0)) }
            val participant = adapter.snapshot().participants.single()
            callbacks.connectionClosed(first, "claimed")
            assertEquals(account, adapter.snapshot().participants.single().authenticatedAccount,
                "close may arrive before the official offline sample")
            adapter.drainConnectionEvents()
            assertEquals(account, adapter.snapshot().participants.single().authenticatedAccount)
            records = records.map { it.copy(connection = Any(), connected = false, remoteHuman = false) }
            assertEquals(account, adapter.snapshot().participants.single().authenticatedAccount)
            assertTrue(accounts.isEmpty())

            val replacement = RegistrationConnection(RegistrationPlayer(2))
            records = records.map { it.copy(connection = replacement, player = replacement.z, connected = true, remoteHuman = true) }
            assertNull(adapter.snapshot().players.single().authenticatedAccount, "matching slot and fingerprint cannot authenticate")
            assertNull(adapter.snapshot().participants.single().authenticatedAccount)
            nextAccount = otherAccount
            assertNull(callbacks.beforeRegistration(replacement, null))
            callbacks.playerRegistered(replacement, "claimed", null)
            assertNotEquals(ids.first(), ids.last())
            val reconnected = adapter.snapshot()
            assertEquals(otherAccount, reconnected.players.single().authenticatedAccount)
            assertEquals(otherAccount, reconnected.participants.single().authenticatedAccount)
            assertEquals(participant.participantId, reconnected.participants.single().participantId)

            callbacks.connectionClosed(replacement, "claimed")
            adapter.drainConnectionEvents()
            val anonymous = RegistrationConnection(RegistrationPlayer(2))
            records = records.map { it.copy(connection = anonymous, player = anonymous.z) }
            nextAccount = null
            assertNull(callbacks.beforeRegistration(anonymous, null))
            callbacks.playerRegistered(anonymous, "claimed", null)
            assertNull(adapter.snapshot().players.single().authenticatedAccount)

            val denied = RegistrationConnection(RegistrationPlayer(9))
            records = records.map { it.copy(connection = denied, player = denied.z, slot = 9) }
            nextAccount = account; allow = false
            assertNull(callbacks.beforeRegistration(denied, null))
            callbacks.playerRegistered(denied, "claimed", null)
            assertEquals(9, slots.last())
            assertEquals(1, reject)
            assertNull(adapter.snapshot().players.single().authenticatedAccount)

            val missingSlot = Any()
            allow = true
            assertNull(callbacks.beforeRegistration(missingSlot, null))
            succeed = { connection -> callbacks.connectionClosed(connection, "claimed"); true }
            callbacks.playerRegistered(missingSlot, "claimed", null)
            assertNull(slots.last())
            assertEquals(2, reject, "close between commit and publication must invalidate the copied principal")
            assertEquals(listOf("registered", "account", "closed"), order.takeLast(3))
            assertEquals(listOf(tserver.game.ConnectionEvent.Kind.REGISTERED),
                adapter.drainConnectionEvents().map { it.kind }, "only the earlier anonymous registration may remain queued")
        } finally { adapter.destroy() }
    }

    @Test fun `registered principal capture is serialized before concurrent admission close`(@TempDir dir: Path) {
        prepareDirectory(dir)
        lateinit var callbacks: Official115CallbackSink
        val connection = RegistrationConnection(RegistrationPlayer(3))
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val closeEntered = java.util.concurrent.CountDownLatch(1)
        val account = tserver.game.AuthenticatedPlayerAccount("account", "host", "subject")
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        val adapter = Official115Adapter(dir) { _, _ -> object : Official115Engine {
            override fun start() {}
            override fun installCallbacks(sink: Official115CallbackSink) { callbacks = sink }
            override fun deferredConnectionClosed(connection: Any) { closeEntered.countDown() }
            override fun connections() = listOf(Official115Connection(connection, connection.z, 3, true, true))
            override fun close() {}
        } }
        adapter.setRegistrationAdmission(object : tserver.game.RegistrationAdmission {
            override fun beforeRegister(connection: tserver.room.ConnectionId, query: String?): String? = null
            override fun registered(connection: tserver.room.ConnectionId): Boolean {
                order += "registered"; entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                return true
            }
            override fun authenticatedAccount(connection: tserver.room.ConnectionId): tserver.game.AuthenticatedPlayerAccount {
                order += "account"; return account
            }
            override fun closed(connection: tserver.room.ConnectionId) { order += "closed" }
        })
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertNull(callbacks.beforeRegistration(connection, null))
            val registered = executor.submit { callbacks.playerRegistered(connection, "name", null) }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val closed = executor.submit { callbacks.connectionClosed(connection, "name") }
            assertTrue(closeEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            release.countDown()
            registered.get(5, java.util.concurrent.TimeUnit.SECONDS)
            closed.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(listOf("registered", "account", "closed"), order)
            assertNull(adapter.snapshot().players.singleOrNull()?.authenticatedAccount)
        } finally { release.countDown(); executor.shutdownNow(); adapter.destroy() }
    }

    private fun prepareDirectory(dir: Path) {
        Files.createDirectory(dir.resolve("assets"))
        Files.createDirectory(dir.resolve("libs"))
        writeEngineJar(dir)
    }

    @Test
    fun `rejected hosting never publishes lobby and can be retried`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var calls = 0
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var active = false
                override val lobbyOpen: Boolean get() = active
                override fun start() { }
                override fun openLobby(): Boolean {
                    active = calls++ > 0
                    return active
                }
                override fun close() { active = false }
            }
        }
        assertEquals(OperationResult.Accepted, adapter.load())
        val first = adapter.openLobby() as OperationResult.Rejected
        assertEquals(RejectReason.OPEN_FAILED, first.reason)
        assertEquals(OperationFailureCode.ENGINE_START_REJECTED, first.detail?.code)
        assertEquals(EnginePhase.READY, adapter.report().phase)
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        assertEquals(EnginePhase.LOBBY, adapter.report().phase)
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    @Test
    fun `uncertain hosting failure closes session instead of retrying`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var closed = false
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                override fun start() { }
                override fun openLobby(): Boolean = throw java.util.concurrent.TimeoutException()
                override fun close() { closed = true }
            }
        }
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Rejected(RejectReason.OPEN_FAILED), adapter.openLobby())
        assertTrue(closed)
        assertEquals(EnginePhase.DESTROYED, adapter.report().phase)
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.openLobby())
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    @Test
    fun `failed stop preserves resources for destroy retry`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var stops = 0
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                override fun start() { }
                override fun close() {
                    if (stops++ == 0) throw java.io.IOException("模拟停止失败")
                }
            }
        }
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Rejected(RejectReason.RELEASE_FAILED), adapter.destroy())
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.load())
        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(2, stops)
    }

    @Test
    fun `empty jar and missing dependency fail inspection but allow retry`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val adapter = testAdapter(dir)
        JarOutputStream(Files.newOutputStream(dir.resolve("game-lib.jar"))).use { }
        assertEquals(OperationResult.Rejected(RejectReason.LOAD_FAILED), adapter.load())
        writeEngineJar(dir, omitCallback = true)
        assertEquals(OperationResult.Rejected(RejectReason.LOAD_FAILED), adapter.load())
        assertEquals(EnginePhase.ABSENT, adapter.report().phase)
        writeEngineJar(dir)
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    private fun writeEngineJar(dir: Path, omitCallback: Boolean = false) {
        val entries = listOf(
            "android/content/Context.class",
            "com/corrodinggames/rts/gameFramework/l.class",
            "com/corrodinggames/rts/game/i.class",
        ) + if (omitCallback) emptyList() else listOf("com/corrodinggames/rts/gameFramework/n.class")
        JarOutputStream(Files.newOutputStream(dir.resolve("game-lib.jar"))).use { jar ->
            for (entry in entries) {
                jar.putNextEntry(JarEntry(entry))
                requireNotNull(javaClass.classLoader.getResourceAsStream(entry)).use { it.copyTo(jar) }
                jar.closeEntry()
            }
        }
    }

    // 最小入口替身不包含完整无头类，使用内部准备入口隔离测试职责。
    private fun testAdapter(dir: Path) = Official115Adapter(dir) { _, _ ->
        object : Official115Engine {
            private var hosting = false
            override val lobbyOpen: Boolean get() = hosting
            override fun openLobby(): Boolean {
                hosting = true
                return true
            }
            override fun start() {
                assertTrue(Thread.currentThread().name.startsWith("tserver-official115-init"))
            }
            override fun close() { hosting = false }
        }
    }

    @Test
    fun `preparation failure releases worker and permits retry`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var attempts = 0
        val threads = mutableListOf<Thread>()
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                override fun start() {
                    threads += Thread.currentThread()
                    if (attempts++ == 0) error("模拟无头准备失败")
                }
                override fun close() { }
            }
        }
        assertEquals(OperationResult.Rejected(RejectReason.LOAD_FAILED), adapter.load())
        // awaitTermination 发布终止状态后，worker 的 Thread.run 仍可能尚未完全返回。
        threads.first().join(1000)
        assertTrue(!threads.first().isAlive)
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(2, attempts)
        assertEquals(OperationResult.Accepted, adapter.destroy())
        threads.forEach { it.join(1000) }
        assertTrue(threads.none { it.isAlive })
    }

    @Test
    fun `destroy is repeatable and closes later operations`() {
        val adapter = Official115Adapter()

        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(EnginePhase.DESTROYED, adapter.report().phase)
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.load())
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.sendChat("x"))
        assertEquals(
            Submission.Rejected(RejectReason.DESTROYED),
            adapter.submit(LockstepCommand(MatchGeneration(0), "spawn", emptyMap(), null)),
        )
    }
    @Test
    fun `snapshot maps sampled roster fields and retires disconnected identities`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var records: List<Official115Connection> = emptyList()
        lateinit var callbacks: Official115CallbackSink
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen: Boolean get() = hosting
                override fun start() { }
                override fun openLobby(): Boolean {
                    hosting = true
                    return true
                }
                override fun installCallbacks(sink: Official115CallbackSink) { callbacks = sink }
                override fun connections(): List<Official115Connection> = records
                override fun close() { hosting = false }
            }
        }
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.openLobby())

        val first = Any()
        val second = Any()
        records = listOf(
            Official115Connection(first, null, 1, true, true, name = "Alice", teamIndex = 1, pingMillis = 42),
            Official115Connection(second, null, 0, true, true, name = "Bob", teamIndex = -1, pingMillis = null),
        )
        val snapshot = adapter.snapshot()
        assertEquals(2, snapshot.players.size)
        val alice = snapshot.players.single { it.slot == 1 }
        assertEquals("Alice", alice.name)
        assertEquals(LobbyTeam.Fixed(1), alice.team)
        assertEquals(42, alice.pingMillis)
        assertEquals(1L, alice.joinSequence)
        val bob = snapshot.players.single { it.slot == 0 }
        // 负队伍值是「自动」的待实测假设；这里固定住当前映射，联机后再改。
        assertEquals(LobbyTeam.Auto, bob.team)
        assertNull(bob.pingMillis)

        // 采样缺失只是待对账，不销毁身份；官方关闭事实才退役当前连接。
        records = emptyList()
        assertTrue(adapter.snapshot().players.isEmpty())
        callbacks.playerRegistered(first, "Alice", null)
        assertEquals(alice.id, adapter.drainConnectionEvents().single().player)
        callbacks.connectionClosed(first, "Alice")
        assertEquals(ConnectionEvent.Kind.CLOSED, adapter.drainConnectionEvents().single().kind)
        // 已关闭连接对象不能被晚到的名册复活；重连使用新的官方连接实例。
        records = listOf(Official115Connection(Any(), null, 1, true, true, name = "Alice"))
        val reconnected = adapter.snapshot().players.single()
        assertEquals(PlayerId("official-115-3"), reconnected.id)
        assertEquals(3L, reconnected.joinSequence)
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    @Test
    fun `chat only reaches the engine while the lobby is open`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val sent = mutableListOf<String>()
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen: Boolean get() = hosting
                override fun start() { }
                override fun openLobby(): Boolean {
                    hosting = true
                    return true
                }
                override fun sendChat(text: String): Boolean {
                    sent += text
                    return true
                }
                override fun close() { hosting = false }
            }
        }
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.sendChat("SERVER: 早"))
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.sendChat("SERVER: 早"))
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        assertEquals(OperationResult.Accepted, adapter.sendChat("SERVER: 欢迎"))
        assertEquals(listOf("SERVER: 欢迎"), sent)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.sendChat("   "))
        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.sendChat("SERVER: 晚"))
    }
    @Test
    fun `controller can add an ai and it shows up in the roster`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val human = Any()
        var teamsLocked: Boolean? = false
        var records: List<Official115Connection> = listOf(
            Official115Connection(human, null, 0, true, true, name = "Alice", teamIndex = 0, pingMillis = 12),
        )
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen: Boolean get() = hosting
                override val teamsLocked: Boolean? get() = teamsLocked
                override fun start() { }
                override fun openLobby(): Boolean {
                    hosting = true
                    return true
                }
                override fun connections(): List<Official115Connection> = records
                override fun assignController(connection: Any?): Boolean = connection != null
                override fun addAi(): Boolean {
                    records = records + Official115Connection(
                        Any(), null, 1, true, false, name = "AI - Hard", teamIndex = 1, pingMillis = -1, ai = true,
                    )
                    return true
                }
                override fun close() { hosting = false }
            }
        }
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        val controller = adapter.snapshot().players.single().id
        assertEquals(
            OperationResult.Accepted,
            adapter.assignController(RoomControllerAssignment(controller, adapter.report().generation)),
        )
        assertEquals(1, adapter.snapshot().players.size)
        assertEquals(false, adapter.snapshot().teamsLocked)
        teamsLocked = true

        val request = LobbyRequest(RoomActor.Player(controller), adapter.report().generation, LobbyAction.AddAi)
        assertEquals(OperationResult.Accepted, adapter.applyLobbyAction(request))
        val after = adapter.snapshot()
        assertEquals(true, after.teamsLocked)
        assertEquals(2, after.players.size)
        val ai = after.players.single { it.ai == true }
        assertEquals(1, ai.slot)
        assertEquals("AI - Hard", ai.name)
        assertEquals(true, ai.connected)
        assertEquals(LobbyTeam.Fixed(1), ai.team)

        assertEquals(
            OperationResult.Rejected(RejectReason.NOT_AUTHORIZED),
            adapter.applyLobbyAction(LobbyRequest(RoomActor.Player(PlayerId("someone-else")), adapter.report().generation, LobbyAction.AddAi)),
        )
        assertEquals(
            OperationResult.Rejected(RejectReason.STALE_GENERATION),
            adapter.applyLobbyAction(LobbyRequest(RoomActor.Player(controller), MatchGeneration(9), LobbyAction.AddAi)),
        )
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }
    @Test
    fun `entering a match advances the generation and retires older requests`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val human = Any()
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen: Boolean get() = hosting
                override fun start() { }
                override fun openLobby(): Boolean {
                    hosting = true
                    return true
                }
                override fun connections(): List<Official115Connection> =
                    listOf(Official115Connection(human, null, 0, true, true, name = "Alice"))
                override fun assignController(connection: Any?): Boolean = connection != null
                override fun startMatch(): Boolean = true
                override fun startMatchAsController(connection: Any?): Boolean = startMatch()
                override fun close() { hosting = false }
            }
        }
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        val controller = adapter.snapshot().players.single().id
        assertEquals(
            OperationResult.Accepted,
            adapter.assignController(RoomControllerAssignment(controller, adapter.report().generation)),
        )
        assertEquals(MatchGeneration(0), adapter.report().generation)

        assertEquals(
            OperationResult.Accepted,
            adapter.startMatchAsController(ControllerStartRequest(controller, MatchGeneration(0))),
        )
        assertEquals(MatchGeneration(1), adapter.report().generation)
        assertEquals(1L, adapter.snapshot().players.single().generation.value)

        // 旧代次的房间操作在开局后失效。
        assertEquals(
            OperationResult.Rejected(RejectReason.STALE_GENERATION),
            adapter.applyLobbyAction(LobbyRequest(RoomActor.Player(controller), MatchGeneration(0), LobbyAction.AddAi)),
        )
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }
    @Test
    fun `guarded start forwards final facts and preserves an execution not started rejection`(@TempDir dir: Path) {
        val engine = LobbySettingsEngine()
        val adapter = lobbySettingsAdapter(dir, engine)
        try {
            val expected = lobbySettingsGuard(adapter)
            val stale = OperationResult.Rejected(RejectReason.INVALID_STATE, operationRejectionDetail(
                OperationFailureCode.STALE_FACTS, "start-guard",
                mapOf(EXECUTION_NOT_STARTED to "true", "reason" to "precondition_changed")))
            engine.guardedStartResult = stale
            val generation = adapter.report().generation

            assertEquals(stale, adapter.startMatch(expected))
            assertEquals(1, engine.guardedStartCalls)
            assertEquals(0, engine.unguardedStartCalls)
            assertEquals(generation, adapter.report().generation)
        } finally { adapter.destroy() }
    }

    @Test
    fun `lobby settings reject invalid or empty batches without entering either writer`(@TempDir dir: Path) {
        val engine = LobbySettingsEngine()
        val adapter = lobbySettingsAdapter(dir, engine)
        try {
            val expected = lobbySettingsGuard(adapter)
            val invalid = buildList {
                add(LobbySettingsPatch())
                for (index in listOf(-1, 9, 4000, Int.MAX_VALUE))
                    add(LobbySettingsPatch(startingCredits = StartingCredits.Preset(index), sharedControl = true))
                for (units in listOf("-1", "256", "2147483648", "", " 1 ", "1.0", "abc"))
                    add(LobbySettingsPatch(startingUnits = StartingUnitsId(units), sharedControl = true))
                for (income in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -0f, -1f))
                    add(LobbySettingsPatch(incomeMultiplier = income, sharedControl = true))
                for (cap in listOf(-1, 0, 1_000_001, Int.MAX_VALUE))
                    add(LobbySettingsPatch(unitCap = cap, sharedControl = true))
            }
            for (patch in invalid) {
                val request = LobbyRequest(RoomActor.Server, expected.generation, LobbyAction.UpdateSettings(patch))
                assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.applyLobbyAction(request), patch.toString())
                assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE, operationRejectionDetail(
                    OperationFailureCode.POLICY_DENIED, "lobby-guard", mapOf(EXECUTION_NOT_STARTED to "true"))),
                    adapter.applyGuardedLobbyAction(request, expected), patch.toString())
                assertTrue(engine.applied.isEmpty(), "A rejected batch must not partially write: $patch")
                assertEquals(0, engine.guardCalls, "Validation must finish before the final-lock operation: $patch")
            }
        } finally { adapter.destroy() }
    }

    @Test
    fun `lobby settings preserve boundaries raw unit ids and ordered single batch writes`(@TempDir dir: Path) {
        val engine = LobbySettingsEngine()
        val adapter = lobbySettingsAdapter(dir, engine)
        try {
            val expected = lobbySettingsGuard(adapter)
            val cases = buildList<Pair<LobbySettingsPatch, Map<String, String>>> {
                add(LobbySettingsPatch(startingCredits = StartingCredits.Default) to mapOf("starting_credits" to "0"))
                for (index in listOf(0, 8))
                    add(LobbySettingsPatch(startingCredits = StartingCredits.Preset(index)) to mapOf("starting_credits" to "$index"))
                for (units in listOf("0", "255", "+1", "01", "-0"))
                    add(LobbySettingsPatch(startingUnits = StartingUnitsId(units)) to mapOf("starting_units" to units))
                for (income in listOf(Float.MIN_VALUE, 1f, Float.MAX_VALUE))
                    add(LobbySettingsPatch(incomeMultiplier = income) to mapOf("income_multiplier" to income.toString()))
                for (cap in listOf(1, 1_000_000))
                    add(LobbySettingsPatch(unitCap = cap) to mapOf("unit_cap" to cap.toString()))
                add(LobbySettingsPatch(startingCredits = StartingCredits.Preset(8), fog = FogMode.LINE_OF_SIGHT,
                    aiDifficulty = AiDifficulty.VERY_EASY, startingUnits = StartingUnitsId("01"), incomeMultiplier = 2.5f,
                    noNukes = false, sharedControl = false, teamsLocked = false, fixedTeams = false,
                    allowSpectators = false, revealedMap = false, roomLocked = false, unitCap = 1_000_000) to linkedMapOf(
                    "starting_credits" to "8", "fog" to "2", "ai_difficulty" to "-2", "starting_units" to "01",
                    "income_multiplier" to "2.5", "no_nukes" to "false", "shared_control" to "false",
                    "team_lock" to "false", "fixed_ally_teams" to "false", "allow_spectators" to "false",
                    "revealed_map" to "false", "room_lock" to "false", "unit_cap" to "1000000"))
            }
            for ((patch, rules) in cases) {
                engine.applied.clear()
                engine.guardCalls = 0
                val request = LobbyRequest(RoomActor.Server, expected.generation, LobbyAction.UpdateSettings(patch))
                assertEquals(OperationResult.Accepted, adapter.applyLobbyAction(request), patch.toString())
                assertEquals(listOf(rules.entries.toList()), engine.applied.map { it.entries.toList() })
                assertEquals(0, engine.guardCalls)
                assertEquals(OperationResult.Accepted, adapter.applyGuardedLobbyAction(request, expected), patch.toString())
                assertEquals(listOf(rules.entries.toList(), rules.entries.toList()), engine.applied.map { it.entries.toList() })
                assertEquals(1, engine.guardCalls, "The guarded path must enter the final lock exactly once")
            }
        } finally { adapter.destroy() }
    }

    @Test
    fun `lobby settings keep ordinary and guarded unconfirmed writer receipts distinct`(@TempDir dir: Path) {
        val engine = LobbySettingsEngine().apply { rulesResult = false }
        val adapter = lobbySettingsAdapter(dir, engine)
        try {
            val expected = lobbySettingsGuard(adapter)
            val request = LobbyRequest(RoomActor.Server, expected.generation,
                LobbyAction.UpdateSettings(LobbySettingsPatch(noNukes = false)))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.applyLobbyAction(request))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE, operationRejectionDetail(
                OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED, "lobby-settings")),
                adapter.applyGuardedLobbyAction(request, expected))
            assertEquals(listOf(mapOf("no_nukes" to "false"), mapOf("no_nukes" to "false")), engine.applied)
            assertEquals(1, engine.guardCalls)
        } finally { adapter.destroy() }
    }

    @Test
    fun `lobby settings do not recast ordinary exceptions or retry uncertain guarded writes`(@TempDir dir: Path) {
        val engine = LobbySettingsEngine()
        val adapter = lobbySettingsAdapter(dir, engine)
        try {
            val expected = lobbySettingsGuard(adapter)
            val request = LobbyRequest(RoomActor.Server, expected.generation,
                LobbyAction.UpdateSettings(LobbySettingsPatch(unitCap = 500)))
            val ordinaryFailure = java.io.IOException("writer receipt lost")
            engine.ruleFailure = ordinaryFailure
            assertSame(ordinaryFailure, assertThrows(java.io.IOException::class.java) { adapter.applyLobbyAction(request) })
            assertEquals(1, engine.applied.size)
            assertEquals(0, engine.guardCalls)
            for (failure in listOf(java.io.IOException("broadcast receipt lost"), InterruptedException("cancelled"))) {
                assertFalse(Thread.currentThread().isInterrupted)
                engine.ruleFailure = failure
                val before = engine.applied.size
                try {
                    assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE, operationRejectionDetail(
                        OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED, "lobby-guard",
                        mapOf("failure" to failure.javaClass.simpleName))), adapter.applyGuardedLobbyAction(request, expected))
                    assertEquals(before + 1, engine.applied.size, "Unconfirmed writes must not retry")
                    assertEquals(failure is InterruptedException, Thread.currentThread().isInterrupted)
                } finally { Thread.interrupted() }
            }
            assertEquals(2, engine.guardCalls)
        } finally { adapter.destroy() }
    }

    @Test
    fun `lobby settings preserve final guard refusals and uncertain guard failures without fallback`(@TempDir dir: Path) {
        val engine = LobbySettingsEngine()
        val adapter = lobbySettingsAdapter(dir, engine)
        try {
            val expected = lobbySettingsGuard(adapter)
            val request = LobbyRequest(RoomActor.Server, expected.generation,
                LobbyAction.UpdateSettings(LobbySettingsPatch(sharedControl = false)))
            val refusal = OperationResult.Rejected(RejectReason.INVALID_STATE, operationRejectionDetail(
                OperationFailureCode.STALE_FACTS, "lobby-guard", mapOf(EXECUTION_NOT_STARTED to "true")))
            engine.guardResult = refusal
            assertSame(refusal, adapter.applyGuardedLobbyAction(request, expected))
            engine.guardResult = null
            engine.guardFailure = java.io.IOException("final lock failed")
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE, operationRejectionDetail(
                OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED, "lobby-guard", mapOf("failure" to "IOException"))),
                adapter.applyGuardedLobbyAction(request, expected))
            assertTrue(engine.applied.isEmpty())
            assertEquals(2, engine.guardCalls)
        } finally { adapter.destroy() }
    }

    @Test
    fun `lobby settings map routing keeps unsupported and unknown outcomes ahead of rule validation`(@TempDir dir: Path) {
        val engine = LobbySettingsEngine()
        val adapter = lobbySettingsAdapter(dir, engine)
        try {
            val expected = lobbySettingsGuard(adapter)
            val map = LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("maps/skirmish/x.tmx"))
            for (patch in listOf(LobbySettingsPatch(map = map, noNukes = false),
                LobbySettingsPatch(map = map, unitCap = 0),
                LobbySettingsPatch(map = LobbyMapSelection(LobbyMapType.SAVED_GAME, LobbyMapId("save"))))) {
                val request = LobbyRequest(RoomActor.Server, expected.generation, LobbyAction.UpdateSettings(patch))
                assertEquals(OperationResult.Rejected(RejectReason.UNSUPPORTED), adapter.applyLobbyAction(request))
                assertEquals(OperationResult.Rejected(RejectReason.UNSUPPORTED), adapter.applyGuardedLobbyAction(request, expected))
            }
            val unknown = LobbyRequest(RoomActor.Server, expected.generation,
                LobbyAction.UpdateSettings(LobbySettingsPatch(map = LobbyMapSelection(LobbyMapType.CUSTOM, LobbyMapId("missing")))))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), adapter.applyLobbyAction(unknown))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE, operationRejectionDetail(
                OperationFailureCode.MAP_NOT_SELECTED, "lobby-guard", mapOf(EXECUTION_NOT_STARTED to "true"))),
                adapter.applyGuardedLobbyAction(unknown, expected))
            assertEquals(0, engine.guardCalls)
            assertTrue(engine.applied.isEmpty())
            assertTrue(engine.selected.isEmpty())
            val known = LobbyRequest(RoomActor.Server, expected.generation, LobbyAction.UpdateSettings(LobbySettingsPatch(map = map)))
            assertEquals(OperationResult.Accepted, adapter.applyLobbyAction(known))
            assertEquals(OperationResult.Accepted, adapter.applyGuardedLobbyAction(known, expected))
            assertEquals(listOf(map, map), engine.selected.map { it.selection() })
            assertEquals(1, engine.guardCalls)
            assertTrue(engine.applied.isEmpty())
        } finally { adapter.destroy() }
    }

    private fun lobbySettingsAdapter(dir: Path, engine: LobbySettingsEngine): Official115Adapter {
        prepareDirectory(dir)
        Files.createDirectories(dir.resolve("assets/maps/skirmish"))
        Files.writeString(dir.resolve("assets/maps/skirmish/x.tmx"), "", java.nio.charset.StandardCharsets.UTF_8)
        val adapter = Official115Adapter(dir) { _, _ -> engine }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            return adapter
        } catch (failure: Throwable) {
            adapter.destroy()
            throw failure
        }
    }

    private fun lobbySettingsGuard(adapter: Official115Adapter): LobbyWritePrecondition {
        val roster = adapter.snapshot()
        assertTrue(roster.players.isEmpty())
        return LobbyWritePrecondition(roster.sessionId, requireNotNull(adapter.messageSnapshot()).instanceId, roster.generation,
            roster.controller, emptyList(), roster.lobbySettings, roster.teamsLocked, roster.lobbyRules)
    }

    private class LobbySettingsEngine : Official115Engine {
        private var hosting = false
        override val lobbyOpen get() = hosting
        override val guardedLobbySupported get() = true
        override val teamsLocked get() = false
        override val lobbySettings = LobbySettings(
            LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("maps/skirmish/x.tmx")),
            AiDifficulty.NORMAL, StartingUnitsId("1"), FogMode.BASIC, StartingCredits.Default, 1f, false, false)
        private val rules = LobbyRulesObservation(fixedTeams = false, allowSpectators = true, capacity = 10)
        override fun observe(reportObserver: (Official115ReportFacts) -> Unit) =
            super<Official115Engine>.observe(reportObserver).copy(lobbyRules = rules)
        val applied = mutableListOf<Map<String, String>>()
        val selected = mutableListOf<Official115MapEntry>()
        var guardCalls = 0
        var guardedStartCalls = 0
        var unguardedStartCalls = 0
        var guardedStartResult: OperationResult? = null
        var rulesResult = true
        var ruleFailure: Exception? = null
        var guardResult: OperationResult? = null
        var guardFailure: Exception? = null
        override fun start() {}
        override fun openLobby(): Boolean { hosting = true; return true }
        override fun applyRoomRules(rules: Map<String, String>): Boolean {
            applied += LinkedHashMap(rules)
            ruleFailure?.let { throw it }
            return rulesResult
        }
        override fun selectMap(entry: Official115MapEntry, connection: Any?): Boolean {
            assertNull(connection)
            selected += entry
            return true
        }
        override fun guardedLobbyOperation(expected: Official115LobbyGuard, op: () -> OperationResult): OperationResult {
            guardCalls++
            assertExpectedGuard(expected)
            guardResult?.let { return it }
            guardFailure?.let { throw it }
            return op()
        }
        override fun startMatchResult(expected: Official115LobbyGuard,
            observe: (Official115ReportFacts) -> Unit): OperationResult {
            guardedStartCalls++
            assertExpectedGuard(expected)
            return guardedStartResult ?: OperationResult.Rejected(RejectReason.UNSUPPORTED)
        }
        override fun startMatchResult(observe: (Official115ReportFacts) -> Unit): OperationResult {
            unguardedStartCalls++
            return OperationResult.Accepted
        }
        private fun assertExpectedGuard(expected: Official115LobbyGuard) {
            assertTrue(expected.members.isEmpty())
            assertNull(expected.controller)
            assertEquals(lobbySettings, expected.settings)
            assertEquals(teamsLocked, expected.teamsLocked)
            assertEquals(rules, expected.rules)
        }
        override fun close() { hosting = false }
    }

    @Test
    fun `room rules and catalog map reach the engine while unknown maps are rejected`(@TempDir dir: Path) {
        prepareDirectory(dir)
        Files.createDirectories(dir.resolve("assets/maps/skirmish"))
        Files.writeString(dir.resolve("assets/maps/skirmish/x.tmx"), "")
        val mapsDir = Files.createDirectories(dir.resolve("user-maps"))
        Files.writeString(mapsDir.resolve("Custom Trial.tmx"), "")
        val human = Any()
        val applied = mutableListOf<Map<String, String>>()
        val selected = mutableListOf<Official115MapEntry>()
        lateinit var callbacks: Official115CallbackSink
        val adapter = Official115Adapter(dir, customMapsDir = mapsDir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen: Boolean get() = hosting
                override fun start() { }
                override fun installCallbacks(sink: Official115CallbackSink) { callbacks = sink }
                override fun openLobby(): Boolean {
                    hosting = true
                    return true
                }
                override fun connections(): List<Official115Connection> =
                    listOf(Official115Connection(human, null, 0, true, true, name = "Alice"))
                override fun assignController(connection: Any?): Boolean = connection != null
                override fun applyRoomRules(rules: Map<String, String>): Boolean {
                    applied += rules
                    return true
                }
                override fun selectMap(entry: Official115MapEntry, connection: Any?): Boolean {
                    assertTrue(connection == null || connection === human)
                    selected += entry
                    return true
                }
                override fun close() { hosting = false }
            }
        }
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        val controller = adapter.snapshot().players.single().id
        assertEquals(
            OperationResult.Accepted,
            adapter.assignController(RoomControllerAssignment(controller, adapter.report().generation)),
        )

        val noNukes = Official115LobbySettings.patch("nukes", "false")!!
        assertEquals(
            OperationResult.Accepted,
            adapter.applyLobbyAction(
                LobbyRequest(RoomActor.Player(controller), adapter.report().generation, LobbyAction.UpdateSettings(noNukes)),
            ),
        )
        assertEquals(mapOf("no_nukes" to "true"), applied.single())

        // 只有目录中已存在的地图才能进入引擎。
        val withMap = LobbySettingsPatch(
            map = LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("maps/skirmish/x.tmx")),
        )
        assertEquals(
            OperationResult.Accepted,
            adapter.applyLobbyAction(
                LobbyRequest(RoomActor.Player(controller), adapter.report().generation, LobbyAction.UpdateSettings(withMap)),
            ),
        )
        assertEquals("maps/skirmish/x.tmx", selected.single().enginePath)
        val unknown = withMap.copy(map = LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("maps/skirmish/missing.tmx")))
        assertEquals(
            OperationResult.Rejected(RejectReason.INVALID_ARGUMENT),
            adapter.applyLobbyAction(LobbyRequest(RoomActor.Player(controller), adapter.report().generation, LobbyAction.UpdateSettings(unknown))),
        )
        assertEquals(1, selected.size)
        assertEquals(false, callbacks.chat(human, "Alice", "-qc -map 'Custom Trial'"))
        val request = adapter.drainLobbyRequests().single()
        assertEquals(LobbyMapType.CUSTOM, (request.action as LobbyAction.UpdateSettings).patch.map!!.type)
        assertEquals(OperationResult.Accepted, adapter.applyLobbyAction(request))
        assertEquals("Custom Trial.tmx", selected.last().enginePath)
        // 代理房主切换类型可能发送 null，不应被当成地图名，也不生成房间操作。
        assertEquals(false, callbacks.chat(human, "Alice", "-qc -map ['null']"))
        assertEquals(emptyList<LobbyRequest>(), adapter.drainLobbyRequests())
        assertEquals(OperationResult.Accepted, adapter.applyLobbyAction(
            LobbyRequest(RoomActor.Server, adapter.report().generation, LobbyAction.UpdateSettings(withMap)),
        ))
        assertEquals("maps/skirmish/x.tmx", selected.last().enginePath)
        val saved = LobbySettingsPatch(map = LobbyMapSelection(LobbyMapType.SAVED_GAME, LobbyMapId("save")))
        assertEquals(OperationResult.Rejected(RejectReason.UNSUPPORTED), adapter.applyLobbyAction(
            LobbyRequest(RoomActor.Player(controller), adapter.report().generation, LobbyAction.UpdateSettings(saved)),
        ))
        assertEquals(1, applied.size)
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    @Test
    fun `custom text uses trusted connection identities bounded queue and private replies`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val human = Any()
        var connected = true
        lateinit var callbacks: Official115CallbackSink
        val sent = mutableListOf<Pair<Any, String>>()
        val adapter = Official115Adapter(dir, commandPrefixes = listOf(".", "..", "/")) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen get() = hosting
                override fun start() { }
                override fun openLobby(): Boolean { hosting = true; return true }
                override fun installCallbacks(sink: Official115CallbackSink) { callbacks = sink }
                override fun connections() = listOf(Official115Connection(human, null, 0, connected, true))
                override fun sendPrivateChat(connection: Any, text: String): Boolean {
                    if (!connected || connection !== human) return false
                    sent += connection to text
                    return true
                }
                override fun sendChat(text: String): Boolean = error("不能广播命令回执")
                override fun close() { hosting = false }
            }
        }
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        val player = adapter.snapshot().players.single().id
        assertTrue(callbacks.chat(human, "ignored", "start"))
        assertTrue(adapter.drainStartRequests().isEmpty())
        val observed = adapter.drainPlayerTextInputs().single()
        assertFalse(observed.dispatchCommand)
        assertEquals("start", observed.rawText)
        assertTrue(adapter.roomRequestReceipts().isEmpty(), "ordinary input must not acquire command receipts")
        assertEquals(false, callbacks.chat(Any(), "spoofed", ".help"))
        assertTrue(adapter.drainTextCommands().isEmpty())
        assertEquals(false, callbacks.chat(human, "spoofed", "..help"))
        val input = adapter.drainTextCommands().single()
        assertEquals(player, input.player)
        assertEquals("help", input.text)
        repeat(20) { callbacks.chat(human, "ignored", "/status") }
        assertEquals(8, adapter.drainTextCommands().size)
        repeat(70) { callbacks.chat(human, "ignored", " ") }
        val overflowInputs = adapter.drainPlayerTextInputs()
        assertEquals(64, overflowInputs.count { it.historyComplete })
        assertTrue(overflowInputs.all { !it.dispatchCommand })
        assertTrue(overflowInputs.any { !it.historyComplete }, "overflow must conservatively invalidate pending intents")
        assertEquals(OperationResult.Accepted, adapter.sendPrivateChat(player, input.generation, "only you"))
        assertEquals(listOf(human to "only you"), sent)
        assertEquals(OperationResult.Rejected(RejectReason.STALE_GENERATION),
            adapter.sendPrivateChat(player, MatchGeneration(99), "stale"))
        connected = false
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE),
            adapter.sendPrivateChat(player, input.generation, "offline"))
        assertEquals(1, sent.size)
        adapter.destroy()
    }

    @Test
    fun `return announcement management defaults off and bridges to one official call`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var matching = false
        var requests = 0
        val managedChanges = mutableListOf<Boolean>()
        val human = Any()
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen get() = hosting
                override val inMatch get() = matching
                override fun start() {}
                override fun openLobby(): Boolean { hosting = true; return true }
                override fun startMatch(): Boolean { matching = true; return true }
                override fun startMatchAsController(connection: Any?): Boolean = startMatch()
                override fun returnToLobby(delaySeconds: Int): Boolean { requests++; return true }
                override fun assignController(connection: Any?): Boolean = connection != null
                override fun setReturnAnnouncementsManaged(enabled: Boolean) { managedChanges += enabled }
                override fun connections() = listOf(Official115Connection(human, Any(), 0, true, true))
                override fun close() { hosting = false }
            }
        }
        try {
            assertEquals(OperationResult.Accepted, adapter.load())
            // 默认 false：加载时也把原版通知的透传状态交给引擎。
            assertEquals(listOf(false), managedChanges)
            adapter.setReturnAnnouncementsManaged(true)
            assertEquals(listOf(false, true), managedChanges)
            assertEquals(OperationResult.Accepted, adapter.openLobby())
            val controller = adapter.snapshot().players.single().id
            adapter.assignController(RoomControllerAssignment(controller, adapter.report().generation))
            adapter.startMatchAsController(ControllerStartRequest(controller, adapter.report().generation))
            assertEquals(OperationResult.Accepted, adapter.returnToLobby(3))
            assertEquals(OperationResult.Accepted, adapter.returnToLobby(3))
            // 重复返厅请求不能重复调用官方 d(float)。
            assertEquals(1, requests)
            adapter.setReturnAnnouncementsManaged(false)
            assertEquals(listOf(false, true, false), managedChanges)
        } finally {
            adapter.destroy()
        }
    }
}
