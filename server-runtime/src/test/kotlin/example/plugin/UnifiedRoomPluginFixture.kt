package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.room.*
import tserver.room.RoomComponentId
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.util.UUID

/** Packaged in a private plugin JAR; communicates using only shared API/JDK types. */
class UnifiedRoomPluginFixture : Plugin, RoomComponentContributor {
    private val instance = UUID.randomUUID().toString()
    private var registrationCalls = 0
    private var componentRoom: tserver.room.RoomRef? = null
    private var context: PluginContext? = null

    override fun registerRoomComponents(registrar: PluginRoomComponentRegistrar) {
        registrationCalls++
        registrar.register(RoomComponentDefinition(RoomComponentId("contributor.probe"), emptySet()),
            RoomComponentFactory { room ->
                check(componentRoom == null) { "Component factory invoked twice" }
                componentRoom = room
                object : RoomComponent {
                    override fun start(context: RoomComponentContext) {
                        check(context.room == room)
                    }
                    override fun close(context: RoomCleanupContext) {}
                }
            })
    }

    override fun onEnable(context: PluginContext) {
        this.context = context
        val directory = context.dataDirectory
        val prefix = directory.toAbsolutePath().normalize().toString()
        System.getProperties()[prefix + ".context"] = context
        System.getProperties()[prefix + ".loader"] = javaClass.classLoader
        componentRoom?.let { System.getProperties()[prefix + ".componentRoom"] = it }
        append(directory, "enable.log", instance)
        Files.writeString(directory.resolve("contributions.txt"), registrationCalls.toString())
        var cleanupAttempts = 0
        context.resources.own(AutoCloseable {
            cleanupAttempts++
            append(directory, "cleanup.log", cleanupAttempts.toString())
            check(!Files.exists(directory.resolve("fail-cleanup-once")) || cleanupAttempts > 1) {
                "Deliberate retryable plugin resource cleanup"
            }
        })
        check(!Files.exists(directory.resolve("fail-enable"))) { "Deliberate plugin enable failure" }
    }

    override fun onDisable() {
        context?.let { append(it.dataDirectory, "disable.log", instance) }
    }

    private fun append(directory: Path, file: String, value: String) {
        Files.writeString(directory.resolve(file), value + "\n", CREATE, APPEND)
    }
}
