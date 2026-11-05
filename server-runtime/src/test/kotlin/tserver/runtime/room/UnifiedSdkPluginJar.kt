package tserver.runtime.room

import tserver.api.Plugin
import tserver.api.PluginApiLevel
import tserver.room.RoomRef
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider

/** javac sees only the public API, room-contract and Kotlin stdlib, never server-runtime. */
internal object UnifiedSdkPluginJar {
    fun write(directory: Path, id: String = "ordinary") {
        Files.createDirectories(directory)
        val scratch = Files.createTempDirectory(directory.parent, "unified-sdk-javac-")
        val source = scratch.resolve("IndependentUnifiedPlugin.java")
        Files.writeString(source, """
            package independent;
            import java.nio.file.*;
            import tserver.api.*;
            public final class IndependentUnifiedPlugin implements Plugin {
                private Path data;
                public void onEnable(PluginContext context) {
                    try {
                        data = context.getDataDirectory();
                        String prefix = data.toAbsolutePath().normalize().toString();
                        System.getProperties().put(prefix + ".context", context);
                        System.getProperties().put(prefix + ".loader", getClass().getClassLoader());
                        Files.writeString(data.resolve("enable.log"), "independent-java\n",
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    } catch (java.io.IOException failure) { throw new RuntimeException(failure); }
                }
                public void onDisable() {
                    try { Files.writeString(data.resolve("disable.log"), "independent-java\n",
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
                    catch (java.io.IOException failure) { throw new RuntimeException(failure); }
                }
            }
        """.trimIndent())
        val classes = Files.createDirectories(scratch.resolve("classes"))
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) { "A JDK is required for the SDK JAR acceptance fixture" }
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        compiler.getStandardFileManager(diagnostics, null, Charsets.UTF_8).use { manager ->
            val apiClasspath = listOf(Plugin::class.java, RoomRef::class.java, Unit::class.java)
                .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
                .distinct().joinToString(File.pathSeparator)
            val result = compiler.getTask(null, manager, diagnostics,
                listOf("-encoding", "UTF-8", "-proc:none", "-classpath", apiClasspath, "-d", classes.toString()),
                null, manager.getJavaFileObjects(source.toFile())).call()
            check(result) { diagnostics.diagnostics.joinToString("\n") }
        }
        JarOutputStream(Files.newOutputStream(directory.resolve("$id.jar"))).use { jar ->
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            jar.write("""
                id=$id
                name=Independent unified host probe
                version=1
                author=Tests
                api-version=${PluginApiLevel.CURRENT}
                main=independent.IndependentUnifiedPlugin
                message-access=broadcast
                room-capabilities.optional=core.game.authoritative@1
            """.trimIndent().toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            Files.walk(classes).use { paths ->
                paths.filter { Files.isRegularFile(it) }.forEach { file ->
                    jar.putNextEntry(JarEntry(classes.relativize(file).toString().replace(File.separatorChar, '/')))
                    Files.copy(file, jar)
                    jar.closeEntry()
                }
            }
        }
    }
}
