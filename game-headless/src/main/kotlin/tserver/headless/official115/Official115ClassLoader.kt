package tserver.headless.official115

import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

/**
 * 官方 PC 1.15 的类加载器。官方类和 Android 兼容类由本加载器定义，
 * 其余类沿用父加载器优先的规则。本步骤只加载类，不初始化引擎，也不修改字节码。
 *
 * 使用方负责 close() 释放 JAR 文件句柄；关闭加载器不等于停止引擎线程或卸载类。
 */
internal class Official115ClassLoader private constructor(
    urls: Array<URL>,
    parent: ClassLoader,
) : URLClassLoader(urls, parent) {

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
        ): Official115ClassLoader {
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
            return Official115ClassLoader(jars.map { it.toUri().toURL() }.toTypedArray(), parent)
        }
    }
}
