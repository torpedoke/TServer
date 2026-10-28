package tserver.headless.official115

import java.nio.file.Path

/** 已实际加载的私有 Mod 副本。只供宿主带外分发，不向玩法插件暴露文件访问能力。 */
class Official115ModExport internal constructor(
    val id: String,
    val name: String,
    val directory: Path,
    private val contentDigest: String,
    private val runtimeHome: Path,
) {
    /** 只能在 IO 线程调用；打包前后均复核，防止传输内容与引擎加载内容不一致。 */
    fun verify() = Official115ModFiles.verifyLoadedSource(runtimeHome, Official115Mod(id, contentDigest), directory)
}
