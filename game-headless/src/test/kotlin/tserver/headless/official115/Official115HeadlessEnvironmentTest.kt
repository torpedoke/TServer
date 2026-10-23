package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import tserver.game.OperationResult

class Official115HeadlessEnvironmentTest {
    @Test
    fun `optional official adapter prepares environment and releases initialization thread`() {
        val directory = System.getenv("TSERVER_INSPECT_GAME_DIR")
        assumeTrue(!directory.isNullOrBlank(), "未指定官方目录，跳过可选无头准备验证")
        Official115ClassLoader.open(Path.of(directory)).use { loader ->
            Official115Initialization().use { worker ->
                val bindings = Official115Bindings.inspect(loader)
                worker.call { Official115HeadlessEnvironment.inspect(loader, bindings).prepare() }
            }
        }
        // 不调用引擎工厂或 J()。
    }
    @Test
    fun `view distinguishes overloaded methods and has stable object behavior`() {
        val renderer = RendererProbe()
        val pointers = PointerProbe()
        val view = Official115HeadlessEnvironment.createView(ViewProbe::class.java, renderer, pointers) as ViewProbe
        assertTrue(view.b())
        assertTrue(view.n())
        assertFalse(view.c())
        assertSame(renderer, view.b(true))
        assertSame(renderer, view.b(false))
        assertSame(pointers, view.k())
        assertEquals("TServerHeadlessView", view.toString())
        assertTrue(view == view)
        assertFalse(view.equals(Any()))
        assertEquals(System.identityHashCode(view), view.hashCode())
        view.a()
    }

    @Test
    fun `optional official installation passes structural inspection only`() {
        val directory = System.getenv("TSERVER_INSPECT_GAME_DIR")
        assumeTrue(!directory.isNullOrBlank(), "未指定官方目录，仅跳过可选结构检查")
        Official115ClassLoader.open(Path.of(directory)).use { loader ->
            val bindings = Official115Bindings.inspect(loader)
            Official115HeadlessEnvironment.inspect(loader, bindings)
            // 不调用 prepare、工厂或 J()，不会启动游戏或写入玩家配置。
        }
    }
}

interface ViewProbe {
    fun b(): Boolean
    fun n(): Boolean
    fun c(): Boolean
    fun b(ready: Boolean): RendererProbe
    fun k(): PointerProbe
    fun a()
}

class RendererProbe
class PointerProbe
