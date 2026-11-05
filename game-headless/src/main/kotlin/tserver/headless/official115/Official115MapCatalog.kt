package tserver.headless.official115

import tserver.game.LobbyMapId
import tserver.game.LobbyMapSelection
import tserver.game.LobbyMapType
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.name

/** 目录里的一条地图记录。`enginePath` 是官方相对路径，`title` 是客户端看到的显示名。 */
internal data class Official115MapEntry(
    val type: LobbyMapType,
    val enginePath: String,
    val title: String,
    val maxPlayers: Int,
) {
    fun selection(): LobbyMapSelection = LobbyMapSelection(type, LobbyMapId(enginePath))
}

/** 标题解析结果：找到 / 没找到 / 有歧义。歧义不能默默挑一个。 */
internal sealed interface Official115MapResolution {
    data class Found(val entry: Official115MapEntry) : Official115MapResolution
    data object Missing : Official115MapResolution
    data class Ambiguous(val matches: List<Official115MapEntry>) : Official115MapResolution
}

/**
 * 地图目录：把客户端发来的**标题**翻译成官方路径。
 *
 * 客户端选图时发的是显示名（实测原文：`-qc -map 'Crossing Large (10p)'`、
 * `-qc -map 'Fire Bridge (2p) [by uber]'`），而引擎里存的是带 `[z;p10]` 前缀的文件名，
 * 两者不同形，只能靠目录匹配，不能拼字符串。
 *
 * 匹配规则照抄旧服 `MapCatalog.matches` 的语义：忽略大小写、去掉前导 `[…]` 标记、
 * 去掉 ` [by 作者]` 后缀、下划线当空格。
 */
internal object Official115MapCatalog {
    private val PLAYER_HINT = Regex("^\\[[^]]*?p(\\d+)[^]]*]", RegexOption.IGNORE_CASE)

    /** 扫描允许的来源；不解析 tmx 内容，官方资源只读，自定义资源仍使用服务端目录。 */
    fun scan(gameDir: Path?, homeDir: Path?, officialMapsEnabled: Boolean = true): List<Official115MapEntry> {
        return scanDirectories(gameDir, homeDir?.resolve("maps"), officialMapsEnabled)
    }

    fun scanDirectories(gameDir: Path?, customMapsDir: Path?, officialMapsEnabled: Boolean = true): List<Official115MapEntry> {
        val entries = ArrayList<Official115MapEntry>()
        if (officialMapsEnabled) gameDir?.let { root ->
            entries += scanRoot(root.resolve("assets/maps/skirmish"), LobbyMapType.SKIRMISH, "maps/skirmish/")
        }
        customMapsDir?.let { root ->
            entries += scanRoot(root, LobbyMapType.CUSTOM, "")
        }
        return entries.sortedWith(compareBy({ it.type.ordinal }, { it.title.lowercase(Locale.ROOT) }))
    }

    private fun scanRoot(root: Path, type: LobbyMapType, prefix: String): List<Official115MapEntry> {
        if (!Files.isDirectory(root)) return emptyList()
        val result = ArrayList<Official115MapEntry>()
        Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.name.lowercase(Locale.ROOT).endsWith(".tmx") }
                .forEach { file ->
                    val relative = root.relativize(file).toString().replace('\\', '/')
                    val title = file.name.substring(0, file.name.length - ".tmx".length)
                    result += Official115MapEntry(
                        type = type,
                        enginePath = prefix + relative,
                        title = title,
                        maxPlayers = playerHint(title),
                    )
                }
        }
        return result
    }

    /** 文件名里的 `[p4]` / `[z;p10]` 提示；没有则 0。 */
    fun playerHint(title: String): Int =
        PLAYER_HINT.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

    /** 客户端标题 → 目录条目。完全匹配优先于包含匹配；多义不猜。 */
    fun resolve(entries: List<Official115MapEntry>, query: String?): Official115MapResolution {
        val needle = query?.trim() ?: return Official115MapResolution.Missing
        if (needle.isEmpty()) return Official115MapResolution.Missing
        val exact = ArrayList<Official115MapEntry>()
        val partial = ArrayList<Official115MapEntry>()
        for (entry in entries) {
            when {
                matches(needle, entry) -> exact += entry

                entry.title.contains(needle, ignoreCase = true) -> partial += entry
            }
        }
        val candidates = if (exact.isNotEmpty()) exact else partial
        return when {
            candidates.isEmpty() -> Official115MapResolution.Missing
            candidates.size == 1 -> Official115MapResolution.Found(candidates.single())
            else -> Official115MapResolution.Ambiguous(candidates)
        }
    }

    /** 原版选图提交完整标题；不使用包含匹配，重名必须拒绝。 */
    fun resolveSelection(entries: List<Official115MapEntry>, raw: String): Official115MapResolution {
        val text = raw.trim()
        val query = if (text.length >= 2 && text.first() == text.last() &&
            (text.first() == '\'' || text.first() == '"')) text.substring(1, text.length - 1).trim() else text
        if (query.isBlank()) return Official115MapResolution.Missing
        val candidates = entries.filter { entry ->
            query.equals(entry.enginePath, true) ||
                stripAuthorSuffix(proxyTitle(query)).equals(stripAuthorSuffix(proxyTitle(entry.title)), true)
        }
        return when (candidates.size) {
            0 -> Official115MapResolution.Missing
            1 -> Official115MapResolution.Found(candidates.single())
            else -> Official115MapResolution.Ambiguous(candidates)
        }
    }

    /** 与旧服同语义：显示名 / 路径 / 文件名（含去扩展名）/ 去前导标记 / 去作者后缀 全比较。 */
    fun matches(query: String, entry: Official115MapEntry): Boolean {
        val needle = query.trim()
        if (needle.isEmpty()) return false
        val display = entry.title
        val proxy = proxyTitle(display)
        val basename = entry.enginePath.substringAfterLast('/')
        val requestedBase = stripAuthorSuffix(needle)
        val displayBase = stripAuthorSuffix(display)
        val proxyBase = stripAuthorSuffix(proxy)
        return needle.equals(display, ignoreCase = true) ||
            needle.equals(entry.enginePath, ignoreCase = true) ||
            needle.equals(basename, ignoreCase = true) ||
            needle.equals(stripExtension(basename), ignoreCase = true) ||
            needle.equals(proxy, ignoreCase = true) ||
            requestedBase.equals(displayBase, ignoreCase = true) ||
            requestedBase.equals(proxyBase, ignoreCase = true) ||
            displayBase.contains(requestedBase, ignoreCase = true)
    }

    /** 去掉前导 `[…]` 标记并把下划线换成空格——客户端显示名的形态。 */
    fun proxyTitle(title: String): String =
        title.replaceFirst(Regex("^\\[[^]]*]"), "").replace('_', ' ').trim()

    fun stripAuthorSuffix(value: String): String {
        val marker = value.indexOf(" [by ")
        return (if (marker < 0) value else value.substring(0, marker)).trim()
    }

    private fun stripExtension(name: String): String =
        if (name.lowercase(Locale.ROOT).endsWith(".tmx")) name.dropLast(4) else name

    /** 写入 room 的地图路径：skirmish 去掉 `maps/skirmish/` 前缀。 */
    fun roomPath(entry: Official115MapEntry): String {
        val path = entry.enginePath.replace('\\', '/')
        return if (entry.type == LobbyMapType.SKIRMISH && path.startsWith("maps/skirmish/")) {
            path.removePrefix("maps/skirmish/")
        } else {
            path
        }
    }

    /** 写入 NetworkEngine 的网络地图路径：skirmish 必须带前缀。 */
    fun networkPath(entry: Official115MapEntry): String {
        val path = entry.enginePath.replace('\\', '/')
        return when (entry.type) {
            LobbyMapType.SKIRMISH -> if (path.startsWith("maps/skirmish/")) path else "maps/skirmish/$path"
            else -> path
        }
    }

    /** 官方地图类型枚举的引擎名（`j/ai` 的三个常量返回这些字符串）。 */
    fun engineTypeName(type: LobbyMapType): String = when (type) {
        LobbyMapType.SKIRMISH -> "skirmishMap"
        LobbyMapType.CUSTOM -> "customMap"
        LobbyMapType.SAVED_GAME -> "savedGame"
    }

    /**
     * Player positions referenced by placed map objects. Values are the zero-based team indexes
     * stored in Tiled object properties; `none` and negative neutral values are not player slots.
     *
     * Returns null for an unreadable/malformed map. An empty set is valid (for example many
     * built-in skirmish maps contain no pre-placed units).
     */
    fun referencedPlayerSlots(source: Path): Set<Int>? = runCatching {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isXIncludeAware = false
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }
        val document = Files.newInputStream(source).use { input ->
            factory.newDocumentBuilder().parse(input)
        }
        val objects = document.getElementsByTagName("object")
        val slots = linkedSetOf<Int>()
        for (objectIndex in 0 until objects.length) {
            val objectNode = objects.item(objectIndex)
            val properties = objectNode.childNodes
            for (propertyIndex in 0 until properties.length) {
                val propertyGroup = properties.item(propertyIndex)
                if (propertyGroup.nodeName != "properties") continue
                val entries = propertyGroup.childNodes
                for (entryIndex in 0 until entries.length) {
                    val entry = entries.item(entryIndex)
                    if (entry.nodeName != "property") continue
                    val attributes = entry.attributes ?: continue
                    if (attributes.getNamedItem("name")?.nodeValue != "team") continue
                    val raw = attributes.getNamedItem("value")?.nodeValue?.trim() ?: continue
                    if (raw.equals("none", ignoreCase = true)) continue
                    val slot = raw.toIntOrNull() ?: error("地图玩家位不是整数")
                    if (slot >= 0) slots += slot
                }
            }
        }
        slots.toSet()
    }.getOrNull()
}
