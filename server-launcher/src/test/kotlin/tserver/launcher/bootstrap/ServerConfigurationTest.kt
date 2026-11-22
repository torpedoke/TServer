package tserver.launcher.bootstrap

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.runtime.RoomHostPolicyMode

class ServerConfigurationTest {
    @Test fun unsupportedBackendSelectionFailsBeforeServiceCreation() {
        val selected = ServerConfiguration(connectionAdmissionSelection = tserver.api.policy.ConnectionAdmissionSelection(
            setOf(tserver.api.policy.PolicyId("check", "identity"))))
        assertThrows(IllegalArgumentException::class.java) { selected.validateConnectionAdmissionBackend("PROTOCOL") }
        assertThrows(IllegalArgumentException::class.java) { selected.validateConnectionAdmissionBackend("PROTOCOL", true) }
        assertThrows(IllegalArgumentException::class.java) { selected.validateConnectionAdmissionBackend("OFFICIAL", false) }
        selected.validateConnectionAdmissionBackend("OFFICIAL", true)
        ServerConfiguration().validateConnectionAdmissionBackend("PROTOCOL", false)
    }
    @Test fun requestAdmissionSelectionIsIndependent(@TempDir root: Path) {
        assertEquals(tserver.api.policy.ConnectionAdmissionSelection(), ServerConfiguration.load(root).connectionAdmissionSelection)
        write(root, "room.policies.connection_admission=checks:identity,checks:banlist\nroom.policies.admission_gates=checks:room\n")
        val config = ServerConfiguration.load(root)
        assertEquals(2, config.connectionAdmissionSelection.policies.size)
        assertEquals(setOf(tserver.api.policy.PolicyId("checks", "room")), config.policySelection.admissionGates)
        for (value in listOf("bad", "p:a,p:a", "p:a,", "Bad:a", ":a")) {
            write(root, "room.policies.connection_admission=$value\n")
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    @Test
    fun `policy selection is explicit and rejects malformed providers`(@TempDir root: Path) {
        assertEquals(tserver.api.policy.PolicySelection(), ServerConfiguration.load(root).policySelection)
        write(root, "room.policies.controller=tserver-room-info:afk\nroom.policies.start_gates=checks:ready,checks:rules\n")
        val selected = ServerConfiguration.load(root).policySelection
        assertEquals(tserver.api.policy.PolicyId("tserver-room-info", "afk"), selected.controller)
        assertEquals(2, selected.startGates.size)
        for (text in listOf("room.policies.controller=unknown", "room.policies.start_gates=p:a,p:a",
            "room.policies.admission_gates=p:a,")) {
            write(root, text)
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    @Test
    fun `automatic return defaults distinguish vanilla and mod matches`(@TempDir root: Path) {
        val vanilla = ServerConfiguration.load(root).autoReturnPolicy
        assertEquals(tserver.runtime.application.ResultReturnPolicy.STANDARD_ELIMINATION, vanilla.resultPolicy)
        assertEquals("return_to_lobby", vanilla.endMode)
        assertEquals(30, vanilla.delaySeconds)
        assertEquals(java.time.Duration.ofSeconds(120), vanilla.emptyGrace)
        assertTrue(Files.readString(root.resolve("config/server.properties")).contains("room.return.empty_grace_seconds=120"))
        write(root, "server.port=5123\n")
        assertEquals(java.time.Duration.ofSeconds(120), ServerConfiguration.load(root).autoReturnPolicy.emptyGrace)
        write(root, "room.return.empty_grace_seconds=30\n")
        assertEquals(java.time.Duration.ofSeconds(30), ServerConfiguration.load(root).autoReturnPolicy.emptyGrace)
        write(root, "mods.enabled=demo\n")
        assertEquals(tserver.runtime.application.ResultReturnPolicy.OFFICIAL_ONLY,
            ServerConfiguration.load(root).autoReturnPolicy.resultPolicy)
        write(root, "mods.enabled=demo\nroom.return.result_policy=standard_elimination\nroom.return.delay_seconds=15\nroom.return.empty_grace_seconds=60\n")
        val explicit = ServerConfiguration.load(root).autoReturnPolicy
        assertEquals(tserver.runtime.application.ResultReturnPolicy.STANDARD_ELIMINATION, explicit.resultPolicy)
        assertEquals(15, explicit.delaySeconds)
        assertEquals(java.time.Duration.ofSeconds(60), explicit.emptyGrace)
        write(root, "room.return.result_policy=disabled\nroom.return.empty_grace_seconds=0\n")
        assertEquals(tserver.runtime.application.ResultReturnPolicy.DISABLED,
            ServerConfiguration.load(root).autoReturnPolicy.resultPolicy)
        assertTrue(ServerConfiguration.load(root).autoReturnPolicy.emptyGrace.isZero)
        write(root, "room.end.mode=restart_room\n")
        assertEquals("restart_room", ServerConfiguration.load(root).autoReturnPolicy.endMode)
        write(root, "room.end.mode=example-plugin:by-round\n")
        assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
    }

    @Test
    fun `invalid automatic return settings fail before loading engine`(@TempDir root: Path) {
        for (value in listOf("room.return.result_policy=typo", "room.return.delay_seconds=-1",
            "room.return.delay_seconds=3601", "room.return.delay_seconds=1.5",
            "room.return.empty_grace_seconds=-1", "room.return.empty_grace_seconds=86401",
            "room.end.mode=restart", "room.end.mode=", "room.end.mode=plugin:", "room.end.mode=Bad:mode")) {
            write(root, value)
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    @Test
    fun `plugin actions are server reserved by default with explicit legacy opt out`(@TempDir root: Path) {
        write(root, "mods.enabled=demo\ngameplay.unit_actions=pad/cdeploy\n")
        assertEquals(setOf("pad/cdeploy"), ServerConfiguration.load(root).serverOnlyUnitActions)
        write(root, "mods.enabled=demo\ngameplay.unit_actions=pad/cdeploy\ngameplay.server_only_actions=\n")
        assertTrue(ServerConfiguration.load(root).serverOnlyUnitActions.isEmpty())
        write(root, "gameplay.server_only_actions=pad/cdeploy\n")
        assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
    }

    @Test
    fun `required plugins cannot be disabled or have malformed identifiers`(@TempDir root: Path) {
        write(root, "plugins.required=wallet,admin\n")
        assertEquals(setOf("wallet", "admin"), ServerConfiguration.load(root).requiredPlugins)
        write(root, "plugins.required=wallet\nplugins.disabled=wallet\n")
        assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        write(root, "plugins.required=../wallet\n")
        assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
    }
    @Test
    fun `controller debug access is disabled unless explicitly enabled`(@TempDir root: Path) {
        assertEquals(false, ServerConfiguration.load(root).debugAllowRoomController)
        write(root, "debug.allow_room_controller=true\n")
        assertEquals(true, ServerConfiguration.load(root).debugAllowRoomController)
        write(root, "room.host_policy=first_player\n")
        assertEquals(false, ServerConfiguration.load(root).debugAllowRoomController)
        for (value in listOf("yes", "1", "TRUE", "")) {
            write(root, "debug.allow_room_controller=$value\n")
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    @Test
    fun `unit action writes are opt in and require explicit mod selection`(@TempDir root: Path) {
        assertTrue(ServerConfiguration.load(root).allowedUnitActions.isEmpty())
        write(root, "mods.enabled=tserver-l4-probe\ngameplay.unit_actions=tserverProbe/clab0001,tserverProbe/cburst0001\n")
        assertEquals(setOf("tserverProbe/clab0001", "tserverProbe/cburst0001"), ServerConfiguration.load(root).allowedUnitActions)
        for (value in listOf("tserverProbe/lab0001", "tserverProbe/*", "../clab0001", "probe/c")) {
            write(root, "mods.enabled=tserver-l4-probe\ngameplay.unit_actions=$value\n")
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
        write(root, "gameplay.unit_actions=tserverProbe/clab0001\n")
        assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
    }

    @Test
    fun nativeActionIdsAndEngineNamesAreConfiguredWithoutChangingTheMod(@TempDir root: Path) {
        write(root, "mods.enabled=test-actions\ngameplay.unit_actions=actiontor/action:撤离233666,actiontor/_0,helper/tank_12\n")
        val config = ServerConfiguration.load(root)
        assertEquals(setOf("actiontor/action:撤离233666", "actiontor/_0", "helper/tank_12"), config.allowedUnitActions)
        assertEquals(config.allowedUnitActions, config.serverOnlyUnitActions)
        write(root, "mods.enabled=test-actions\ngameplay.unit_actions=actiontor/action:撤离233666\ngameplay.server_only_actions=\n")
        assertTrue(ServerConfiguration.load(root).serverOnlyUnitActions.isEmpty())
        for (value in listOf("actiontor/action:", "actiontor/action:*", "actiontor/action:name/other", "actiontor/_x")) {
            write(root, "mods.enabled=test-actions\ngameplay.unit_actions=$value\n")
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
        // Reserved client actions are independently configurable; they need not grant plugin writes.
        write(root, "mods.enabled=test-actions\ngameplay.unit_actions=actiontor/action:撤离233666\ngameplay.server_only_actions=other/action:撤离233666\n")
        assertEquals(setOf("other/action:撤离233666"), ServerConfiguration.load(root).serverOnlyUnitActions)
    }

    @Test
    fun `host policy defaults to first player and none can be selected`(@TempDir root: Path) {
        assertEquals(RoomHostPolicyMode.FIRST_PLAYER, ServerConfiguration.load(null).hostPolicy)
        assertEquals(RoomHostPolicyMode.FIRST_PLAYER, ServerConfiguration.load(root).hostPolicy)
        assertTrue(Files.readString(root.resolve("config/server.properties")).contains("room.host_policy=first_player"))
        write(root, "server.port=5123\n")
        assertEquals(RoomHostPolicyMode.FIRST_PLAYER, ServerConfiguration.load(root).hostPolicy)
        write(root, "room.host_policy=none\n")
        assertEquals(RoomHostPolicyMode.NONE, ServerConfiguration.load(root).hostPolicy)
        write(root, "room.host_policy= first_player \n")
        assertEquals(RoomHostPolicyMode.FIRST_PLAYER, ServerConfiguration.load(root).hostPolicy)
    }

    @Test
    fun `invalid and todo host policies fail explicitly`(@TempDir root: Path) {
        for (value in listOf("", "random", "FIRST_PLAYER", "specified_uid")) {
            write(root, "room.host_policy=$value\n")
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    @Test
    fun `missing root keeps the official default port`() {
        val configuration = ServerConfiguration.load(null)
        assertEquals(5123, configuration.listenPort)
        assertTrue(configuration.allowControllerReturn)
        assertEquals(emptySet<String>(), configuration.disabledPlugins)
    }

    @Test
    fun `new config file is created in utf8 with the default port`(@TempDir root: Path) {
        val configuration = ServerConfiguration.load(root)
        assertEquals(5123, configuration.listenPort)
        val file = root.resolve("config/server.properties")
        val text = Files.readString(file, Charsets.UTF_8)
        assertTrue(text.contains("server.port=5123"))
        assertTrue(text.contains("修改后重启生效"))
    }

    @Test
    fun `legacy config without server port falls back to 5123`(@TempDir root: Path) {
        write(root, "room.allow_controller_return=false\nplugins.disabled=demo-plugin\n")
        val configuration = ServerConfiguration.load(root)
        assertEquals(5123, configuration.listenPort)
        assertEquals(false, configuration.allowControllerReturn)
        assertEquals(setOf("demo-plugin"), configuration.disabledPlugins)
    }

    @Test
    fun `explicit server port is parsed strictly`(@TempDir root: Path) {
        write(root, "server.port=6010\n")
        assertEquals(6010, ServerConfiguration.load(root).listenPort)

        // 前后空白允许；数值本身仍要落在 1..65535。
        write(root, "server.port= 65535 \n")
        assertEquals(65535, ServerConfiguration.load(root).listenPort)

        write(root, "server.port=1\n")
        assertEquals(1, ServerConfiguration.load(root).listenPort)
    }

    @Test
    fun `standalone server capacity is optional strict and passed to the engine`(@TempDir root: Path) {
        assertNull(ServerConfiguration.load(root).capacity)
        write(root, "server.capacity=12\n")
        assertEquals(12, ServerConfiguration.load(root).capacity)
        for (value in listOf("0", "101", "-1", "abc", "", "1.2")) {
            write(root, "server.capacity=$value\n")
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    @Test
    fun `invalid server port values are rejected`(@TempDir root: Path) {
        listOf("0", "65536", "-1", "abc", "", "51 23", "5123.0", "1e3").forEach { value ->
            write(root, "server.port=$value\n")
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    @Test
    fun `mods are disabled by default and explicit ids are parsed strictly`(@TempDir root: Path) {
        write(root, "server.port=5123\n")
        assertEquals(emptySet<String>(), ServerConfiguration.load(root).enabledMods)

        write(root, "mods.enabled=alpha, beta-2,alpha\n")
        assertEquals(setOf("alpha", "beta-2"), ServerConfiguration.load(root).enabledMods)

        write(root, "mods.enabled=../alpha\n")
        assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
    }

    @Test
    fun `official maps default on and can be disabled without affecting custom maps`(@TempDir root: Path) {
        assertTrue(ServerConfiguration.load(null).officialMapsEnabled)
        write(root, "server.port=5123\n")
        assertTrue(ServerConfiguration.load(root).officialMapsEnabled)
        write(root, "maps.official_enabled=false\n")
        assertFalse(ServerConfiguration.load(root).officialMapsEnabled)
        write(root, "maps.official_enabled=true\n")
        assertTrue(ServerConfiguration.load(root).officialMapsEnabled)
        for (value in listOf("", "yes", "TRUE", "0")) {
            write(root, "maps.official_enabled=$value\n")
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    @Test
    fun `auto open defaults to true for legacy configs`(@TempDir root: Path) {
        write(root, "server.port=5123\n")
        assertTrue(ServerConfiguration.load(root).autoOpen)
        // 完全没有配置键时同样保持自动开房。
        assertTrue(ServerConfiguration.load(null).autoOpen)
    }

    @Test
    fun `auto open can be disabled explicitly`(@TempDir root: Path) {
        write(root, "room.auto_open=false\n")
        assertEquals(false, ServerConfiguration.load(root).autoOpen)

        write(root, "room.auto_open=true\n")
        assertTrue(ServerConfiguration.load(root).autoOpen)

        write(root, "room.auto_open=no\n")
        assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
    }

    @Test
    fun `official map discovery defaults on and can be disabled explicitly`(@TempDir root: Path) {
        assertTrue(ServerConfiguration.load(null).officialMapsEnabled)
        assertTrue(ServerConfiguration.load(root).officialMapsEnabled)
        assertTrue(Files.readString(root.resolve("config/server.properties")).contains("maps.official_enabled=true"))

        write(root, "maps.official_enabled=false\n")
        assertFalse(ServerConfiguration.load(root).officialMapsEnabled)

        for (value in listOf("yes", "1", "FALSE", "")) {
            write(root, "maps.official_enabled=$value\n")
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    @Test
    fun modSyncDefaultsOnAndCanBeDisabled(@TempDir root: Path) {
        assertTrue(ServerConfiguration.load(null).modSync.enabled)
        assertTrue(ServerConfiguration.load(null).modSync.httpEnabled)
        assertTrue(ServerConfiguration.load(root).modSync.enabled)
        assertTrue(Files.readString(root.resolve("config/server.properties")).contains("mods.sync.enabled=true"))
        write(root, "server.port=15330\n")
        assertEquals(15332, ServerConfiguration.load(root).modSync.port)
        write(root, "server.port=65535\n")
        assertEquals(65533, ServerConfiguration.load(root).modSync.port)
        write(root, "mods.sync.enabled=false\nmods.sync.port=15335\n")
        assertFalse(ServerConfiguration.load(root).modSync.enabled)
        assertEquals(15335, ServerConfiguration.load(root).modSync.port)
        write(root, "mods.sync.http.enabled=false\nmods.sync.port=5123\n")
        val directOnly = ServerConfiguration.load(root).modSync
        assertTrue(directOnly.enabled)
        assertFalse(directOnly.httpEnabled)
        assertEquals(5123, directOnly.port)
    }

    @Test
    fun nativeModSpawnKeysRetainVariantPunctuationButRejectPathsAndWhitespace(@TempDir root: Path) {
        write(root, "mods.enabled=dark-forest\ngameplay.spawn_units=玩具坦克<飞行>,独角仙(地下),轻型坦克\n")
        assertEquals(setOf("玩具坦克<飞行>", "独角仙(地下)", "轻型坦克"), ServerConfiguration.load(root).allowedSpawnTypes)
        for (bad in listOf("a/b", "a b", "a;b", "[a]", "a|b")) {
            write(root, "mods.enabled=dark-forest\ngameplay.spawn_units=" + bad + "\n")
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    @Test
    fun modSyncRejectsInvalidConfig(@TempDir root: Path) {
        for (text in listOf("mods.sync.enabled=yes", "mods.sync.http.enabled=yes", "mods.sync.port=0", "mods.sync.port=65536",
            "mods.sync.port=5123", "mods.sync.bind=http://a/b", "mods.sync.max_mod_bytes=0",
            "mods.sync.max_mod_bytes=1000\nmods.sync.max_total_bytes=999",
            "mods.sync.advertise_host=http://a/b", "mods.sync.server_id=bad id")) {
            write(root, text)
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    private fun write(root: Path, text: String) {
        val file = root.resolve("config/server.properties")
        Files.createDirectories(file.parent)
        Files.writeString(file, text, Charsets.UTF_8)
    }
}
