package tserver.runtime.plugin

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PluginRoomContractClassLoaderTest {
    @Test fun `plugins see shared room descriptors but cannot load runtime implementation`() {
        val parent = PluginApiParent(javaClass.classLoader)
        assertSame(tserver.room.RoomDescriptor::class.java, parent.loadClass("tserver.room.RoomDescriptor"))
        assertSame(tserver.api.application.ApplicationSnapshot::class.java, parent.loadClass("tserver.api.application.ApplicationSnapshot"))
        assertThrows(ClassNotFoundException::class.java) { parent.loadClass("tserver.runtime.GameSession") }
    }
}
