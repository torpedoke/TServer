package tserver.launcher.bootstrap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LauncherPortPreflightTest {
    @Test
    fun `enabled service matrix rejects every conflicting pair`() {
        data class MatrixCase(
            val name: String,
            val web: LauncherPortUse?,
            val modSync: LauncherPortUse?,
            val expected: Set<Set<LauncherService>>,
        )

        val game = LauncherPortUse(LauncherService.GAME, 5123)
        val web = LauncherPortUse(LauncherService.WEB, 5123, "127.0.0.1")
        val modSync = LauncherPortUse(LauncherService.MOD_SYNC, 5123, "0.0.0.0")
        val cases = listOf(
            MatrixCase("web with game", web, null, setOf(setOf(LauncherService.GAME, LauncherService.WEB))),
            MatrixCase("mod sync with game", null, modSync, setOf(setOf(LauncherService.GAME, LauncherService.MOD_SYNC))),
            MatrixCase(
                "web with mod sync",
                LauncherPortUse(LauncherService.WEB, 5125, "127.0.0.1"),
                modSync.copy(port = 5125),
                setOf(setOf(LauncherService.WEB, LauncherService.MOD_SYNC)),
            ),
            MatrixCase(
                "all services share one port",
                web,
                modSync,
                setOf(
                    setOf(LauncherService.GAME, LauncherService.WEB),
                    setOf(LauncherService.GAME, LauncherService.MOD_SYNC),
                    setOf(LauncherService.WEB, LauncherService.MOD_SYNC),
                ),
            ),
            MatrixCase(
                "distinct ports",
                web.copy(port = 5124),
                modSync.copy(port = 5125),
                emptySet(),
            ),
            MatrixCase(
                "disabled web does not conflict",
                null,
                null,
                emptySet(),
            ),
            MatrixCase(
                "disabled mod sync does not conflict",
                web,
                null,
                setOf(setOf(LauncherService.GAME, LauncherService.WEB)),
            ),
            MatrixCase(
                "ephemeral web port does not numerically conflict",
                web.copy(port = 0),
                null,
                emptySet(),
            ),
        )

        cases.forEach { case ->
            val actual = findLauncherPortConflicts(game, case.web, case.modSync)
                .map { setOf(it.first.service, it.second.service) }
                .toSet()
            assertEquals(case.expected, actual, case.name)
        }
    }

    @Test
    fun `different bind addresses still produce a clear conflict without secret material`() {
        val conflicts = findLauncherPortConflicts(
            game = LauncherPortUse(LauncherService.GAME, 5123),
            web = LauncherPortUse(LauncherService.WEB, 5123, "::1"),
            modSync = LauncherPortUse(LauncherService.MOD_SYNC, 5123, "127.0.0.1"),
        )

        assertEquals(3, conflicts.size)
        val message = launcherPortConflictMessage(conflicts)
        assertTrue(message.contains("即使 bind 不同也保守拒绝"))
        assertTrue(message.contains("[::1]:5123"))
        assertTrue(message.contains("server.port"))
        assertTrue(message.contains("mods.sync.port"))
        assertFalse(message.contains("token", ignoreCase = true))
    }
}
