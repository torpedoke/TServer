package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.application.RoomContext
import tserver.api.room.*
import tserver.api.RoomStartResult
import tserver.game.OperationResult
import tserver.room.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.application.*
import java.util.UUID

class OfficialGameComponentTest {
    private val server = ServerRef(ClusterId("test"), ServerId("official"))
    private fun ref() = RoomRef(server, RoomInstanceId(UUID.randomUUID().toString()))

    @Test fun `composed game preserves deferred cleanup and restart`() {
        val games = mutableListOf<FakeGame>()
        val host = RoomHost {
            ComposedGameRoom(server, ::ref, OfficialRoomMode.GAME, OfficialRoomFactory { _, _ ->
                val game = FakeGame().also { games += it }
                HostedGameRoom(GameSession(game.ports()), null, null)
            }, null)
        }
        assertEquals(OperationResult.Accepted, host.open())
        assertTrue(host.room!!.admissionOpen())
        host.room!!.step()
        games.single().deferDestroy = true
        host.restart()
        assertEquals(HostState.CLOSING, host.state)
        host.pollClose()
        assertEquals(1, games.size)
        games.single().completeDeferredDestroy()
        host.pollClose()
        assertEquals(HostState.OPEN, host.state)
        assertEquals(2, games.size)
        assertEquals(OperationResult.Accepted, host.shutdown())
    }

    @Test fun `official capabilities enforce generation and start guard`() {
        val game = FakeGame()
        var guarded = 0
        val builder = RoomCompositionBuilder()
        builder.registerHostComponent(OfficialGameComponent.definition(OfficialRoomMode.GAME)) {
            OfficialGameComponent(OfficialRoomMode.GAME, OfficialRoomFactory { _, _ ->
                HostedGameRoom(GameSession(game.ports(), startGuard = { guarded++; it() }), null, null)
            })
        }
        lateinit var start: RoomStartGameCapability
        lateinit var state: RoomAuthoritativeGameCapability
        val probe = RoomComponentDefinition(RoomComponentId("core.probe"), emptySet(),
            setOf(StandardRoomCapabilityContracts.START_GAME, StandardRoomCapabilityContracts.AUTHORITATIVE_GAME))
        builder.registerHostComponent(probe) {
            object : RoomComponent {
                override fun start(context: RoomComponentContext) {
                    start = context.require(StandardRoomCapabilityContracts.START_GAME)
                    state = context.require(StandardRoomCapabilityContracts.AUTHORITATIVE_GAME)
                }
                override fun close(context: RoomCleanupContext) {}
            }
        }
        val host = ComposedRoomHost(server, builder.plan(StandardRoomTypes.GAME, setOf(probe.id)))
        assertTrue(host.open() is RoomResult.Value)
        assertEquals(RoomStartResult.STALE, start.requestStart(RoomContext("old", 0)))
        assertEquals(RoomStartResult.ACCEPTED, start.requestStart(state.state().context!!))
        assertEquals(1, guarded)
        assertTrue(host.shutdown() is RoomResult.Value)
        builder.close()
    }

    @Test fun `detailed stale start facts map to public stale result`() {
        val game = FakeGame().apply {
            startResult = OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE,
                tserver.game.OperationRejectionDetail(tserver.game.OperationFailureCode.STALE_FACTS,
                    "start-guard", mapOf(tserver.game.EXECUTION_NOT_STARTED to "true")))
        }
        val builder = RoomCompositionBuilder()
        builder.registerHostComponent(OfficialGameComponent.definition(OfficialRoomMode.GAME)) {
            OfficialGameComponent(OfficialRoomMode.GAME, OfficialRoomFactory { _, _ ->
                HostedGameRoom(GameSession(game.ports()), null, null)
            })
        }
        lateinit var start: RoomStartGameCapability
        lateinit var state: RoomAuthoritativeGameCapability
        val probe = RoomComponentDefinition(RoomComponentId("core.start-probe"), emptySet(),
            setOf(StandardRoomCapabilityContracts.START_GAME, StandardRoomCapabilityContracts.AUTHORITATIVE_GAME))
        builder.registerHostComponent(probe) {
            object : RoomComponent {
                override fun start(context: RoomComponentContext) {
                    start = context.require(StandardRoomCapabilityContracts.START_GAME)
                    state = context.require(StandardRoomCapabilityContracts.AUTHORITATIVE_GAME)
                }
                override fun close(context: RoomCleanupContext) {}
            }
        }
        val host = ComposedRoomHost(server, builder.plan(StandardRoomTypes.GAME, setOf(probe.id)))
        assertTrue(host.open() is RoomResult.Value)
        assertEquals(RoomStartResult.STALE, start.requestStart(state.state().context!!))
        assertTrue(host.shutdown() is RoomResult.Value)
        builder.close()
    }

    @Test fun `legacy and composition plugins enable exactly once`(@org.junit.jupiter.api.io.TempDir root: java.nio.file.Path) {
        val directory = root.resolve("plugins")
        tserver.runtime.PluginTestJars.write(directory, "legacy.jar", "legacy", example.plugin.CompositionProbePlugin::class.java)
        tserver.runtime.PluginTestJars.write(directory, "composed.jar", "composed", example.plugin.CompositionProbePlugin::class.java)
        val jar = directory.resolve("composed.jar")
        val uri = java.net.URI.create("jar:" + jar.toUri())
        java.nio.file.FileSystems.newFileSystem(uri, emptyMap<String, Any>()).use { fs ->
            java.nio.file.Files.writeString(fs.getPath("/tserver-plugin.properties"),
                "\nroom-capabilities.required=core.game.authoritative@1\n", java.nio.file.StandardOpenOption.APPEND)
        }
        val catalog = tserver.runtime.plugin.PluginCatalog.scan(directory)
        val room = ComposedGameRoom(server, ::ref, OfficialRoomMode.GAME, OfficialRoomFactory { _, _ ->
            HostedGameRoom(GameSession(FakeGame().ports()), root, catalog, requiredPlugins = setOf("legacy"))
        }, ComposedRoomPlugins(directory, catalog, setOf("composed")))
        assertEquals(OperationResult.Accepted, room.open())
        assertTrue(java.nio.file.Files.exists(directory.resolve("legacy/enabled.txt")))
        assertTrue(java.nio.file.Files.exists(directory.resolve("composed/enabled.txt")))
        assertEquals(OperationResult.Accepted, room.close())
    }

    @Test fun `lobby component cannot be installed in strict entry`() {
        val builder = RoomCompositionBuilder()
        builder.registerHostComponent(OfficialGameComponent.definition(OfficialRoomMode.LOBBY)) { error("must not create") }
        assertEquals("TYPE_FORBIDDEN", assertThrows(RoomAssemblyException::class.java) {
            builder.plan(StandardRoomTypes.ENTRY, setOf(StandardRoomComponents.OFFICIAL_LOBBY), false)
        }.code)
        val plan = builder.plan(StandardRoomTypes.ROOM, setOf(StandardRoomComponents.OFFICIAL_LOBBY))
        assertFalse(StandardRoomCapabilities.START_GAME in plan.capabilities)
        assertFalse(StandardRoomCapabilities.AUTHORITATIVE_GAME in plan.capabilities)
        builder.close()
    }
}
