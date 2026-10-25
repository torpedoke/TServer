package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.ControllerStartRequest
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
import tserver.game.MatchGeneration
import tserver.game.MessageAppearance
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.game.Submission
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarOutputStream
import java.util.jar.JarEntry

class Official115AdapterTest {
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
                    team: LobbyTeam?): OperationResult {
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

            // 未实现的 self 路径继续原版处理；管理路径不能借参数改别人。
            assertTrue(callback.chat(guest, "ignored", "-qc -self_move 3 -1"))
            assertTrue(adapter.drainLobbyRequests().isEmpty())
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
        assertEquals(OperationResult.Rejected(RejectReason.OPEN_FAILED), adapter.openLobby())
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
        assertTrue(!threads.first().isAlive)
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(2, attempts)
        assertEquals(OperationResult.Accepted, adapter.destroy())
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
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen: Boolean get() = hosting
                override fun start() { }
                override fun openLobby(): Boolean {
                    hosting = true
                    return true
                }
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

        // 断开即退役身份；重连是一个新身份，序号继续递增而不是复用。
        records = emptyList()
        assertTrue(adapter.snapshot().players.isEmpty())
        records = listOf(Official115Connection(first, null, 1, true, true, name = "Alice"))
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
        var records: List<Official115Connection> = listOf(
            Official115Connection(human, null, 0, true, true, name = "Alice", teamIndex = 0, pingMillis = 12),
        )
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var hosting = false
                override val lobbyOpen: Boolean get() = hosting
                override fun start() { }
                override fun openLobby(): Boolean {
                    hosting = true
                    return true
                }
                override fun connections(): List<Official115Connection> = records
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

        val request = LobbyRequest(RoomActor.Player(controller), adapter.report().generation, LobbyAction.AddAi)
        assertEquals(OperationResult.Accepted, adapter.applyLobbyAction(request))
        val after = adapter.snapshot()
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
                override fun startMatch(): Boolean = true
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
        assertEquals(false, callbacks.chat(Any(), "spoofed", ".help"))
        assertTrue(adapter.drainTextCommands().isEmpty())
        assertEquals(false, callbacks.chat(human, "spoofed", "..help"))
        val input = adapter.drainTextCommands().single()
        assertEquals(player, input.player)
        assertEquals("help", input.text)
        repeat(20) { callbacks.chat(human, "ignored", "/status") }
        assertEquals(8, adapter.drainTextCommands().size)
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


}
