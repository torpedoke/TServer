package tserver.runtime.room

import kotlin.jvm.internal.Ref
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.AutomationSnapshot
import tserver.api.RoomStartResult
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.security.MessageDigest
import java.util.HexFormat
import java.util.jar.JarInputStream

/** Frozen class bytes only: no fixture compiler or current-SDK source compilation in this test. */
class FrozenAutomationSnapshotCompatibilityTest {
    @Test
    fun `unchanged pre controller Java caller links its two field constructor and copy`() {
        val caller = frozen("/compat/pre-controller-snapshot-caller.jar",
            "6bfdb45e70c73cc60ce99fb4eebc18384e1fef7c51dc818b91e1770966fea8d0").loadClass("FrozenSnapshotCopy")
        invoke(caller.getMethod("main", Array<String>::class.java), null, emptyArray<String>())
    }

    @Test
    fun `unchanged API11 caller links the original Kotlin default constructor`() {
        val caller = api11().loadClass("tserver.api.LobbyCapabilitiesTest")
        val instance = caller.getConstructor().newInstance()
        invoke(caller.getMethod("defaultMethodsAreExplicitlyUnsupportedAndDoNotRequireLegacyImplementersToChange"), instance)
    }

    @Test
    fun `unchanged API11 copy default caller still receives stale for copies and queued acceptance for original`() {
        // Execute only the original compiled callback. The full old runtime test also constructs
        // GameSession, which is host-internal and intentionally not part of the plugin SDK ABI.
        val caller = api11().loadClass("tserver.runtime.room.PluginRoomAutomationAdapterTest")
        val callback = caller.getDeclaredMethod(
            "only_current_callback_may_start_and_accepted_scope_cannot_submit_twice\$lambda\$1",
            Ref.ObjectRef::class.java, List::class.java, PluginRoomAutomationAdapter::class.java,
            AutomationSnapshot::class.java,
        ).apply { isAccessible = true }
        val game = FakeGame().apply {
            phase = tserver.game.EnginePhase.LOBBY
            players = listOf(tserver.game.PlayerView(tserver.game.PlayerId("one"), generation, 0, true, true, 1,
                ai = false, spectator = false))
        }
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
        val retained = Ref.ObjectRef<AutomationSnapshot>()
        val results = mutableListOf<RoomStartResult>()
        var failure: Throwable? = null
        adapter.subscribe { snapshot ->
            try {
                invoke(callback, null, retained, results, adapter, snapshot)
                assertEquals(0, game.startCalls, "ACCEPTED must still mean queued during observe")
            } catch (error: Throwable) { failure = error }
        }
        try {
            adapter.observe(game.snapshot())
            failure?.let { throw it }
            assertEquals(listOf(RoomStartResult.STALE, RoomStartResult.ACCEPTED, RoomStartResult.STALE), results)
            assertEquals(1, game.startCalls)
            assertEquals(RoomStartResult.STALE, adapter.requestStart(retained.element))
        } finally { adapter.close() }
    }

    private fun api11(): ClassLoader = frozen("/compat/api11-automation-snapshot-callers.jar",
        "700c6bcfaeb485e302f4c2edca3708dca5dd8af53faff75ff26f80455bfc6a4c")

    private fun frozen(resource: String, sha256: String): ClassLoader {
        val bytes = requireNotNull(javaClass.getResourceAsStream(resource)).use { it.readBytes() }
        assertEquals(sha256, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
        val classes = mutableMapOf<String, ByteArray>()
        JarInputStream(bytes.inputStream()).use { jar ->
            while (true) {
                val entry = jar.nextJarEntry ?: break
                if (entry.name.endsWith(".class")) {
                    val name = entry.name.removeSuffix(".class").replace("/", ".")
                    classes[name] = jar.readBytes()
                }
            }
        }
        // Child first only for fixture callers; parent first for actual SDK/host/JUnit.
        // Delegating fixture names would accidentally test recompiled current callers.
        return object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                val data = classes[name] ?: return super.loadClass(name, resolve)
                synchronized(getClassLoadingLock(name)) {
                    val loaded = findLoadedClass(name) ?: defineClass(name, data, 0, data.size)
                    if (resolve) resolveClass(loaded)
                    return loaded
                }
            }
        }
    }

    private fun invoke(method: Method, receiver: Any?, vararg arguments: Any?): Any? = try {
        method.invoke(receiver, *arguments)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }
}
