package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import tserver.game.*
import java.nio.file.Files
import java.nio.file.Path

class Official115UnitCountSmokeTest {
    class TickFixture { @JvmField val bx = 42 }

    @Test
    fun `aggregate query can read an empty real official unit pool`() {
        val home = System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of)
        assumeTrue(home != null && Files.isRegularFile(home.resolve("game-lib.jar")), "需要 TSERVER_TEST_ENGINE_DIR")
        Official115ClassLoader.open(home!!).use { loader ->
            val gameplay = Official115UnitGameplay(loader, emptySet())
            val context = GameplayContext(SessionId("fixture"), MatchGeneration(1), SimulationEpoch(1))
            val result = gameplay.count(TickFixture(), context, UnitCountQuery(setOf("extractor")))
            val available = assertInstanceOf(UnitCountResult.Available::class.java, result)
            assertEquals(42L, available.snapshot.tick)
            assertEquals(context, available.snapshot.context)
            assertTrue(available.snapshot.counts.isEmpty())
        }
    }

}
