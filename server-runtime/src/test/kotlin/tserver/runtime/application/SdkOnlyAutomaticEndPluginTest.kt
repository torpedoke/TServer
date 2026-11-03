package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.api.policy.PolicyId
import tserver.api.policy.PolicySelection
import tserver.game.*
import tserver.room.*
import tserver.runtime.CurrentSdkPluginJar
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.SessionEndReason
import tserver.runtime.command.SessionCommands
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginHost
import tserver.runtime.policy.RoomPolicyRuntime
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** Compiles against the current SDK and loads through the production descriptor and classloader path. */
class SdkOnlyAutomaticEndPluginTest {
    @Test fun `SDK-only independent jar selects deadline policy with default rules disabled`(@TempDir directory: Path) {
        CurrentSdkPluginJar.compile(directory, "/sdk/DeadlinePlugin.java.txt",
            "external-deadline", "example.sdk.DeadlinePlugin",
            requiredHostCapabilities = setOf("core.room.policies"))
        val catalog = PluginCatalog.scan(directory)
        assertEquals(listOf("external-deadline"), catalog.descriptors.map { it.id })
        assertEquals(listOf(PluginApiLevel.CURRENT), catalog.descriptors.map { it.apiVersion })
        var nanos = 0L
        val game = FakeGame().apply {
            phase = EnginePhase.IN_MATCH
            deferReturn = true
            players = listOf(PlayerView(PlayerId("human"), generation, 0, true, true, 1))
        }
        val origin = MatchTimeOrigin("actual-match", Instant.EPOCH, 0)
        val lifecycle = object : HostLifecycle by game { override fun report() = game.report().copy(matchTimeOrigin = origin) }
        val runtime = RoomPolicyRuntime(ROOM, clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), nanoTime = { nanos })
        val session = GameSession(game.ports().copy(lifecycle = lifecycle), policyRuntime = runtime, lifecycleNanoTime = { nanos })
        val auto = RoomAutoReturn(RoomAutoReturnPolicy(ResultReturnPolicy.DISABLED, emptyGrace = Duration.ZERO), { nanos }, runtime)
        SessionMessages(SessionMessageTransport(session)).use { messages ->
            SessionCommands(session, messages).use { commands ->
                PluginHost(directory, commands, catalog = catalog, policyRuntime = runtime).use { host ->
                    host.start()
                    assertEquals(setOf("external-deadline"), host.enabledPluginIds())
                    nanos = Duration.ofSeconds(30).toNanos()
                    auto.observe(session, game.snapshot())
                    assertEquals(0, game.returnCalls, "an installed but unselected provider must not take over even after its deadline")
                    runtime.select(PolicySelection(automaticEnd = PolicyId("external-deadline", "deadline")))
                    runtime.requireValidSelection()
                    auto.observe(session, game.snapshot())
                    assertEquals(1, game.returnCalls)
                    assertEquals(2, game.lastReturnDelay)
                    assertEquals(SessionEndReason.POLICY, session.lifecycleStatus()?.request?.reason)
                    assertNull(session.matchResult())
                }
                assertFalse(runtime.validateSelection().isEmpty(), "unload revokes the selected provider")
            }
        }
    }

    private companion object {
        val ROOM = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"))
    }
}
