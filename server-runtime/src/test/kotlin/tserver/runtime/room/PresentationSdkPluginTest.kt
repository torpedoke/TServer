package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.*
import tserver.api.policy.*
import tserver.api.presentation.*
import tserver.game.*
import tserver.room.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.plugin.PluginCatalog
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider

/** Public API + room-contract + Kotlin stdlib only at javac; real catalog/classloader/RoomSpec binding. */
class PresentationSdkPluginTest {
    @TempDir lateinit var root: Path

    @Test fun selectedSdkProviderOutputsOnceAndUnselectedProviderIsInert() = runProbe(selected = true) { room, game, prefix ->
        assertEquals(OperationResult.Accepted, room.open())
        val context = System.getProperties()[prefix + ".context"] as PluginContext
        assertTrue(context.supports(HostCapability.PRESENTATION))
        assertNotSame(javaClass.classLoader, System.getProperties()[prefix + ".loader"])
        game.players = listOf(PlayerView(PlayerId("p"), game.generation, 0, true, true, 1))
        room.step(); room.step()
        assertEquals("1", System.getProperty(prefix + ".calls"))
        assertEquals(listOf("SDK custom welcome"), game.messageFrames.map { it.second.text })
        assertEquals(OperationResult.Accepted, room.close())
        assertThrows(IllegalStateException::class.java) { context.presentation.register(PresentationSlot.WELCOME, "late") { null } }
    }

    @Test fun installedSdkPresenterWithNoSelectionKeepsLegacyWelcomeSilent() = runProbe(selected = false) { room, game, prefix ->
        assertEquals(OperationResult.Accepted, room.open())
        game.players = listOf(PlayerView(PlayerId("p"), game.generation, 0, true, true, 1))
        room.step()
        assertEquals("0", System.getProperty(prefix + ".calls"))
        assertFalse(game.messageFrames.any { it.second.text.contains("SDK") })
        assertTrue(game.messageFrames.isEmpty())
    }

    @Test fun declaredButUnregisteredSelectedSdkPresenterNeverOpensAdmission() = runProbe(selected = true, mode = "missing") { room, _, _ ->
        assertTrue(room.open() is OperationResult.Rejected)
        assertFalse(room.acceptsRegistration)
    }

    @Test fun throwingSelectedSdkPresenterFallsBackWithoutLeakingText() = runProbe(selected = true, mode = "throw") { room, game, prefix ->
        assertEquals(OperationResult.Accepted, room.open())
        game.players = listOf(PlayerView(PlayerId("p"), game.generation, 0, true, true, 1))
        room.step()
        assertEquals("1", System.getProperty(prefix + ".calls"))
        assertEquals(1, game.messageFrames.size)
        assertFalse(game.messageFrames.single().second.text.contains("private"))
        assertEquals("CALLBACK_FAILED", room.roomPresentationRuntime!!.diagnostics().single { it.selected && it.provider != null }.lastOutcome)
    }

    private fun runProbe(selected: Boolean, mode: String = "normal", block: (ComposedGameRoom, FakeGame, String) -> Unit) {
        val directory = Files.createDirectories(root.resolve("plugins"))
        writeJar(directory)
        val prefix = directory.resolve("presenter").toAbsolutePath().normalize().toString()
        System.setProperty(prefix + ".mode", mode)
        val catalog = PluginCatalog.scan(directory)
        val server = ServerRef(ClusterId("test"), ServerId("presentation"))
        val spec = ResolvedRoomSpec(
            specId = "presentation", schema = 1, desiredRevision = 1, roomType = StandardRoomTypes.GAME,
            components = emptySet(), includeDefaults = true, excludedDefaults = emptySet(),
            enabledPlugins = setOf("presenter"), disabledPlugins = emptySet(), requiredPlugins = emptySet(),
            authorizations = mapOf("presenter" to RoomPluginAuthorization(presentationSlots = setOf(PresentationSlot.WELCOME))),
            policySelection = PolicySelection(), connectionAdmissionSelection = ConnectionAdmissionSelection(),
            selectedPolicyProviders = emptySet(),
            plugins = catalog.descriptors.associate { it.id to ResolvedRoomPlugin(it.id, it.version, it.apiVersion) },
            recommendationImports = emptyList(), fieldSources = emptyMap(), effectiveValues = emptyMap(), effectiveDigest = "0".repeat(64),
            presentationSelection = PresentationSelection(welcome = if (selected) PresentationId("presenter", "welcome") else null))
        val game = FakeGame()
        lateinit var room: ComposedGameRoom
        room = ComposedGameRoom(server, { RoomRef(server, RoomInstanceId("room")) }, OfficialRoomMode.GAME,
            OfficialRoomFactory { _, _ -> HostedGameRoom(GameSession(game.ports()), root, catalog) },
            ComposedRoomPlugins(directory, catalog, emptySet(), resolvedSpec = spec))
        try { block(room, game, prefix) } finally {
            room.close()
            for (suffix in listOf("mode", "context", "loader", "calls")) System.getProperties().remove(prefix + "." + suffix)
        }
    }

    private fun writeJar(directory: Path) {
        val scratch = Files.createDirectories(root.resolve("compile"))
        val source = scratch.resolve("PresentationProbe.java")
        Files.writeString(source, requireNotNull(javaClass.getResourceAsStream("/presentation/PresentationProbe.java")).use { it.readBytes().toString(Charsets.UTF_8) })
        val classes = Files.createDirectories(scratch.resolve("classes"))
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
        compiler.getStandardFileManager(null, null, Charsets.UTF_8).use { manager ->
            val classpath = listOf(Plugin::class.java, RoomRef::class.java, Unit::class.java)
                .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }.distinct().joinToString(File.pathSeparator)
            assertTrue(compiler.getTask(null, manager, null, listOf("-encoding", "UTF-8", "-proc:none", "-classpath", classpath, "-d", classes.toString()),
                null, manager.getJavaFileObjects(source.toFile())).call())
        }
        JarOutputStream(Files.newOutputStream(directory.resolve("presenter.jar"))).use { jar ->
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            jar.write("""
                id=presenter
                name=Presentation SDK probe
                version=1
                author=Tests
                api-version=${PluginApiLevel.CURRENT}
                main=independent.PresentationProbe
                host-capabilities.required=core.room.presentation
                room.presentation.providers.welcome=presenter:welcome,presenter:unselected
            """.trimIndent().toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            Files.walk(classes).use { paths -> paths.filter { Files.isRegularFile(it) }.forEach { file ->
                jar.putNextEntry(JarEntry(classes.relativize(file).toString().replace(File.separatorChar, '/')))
                Files.copy(file, jar); jar.closeEntry()
            } }
        }
    }
}
