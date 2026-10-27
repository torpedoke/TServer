package tserver.headless.official115

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class Official115LobbyMemberBindingsTest {
    @Test
    fun `official jar exposes exact member execution bindings without starting the engine`() {
        val gameDir = listOfNotNull(System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
            Path.of("dist/dev/tserver/engine/official115"), Path.of("../dist/dev/tserver/engine/official115"))
            .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) }
        assumeTrue(gameDir != null, "未提供官方引擎目录，跳过可选绑定验证")
        Official115ClassLoader.open(requireNotNull(gameDir)).use { loader ->
            Official115LobbyMembers(
                Class.forName("com.corrodinggames.rts.gameFramework.j.ad", false, loader),
                Class.forName("com.corrodinggames.rts.game.n", false, loader),
                Class.forName("com.corrodinggames.rts.gameFramework.j.c", false, loader),
            )
            Official115AiRemoval(
                Class.forName("com.corrodinggames.rts.gameFramework.j.ad", false, loader),
                Class.forName("com.corrodinggames.rts.game.n", false, loader),
                Class.forName("com.corrodinggames.rts.gameFramework.j.c", false, loader),
                Class.forName("com.corrodinggames.rts.game.a.a", false, loader),
            )
        }
    }
}
