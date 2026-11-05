package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext
import java.nio.file.Files

/** Deliberately uses only JDK and public API dependencies inside its isolated loader. */
class RoomLifecycleProbePlugin : Plugin {
    private var context: PluginContext? = null
    override fun onEnable(context: PluginContext) {
        this.context = context
        System.getProperties()[context.dataDirectory.toAbsolutePath().toString() + ".context"] = context
        Files.writeString(context.dataDirectory.resolve("enabled.txt"), "1")
    }
    override fun onDisable() { context?.let { Files.writeString(it.dataDirectory.resolve("disabled.txt"), "1") } }
}
