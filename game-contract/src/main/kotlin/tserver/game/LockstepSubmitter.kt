package tserver.game

data class LockstepCommand(
    val generation: MatchGeneration,
    val action: String,
    val parameters: Map<String, String>,
    val target: PlayerId?,
    val epoch: SimulationEpoch = SimulationEpoch(0),
)

sealed interface Submission {
    data class Rejected(val reason: RejectReason) : Submission

    data class Received(val generation: MatchGeneration) : Submission

    data class Queued(val generation: MatchGeneration, val targetTick: Long) : Submission

    /** 已提交之后遇到重载、超时或回执缺口；不表示未执行，禁止盲目重发。 */
    data class Unknown(val generation: MatchGeneration, val epoch: SimulationEpoch) : Submission
}

interface LockstepSubmitter {
    fun submit(command: LockstepCommand): Submission
}
