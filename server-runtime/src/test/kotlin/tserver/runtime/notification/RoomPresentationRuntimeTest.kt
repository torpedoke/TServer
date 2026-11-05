package tserver.runtime.notification

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.api.presentation.*
import java.util.concurrent.atomic.AtomicReference

class RoomPresentationRuntimeTest {
    private val scope = MessageScope("s", "i", 1, RoomPhase.LOBBY)
    private val notice = PresentationNotice.Welcome(scope, RoomMember(MessageTarget("s", "i", "p"), "player", 0, null, false), false)
    private val fallback = PresentationOutput("host default")

    @Test fun unselectedRegistrationNeverExecutesOrSuppressesHostOutput() {
        val runtime = RoomPresentationRuntime()
        var calls = 0
        runtime.forOwner("p", setOf(PresentationSlot.WELCOME)) { true }
            .register(PresentationSlot.WELCOME, "custom") { calls++; PresentationOutput("unselected") }
        runtime.validateSelections()
        assertEquals(fallback, runtime.present(notice, fallback))
        assertEquals(0, calls)
        assertEquals("UNSELECTED", runtime.diagnostics().single { it.provider != null }.lastOutcome)
    }

    @Test fun explicitSelectionInvokesOnlyTheNamedProviderAndRevocationRestoresDefault() {
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("p", "selected")))
        val api = runtime.forOwner("p", setOf(PresentationSlot.WELCOME)) { true }
        var calls = 0
        api.register(PresentationSlot.WELCOME, "other") { error("Unselected callback executed") }
        val selected = api.register(PresentationSlot.WELCOME, "selected") { calls++; PresentationOutput("custom") }
        runtime.validateSelections()
        assertEquals("custom", runtime.present(notice, fallback).text)
        assertEquals(1, calls)
        selected.close()
        assertEquals(fallback, runtime.present(notice, fallback))
        assertEquals(PresentationFallback.WITHDRAWN, runtime.snapshot().first().fallback)
        assertThrows(IllegalStateException::class.java) { runtime.validateSelections() }
    }

    @Test fun missingSelectedRegistrationPreventsAdmission() {
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("p", "missing")))
        assertThrows(IllegalStateException::class.java) { runtime.validateSelections() }
        assertEquals(fallback, runtime.present(notice, fallback))
    }

    @Test fun throwingProviderFallsBackAndDoesNotLeakExceptionTextOrRunAgain() {
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("p", "bad")))
        var calls = 0
        runtime.forOwner("p", setOf(PresentationSlot.WELCOME)) { true }.register(PresentationSlot.WELCOME, "bad") {
            calls++; error("secret plugin text")
        }
        assertEquals(fallback, runtime.present(notice, fallback))
        runtime.beginBoundary()
        assertEquals(fallback, runtime.present(notice, fallback))
        assertEquals(1, calls)
        assertEquals("CALLBACK_FAILED", runtime.diagnostics().single { it.provider != null }.lastOutcome)
        assertFalse(runtime.diagnostics().toString().contains("secret"))
    }

    @Test fun invalidOutputAndInactiveOwnerUseHostDefault() {
        var active = true
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("p", "bad")))
        val api = runtime.forOwner("p", setOf(PresentationSlot.WELCOME)) { active }
        val registration = api.register(PresentationSlot.WELCOME, "bad") { PresentationOutput("x".repeat(1025)) }
        assertEquals(fallback, runtime.present(notice, fallback))
        assertEquals(PresentationFallback.INVALID_OUTPUT, runtime.snapshot().first().fallback)
        registration.close()
        api.register(PresentationSlot.WELCOME, "bad") { PresentationOutput("good") }
        active = false
        assertEquals(fallback, runtime.present(notice, fallback))
        assertEquals(PresentationFallback.OWNER_INACTIVE, runtime.snapshot().first().fallback)
    }

    @Test fun individuallySlowCallbackStaysIsolatedAcrossBoundaries() {
        var now = 0L
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("p", "slow")),
            callbackBudgetNanos = 10, nanoTime = { now })
        var calls = 0
        runtime.forOwner("p", setOf(PresentationSlot.WELCOME)) { true }.register(PresentationSlot.WELCOME, "slow") {
            calls++; now += 11; PresentationOutput("late")
        }
        assertEquals(fallback, runtime.present(notice, fallback))
        assertEquals(PresentationFallback.CALLBACK_OVERRUN, runtime.snapshot().first().fallback)
        assertFalse(runtime.snapshot().first().active)
        runtime.beginBoundary()
        assertEquals(fallback, runtime.present(notice, fallback))
        assertEquals(1, calls)
    }

    @Test fun cumulativeTimeBudgetDoesNotIsolateTheCallbackThatCrossesIt() {
        var now = 0L
        val runtime = RoomPresentationRuntime(PresentationSelection(
            welcome = PresentationId("a", "welcome"), lifecycleCountdown = PresentationId("b", "countdown")),
            callbackBudgetNanos = 20_000_000L, nanoTime = { now })
        var aCalls = 0
        var bCalls = 0
        runtime.forOwner("a", setOf(PresentationSlot.WELCOME)) { true }.register(PresentationSlot.WELCOME, "welcome") {
            aCalls++; now += 19_000_000L; PresentationOutput("A")
        }
        runtime.forOwner("b", setOf(PresentationSlot.LIFECYCLE_COUNTDOWN)) { true }.register(PresentationSlot.LIFECYCLE_COUNTDOWN, "countdown") {
            bCalls++; now += 2_000_000L; PresentationOutput("B")
        }
        val countdown = PresentationNotice.LifecycleCountdown(scope, 1,
            LifecyclePresentationAction.RETURN_TO_LOBBY, 3)
        val bPublication = runtime.publication(PresentationSlot.LIFECYCLE_COUNTDOWN)
        assertEquals("A", runtime.present(notice, fallback).text)
        assertEquals(fallback, runtime.present(countdown, fallback))
        val exhausted = runtime.diagnostics().single { it.slot == PresentationSlot.LIFECYCLE_COUNTDOWN.key }
        assertEquals("CALLBACK_OVERRUN", exhausted.lastOutcome)
        assertTrue(exhausted.active, "B took only 2ms; exhausting the shared 20ms budget must not isolate it")
        assertSame(bPublication, runtime.publication(PresentationSlot.LIFECYCLE_COUNTDOWN))
        assertTrue(runtime.snapshot().all { it.selected == null || it.active })
        assertEquals(fallback, runtime.present(notice, fallback))
        assertEquals(fallback, runtime.present(countdown, fallback))
        assertEquals(1, aCalls)
        assertEquals(1, bCalls)

        runtime.beginBoundary()
        runtime.validateSelections()
        assertEquals("B", runtime.present(countdown, fallback).text)
        assertEquals(2, bCalls)
        assertEquals("NONE", runtime.diagnostics().single { it.slot == PresentationSlot.LIFECYCLE_COUNTDOWN.key }.lastOutcome)
    }

    @Test fun callbackCountBudgetRecoversAtTheNextBoundary() {
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("p", "welcome")),
            maxCallbacksPerBoundary = 1, nanoTime = { 0L })
        var calls = 0
        runtime.forOwner("p", setOf(PresentationSlot.WELCOME)) { true }.register(PresentationSlot.WELCOME, "welcome") {
            calls++; PresentationOutput("custom")
        }
        assertEquals("custom", runtime.present(notice, fallback).text)
        assertEquals(fallback, runtime.present(notice, fallback))
        assertTrue(runtime.snapshot().first().active)
        assertEquals(1, calls)
        runtime.beginBoundary()
        assertEquals("custom", runtime.present(notice, fallback).text)
        assertEquals(2, calls)
    }

    @Test fun hostValidationRejectionIsolatesOnlySelectedOutputAndPreservesItsDiagnostic() {
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("p", "selected")), nanoTime = { 0L })
        val api = runtime.forOwner("p", setOf(PresentationSlot.WELCOME)) { true }
        var calls = 0
        val selected = api.register(PresentationSlot.WELCOME, "selected") {
            calls++; PresentationOutput("custom")
        }
        api.register(PresentationSlot.WELCOME, "other") { error("Unselected callback executed") }
        val publication = runtime.publication(PresentationSlot.WELCOME)
        assertNotNull(publication)
        assertEquals("custom", runtime.present(notice, fallback).text)
        assertSame(publication, runtime.publication(PresentationSlot.WELCOME))
        runtime.rejectOutput(PresentationSlot.WELCOME, publication)
        val rejected = runtime.diagnostics().single { it.selected && it.provider != null }
        assertEquals("INVALID_OUTPUT", rejected.lastOutcome)
        assertFalse(rejected.active)
        assertTrue(runtime.diagnostics().single { it.provider == "p:other" }.active)
        assertNull(runtime.publication(PresentationSlot.WELCOME))
        runtime.rejectOutput(PresentationSlot.WELCOME, publication)
        runtime.beginBoundary()
        assertEquals(fallback, runtime.present(notice, fallback))
        assertEquals(PresentationFallback.INVALID_OUTPUT, runtime.snapshot().first().fallback)
        assertEquals(1, calls)

        selected.close()
        api.register(PresentationSlot.WELCOME, "selected") { PresentationOutput("replacement") }
        assertEquals("replacement", runtime.present(notice, fallback).text)
    }

    @Test fun rejectingHostDefaultDoesNotBlameAnUnselectedOrDecliningProvider() {
        val defaultRuntime = RoomPresentationRuntime(nanoTime = { 0L })
        defaultRuntime.forOwner("p", setOf(PresentationSlot.WELCOME)) { true }
            .register(PresentationSlot.WELCOME, "unselected") { error("Unselected callback executed") }
        assertEquals(fallback, defaultRuntime.present(notice, fallback))
        defaultRuntime.rejectOutput(PresentationSlot.WELCOME, defaultRuntime.publication(PresentationSlot.WELCOME))
        assertEquals(PresentationFallback.HOST_DEFAULT, defaultRuntime.snapshot().first().fallback)
        assertTrue(defaultRuntime.diagnostics().single { it.provider != null }.active)

        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("p", "declines")), nanoTime = { 0L })
        var calls = 0
        runtime.forOwner("p", setOf(PresentationSlot.WELCOME)) { true }.register(PresentationSlot.WELCOME, "declines") {
            calls++; null
        }
        assertEquals(fallback, runtime.present(notice, fallback))
        runtime.rejectOutput(PresentationSlot.WELCOME, null)
        assertEquals(PresentationFallback.DECLINED, runtime.snapshot().first().fallback)
        assertTrue(runtime.snapshot().first().active)
        runtime.beginBoundary()
        assertEquals(fallback, runtime.present(notice, fallback))
        assertEquals(2, calls)
    }

    @Test fun publicationTracksRegistrationIdentityAndActivityWithoutCallingProvider() {
        var active = true
        var calls = 0
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("p", "welcome")), nanoTime = { 0L })
        assertNull(runtime.publication(PresentationSlot.WELCOME))
        val api = runtime.forOwner("p", setOf(PresentationSlot.WELCOME)) { active }
        val registration = api.register(PresentationSlot.WELCOME, "welcome") { calls++; PresentationOutput("custom") }
        val first = runtime.publication(PresentationSlot.WELCOME)
        assertNotNull(first)
        assertSame(first, runtime.publication(PresentationSlot.WELCOME))
        assertNull(runtime.publication(PresentationSlot.RETURN_TO_LOBBY))
        active = false
        assertNull(runtime.publication(PresentationSlot.WELCOME))
        active = true
        registration.close()
        assertNull(runtime.publication(PresentationSlot.WELCOME))
        api.register(PresentationSlot.WELCOME, "welcome") { calls++; PresentationOutput("replacement") }
        val replacement = runtime.publication(PresentationSlot.WELCOME)
        assertNotNull(replacement)
        assertNotSame(first, replacement)
        runtime.close()
        assertNull(runtime.publication(PresentationSlot.WELCOME))
        assertEquals(0, calls)
    }

    @Test fun staleAndWrongSlotPublicationCannotRejectAReplacement() {
        val runtime = RoomPresentationRuntime(PresentationSelection(
            welcome = PresentationId("p", "welcome"), lifecycleCountdown = PresentationId("p", "countdown")), nanoTime = { 0L })
        val api = runtime.forOwner("p", setOf(PresentationSlot.WELCOME, PresentationSlot.LIFECYCLE_COUNTDOWN)) { true }
        val first = api.register(PresentationSlot.WELCOME, "welcome") { PresentationOutput("old") }
        val stale = runtime.publication(PresentationSlot.WELCOME)
        assertEquals("old", runtime.present(notice, fallback).text)
        first.close()
        api.register(PresentationSlot.WELCOME, "welcome") { PresentationOutput("new") }
        api.register(PresentationSlot.LIFECYCLE_COUNTDOWN, "countdown") { null }
        val replacement = runtime.publication(PresentationSlot.WELCOME)
        runtime.rejectOutput(PresentationSlot.WELCOME, stale)
        runtime.rejectOutput(PresentationSlot.WELCOME, runtime.publication(PresentationSlot.LIFECYCLE_COUNTDOWN))
        runtime.rejectOutput(PresentationSlot.WELCOME, Any())
        assertSame(replacement, runtime.publication(PresentationSlot.WELCOME))
        assertEquals("new", runtime.present(notice, fallback).text)
        // A later send retry must still reject this exact publication after an unrelated send outcome.
        runtime.recordHostOutcome(PresentationSlot.WELCOME, PresentationFallback.SEND_REJECTED)
        runtime.rejectOutput(PresentationSlot.WELCOME, replacement)
        assertNull(runtime.publication(PresentationSlot.WELCOME))
        assertEquals(PresentationFallback.INVALID_OUTPUT, runtime.snapshot().first().fallback)
        assertEquals(fallback, runtime.present(notice, fallback))
    }

    @Test fun grantsAreDefensiveAndDoNotAuthorizeOtherSlotsOrOtherThreads() {
        val runtime = RoomPresentationRuntime()
        val slots = mutableSetOf(PresentationSlot.WELCOME)
        val api = runtime.forOwner("p", slots) { true }
        slots += PresentationSlot.RETURN_TO_LOBBY
        assertThrows(IllegalArgumentException::class.java) { api.register(PresentationSlot.RETURN_TO_LOBBY, "end") { null } }
        val failure = AtomicReference<Throwable?>()
        Thread { try { api.register(PresentationSlot.WELCOME, "other_thread") { null } } catch (error: Throwable) { failure.set(error) } }.apply { start(); join() }
        assertTrue(failure.get() is IllegalStateException)
    }

    @Test fun staleCloseCannotRevokeReplacementRegistration() {
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("p", "welcome")))
        val api = runtime.forOwner("p", setOf(PresentationSlot.WELCOME)) { true }
        val old = api.register(PresentationSlot.WELCOME, "welcome") { PresentationOutput("old") }
        old.close()
        api.register(PresentationSlot.WELCOME, "welcome") { PresentationOutput("new") }
        old.close()
        assertEquals("new", runtime.present(notice, fallback).text)
    }
}
