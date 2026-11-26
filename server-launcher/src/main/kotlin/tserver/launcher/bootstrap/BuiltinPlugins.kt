package tserver.launcher.bootstrap

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.jar.JarFile

/** 初始化外置数据目录时只补发行包内置插件；已安装的插件和配置永不覆盖。 */
internal object BuiltinPlugins {
    internal val defaults = linkedMapOf(
        "tserver-room-commands.jar" to "tserver-room-commands",
        "tserver-room-messages.jar" to "tserver-room-messages",
        "tserver-unit-commands.jar" to "tserver-unit-commands",
        "tserver-admin.jar" to "tserver-admin",
        "tserver-auto-start.jar" to "tserver-auto-start",
        "tserver-fixed-teams.jar" to "tserver-fixed-teams",
        "tserver-entry-flow.jar" to "tserver-entry-flow",
        // Keep deployed IDs: both per-room configuration and duplicate detection are keyed by ID.
        "tserver-rwjs-identity.jar" to "the-extraction-identity",
        "tserver-rwjs-listing.jar" to "the-extraction-listing",
    )

    fun distributionDirectory(): Path? {
        val location = BuiltinPlugins::class.java.protectionDomain.codeSource?.location ?: return null
        val jar = Path.of(location.toURI()).toAbsolutePath().normalize()
        if (!jar.fileName.toString().endsWith(".jar")) return null
        return jar.parent?.parent?.resolve("plugins")?.takeIf(Files::isDirectory)
    }

    fun provision(root: Path, distribution: Path?) {
        if (distribution == null) return // 源码运行时没有发行包插件目录。
        val target = root.resolve("plugins")
        Files.createDirectories(target)
        if (target.toAbsolutePath().normalize() == distribution.toAbsolutePath().normalize()) return
        val existingIds = Files.list(target).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }
                .map(::pluginId).filter { it != null }.toList().toMutableSet()
        }
        for ((name, id) in defaults) {
            val source = distribution.resolve(name)
            if (!Files.isRegularFile(source)) {
                System.err.println("[WARN] 发行包缺少内置插件：$name")
                continue
            }
            require(pluginId(source) == id) { "发行包内置插件描述无效：$name" }
            val destination = target.resolve(name)
            if (id in existingIds || Files.exists(destination)) continue
            try {
                Files.copy(source, destination)
                existingIds.add(id)
                println("[插件] 已安装内置插件：$id")
            } catch (_: FileAlreadyExistsException) {
                // 另一个启动过程已创建文件；不覆盖其内容。
            }
        }
    }

    private fun pluginId(path: Path): String? = try {
        JarFile(path.toFile()).use { jar ->
            val entry = jar.getJarEntry("tserver-plugin.properties") ?: return null
            if (entry.size !in 0..65536) return null
            val properties = Properties()
            jar.getInputStream(entry).reader(Charsets.UTF_8).use(properties::load)
            properties.getProperty("id")?.trim()?.takeIf { it.isNotEmpty() }
        }
    } catch (_: Exception) {
        null // 非法插件由统一目录扫描器报告，不能阻止其他内置插件安装。
    }
}
