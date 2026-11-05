package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.room.ConnectionId
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** SPI and packet ownership tests, not real PC/Android protocol acceptance. */
class Official115DeferredRegistrationTest {
    class Connection {
        @JvmField var o: String? = "token"
        @JvmField var d: Socket? = null
        @JvmField var a = false
        @JvmField var z: Any? = null
    }
    class Packet(@JvmField var b: Int) {
        @JvmField var a: Connection? = null
        @JvmField var c: ByteArray? = null
    }
    private class Ticket : DeferredRegistrationTicket {
        @Volatile var decision: DeferredRegistrationDecision = DeferredRegistrationDecision.Pending
        @Volatile var valid = true
        var cancelled = 0
        override fun poll() = decision
        override fun validateAllow() = valid && decision == DeferredRegistrationDecision.Allow
        override fun cancel() { valid = false; cancelled++ }
    }
    private class Fixture(timeout: Long = TimeUnit.SECONDS.toNanos(5), maxRecords: Int = 2,
        maxBytes: Int = 20000, queueSize: Int = 32) : AutoCloseable {
        val owner = Any()
        var now = 0L
        var scope = 0L
        val queue = ArrayBlockingQueue<Runnable>(queueSize)
        val attempts = mutableListOf<RegistrationAttempt>()
        val tickets = mutableListOf<Ticket>()
        val rejected = mutableListOf<Any>()
        val aborted = mutableListOf<Any>()
        var resumes = 0
        var nativeChecks = 0
        var invalidateAtNativeCheck = false
        var afterLedgerAdmit: (() -> Unit)? = null
        lateinit var controller: Official115DeferredRegistrations
        init {
            controller = Official115DeferredRegistrations(owner,
                Official115RegistrationCodec(Packet::class.java, Connection::class.java),
                object : DeferredRegistrationAdmission {
                    override fun enqueue(attempt: RegistrationAttempt): DeferredRegistrationTicket {
                        attempts += attempt
                        return Ticket().also(tickets::add)
                    }
                    override fun beforeRegister(connection: ConnectionId, query: String?): String? = null
                    override fun registered(connection: ConnectionId) = true
                    override fun closed(connection: ConnectionId) {}
                }, identity = { ConnectionId("test-connection") }, scope = { scope }, offer = queue::offer,
                reject = rejected::add, abort = aborted::add,
                resume = { raw ->
                    resumes++
                    val connection = (raw as Packet).a!!
                    nativeChecks++ // original checks still run AFTER resume
                    if (invalidateAtNativeCheck) tickets.last().valid = false
                    if (controller.validate(connection)) {
                        connection.z = Any()
                        controller.commitRegistration(connection) {
                            afterLedgerAdmit?.invoke()
                            assertTrue(controller.registered(connection))
                        }
                    }
                }, nanoTime = { now }, timeoutNanos = timeout, maxRecords = maxRecords, maxBytes = maxBytes)
        }
        fun packet(connection: Connection = Connection(), bytes: ByteArray = registration()) = Packet(110).also {
            it.a = connection; it.c = bytes
        }
        fun drain() { while (true) (queue.poll() ?: return).run() }
        override fun close() { controller.close(); drain() }
    }

    @Test fun `packet is retained before effects and resumes once only after Allow`() {
        Fixture().use { f ->
            val packet = f.packet()
            assertTrue(f.controller.intercept(packet))
            assertTrue(f.controller.intercept(packet))
            assertEquals(1, f.attempts.size)
            assertEquals("Alice", f.attempts.single().claimedName)
            assertEquals("fingerprint", f.attempts.single().clientFingerprint)
            assertNull(packet.a!!.z)
            assertEquals(0, f.controller.poll())
            f.tickets.single().decision = DeferredRegistrationDecision.Allow
            assertEquals(1, f.controller.poll())
            assertEquals(0, f.controller.poll())
            assertNull(packet.a!!.z)
            f.drain()
            assertEquals(1, f.resumes)
            assertEquals(1, f.nativeChecks)
            assertNotNull(packet.a!!.z)
            assertTrue(f.controller.intercept(packet)) // admitted replay cannot start a fresh request
            assertEquals(1, f.attempts.size)
            assertEquals(1, f.resumes)
            assertTrue(f.rejected.isEmpty())
        }
    }
    @Test fun `fixed deadline scope disconnect and revoked Allow defeat queued resume`() {
        for (invalidate in 0..3) Fixture(timeout = 100).use { f ->
            val packet = f.packet()
            f.controller.intercept(packet)
            f.tickets.single().decision = DeferredRegistrationDecision.Allow
            f.controller.poll()
            when (invalidate) {
                0 -> f.now = 100
                1 -> f.scope++
                2 -> f.controller.left(packet.a!!)
                3 -> f.tickets.single().valid = false
            }
            f.drain()
            assertEquals(0, f.resumes)
            assertNull(packet.a!!.z)
        }
    }
    @Test fun `duplicate does not renew deadline and altered packet is rejected`() {
        Fixture(timeout = 100).use { f ->
            val packet = f.packet()
            f.controller.intercept(packet)
            f.now = 99
            f.controller.intercept(packet)
            f.now = 100
            f.tickets.single().decision = DeferredRegistrationDecision.Allow
            f.controller.poll(); f.drain()
            assertEquals(0, f.resumes)
            assertEquals(1, f.attempts.size)
        }
        Fixture().use { f ->
            val packet = f.packet()
            f.controller.intercept(packet)
            f.controller.intercept(f.packet(packet.a!!, registration("Bob")))
            f.drain()
            assertEquals(1, f.attempts.size)
            assertFalse(f.tickets.single().valid)
            assertTrue(f.rejected.isNotEmpty())
        }
    }
    @Test fun `bounded records bytes packets and queue fail closed`() {
        Fixture(maxRecords = 1).use { f ->
            f.controller.intercept(f.packet())
            f.controller.intercept(f.packet())
            f.drain()
            assertEquals(1, f.attempts.size)
            assertEquals(1, f.rejected.size)
        }
        Fixture(maxBytes = 1).use { f ->
            f.controller.intercept(f.packet()); f.drain()
            assertTrue(f.attempts.isEmpty())
            assertEquals(1, f.rejected.size)
        }
        Fixture(queueSize = 1).use { f ->
            f.controller.intercept(f.packet())
            f.queue.offer(Runnable {})
            f.tickets.single().decision = DeferredRegistrationDecision.Allow
            assertEquals(0, f.controller.poll())
            assertEquals(1, f.aborted.size)
            f.drain(); assertEquals(0, f.resumes)
        }
        Fixture().use { f ->
            f.controller.intercept(f.packet(bytes = ByteArray(10001))); f.drain()
            assertTrue(f.attempts.isEmpty())
        }
    }
    @Test fun `final check revalidates after original checks and blocks subsequent traffic`() {
        Fixture().use { f ->
            val packet = f.packet()
            f.controller.intercept(packet)
            f.tickets.single().decision = DeferredRegistrationDecision.Allow
            f.invalidateAtNativeCheck = true
            f.controller.poll(); f.drain()
            assertEquals(1, f.nativeChecks)
            assertNull(packet.a!!.z)
            assertTrue(f.rejected.isNotEmpty())
        }
        Fixture().use { f ->
            val packet = f.packet()
            f.controller.intercept(packet)
            assertFalse(f.controller.intercept(Packet(108).also { it.a = packet.a }))
            assertTrue(f.controller.intercept(Packet(140).also { it.a = packet.a }))
            assertFalse(f.tickets.single().valid)
        }
    }
    @Test fun `admit consuming ticket cannot revoke a committed player and expiry races serialize`() {
        Fixture(timeout = 100).use { f ->
            val packet = f.packet()
            f.controller.intercept(packet)
            f.tickets.single().decision = DeferredRegistrationDecision.Allow
            f.afterLedgerAdmit = {
                // Simulate Ledger.admit consuming its ticket inside the local commit boundary.
                f.tickets.single().valid = false
                f.now = 100
            }
            f.controller.poll(); f.drain()
            assertNotNull(packet.a!!.z)
            Thread.sleep(150) // watchdog cannot retroactively evict a committed player
            f.drain()
            assertTrue(f.rejected.isEmpty())
            assertTrue(f.controller.intercept(packet))
            assertEquals(1, f.attempts.size)
        }
    }
    @Test fun `repeated denied packets schedule a single rejection and preregistration is narrow`() {
        Fixture().use { f ->
            val connection = Connection()
            for (type in listOf(105, 160, 108, 109, 111)) {
                assertFalse(f.controller.intercept(Packet(type).also { it.a = connection }))
            }
            assertTrue(f.controller.intercept(Packet(140).also { it.a = connection }))
            repeat(1000) {
                assertTrue(f.controller.intercept(Packet(140).also { it.a = connection }))
                assertTrue(f.controller.intercept(f.packet(connection)))
            }
            assertEquals(1, f.queue.size)
            assertTrue(f.attempts.isEmpty())
            f.drain()
            assertEquals(1, f.rejected.size)
        }
    }
    @Test fun `fatal errors from ticket validation propagate rather than becoming policy denial`() {
        val sentinel = AssertionError("fatal")
        val admission = object : DeferredRegistrationAdmission {
            override fun enqueue(attempt: RegistrationAttempt): DeferredRegistrationTicket = throw sentinel
            override fun beforeRegister(connection: ConnectionId, query: String?): String? = null
            override fun registered(connection: ConnectionId) = true
            override fun closed(connection: ConnectionId) {}
        }
        val controller = Official115DeferredRegistrations(Any(),
            Official115RegistrationCodec(Packet::class.java, Connection::class.java), admission,
            { ConnectionId("fatal-test") }, { 0L }, { true }, {}, {}, {})
        try {
            assertSame(sentinel, assertThrows(AssertionError::class.java) {
                controller.intercept(Packet(110).also { it.a = Connection(); it.c = registration() })
            })
        } finally { controller.close() }
    }
    @Test fun `deadline watchdog cleans without host poll and close kills late results`() {
        Fixture(timeout = 100).use { f ->
            f.controller.intercept(f.packet())
            f.now = 100
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (f.tickets.single().valid && System.nanoTime() < deadline) Thread.sleep(10)
            assertFalse(f.tickets.single().valid)
        }
        Fixture().use { f ->
            f.controller.intercept(f.packet())
            f.controller.close()
            f.tickets.single().decision = DeferredRegistrationDecision.Allow
            f.controller.poll(); f.drain()
            assertEquals(0, f.resumes)
        }
    }
    @Test fun `codec accepts supported schemas rejects malformed payload and ignores passwords`() {
        assertEquals("fingerprint", Official115RegistrationCodec.decode(registration()).clientFingerprint)
        assertThrows(IllegalArgumentException::class.java) { Official115RegistrationCodec.decode(registration() + byteArrayOf(1)) }
        assertThrows(Exception::class.java) { Official115RegistrationCodec.decode(byteArrayOf(0)) }
    }
    companion object {
        fun registration(name: String = "Alice"): ByteArray = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use {
                it.writeUTF("com.corrodinggames.rts"); it.writeInt(5); it.writeInt(176); it.writeInt(176)
                it.writeUTF(name); it.writeBoolean(false); it.writeUTF("PC"); it.writeUTF("fingerprint")
                it.writeInt(123); it.writeUTF("extra"); it.writeUTF("extra2")
            }
        }.toByteArray()
    }
}
