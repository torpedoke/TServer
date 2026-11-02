package tserver.runtime.notification

import tserver.api.Registration
import tserver.api.presentation.*
import tserver.api.application.PresentationDiagnostic
import tserver.runtime.plugin.rethrowFatalPluginError
import java.util.Collections

/** Stable diagnostic values exclude provider text and exception messages. */
enum class PresentationFallback { NONE, HOST_DEFAULT, NOT_REGISTERED, WITHDRAWN, OWNER_INACTIVE, CALLBACK_FAILED, CALLBACK_OVERRUN, INVALID_OUTPUT, DECLINED, QUEUE_FULL, STALE_SCOPE, SEND_REJECTED }
data class PresentationSlotStatus(val slot: PresentationSlot, val selected: PresentationId?,
    val registered: Boolean, val active: Boolean, val fallback: PresentationFallback, val evaluations: Long)

/** Owner-thread registry, fixed selection and finite callback count/time per boundary. */
class RoomPresentationRuntime(
    val selection: PresentationSelection = PresentationSelection(),
    private val maxProviders: Int = 128,
    private val maxCallbacksPerBoundary: Int = 64,
    private val callbackBudgetNanos: Long = 20_000_000L,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private data class Key(val slot: PresentationSlot, val id: PresentationId)
    private class Entry(val key: Key, val provider: PresentationProvider, val active: () -> Boolean) {
        var failed: PresentationFallback? = null
    }
    private val thread = Thread.currentThread()
    private val entries = LinkedHashMap<Key, Entry>()
    private val grants = mutableMapOf<String, Set<PresentationSlot>>()
    private val reasons = mutableMapOf<PresentationSlot, PresentationFallback>()
    private val evaluations = mutableMapOf<PresentationSlot, Long>()
    private var callbacks = 0
    private var spentNanos = 0L
    private var evaluating = false
    private var closed = false
    init { require(maxProviders > 0 && maxCallbacksPerBoundary > 0 && callbackBudgetNanos > 0) }
    private fun checkThread() { check(Thread.currentThread() === thread) { "Presentation requires the room owner thread" } }

    fun forOwner(owner: String, slots: Set<PresentationSlot>, active: () -> Boolean): PluginPresentation {
        checkThread()
        val allowed = slots.toSet()
        grants[owner] = allowed
        return object : PluginPresentation {
            override fun register(slot: PresentationSlot, name: String, provider: PresentationProvider): Registration {
                checkThread(); check(!closed && !evaluating && active()) { "Presentation registration is not currently permitted" }
                require(slot in allowed) { "Presentation slot is not authorized: $slot" }
                val key = Key(slot, PresentationId(owner, name))
                check(key !in entries) { "Duplicate presentation ID" }
                check(entries.size < maxProviders && entries.keys.count { it.id.owner == owner } < 16) { "Presentation registration budget exceeded" }
                val entry = Entry(key, provider, active)
                entries[key] = entry
                return Registration {
                    // The enclosing host may release resources under its shutdown lock.
                    synchronized(this@RoomPresentationRuntime) {
                        if (entries[key] === entry) {
                            entries.remove(key)
                            if (selection.selected(slot) == key.id) reasons[slot] = PresentationFallback.WITHDRAWN
                        }
                    }
                }
            }
        }
    }

    @Synchronized fun validateSelections() {
        checkThread(); check(!closed)
        PresentationSlot.entries.forEach { slot -> selection.selected(slot)?.let { id ->
            val entry = entries[Key(slot, id)]
            check(entry != null && entry.active() && entry.failed == null) { "Selected presentation provider is unavailable: $slot/$id" }
        } }
    }

    fun beginBoundary() { checkThread(); callbacks = 0; spentNanos = 0L }

    @Synchronized fun present(notice: PresentationNotice, default: PresentationOutput): PresentationOutput {
        checkThread(); check(!evaluating) { "Presentation callbacks cannot reenter presentation" }
        val slot = notice.slot
        fun fallback(reason: PresentationFallback): PresentationOutput { reasons[slot] = reason; return default }
        val id = selection.selected(slot) ?: return fallback(PresentationFallback.HOST_DEFAULT)
        val entry = entries[Key(slot, id)] ?: return fallback(reasons[slot]?.takeIf { it == PresentationFallback.WITHDRAWN } ?: PresentationFallback.NOT_REGISTERED)
        if (closed || !entry.active()) return fallback(PresentationFallback.OWNER_INACTIVE)
        entry.failed?.let { return fallback(it) }
        if (callbacks >= maxCallbacksPerBoundary || spentNanos >= callbackBudgetNanos) return fallback(PresentationFallback.CALLBACK_OVERRUN)
        callbacks++; evaluations[slot] = (evaluations[slot] ?: 0L) + 1
        val start = nanoTime()
        var elapsedNanos = 0L
        val output = try {
            evaluating = true
            entry.provider.present(notice)
        } catch (error: Throwable) {
            rethrowFatalPluginError(error)
            entry.failed = PresentationFallback.CALLBACK_FAILED
            return fallback(PresentationFallback.CALLBACK_FAILED)
        } finally {
            evaluating = false
            elapsedNanos = (nanoTime() - start).coerceAtLeast(0L)
            spentNanos += elapsedNanos
        }
        if (entries[Key(slot, id)] !== entry || !entry.active()) return fallback(PresentationFallback.WITHDRAWN)
        // Isolate only a callback that exceeds the limit by itself; shared budget exhaustion is per-boundary.
        if (elapsedNanos > callbackBudgetNanos) { entry.failed = PresentationFallback.CALLBACK_OVERRUN; return fallback(PresentationFallback.CALLBACK_OVERRUN) }
        if (spentNanos > callbackBudgetNanos) return fallback(PresentationFallback.CALLBACK_OVERRUN)
        if (output == null) return fallback(PresentationFallback.DECLINED)
        if (output.text.isBlank() || output.text.length > 1024 || output.text.any { it.code < 32 && it.code !in setOf(9, 10) }) {
            entry.failed = PresentationFallback.INVALID_OUTPUT
            return fallback(PresentationFallback.INVALID_OUTPUT)
        }
        reasons[slot] = PresentationFallback.NONE
        return output
    }

    @Synchronized fun snapshot(): List<PresentationSlotStatus> {
        checkThread()
        return Collections.unmodifiableList(PresentationSlot.entries.map { slot ->
            val selected = selection.selected(slot)
            val entry = selected?.let { entries[Key(slot, it)] }
            PresentationSlotStatus(slot, selected, entry != null, !closed && entry != null && entry.active() && entry.failed == null,
                reasons[slot] ?: if (selected == null) PresentationFallback.HOST_DEFAULT else if (entry == null) PresentationFallback.NOT_REGISTERED else PresentationFallback.NONE,
                evaluations[slot] ?: 0L)
        })
    }
    /** Opaque registration identity for host output caching; never evaluates the provider. */
    @Synchronized internal fun publication(slot: PresentationSlot): Any? {
        checkThread()
        if (closed) return null
        val id = selection.selected(slot) ?: return null
        return entries[Key(slot, id)]?.takeIf { it.failed == null && it.active() }
    }

    /** Reject content from this exact publication, including on a later bounded send retry.
     * A withdrawn/replaced registration cannot be failed by a stale token. The host sends its
     * default directly, preserving INVALID_OUTPUT without evaluating the provider again.
     */
    @Synchronized internal fun rejectOutput(slot: PresentationSlot, publication: Any?) {
        checkThread(); check(!evaluating) { "Output rejection cannot reenter a presentation callback" }
        if (publication == null || this.publication(slot) !== publication) return
        val entry = publication as Entry
        entry.failed = PresentationFallback.INVALID_OUTPUT
        reasons[slot] = PresentationFallback.INVALID_OUTPUT
    }

    @Synchronized internal fun recordHostOutcome(slot: PresentationSlot, outcome: PresentationFallback) {
        checkThread(); reasons[slot] = outcome
    }

    @Synchronized fun diagnostics(): List<PresentationDiagnostic> {
        checkThread()
        val keys = (entries.keys + PresentationSlot.entries.mapNotNull { slot -> selection.selected(slot)?.let { Key(slot, it) } }).distinct()
        val reports = PresentationSlot.entries.filter { selection.selected(it) == null }.map {
            PresentationDiagnostic(it.key, null, false, true, true, !closed, (reasons[it] ?: PresentationFallback.HOST_DEFAULT).name)
        } + keys.map { key ->
            val entry = entries[key]
            val selected = selection.selected(key.slot) == key.id
            PresentationDiagnostic(key.slot.key, key.id.toString(), entry != null, selected,
                key.slot in grants[key.id.owner].orEmpty(), !closed && entry != null && entry.active() && entry.failed == null,
                if (selected) (reasons[key.slot] ?: entry?.failed ?: PresentationFallback.NONE).name else "UNSELECTED")
        }
        return Collections.unmodifiableList(reports)
    }

    @Synchronized fun revokeOwner(owner: String) {
        entries.keys.filter { it.id.owner == owner }.forEach {
            entries.remove(it)
            if (selection.selected(it.slot) == it.id) reasons[it.slot] = PresentationFallback.WITHDRAWN
        }
    }
    @Synchronized override fun close() { closed = true; entries.clear() }
}
