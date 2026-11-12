package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path

class Official115ChatPacketCodecTest {
    @Test
    fun `official jar writer encodes plain and server label packet 141 fields in stock order`() {
        val candidates = listOfNotNull(
            System.getenv("TSERVER_GAME_DIR")?.let { Path.of(it) },
            Path.of("dist/dev/tserver/engine/official115"),
            Path.of("../dist/dev/tserver/engine/official115"),
        ).map { it.toAbsolutePath().normalize() }
        val gameDir = candidates.firstOrNull {
            Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs"))
        }
        assumeTrue(gameDir != null, "本机未提供官方引擎目录，跳过可选的真实序列化验证")
        Official115ClassLoader.open(requireNotNull(gameDir)).use { loader ->
            val connectionType = Class.forName("com.corrodinggames.rts.gameFramework.j.c", false, loader)
            val codec = Official115ChatPacketCodec(loader, connectionType)
            assertPacket(codec, "plain text", null, -1)
            assertPacket(codec, "server text", "SERVER", 10)
            assertPacket(codec, "资金 +50,000", "领取成功", 3)
        }
    }

    private fun assertPacket(codec: Official115ChatPacketCodec, text: String, sender: String?, color: Int) {
        val packet = codec.encode(text, sender, color)
        val type = packet.javaClass
        assertEquals(141, type.getField("b").getInt(packet))
        val bytes = type.getField("c").get(packet) as ByteArray
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            assertEquals(text, input.readUTF())
            assertEquals(3, input.readUnsignedByte())
            val hasSender = input.readBoolean()
            assertEquals(sender != null, hasSender)
            if (hasSender) assertEquals(sender, input.readUTF())
            assertEquals(0, input.readInt(), "null source connection serializes to official zero")
            assertEquals(color, input.readInt())
            assertEquals(0, input.available(), "packet has no trailing fields")
        }
    }
}
