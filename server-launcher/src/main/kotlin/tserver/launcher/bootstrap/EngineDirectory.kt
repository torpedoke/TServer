package tserver.launcher.bootstrap

import java.nio.file.Path

/** 定位 official115 运行目录.
 *
 * 发行布局里，安装根是 launcher 所在 `lib/` 的上一级，
 * 运行目录在 `<安装根>/engine/official115`。
 * 开发与调试（如 `gradlew runServer`）用环境变量 `TSERVER_GAME_DIR`
 * 覆盖，指向仓库外的准备目录；本机路径不写进仓库。
 *
 * 这里只决定传给适配器的目录。官方引擎自己仍按它的进程工作目录
 * 相对读取 `assets/`，定位安装目录和引擎进程工作目录是两件事。*/
object EngineDirectory {
    const val ENV_OVERRIDE = "TSERVER_GAME_DIR"

    fun resolve(): Path? = override() ?: fromInstallation()

    /** 环境变量覆盖，指向仓库外准备好的 official115 目录。 */
    private fun override(): Path? =
        System.getenv(ENV_OVERRIDE)?.takeIf { it.isNotBlank() }?.let { Path.of(it) }

    /** 从 launcher 所在的 lib 目录里的 jar 向上找安装根。 */
    private fun fromInstallation(): Path? {
        val location = EngineDirectory::class.java.protectionDomain.codeSource?.location ?: return null
        val path = runCatching { Path.of(location.toURI()) }.getOrNull() ?: return null
        if (path.fileName?.toString()?.endsWith(".jar") != true) {
            // 开发环境（classes 目录）不按安装布局定位，交给 TSERVER_GAME_DIR。
            return null
        }
        // tserver/lib/server-launcher-0.1.0.jar → tserver/engine/official115
        return path.parent?.parent?.resolve("engine/official115")
    }
}