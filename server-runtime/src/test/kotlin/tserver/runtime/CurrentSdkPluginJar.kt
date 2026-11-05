package tserver.runtime

import tserver.api.Plugin
import tserver.api.PluginApiLevel
import tserver.room.RoomRef
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider

/** Builds fresh Java plugin bytes using only server-api, room-contract and Kotlin stdlib.
 * Never uses the test/runtime classpath, frozen compatibility JARs or bundled SDK classes.
 * Callers own the output directory (normally a JUnit TempDir), including compiler scratch files.
 */
object CurrentSdkPluginJar {
    fun compile(
        directory: Path,
        sourceResource: String,
        pluginId: String,
        mainClass: String,
        requiredHostCapabilities: Set<String> = emptySet(),
    ): Path {
        require(sourceResource.startsWith("/sdk/")) { "Current SDK fixtures belong in /sdk/" }
        Files.createDirectories(directory)
        val scratch = Files.createTempDirectory(directory, ".current-sdk-javac-")
        val sources = Files.createDirectories(scratch.resolve("sources"))
        val source = sources.resolve("${mainClass.substringAfterLast('.')}.java")
        val text = requireNotNull(javaClass.getResourceAsStream(sourceResource)) {
            "Missing current SDK Java fixture: $sourceResource"
        }.bufferedReader(Charsets.UTF_8).use { it.readText() }
        Files.writeString(source, text, Charsets.UTF_8)
        val classes = Files.createDirectories(scratch.resolve("classes"))
        val sdkClasspath = listOf(Plugin::class.java, RoomRef::class.java, Unit::class.java)
            .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
            .distinct().joinToString(File.pathSeparator)
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) {
            "A JDK is required to compile current SDK-only Java plugin fixtures"
        }
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        compiler.getStandardFileManager(diagnostics, Locale.ROOT, Charsets.UTF_8).use { manager ->
            val compiled = compiler.getTask(null, manager, diagnostics,
                listOf("-encoding", "UTF-8", "-proc:none", "-implicit:none",
                    "-classpath", sdkClasspath, "-sourcepath", sources.toString(), "-d", classes.toString()),
                null, manager.getJavaFileObjects(source.toFile())).call()
            check(compiled) {
                "Current SDK compilation failed for $sourceResource:\n" + diagnostics.diagnostics.joinToString("\n")
            }
        }
        check(Files.isRegularFile(classes.resolve(mainClass.replace('.', '/') + ".class"))) {
            "Current SDK compilation did not emit $mainClass"
        }
        val pluginJar = directory.resolve("$pluginId.jar")
        JarOutputStream(Files.newOutputStream(pluginJar)).use { jar ->
            val descriptor = buildString {
                append("id=$pluginId\nname=Current SDK $pluginId\nversion=1\nauthor=Tests\n")
                append("api-version=${PluginApiLevel.CURRENT}\nmain=$mainClass\nlifecycle=room\n")
                if (requiredHostCapabilities.isNotEmpty()) {
                    append("host-capabilities.required=${requiredHostCapabilities.sorted().joinToString(",")}\n")
                }
            }
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            jar.write(descriptor.toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            Files.walk(classes).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }
                    .sorted().forEach { file ->
                        jar.putNextEntry(JarEntry(classes.relativize(file).toString().replace(File.separatorChar, '/')))
                        Files.copy(file, jar)
                        jar.closeEntry()
                    }
            }
        }
        return pluginJar
    }
}
