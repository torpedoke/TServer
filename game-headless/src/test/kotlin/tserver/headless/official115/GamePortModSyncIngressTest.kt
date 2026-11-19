package tserver.headless.official115

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class GamePortModSyncIngressTest {
    @Test fun `v3 and v4 route with header replay and near magic remains game traffic`() {
        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { server ->
            val handler = object : Official115DirectModSyncHandler {
                override fun handle(socket: Socket) { throw AssertionError("v1 handler") }
                override fun handleV2(socket: Socket) { throw AssertionError("v2 handler") }
                override fun handleV3(socket: Socket) {
                    assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1), socket.getInputStream().readNBytes(8))
                    socket.getOutputStream().write(3)
                }
                override fun handleV4(socket: Socket) {
                    assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1), socket.getInputStream().readNBytes(8))
                    socket.getOutputStream().write(4)
                }
            }
            GamePortModSyncIngress(server, handler).use { ingress ->
                for (version in 3..4) {
                    Socket(InetAddress.getLoopbackAddress(), server.localPort).use { client ->
                        client.soTimeout = 3000
                        client.getOutputStream().write("TXJSMD$version\n".toByteArray() + byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1))
                        assertEquals(version, client.getInputStream().read())
                    }
                    Socket(InetAddress.getLoopbackAddress(), server.localPort).use { client ->
                        val bytes = "TXJSMD${version}x".toByteArray()
                        client.getOutputStream().write(bytes)
                        ingress.acceptGame().use { assertArrayEquals(bytes, it.getInputStream().readNBytes(bytes.size)) }
                    }
                }
            }
        }
    }

    @Test fun `registration log hides prefixed and bare credentials without changing unrelated logs`() {
        val secret = "a".repeat(64)
        assertEquals("Using query string:txjsmd3r_<redacted>", Official115QueryLogs.redact("Using query string: txjsmd3r_$secret"))
        assertEquals("Using query string:txjsmd2_<redacted>", Official115QueryLogs.redact("Using query string:txjsmd2_$secret"))
        assertEquals("Using query string:txjsmd4_<redacted>", Official115QueryLogs.redact("Using query string:txjsmd4_$secret"))
        assertEquals("Using query string:txjsmd4r_<redacted>", Official115QueryLogs.redact("Using query string:txjsmd4r_${secret}_${"b".repeat(32)}"))
        for (query in listOf(secret, "ordinary", " future_kind\nsecond line", "txjsmd4", "")) {
            assertEquals("Using query string:<redacted>", Official115QueryLogs.redact("Using query string:$query"))
        }
        assertEquals("Client registered", Official115QueryLogs.redact("Client registered"))
    }
    @Test
    fun `fragmented prefix is routed only after all eight bytes and original bytes replay intact`() {
        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { server ->
            GamePortModSyncIngress(server, { socket ->
                val input = java.io.DataInputStream(socket.getInputStream())
                assertEquals(0, input.readInt())
                assertEquals(1, input.readInt())
                assertEquals(42, socket.getInputStream().read())
                socket.getOutputStream().write(99)
            }).use { ingress ->
                Socket(InetAddress.getLoopbackAddress(), server.localPort).use { direct ->
                    direct.soTimeout = 3_000
                    GamePortModSyncIngress.MAGIC.forEach { byte ->
                        direct.getOutputStream().write(byte.toInt())
                        direct.getOutputStream().flush()
                        Thread.sleep(10)
                    }
                    direct.getOutputStream().write(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1, 42))
                    assertEquals(99, direct.getInputStream().read())
                    assertEquals(-1, direct.getInputStream().read())
                }
                Socket(InetAddress.getLoopbackAddress(), server.localPort).use { client ->
                    val original = byteArrayOf(84, 88, 0, 127, -1, 5)
                    client.getOutputStream().write(original)
                    ingress.acceptGame().use { game ->
                        assertArrayEquals(original, game.getInputStream().readNBytes(original.size))
                        assertEquals(client.localPort, game.port)
                        assertEquals(client.localAddress, game.inetAddress)
                        game.getOutputStream().write(17)
                        assertEquals(17, client.getInputStream().read())
                    }
                }
            }
        }
    }

    @Test
    fun `slow direct prefix does not block ordinary game admission and no-byte client reaches handshake`() {
        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { server ->
            GamePortModSyncIngress(server, { fail("Incomplete prefix entered handler") }).use { ingress ->
                Socket(InetAddress.getLoopbackAddress(), server.localPort).use { slow ->
                    slow.getOutputStream().write('T'.code)
                    Socket(InetAddress.getLoopbackAddress(), server.localPort).use { ordinary ->
                        ordinary.getOutputStream().write(byteArrayOf(0, 0, 0, 3))
                        val began = System.nanoTime()
                        ingress.acceptGame().use { game ->
                            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 1_500)
                            assertEquals(ordinary.localPort, game.port)
                            assertEquals(0, game.getInputStream().read())
                        }
                    }
                    Socket(InetAddress.getLoopbackAddress(), server.localPort).use { waiting ->
                        waiting.soTimeout = 3_000
                        ingress.acceptGame().use { game ->
                            assertEquals(waiting.localPort, game.port)
                            game.getOutputStream().write(7)
                            assertEquals(7, waiting.getInputStream().read())
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `closing ingress wakes official accept and cancels classified transfer`() {
        ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { server ->
            val pool = Executors.newSingleThreadExecutor()
            val accepting = CountDownLatch(1)
            val classified = CompletableFuture<Socket>()
            val transferStopped = CountDownLatch(1)
            val ingress = GamePortModSyncIngress(server, { socket ->
                try {
                    val input = java.io.DataInputStream(socket.getInputStream())
                    assertEquals(40, input.readInt())
                    assertEquals(3, input.readInt())
                    assertEquals("tserver-modsync-direct", Thread.currentThread().name)
                    classified.complete(socket)
                    input.read() // Withhold the request payload so this transfer waits for close.
                } catch (failure: Throwable) {
                    classified.completeExceptionally(failure)
                    throw failure
                } finally { transferStopped.countDown() }
            })
            try {
                val accepted = pool.submit<Socket> {
                    accepting.countDown()
                    ingress.acceptGame()
                }
                assertTrue(accepting.await(3, TimeUnit.SECONDS))
                Socket(InetAddress.getLoopbackAddress(), server.localPort).use { direct ->
                    direct.soTimeout = 3_000
                    val output = java.io.DataOutputStream(direct.getOutputStream())
                    output.write(GamePortModSyncIngress.MAGIC)
                    output.writeInt(40)
                    output.writeInt(3)
                    output.flush()
                    // A successful client connect/write alone can still leave the socket in the
                    // outer ServerSocket backlog. The handler proves accept, classification and
                    // transfer-worker ownership before exercising ingress cleanup.
                    val owned = classified.get(3, TimeUnit.SECONDS)
                    assertEquals(direct.localPort, owned.port)
                    assertFalse(accepted.isDone)
                    ingress.close()
                    val failure = assertThrows(ExecutionException::class.java) { accepted.get(3, TimeUnit.SECONDS) }
                    assertTrue(failure.cause is SocketException)
                    assertTrue(owned.isClosed)
                    assertTrue(transferStopped.await(3, TimeUnit.SECONDS))
                    assertEquals(-1, direct.getInputStream().read())
                    assertFalse(server.isClosed, "The outer official listener retains its own shutdown obligation")
                }
            } finally {
                ingress.close()
                pool.shutdownNow()
                assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun `closing races with classifier removal without collection-size snapshot failures`() {
        repeat(40) {
            ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { server ->
                val ingress = GamePortModSyncIngress(server, { fail("incomplete prefix must not dispatch") })
                val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
                client.getOutputStream().write('T'.code)
                val closer = Thread { client.close() }
                try {
                    closer.start()
                    assertDoesNotThrow { ingress.close() }
                    closer.join(1000)
                } finally { client.close(); ingress.close() }
            }
        }
    }

    @Test
    fun `accept patch loads verified official class without changing original jar`() {
        val home = listOfNotNull(System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
            Path.of("D:/APP/Steam/steamapps/common/Rusted Warfare")).firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) }
        assumeTrue(home != null, "Official engine fixture unavailable")
        val bytes = JarFile(home!!.resolve("game-lib.jar").toFile()).use { jar ->
            jar.getInputStream(jar.getJarEntry(Official115DirectModSyncPatch.TARGET.replace('.', '/') + ".class")).use { it.readBytes() }
        }
        assertTrue(Official115DirectModSyncPatch.patch(bytes).isNotEmpty())
        Official115ClassLoader.open(home).use { loader ->
            assertNotNull(loader.loadClass(Official115DirectModSyncPatch.TARGET).getMethod("run"))
        }
    }
}
