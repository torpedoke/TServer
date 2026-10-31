package tserver.runtime.room

import example.plugin.ComponentFixturePlugin
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.Plugin
import tserver.api.room.*
import tserver.game.OperationResult
import tserver.room.*
import tserver.runtime.PluginTestJars
import tserver.runtime.plugin.PluginApiParent
import java.net.URLClassLoader
import java.nio.file.Path

class RoomContributorIntegrationTest {
    @Test fun `isolated plugin can register a component and lease revocation invalidates acquired capability`(@TempDir root: Path) {
        PluginTestJars.write(root, "contributor.jar", id = "example", main = ComponentFixturePlugin::class.java)
        URLClassLoader(arrayOf(root.resolve("contributor.jar").toUri().toURL()), PluginApiParent(Plugin::class.java.classLoader)).use { loader ->
            val type = Class.forName(ComponentFixturePlugin::class.java.name, true, loader)
            assertSame(loader, type.classLoader)
            val contributor = type.getConstructor().newInstance() as RoomComponentContributor
            var active = true
            val key = RoomCapabilityKey(RoomCapabilityId("fixture.text"), Runnable::class.java)
            val builder = RoomCompositionBuilder()
            val lease = builder.registerContributor("example", contributor, setOf(key.id)) { active }
            val plan = builder.plan(StandardRoomTypes.ROOM, setOf(RoomComponentId("example.text")))
            val ref = RoomRef(ServerRef(ClusterId("test"), ServerId("server")), RoomInstanceId("one"))
            val room = ComposedRoom(ref, plan)
            assertEquals(OperationResult.Accepted, room.open())
            val view = builder.capabilitiesForPlugin(room, ref, setOf(key.id), setOf(key.id)) { active }
            val service = (view.find(key) as RoomCapabilityLookup.Available).capability
            System.clearProperty("fixture.component.called")
            try {
                service.run()
                assertEquals("yes", System.getProperty("fixture.component.called"))
                active = false
                assertThrows(RoomCapabilityRevokedException::class.java) { service.run() }
                lease.close()
                assertEquals(OperationResult.Accepted, room.close())
                builder.close()
            } finally { System.clearProperty("fixture.component.called") }
        }
    }
}
