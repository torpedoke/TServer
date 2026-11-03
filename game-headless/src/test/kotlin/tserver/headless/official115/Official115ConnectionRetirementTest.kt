package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.JarFile

class Official115ConnectionRetirementTest {
    private class Fixture(val limit: Int = 4) {
        val queue = ArrayDeque<Runnable>()
        val seen = mutableListOf<String>()
        var failRemote = false
        var rejectOffer = false
        var throwOffer = false
        var onLocal: (() -> Unit)? = null
        val lane = Official115ConnectionRetirements(Thread.currentThread(), { task ->
            if (throwOffer) throw IllegalStateException("queue failure")
            if (rejectOffer) false else { queue.add(task); true }
        }, { seen += "local"; onLocal?.invoke() }, { _, a, b, reason ->
            if (failRemote) throw IllegalStateException("native failure")
            seen += "remote:$a:$b:$reason"
        }, limit)
        fun runQueued() { var count = 0; while (queue.isNotEmpty()) { check(++count < 20); queue.removeFirst().run() } }
    }

    @Test fun `hooks do not mutate native facts and duplicate flags coalesce until game thread drains`() {
        val f = Fixture(); val connection = Any()
        f.lane.local(connection); f.lane.remote(connection, true, false, "first")
        f.lane.remote(connection, false, true, "later")
        assertTrue(f.seen.isEmpty()); assertEquals(1, f.lane.pendingCount); assertEquals(1, f.queue.size)
        f.runQueued()
        assertEquals(listOf("local", "remote:true:true:first"), f.seen)
        assertEquals(0, f.lane.pendingCount); assertTrue(f.lane.healthy)
        f.lane.close()
        assertFalse(f.lane.healthy)
        assertThrows(IllegalStateException::class.java) { f.lane.local(connection) }
    }

    @Test @Timeout(5) fun `network retirement cannot pass an active game thread guard or wait for its connection monitor`() {
        val f = Fixture(); val connection = Any(); val arrived = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val net = Any(); val members = Any()
        synchronized(net) { synchronized(members) {
            val network = Thread {
                try { synchronized(connection) { f.lane.remote(connection, true, true, "closed"); arrived.countDown() } }
                catch (error: Throwable) { failure.set(error); arrived.countDown() }
            }
            network.start()
            assertTrue(arrived.await(2, TimeUnit.SECONDS), "network hook must never wait for the game thread")
            network.join(1000); assertFalse(network.isAlive); assertNull(failure.get())
            assertTrue(f.seen.isEmpty(), "native mutation cannot interleave with a guarded game-thread operation")
            assertEquals(1, f.lane.pendingCount)
        } }
        f.lane.drainReady()
        assertEquals(listOf("remote:true:true:closed"), f.seen)
        f.runQueued(); assertEquals(1, f.seen.size)
        f.lane.close()
    }

    @Test fun `reentrant request during native cleanup remains owned and runs after that callback`() {
        val f = Fixture(); val connection = Any()
        f.onLocal = {
            assertEquals(1, f.lane.pendingCount)
            assertThrows(IllegalStateException::class.java) { f.lane.close() }
            f.lane.remote(connection, true, true, "during")
        }
        f.lane.local(connection); f.runQueued()
        assertEquals(listOf("local", "remote:true:true:during"), f.seen)
        assertEquals(0, f.lane.pendingCount); f.lane.close()
    }

    @Test fun `native failure disables support retains ownership and retries only on explicit shutdown`() {
        val f = Fixture(); val connection = Any(); f.failRemote = true
        f.lane.remote(connection, true, true, "reason"); f.runQueued()
        assertFalse(f.lane.healthy); assertEquals(1, f.lane.pendingCount)
        f.lane.drainReady(); assertTrue(f.seen.isEmpty())
        assertThrows(IllegalStateException::class.java) { f.lane.close() }
        assertThrows(IllegalStateException::class.java) { f.lane.drainForShutdown() }
        f.failRemote = false; f.lane.drainForShutdown()
        assertEquals(listOf("remote:true:true:reason"), f.seen)
        assertEquals(0, f.lane.pendingCount); assertFalse(f.lane.healthy)
        f.lane.close()
    }

    @Test fun `failed queue and full lane never fall through to unsynchronized cleanup`() {
        for (throws in listOf(false, true)) {
            val f = Fixture(limit = 1); f.rejectOffer = !throws; f.throwOffer = throws
            assertThrows(IllegalStateException::class.java) { f.lane.remote(Any(), true, true, "x") }
            assertFalse(f.lane.healthy); assertEquals(1, f.lane.pendingCount); assertTrue(f.seen.isEmpty())
            assertThrows(IllegalStateException::class.java) { f.lane.local(Any()) }
            f.rejectOffer = false; f.throwOffer = false
            f.lane.drainForShutdown(); f.lane.close()
            assertEquals(listOf("remote:true:true:x"), f.seen)
        }
    }

    @Test fun `dead game thread cleanup is only explicit and cannot resurrect support`() {
        val dead = Thread { }; val seen = mutableListOf<String>()
        val lane = Official115ConnectionRetirements(dead, { error("no live queue") },
            { seen += "local" }, { _, _, _, _ -> seen += "remote" })
        lane.local(Any()); assertTrue(seen.isEmpty()); assertFalse(lane.healthy)
        lane.drainForShutdown(); assertEquals(listOf("local"), seen); lane.close()
    }

    @Test fun `stock bytecode patch is exact idempotent and wrappers have no synchronized native fallback`() {
        val path = engineDirectory()
        assumeTrue(path != null, "local official 1.15 runtime not supplied")
        val bytes = JarFile(path!!.resolve("game-lib.jar").toFile()).use { jar ->
            jar.getInputStream(jar.getJarEntry("com/corrodinggames/rts/gameFramework/j/c.class")).use { it.readBytes() }
        }
        val patched = Official115ConnectionRetirementPatch.patch(bytes)
        assertFalse(bytes.contentEquals(patched))
        assertArrayEquals(patched, Official115ConnectionRetirementPatch.patch(patched))
        val node = ClassNode().also { ClassReader(patched).accept(it, 0) }
        for ((name, desc) in listOf("a" to "(ZZLjava/lang/String;)V", "j" to "()V")) {
            val wrapper = node.methods.single { it.name == name && it.desc == desc }
            assertEquals(0, wrapper.access and Opcodes.ACC_SYNCHRONIZED)
            val calls = wrapper.instructions.toArray().filterIsInstance<MethodInsnNode>()
            assertEquals(1, calls.size)
            assertEquals("tserver/headless/official115/Official115ConnectionRetirementBridge", calls.single().owner)
        }
        Official115ClassLoader.open(path, patchRegistrationChecksum = false, retirementSerializationEnabled = true).use { loader ->
            val type = loader.loadClass(Official115ConnectionRetirementPatch.TARGET)
            assertNotNull(type.getDeclaredMethod(Official115ConnectionRetirementPatch.ORIGINAL_LOCAL))
            assertNotNull(type.getDeclaredMethod(Official115ConnectionRetirementPatch.ORIGINAL_REMOTE,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, String::class.java))
        }
        node.methods.removeIf { it.name == Official115ConnectionRetirementPatch.ORIGINAL_LOCAL }
        val incomplete = org.objectweb.asm.ClassWriter(0).also { node.accept(it) }.toByteArray()
        assertThrows(IllegalStateException::class.java) { Official115ConnectionRetirementPatch.patch(incomplete) }
    }

    @Test fun `patched live connection wrapper reaches only the installed lane and missing bridge rejects`() {
        val path = engineDirectory()
        assumeTrue(path != null, "local official 1.15 runtime not supplied")
        Official115ClassLoader.open(path!!, patchRegistrationChecksum = false, retirementSerializationEnabled = true).use { loader ->
            val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
                .get(null) as sun.misc.Unsafe
            val connectionType = loader.loadClass(Official115ConnectionRetirementPatch.TARGET)
            val networkType = loader.loadClass("com.corrodinggames.rts.gameFramework.j.ad")
            val owner = unsafe.allocateInstance(networkType)
            val connection = unsafe.allocateInstance(connectionType)
            connectionType.getDeclaredField("W").apply { isAccessible = true }.set(connection, owner)
            val f = Fixture()
            val method = connectionType.getMethod("a", Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, String::class.java)
            val missing = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
                method.invoke(connection, true, true, "test")
            }
            assertInstanceOf(IllegalStateException::class.java, missing.cause)
            Official115ConnectionRetirementBridge.install(owner, f.lane)
            try {
                method.invoke(connection, true, false, "first")
                method.invoke(connection, false, true, "second")
                assertTrue(f.seen.isEmpty(), "Executing the patched class must not execute the native body inline")
                assertEquals(1, f.lane.pendingCount)
                f.runQueued()
                assertEquals(listOf("remote:true:true:first"), f.seen)
            } finally { Official115ConnectionRetirementBridge.clear(owner) }
        }
    }

    @Test fun `shutdown finish makes progress for new connection when dead game thread queue is full`() {
        val a = Any(); val b = Any(); val seen = mutableListOf<Any>()
        val lane = Official115ConnectionRetirements(Thread { }, { error("dead thread has no queue") },
            { seen += it }, { connection, _, _, _ -> seen += connection }, maxPending = 1)
        lane.remote(a, true, true, "a")
        assertEquals(1, lane.pendingCount)
        lane.finish(b, "b")
        assertEquals(listOf(a, b), seen)
        assertEquals(0, lane.pendingCount); lane.close()
    }

    @Test fun `failed retained lane cannot prevent forced cleanup of another tracked connection`() {
        val a = Any(); val b = Any(); val seen = mutableListOf<Any>()
        var fail = true
        val lane = Official115ConnectionRetirements(Thread { }, { error("dead thread has no queue") },
            { }, { connection, _, _, _ ->
                if (connection === a && fail) throw IllegalStateException("persistent A failure")
                seen += connection
            }, maxPending = 1)
        lane.remote(a, true, true, "a")
        assertFalse(lane.prepareShutdown())
        lane.finish(b, "b")
        assertEquals(listOf(b), seen)
        assertEquals(1, lane.pendingCount)
        assertThrows(IllegalStateException::class.java) { lane.close() }
        fail = false; lane.drainForShutdown()
        assertEquals(listOf(b, a), seen); lane.close()
    }

    @Test fun `send worker keeps unconditional exit but cannot preempt remote detach by setting connection flag`() {
        val path = engineDirectory()
        assumeTrue(path != null, "local official 1.15 runtime not supplied")
        val bytes = JarFile(path!!.resolve("game-lib.jar").toFile()).use { jar ->
            jar.getInputStream(jar.getJarEntry("com/corrodinggames/rts/gameFramework/j/e.class")).use { it.readBytes() }
        }
        val patched = Official115ConnectionRetirementPatch.patchSendWorker(bytes)
        val before = ClassNode().also { ClassReader(bytes).accept(it, 0) }
        val after = ClassNode().also { ClassReader(patched).accept(it, 0) }
        val original = before.methods.single { it.name == "run" && it.desc == "()V" }.instructions.toArray().filter { it.opcode >= 0 }
        val current = after.methods.single { it.name == "run" && it.desc == "()V" }.instructions.toArray().filter { it.opcode >= 0 }
        assertEquals(original.size, current.size)
        val changed = original.indices.filter { original[it].opcode != current[it].opcode }
        assertEquals(1, changed.size)
        val index = changed.single()
        val oldWrite = original[index] as org.objectweb.asm.tree.FieldInsnNode
        assertEquals("com/corrodinggames/rts/gameFramework/j/c", oldWrite.owner)
        assertEquals("a", oldWrite.name)
        assertEquals(Opcodes.PUTFIELD, oldWrite.opcode)
        assertEquals(Opcodes.POP2, current[index].opcode)
        assertEquals(Opcodes.GOTO, current[index + 1].opcode)
        assertTrue(current.filterIsInstance<MethodInsnNode>().any {
            it.opcode == Opcodes.INVOKESTATIC && it.owner == oldWrite.owner && it.name == "a" &&
                it.desc == "(Lcom/corrodinggames/rts/gameFramework/j/c;ZZ)V"
        })
        Official115ClassLoader.open(path, patchRegistrationChecksum = false, retirementSerializationEnabled = true).use { loader ->
            assertNotNull(loader.loadClass(Official115ConnectionRetirementPatch.SEND_WORKER).getMethod("run"))
        }
        // Deterministic local -> send-worker tail -> queued remote order: only remote marks detached.
        class Connection { var closing = false; var detached = false; var slot = true; var callbacks = 0 }
        val connection = Connection(); val tasks = ArrayDeque<Runnable>()
        val lane = Official115ConnectionRetirements(Thread.currentThread(), { tasks.add(it); true },
            { (it as Connection).closing = true }, { c, _, _, _ -> (c as Connection).let {
                if (!it.detached) { it.detached = true; it.slot = false; it.callbacks++ }
            } })
        lane.local(connection); lane.drainReady()
        assertTrue(connection.closing); assertFalse(connection.detached); assertTrue(connection.slot)
        lane.remote(connection, false, true, "send finished")
        assertFalse(connection.detached)
        lane.drainReady(); assertFalse(connection.slot); assertEquals(1, connection.callbacks)
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
        lane.remote(connection, true, false, "receive finished"); lane.drainReady()
        assertEquals(1, connection.callbacks); lane.close()
    }

    private fun engineDirectory(): Path? = listOfNotNull(
        System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of), System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
        Path.of("dist/dev/tserver/engine/official115"), Path.of("../dist/dev/tserver/engine/official115"),
    ).map { it.toAbsolutePath().normalize() }.firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) }
}
