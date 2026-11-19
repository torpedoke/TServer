package tserver.launcher.bootstrap

import java.nio.file.Files
import java.nio.file.Path

/** 持久化数据归安装根目录；引擎临时 CWD 不承担用户文件存储。 */
internal object ServerDirectory {
    const val ENV_OVERRIDE = "TSERVER_HOME"

    fun resolve(): Path? {
        System.getenv(ENV_OVERRIDE)?.takeIf { it.isNotBlank() }?.let {
            return Path.of(it).toAbsolutePath().normalize()
        }
        val location = ServerDirectory::class.java.protectionDomain.codeSource?.location ?: return null
        val path = Path.of(location.toURI())
        return if (path.fileName.toString().endsWith(".jar")) path.parent?.parent else null
    }

    fun prepare(root: Path) {
        for (name in listOf("maps", "mods", "plugins")) Files.createDirectories(root.resolve(name))
    }
}
