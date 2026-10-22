package tserver.game

data class LockstepCommand(
    val generation: MatchGeneration,
    val action: String,
    val parameters: Map<String, String>,
    val target: PlayerId?,
)

sealed interface Submission {
    data class Rejected(val reason: RejectReason) : Submission

    data class Received(val generation: MatchGeneration) : Submission

    data class Queued(val generation: MatchGeneration, val targetTick: Long) : Submission
}

interface LockstepSubmitter {
    fun submit(command: LockstepCommand): Submission
}
