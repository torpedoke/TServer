package tserver.web.registry

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.web.registry.WebPathError.AMBIGUOUS_ENCODING
import tserver.web.registry.WebPathError.BACKSLASH
import tserver.web.registry.WebPathError.CONTROL_CHARACTER
import tserver.web.registry.WebPathError.DOT_SEGMENT
import tserver.web.registry.WebPathError.EMPTY
import tserver.web.registry.WebPathError.EMPTY_SEGMENT
import tserver.web.registry.WebPathError.ENCODED_SEPARATOR
import tserver.web.registry.WebPathError.ILLEGAL_CHARACTER
import tserver.web.registry.WebPathError.INVALID_PARAMETER
import tserver.web.registry.WebPathError.INVALID_PERCENT_ESCAPE
import tserver.web.registry.WebPathError.INVALID_UTF8
import tserver.web.registry.WebPathError.NOT_ABSOLUTE
import tserver.web.registry.WebPathError.QUERY_IN_PATH
import tserver.web.registry.WebPathError.TOO_LONG
import tserver.web.registry.WebPathError.TOO_MANY_SEGMENTS

class WebPathRulesTest {
    private fun reasonOf(path: String): WebPathError =
        assertThrows(WebPathException::class.java) { WebPathRules.normalize(path) }.reason

    @Test
    fun `splits absolute paths into decoded segments`() {
        val path = WebPathRules.normalize("/plugins/demo/api/v1/status")
        assertEquals(listOf("plugins", "demo", "api", "v1", "status"), path.segments)
        assertEquals("/plugins/demo/api/v1/status", path.canonicalPath)
        assertEquals(5, path.depth)
    }

    @Test
    fun `root path is the only zero segment path`() {
        val root = WebPathRules.normalize("/")
        assertEquals(emptyList<String>(), root.segments)
        assertEquals("/", root.canonicalPath)
    }

    @Test
    fun `a single trailing slash is ignored and repeated slashes are rejected`() {
        assertEquals(WebPathRules.normalize("/a/b"), WebPathRules.normalize("/a/b/"))
        assertEquals("/a/b", WebPathRules.normalize("/a/b/").canonicalPath)
        assertEquals(EMPTY_SEGMENT, reasonOf("//"))
        assertEquals(EMPTY_SEGMENT, reasonOf("/a//b"))
        assertEquals(EMPTY_SEGMENT, reasonOf("/a//"))
    }

    @Test
    fun `percent escapes decode exactly once and plus is not a space`() {
        assertEquals(listOf("a b"), WebPathRules.normalize("/a%20b").segments)
        assertEquals(listOf("a+b"), WebPathRules.normalize("/a+b").segments)
        assertEquals(listOf("中文"), WebPathRules.normalize("/%E4%B8%AD%E6%96%87").segments)
        assertEquals(WebPathRules.normalize("/中文"), WebPathRules.normalize("/%E4%B8%AD%E6%96%87"))
        // 合法代理对（emoji）在原始形式和百分号编码形式下规范化结果一致。
        assertEquals(WebPathRules.normalize("/😀"), WebPathRules.normalize("/%F0%9F%98%80"))
    }

    @Test
    fun `encoded separators are rejected instead of becoming path structure`() {
        assertEquals(ENCODED_SEPARATOR, reasonOf("/a%2Fb"))
        assertEquals(ENCODED_SEPARATOR, reasonOf("/a%2fb"))
        assertEquals(BACKSLASH, reasonOf("/a%5Cb"))
        assertEquals(BACKSLASH, reasonOf("/a\\b"))
    }

    @Test
    fun `dot segments and double encoded dot segments are rejected`() {
        assertEquals(DOT_SEGMENT, reasonOf("/.."))
        assertEquals(DOT_SEGMENT, reasonOf("/../etc/passwd"))
        assertEquals(DOT_SEGMENT, reasonOf("/a/./b"))
        assertEquals(DOT_SEGMENT, reasonOf("/a/.."))
        assertEquals(DOT_SEGMENT, reasonOf("/%2e%2e/x"))
        assertEquals(DOT_SEGMENT, reasonOf("/a/%2E%2E/b"))
        // 单次解码后得到 "%2e%2e"；若再解码就会变成点段，因此直接拒绝。
        assertEquals(AMBIGUOUS_ENCODING, reasonOf("/%252e%252e/x"))
    }

    @Test
    fun `malformed percent escapes are rejected`() {
        assertEquals(INVALID_PERCENT_ESCAPE, reasonOf("/a%"))
        assertEquals(INVALID_PERCENT_ESCAPE, reasonOf("/a%2"))
        assertEquals(INVALID_PERCENT_ESCAPE, reasonOf("/a%zz"))
        assertEquals(INVALID_PERCENT_ESCAPE, reasonOf("/a%2G"))
    }

    @Test
    fun `invalid utf8 and lone surrogates are rejected`() {
        assertEquals(INVALID_UTF8, reasonOf("/%C3%28"))
        assertEquals(INVALID_UTF8, reasonOf("/%E4%B8"))
        assertEquals(INVALID_UTF8, reasonOf("/%FF"))
        assertEquals(INVALID_UTF8, reasonOf("/a\uD800b"))
        assertEquals(INVALID_UTF8, reasonOf("/a\uDC00b"))
    }

    @Test
    fun `control characters are rejected raw or encoded`() {
        assertEquals(CONTROL_CHARACTER, reasonOf("/a%00b"))
        assertEquals(CONTROL_CHARACTER, reasonOf("/a%0Ab"))
        assertEquals(CONTROL_CHARACTER, reasonOf("/a%7Fb"))
        assertEquals(CONTROL_CHARACTER, reasonOf("/a%09b"))
        assertEquals(CONTROL_CHARACTER, reasonOf("/a\u0001b"))
    }

    @Test
    fun `query strings and fragments never belong to the path`() {
        assertEquals(QUERY_IN_PATH, reasonOf("/a?x=1"))
        assertEquals(ILLEGAL_CHARACTER, reasonOf("/a#frag"))
        assertEquals(ILLEGAL_CHARACTER, reasonOf("/a b"))
        assertEquals(ILLEGAL_CHARACTER, reasonOf("/a%3Fb"))
        assertEquals(ILLEGAL_CHARACTER, reasonOf("/a%23b"))
    }

    @Test
    fun `non absolute empty and oversized paths are rejected`() {
        assertEquals(EMPTY, reasonOf(""))
        assertEquals(NOT_ABSOLUTE, reasonOf("plugins/demo"))
        assertEquals(TOO_LONG, reasonOf("/" + "a".repeat(WebPathRules.MAX_PATH_LENGTH)))
        val deep = "/" + (1..WebPathRules.MAX_SEGMENTS + 1).joinToString("/") { "s$it" }
        assertEquals(TOO_MANY_SEGMENTS, reasonOf(deep))
    }

    @Test
    fun `normalized path keeps an immutable copy`() {
        val source = mutableListOf("a", "b")
        val path = NormalizedPath(source, "/a/b")
        source += "c"
        assertEquals(listOf("a", "b"), path.segments)
        assertThrows(UnsupportedOperationException::class.java) {
            (path.segments as MutableList<String>).clear()
        }
        assertEquals(path, NormalizedPath(listOf("a", "b"), "/a/b"))
        assertNotEquals(path, NormalizedPath(listOf("a", "c"), "/a/c"))
    }

    @Test
    fun `normalizeOrNull reports invalid paths as null`() {
        assertEquals(null, WebPathRules.normalizeOrNull("/a%2Fb"))
        assertEquals("/a", WebPathRules.normalizeOrNull("/a")?.canonicalPath)
    }

    @Test
    fun `route declarations support literal and single segment parameter paths`() {
        val pattern = RoutePathRules.parse("/rooms/{id}/players")
        assertEquals("/rooms/{id}/players", pattern.canonicalPath)
        assertEquals(listOf<String?>("rooms", null, "players"), pattern.signature)
        assertEquals(listOf("id"), pattern.parameterNames)
        assertEquals("/", RoutePathRules.parse("/").canonicalPath)
        assertEquals("/a/b", RoutePathRules.parse("/a/b/").canonicalPath)
    }

    @Test
    fun `different parameter names produce the same route signature`() {
        assertEquals(RoutePathRules.parse("/rooms/{id}").signature, RoutePathRules.parse("/rooms/{roomId}").signature)
        assertNotEquals(RoutePathRules.parse("/rooms/{id}").signature, RoutePathRules.parse("/rooms/id").signature)
    }

    @Test
    fun `route declarations reject catch all regex and malformed parameters`() {
        for (path in listOf("/rooms/{*rest}", "/rooms/{id}.json", "/rooms/id}", "/rooms/{id", "/rooms/{}", "/rooms/{1id}")) {
            assertTrue(
                assertThrows(WebPathException::class.java) { RoutePathRules.parse(path) }.reason == INVALID_PARAMETER,
                "应拒绝 $path",
            )
        }
        assertEquals(
            WebPathError.DUPLICATE_PARAMETER,
            assertThrows(WebPathException::class.java) { RoutePathRules.parse("/{id}/{id}") }.reason,
        )
    }

    @Test
    fun `route declarations reject encoded ambiguous and relative paths`() {
        assertEquals(AMBIGUOUS_ENCODING, assertThrows(WebPathException::class.java) { RoutePathRules.parse("/a%2Fb") }.reason)
        assertEquals(NOT_ABSOLUTE, assertThrows(WebPathException::class.java) { RoutePathRules.parse("a/b") }.reason)
        assertEquals(DOT_SEGMENT, assertThrows(WebPathException::class.java) { RoutePathRules.parse("/a/../b") }.reason)
        assertEquals(EMPTY_SEGMENT, assertThrows(WebPathException::class.java) { RoutePathRules.parse("/a//b") }.reason)
        assertEquals(BACKSLASH, assertThrows(WebPathException::class.java) { RoutePathRules.parse("/a\\b") }.reason)
        assertEquals(
            ILLEGAL_CHARACTER,
            assertThrows(WebPathException::class.java) { RoutePathRules.parse("/a b") }.reason,
        )
    }

    @Test
    fun `route declarations reject lone surrogates but keep legitimate unicode`() {
        for (path in listOf("/a\uD800", "/a\uDC00", "/\uD800/b", "/a/\uDC00b", "/😀\uD83D")) {
            assertEquals(
                INVALID_UTF8,
                assertThrows(WebPathException::class.java) { RoutePathRules.parse(path) }.reason,
                path,
            )
        }
        assertEquals("/emoji/😀", RoutePathRules.parse("/emoji/😀").canonicalPath)
        assertEquals("/中文/页面", RoutePathRules.parse("/中文/页面").canonicalPath)
    }
}
