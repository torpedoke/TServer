package tserver.runtime

import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** 构造独立插件测试 jar；入口类及其内部类从测试 classpath 复制，保证由插件加载器自行加载。 */
internal object PluginTestJars {
    fun write(
        directory: Path,
        file: String = "plugin.jar",
        id: String,
        main: Class<*>,
        lifecycle: String? = null,
        webPath: String? = null,
        serverAccess: String? = null,
        messageAccess: String? = null,
        api: String = tserver.api.PluginApiLevel.CURRENT.toString(),
        namespace: String? = null,
        migrations: String? = null,
        storageImport: String? = null,
        requiresMods: String? = null,
        hostCapabilities: String? = null,
        resources: Map<String, ByteArray> = emptyMap(),
        extraEntries: Map<String, ByteArray> = emptyMap(),
    ) {
        Files.createDirectories(directory)
        JarOutputStream(Files.newOutputStream(directory.resolve(file))).use { jar ->
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            val properties = buildString {
                append("id=$id\nname=Fixture $id\nversion=1\nauthor=Tests\napi-version=$api\nmain=${main.name}\n")
                if (lifecycle != null) append("lifecycle=$lifecycle\n")
                if (webPath != null) append("web-path=$webPath\n")
                if (serverAccess != null) append("server-access=$serverAccess\n")
                if (messageAccess != null) append("message-access=$messageAccess\n")
                if (namespace != null) append("storage.namespace=$namespace\n")
                if (migrations != null) append("storage.migrations=$migrations\n")
                if (storageImport != null) append("storage.import=$storageImport\n")
                if (requiresMods != null) append("requires-mods=$requiresMods\n")
                if (hostCapabilities != null) append("host-capabilities.required=$hostCapabilities\n")
            }
            jar.write(properties.toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            val packagePath = main.name.substringBeforeLast('.').replace('.', '/')
            classFiles(main).forEach { path ->
                jar.putNextEntry(JarEntry("$packagePath/${path.fileName}"))
                Files.copy(path, jar)
                jar.closeEntry()
            }
            resources.forEach { (name, bytes) -> jar.writeEntry(name, bytes) }
            extraEntries.forEach { (name, bytes) -> jar.writeEntry(name, bytes) }
        }
    }

    private fun JarOutputStream.writeEntry(name: String, bytes: ByteArray) {
        putNextEntry(JarEntry(name))
        write(bytes)
        closeEntry()
    }

    /** 入口类被独立加载器加载，测试 jar 必须包含入口及其 lambda/inner 类。 */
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
