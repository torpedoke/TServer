package tserver.headless.official115

import tserver.game.GameplayContext
import tserver.game.UnitGameplayFailure
import tserver.game.UnitSpawnSubmission

/** 入队调用开始后，异常无法证明官方命令尚未生效。 */
internal fun submitSpawnCommand(
    context: GameplayContext,
    prepare: () -> Any,
    enqueue: (Any) -> Unit,
    targetTick: (Any) -> Long,
): UnitSpawnSubmission {
    val command = try {
        prepare()
    } catch (error: Exception) {
        preserveSpawnFailure(error)
        return UnitSpawnSubmission.Rejected(UnitGameplayFailure.ENGINE_FAILURE)
    }
    return try {
        enqueue(command)
        UnitSpawnSubmission.Queued(context, targetTick(command))
    } catch (error: Exception) {
        preserveSpawnFailure(error)
        UnitSpawnSubmission.Unknown(context)
    }
}

private fun preserveSpawnFailure(error: Exception) {
    var cause: Throwable = error
    while (cause is java.lang.reflect.InvocationTargetException || cause is java.util.concurrent.ExecutionException) {
        val nested = cause.cause ?: break
        if (nested === cause) break
        cause = nested
    }
    if (cause is Error) throw cause
    if (cause is InterruptedException) Thread.currentThread().interrupt()
}
