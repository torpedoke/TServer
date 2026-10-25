package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class Official115NetworkEnginePatchTest {
    private val target = "com/corrodinggames/fixture/AnnouncementProbe"
    private val className = target.replace('/', '.')

    @Test
    fun `only the d float announcement call is intercepted`() {
        val original = requireNotNull(
            javaClass.classLoader.getResourceAsStream("$target.class"),
        ).use { it.readBytes() }
        val patched = Official115NetworkEnginePatch.patch(original, target)
        assertFalse(original.contentEquals(patched))
        // 重复应用同样的补丁不应重复注入。
        assertArrayEquals(patched, Official115NetworkEnginePatch.patch(patched, target))

        val loader = PatchLoader(javaClass.classLoader, className, patched)
        val type = Class.forName(className, true, loader)
        val probe = type.getConstructor().newInstance()
        val announce = type.getMethod("d", Float::class.javaPrimitiveType)
        val direct = type.getMethod("j", String::class.java)
        @Suppress("UNCHECKED_CAST")
        val sent = type.getField("sent").get(probe) as MutableList<String>

        val five = Official115ReturnAnnouncementPolicy.officialText(5)
        Official115ReturnAnnouncements.begin(probe, managed = true, expected = five).use {
            announce.invoke(probe, 5f)
            assertEquals(emptyList<String>(), sent)

            // d(float) 的另一条通知文本不同，必须保留。
            announce.invoke(probe, 7f)
            assertEquals(listOf(Official115ReturnAnnouncementPolicy.officialText(7)), sent)

            // 同一文本由玩家/普通消息直接调用 j(String)，必须原样广播。
            direct.invoke(probe, five)
            assertEquals(
                listOf(Official115ReturnAnnouncementPolicy.officialText(7), five),
                sent,
            )
        }

        // 退出同步范围后，即使文本相同也不再抑制。
        announce.invoke(probe, 5f)
        assertEquals(3, sent.size)

        Official115ReturnAnnouncements.begin(probe, managed = false, expected = five).use {
            announce.invoke(probe, 5f)
        }
        assertEquals(4, sent.size)
    }

    @Test
    fun `missing method fails instead of pretending to patch`() {
        val original = requireNotNull(
            javaClass.classLoader.getResourceAsStream(
                "com/corrodinggames/fixture/LoaderProbe.class",
            ),
        ).use { it.readBytes() }
        val failure = runCatching {
            Official115NetworkEnginePatch.patch(original, "com/corrodinggames/fixture/LoaderProbe")
        }.exceptionOrNull()
        assertEquals(IllegalStateException::class.java, failure?.javaClass)
    }

    private class PatchLoader(
        parent: ClassLoader,
        private val targetName: String,
        private val bytes: ByteArray,
    ) : ClassLoader(parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> =
            synchronized(getClassLoadingLock(name)) {
                val loaded = findLoadedClass(name) ?: if (name == targetName) {
                    defineClass(name, bytes, 0, bytes.size)
                } else {
                    super.loadClass(name, false)
                }
                if (resolve) resolveClass(loaded)
                loaded
            }
    }
}
