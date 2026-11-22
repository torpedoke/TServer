package tserver.launcher.bootstrap

import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** 构造独立应用插件测试 jar：入口类从测试 classpath 复制，由插件加载器自行加载。 */
internal object LauncherPluginJars {
    fun writeApplicationPlugin(
        directory: Path,
        id: String,
        main: Class<*>,
        webPath: String? = null,
        serverAccess: String? = "server.read,room.manage",
        resources: Map<String, ByteArray> = emptyMap(),
    ): Path {
        Files.createDirectories(directory)
        val file = directory.resolve("$id.jar")
        JarOutputStream(Files.newOutputStream(file)).use { jar ->
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            val properties = buildString {
                append("id=$id\nname=Fixture $id\nversion=1\nauthor=Tests\napi-version=${tserver.api.PluginApiLevel.CURRENT}\n")
                append("lifecycle=application\nmain=${main.name}\n")
                if (webPath != null) append("web-path=$webPath\n")
                if (serverAccess != null) append("server-access=$serverAccess\n")
            }
            jar.write(properties.toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            val packagePath = main.name.substringBeforeLast('.').replace('.', '/')
            classFiles(main).forEach { path ->
                jar.putNextEntry(JarEntry("$packagePath/${path.fileName}"))
                Files.copy(path, jar)
                jar.closeEntry()
            }
            resources.forEach { (name, bytes) ->
                jar.putNextEntry(JarEntry(name))
                jar.write(bytes)
                jar.closeEntry()
            }
        }
        return file
    }

    /** 入口类及其 lambda/inner 类必须一起进 jar，否则独立加载器找不到引用。 */
    private fun classFiles(main: Class<*>): List<Path> {
        val resource = requireNotNull(main.classLoader.getResource(main.name.replace('.', '/') + ".class"))
        val file = Path.of(resource.toURI())
        val directory = file.parent
        if (!Files.isDirectory(directory)) return listOf(file)
        return Files.list(directory).use { files ->
            files.filter {
                it.fileName.toString().startsWith(main.simpleName) && it.fileName.toString().endsWith(".class")
            }.toList()
        }
    }
}
