package tserver.headless.official115

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal data class Official115Mod(val id: String, val contentDigest: String)

/** 固定本 worker 的内容；不提供运行中换 Mod。客户端校验仍由官方开局 customUnits 路径处理。 */
internal class Official115Mods(
    loader: Official115ClassLoader,
    bindings: Official115Bindings,
    private val sourceRoot: Path?,
    enabledIds: Set<String>,
) {
    private val enabledIds = enabledIds.toSet()
    private val managerField = bindings.engineClass.getField("bZ")
    private val managerType = managerField.type
    private val modsField = managerType.getDeclaredField("e").apply { check(trySetAccessible()) }
    private val modType = Class.forName("com.corrodinggames.rts.gameFramework.i.b", false, loader)
    private val idField = modType.getField("c")
    private val disabledField = modType.getField("f")
    private val errorField = modType.getField("R")
    private val sourceField = modType.getField("q")
    private val resolveOfficialPath = Class.forName("com.corrodinggames.rts.gameFramework.e.a", false, loader)
        .getMethod("e", String::class.java)
    private val saveSelection = managerType.getMethod("e")
    private val rescan = managerType.getMethod("k")
    private val reload = managerType.getMethod("a", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
    private val networkType = Class.forName("com.corrodinggames.rts.gameFramework.j.ad", false, loader)
    private val roomUsesModsField = networkType.getField("o")
    private var installed: List<Official115Mod>? = null
    private var installedNames: Map<String, String> = emptyMap()

    fun displayName(id: String): String = installedNames[id] ?: id

    fun apply(engine: Any, network: Any): List<Official115Mod> {
        val content = installed ?: run {
            val home = Path.of("").toRealPath()
            val staged = Official115ModFiles.install(sourceRoot, enabledIds, home)
            val manager = requireNotNull(managerField.get(engine)) { "官方 ModEngine 未就绪" }
            rescan.invoke(manager)
            fun records() = (modsField.get(manager) as Iterable<*>).filterNotNull()
            val all = records()
            require(all.filter { idField.get(it) in enabledIds }.map { idField.get(it) }.toSet() == enabledIds) {
                "官方未发现全部启用 Mod：$enabledIds"
            }
            require(all.groupBy { idField.get(it) }.values.none { it.size > 1 }) { "官方发现重复 Mod ID" }
            fun verifySources(selected: List<Any>) {
                selected.forEach { record ->
                    val mod = staged.single { it.id == idField.get(record) }
                    val source = requireNotNull(sourceField.get(record) as? String) { "官方 Mod 缺少来源：${mod.id}" }
                    val physical = resolveOfficialPath.invoke(null, source) as String
                    Official115ModFiles.verifyLoadedSource(home, mod, Path.of(physical))
                }
            }
            // 官方会合并跨扫描根的同名记录，名称去重无法证明其来源是本次私有副本。
            verifySources(all.filter { idField.get(it) in enabledIds })
            all.forEach { disabledField.setBoolean(it, idField.get(it) !in enabledIds) }
            saveSelection.invoke(manager)
            // k() 只扫描目录；必须走官方完整的 reloadCustomUnits 才能构建自定义类型。
            reload.invoke(manager, false, false)
            val active = records().filter { !disabledField.getBoolean(it) }
            check(active.map { idField.get(it) }.toSet() == enabledIds) { "官方 Mod 选择与配置不一致" }
            check(active.all { errorField.get(it) == null }) { "官方 Mod 加载失败：${active.map { errorField.get(it) }}" }
            verifySources(active)
            installedNames = active.associate { record ->
                val id = idField.get(record) as String
                id to ((modType.getField("s").get(record) as? String)?.takeIf { it.isNotBlank() } ?: id)
            }
            staged.also { installed = it }
        }
        // x 由官方 host/start 流程管理，不能在空 Mod 房间强行开启。
        roomUsesModsField.setBoolean(network, content.isNotEmpty())
        return content
    }
}

/** 仅从显式 mods 根选择 mod；摘要描述实际装载副本，不接受任意官方扫描来源。 */
internal object Official115ModFiles {
    fun install(
        sourceRoot: Path?,
        enabledIds: Set<String>,
        home: Path,
        copyFile: (Path, Path) -> Unit = { source, target -> Files.copy(source, target); Unit },
        publish: (Path, Path) -> Unit = { source, target -> Files.move(source, target); Unit },
    ): List<Official115Mod> {
        require(enabledIds.all(Official115ModSources::isValidId)) { "mods.enabled 包含无效 mod ID" }
        val writable = home.resolve("assets/builtin_mods_enabled")
        Official115RuntimeHome.verifyWritableRoot(writable, home)
        val existing = Files.list(writable).use { paths ->
            paths.filter { it.fileName.toString() != "mods_here_will_be_enabled_by_default.txt" }.toList()
        }
        require(existing.isEmpty() || existing.map { it.fileName.toString() }.toSet() == enabledIds) {
            "启用目录包含旧的或未配置内容；请使用新的 worker home：$writable"
        }
        if (enabledIds.isEmpty()) return emptyList()
        val root = requireNotNull(sourceRoot) { "启用 Mod 必须提供服务端 mods 根目录" }.toAbsolutePath().normalize()
        requireReal(root)
        val realRoot = root.toRealPath()
        // 全部来源预检通过后才创建 staging，不能让后一个源缺失留下前一个的副本。
        val sources = Official115ModSources.select(realRoot, enabledIds)
        val content = sources.map { (id, source) ->
            Official115Mod(id, sourceDigest(source, home))
        }
        if (existing.isNotEmpty()) {
            // 关房再建只复用已完整发布、与配置及源内容完全一致的真实副本。
            content.forEach { mod -> verifyLoadedSource(home, mod, writable.resolve(mod.id)) }
            return content
        }
        // 与启用目录在同一 home／文件系统内；官方扫描不到 staging。
        val staging = Files.createTempDirectory(home, "tserver-mod-staging-")
        val published = mutableListOf<Path>()
        try {
            for ((id, source) in sources) {
                val destination = Files.createDirectory(staging.resolve(id))
                if (source.archive) Official115ModSources.materialize(source, destination)
                else Files.walk(source.path).use { paths -> paths.sorted().forEach { entry ->
                    requireReal(entry)
                    val target = destination.resolve(source.path.relativize(entry))
                    if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                        if (target != destination) Files.createDirectory(target)
                    } else copyFile(entry, target)
                } }
            }
            content.forEach { mod ->
                require(treeDigest(staging.resolve(mod.id)) == mod.contentDigest &&
                    sourceDigest(sources.getValue(mod.id), home) == mod.contentDigest) {
                    "复制期间 mod 内容发生变化：${mod.id}"
                }
            }
            for (mod in content) {
                val destination = writable.resolve(mod.id)
                require(!Files.exists(destination, NOFOLLOW_LINKS)) { "Mod 发布目标已存在：$destination" }
                publish(staging.resolve(mod.id), destination)
                published.add(destination)
            }
        } catch (failure: Throwable) {
            // 只回滚本次已发布的目录；已有、未知及其他任务的内容一律不删除。
            for (directory in published.asReversed()) {
                try { deleteOwnedTree(directory, home) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            }
            try { deleteOwnedTree(staging, home) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
        deleteOwnedTree(staging, home)
        return content
    }

    fun verifyLoadedSource(home: Path, mod: Official115Mod, actualSource: Path) {
        val expected = home.resolve("assets/builtin_mods_enabled").resolve(mod.id).toAbsolutePath().normalize()
        val actual = actualSource.toAbsolutePath().normalize()
        require(actual.startsWith(expected)) { "官方 Mod 来源冲突：${mod.id}，期望=$expected，实际=$actual" }
        Official115RuntimeHome.verifyWritableRoot(expected, home)
        Official115RuntimeHome.verifyWritableRoot(actual, home)
        require(actual.toRealPath().startsWith(expected.toRealPath())) { "官方 Mod 来源越界：${mod.id}" }
        require(treeDigest(expected) == mod.contentDigest) { "Mod 副本与已验证摘要不一致：${mod.id}" }
    }

    private fun deleteOwnedTree(directory: Path, home: Path) {
        // 校验最终绝对路径和真实路径，不跟随链接或 junction 清理外部目录。
        Official115RuntimeHome.verifyWritableRoot(directory, home)
        val entries = Files.walk(directory).use { paths -> paths.toList() }
        entries.forEach(::requireReal)
        entries.sortedDescending().forEach { Files.delete(it) }
    }

    private fun requireReal(path: Path) {
        Official115ModSources.requireReal(path)
    }

    private fun sourceDigest(source: Official115ModSource, home: Path): String {
        if (!source.archive) return treeDigest(source.path)
        val temporary = Files.createTempDirectory(home, "tserver-mod-inspect-")
        return try {
            Official115ModSources.materialize(source, temporary)
            treeDigest(temporary)
        } finally { deleteOwnedTree(temporary, home) }
    }

    fun treeDigest(root: Path): String {
        requireReal(root)
        val digest = MessageDigest.getInstance("SHA-256")
        Files.walk(root).use { paths -> paths.sorted().forEach { path ->
            requireReal(path)
            val name = root.relativize(path).toString().replace('\\', '/').toByteArray(Charsets.UTF_8)
            digest.update(if (Files.isDirectory(path, NOFOLLOW_LINKS)) 0.toByte() else 1.toByte())
            digest.update(ByteBuffer.allocate(4).putInt(name.size).array())
            digest.update(name)
            if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                digest.update(ByteBuffer.allocate(8).putLong(Files.size(path)).array())
                Files.newInputStream(path).use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
            }
        } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
