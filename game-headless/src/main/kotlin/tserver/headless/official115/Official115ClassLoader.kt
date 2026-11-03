package tserver.headless.official115

import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

/**
 * 官方 PC 1.15 的类加载器。官方类和 Android 兼容类由本加载器定义，
 * 其余类沿用父加载器优先的规则。加载时仅对已验证的返厅通知和包 110 校验和
 * 分支做内存字节码适配，不初始化引擎、不改磁盘 JAR。
 *
 * 使用方负责 close() 释放 JAR 文件句柄；关闭加载器不等于停止引擎线程或卸载类。
 */
internal class Official115ClassLoader private constructor(
    urls: Array<URL>,
    parent: ClassLoader,
    private val patchRegistrationChecksum: Boolean,
    private val serverOnlyActions: Set<String>,
    val registrationSuspensionEnabled: Boolean,
    private val requestedCapacity: Int?,
) : URLClassLoader(urls, parent) {

    override fun findClass(name: String): Class<*> {
        if (name != Official115NetworkEnginePatch.TARGET &&
            name != Official115ChecksumAdmissionPatch.TARGET
        ) return super.findClass(name)
        val resource = findResource(name.replace('.', '/') + ".class") ?: throw ClassNotFoundException(name)
        // jar: URL 默认缓存的 JarFile 不归 URLClassLoader.close 管理，Windows 会因此无法替换 JAR。
        val connection = resource.openConnection().apply { useCaches = false }
        val original = connection.getInputStream().use { it.readBytes() }
        var patched = original
        if (name == Official115NetworkEnginePatch.TARGET) {
            patched = Official115NetworkEnginePatch.patch(patched)
            requestedCapacity?.let { patched = Official115HostingCapacityPatch.patch(patched, it) }
            patched = Official115ClientActionPatch.patch(patched, required = serverOnlyActions.isNotEmpty())
        }
        if (patchRegistrationChecksum && name == Official115ChecksumAdmissionPatch.TARGET) {
            patched = Official115ChecksumAdmissionPatch.patch(patched)
        }
        if (registrationSuspensionEnabled && name == Official115RegistrationPatch.TARGET) {
            patched = Official115RegistrationPatch.patch(patched)
        }
        return defineClass(name, patched, 0, patched.size)
    }

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        synchronized(getClassLoadingLock(name)) {
            val loaded = findLoadedClass(name) ?: if (
                name.startsWith("com.corrodinggames.") || name.startsWith("android.")
            ) {
                // 官方类型不能从宿主悄悄借用，缺失时直接报告 ClassNotFoundException。
                findClass(name)
            } else {
                super.loadClass(name, false)
            }
            if (resolve) resolveClass(loaded)
            loaded
        }

    companion object {
        fun open(
            gameDir: Path,
            parent: ClassLoader = Official115ClassLoader::class.java.classLoader,
            patchRegistrationChecksum: Boolean = true,
            serverOnlyActions: Set<String> = emptySet(),
            registrationSuspensionEnabled: Boolean = false,
            requestedCapacity: Int? = null,
        ): Official115ClassLoader {
            require(requestedCapacity == null || requestedCapacity in 1..100) { "Official capacity must be in 1..100" }
            val directory = gameDir.toAbsolutePath().normalize()
            val gameJar = directory.resolve("game-lib.jar")
            val libs = directory.resolve("libs")
            require(Files.isRegularFile(gameJar)) { "缺少官方游戏 JAR：$gameJar" }
            require(Files.isDirectory(libs)) { "缺少官方依赖目录：$libs" }

            val dependencies = Files.list(libs).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }
                    .sorted()
                    .toList()
            }
            val jars = listOf(gameJar) + dependencies
            // 提前发现损坏或伪装成 JAR 的文件，避免加载深处才报错。
            jars.forEach { jar -> JarFile(jar.toFile()).use { } }
            return Official115ClassLoader(
                jars.map { it.toUri().toURL() }.toTypedArray(),
                parent,
                patchRegistrationChecksum,
                serverOnlyActions.toSet(),
                registrationSuspensionEnabled,
                requestedCapacity,
            ).also {
                Official115ClientActions.register(it, serverOnlyActions)
            }
        }
    }

    override fun close() {
        try { super.close() } finally { Official115ClientActions.unregister(this) }
    }
}
