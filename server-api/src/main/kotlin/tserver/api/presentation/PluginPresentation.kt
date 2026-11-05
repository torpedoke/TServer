package tserver.api.presentation

import tserver.api.*

/** Named semantic slots; provider text never determines or executes the lifecycle action. */
enum class PresentationSlot(val key: String) {
    WELCOME("welcome"), LIFECYCLE_COUNTDOWN("lifecycle_countdown"), RETURN_TO_LOBBY("return_to_lobby");
}

data class PresentationId(val owner: String, val name: String) {
    init {
        require(owner.matches(Regex("[a-z][a-z0-9_-]{0,63}")) && owner != "core")
        require(name.matches(Regex("[a-z][a-z0-9_.-]{0,63}")))
    }
    override fun toString(): String = "$owner:$name"
}

/** null selects the host default. Frozen before enabling admission. */
data class PresentationSelection(
    val welcome: PresentationId? = null,
    val lifecycleCountdown: PresentationId? = null,
    val returnToLobby: PresentationId? = null,
) {
    fun selected(slot: PresentationSlot): PresentationId? = when (slot) {
        PresentationSlot.WELCOME -> welcome
        PresentationSlot.LIFECYCLE_COUNTDOWN -> lifecycleCountdown
        PresentationSlot.RETURN_TO_LOBBY -> returnToLobby
    }
}

enum class LifecyclePresentationAction { RETURN_TO_LOBBY, CLOSE_ROOM, RESTART_ROOM }
enum class ReturnPresentationState { STARTED, COMPLETED, FAILED }

/** Immutable facts only; no engine object, execution handle or arbitrary send target. */
sealed interface PresentationNotice {
    val scope: MessageScope
    val slot: PresentationSlot
    data class Welcome(override val scope: MessageScope, val player: RoomMember, val reconnected: Boolean) : PresentationNotice {
        override val slot: PresentationSlot get() = PresentationSlot.WELCOME
    }
    data class LifecycleCountdown(override val scope: MessageScope, val operationId: Long,
        val action: LifecyclePresentationAction, val remainingSeconds: Int) : PresentationNotice {
        override val slot: PresentationSlot get() = PresentationSlot.LIFECYCLE_COUNTDOWN
    }
    data class ReturnToLobby(override val scope: MessageScope, val operationId: Long,
        val state: ReturnPresentationState, val delaySeconds: Int? = null,
        val failure: RoomReturnFailure? = null) : PresentationNotice {
        override val slot: PresentationSlot get() = PresentationSlot.RETURN_TO_LOBBY
    }
}

/** Host validates length/content, chooses the recipient and owns sending. null uses the host default. */
data class PresentationOutput(val text: String, val color: MessageColor = MessageColor.DEFAULT)
fun interface PresentationProvider { fun present(notice: PresentationNotice): PresentationOutput? }

interface PluginPresentation {
    /** Registration alone is inert. Only the explicitly selected ID executes on the owner thread. */
    fun register(slot: PresentationSlot, name: String, provider: PresentationProvider): Registration
    object Unsupported : PluginPresentation {
        override fun register(slot: PresentationSlot, name: String, provider: PresentationProvider): Registration =
            throw UnsupportedCapabilityException(HostCapability.PRESENTATION)
    }
}
