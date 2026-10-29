package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path

class Official115RedirectPacketCodecTest {
    @Test fun `official writer encodes packet 178 in client order`() {
        val dirs = listOfNotNull(System.getenv("TSERVER_GAME_DIR")?.let { Path.of(it) },
            Path.of("dist/dev/tserver/engine/official115"), Path.of("../dist/dev/tserver/engine/official115"))
        val dir = dirs.firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) }
        assumeTrue(dir != null, "官方引擎目录不可用")
        Official115ClassLoader.open(requireNotNull(dir).toAbsolutePath().normalize()).use { loader ->
            val packet = Official115RedirectPacketCodec(loader).encode("example.com:5123/token")
            assertEquals(178, packet.javaClass.getField("b").getInt(packet))
            DataInputStream(ByteArrayInputStream(packet.javaClass.getField("c").get(packet) as ByteArray)).use { input ->
                assertEquals(0, input.readUnsignedByte())
                assertEquals(3, input.readInt())
                assertEquals(false, input.readBoolean())
                assertEquals(1, input.readInt())
                assertEquals("example.com:5123/token", input.readUTF())
                assertEquals(0, input.available())
            }
        }
    }
}
