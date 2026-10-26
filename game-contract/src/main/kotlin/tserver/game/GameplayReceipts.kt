package tserver.game

/** 单个槽只用于概况；因果操作必须消费有限环形回执，不能靠覆盖式 note 恢复历史。 */
class GameplayReceiptLog<T>(
    private val capacity: Int,
    private val sequence: (T) -> Long,
) {
    private val values = ArrayDeque<T>()
    private var nextSequence = 0L
    init { require(capacity > 0) }

    fun append(receipt: T) {
        check(values.size < capacity) { "未消费回执溢出，必须按 RECEIPT_GAP 对账" }
        require(sequence(receipt) == nextSequence) {
            if (sequence(receipt) < nextSequence) "重复或过期回执" else "回执序号缺口"
        }
        values.addLast(receipt)
        nextSequence++
        // 有消费者尚未读取的回执时不能悄悄覆盖，否则 drain 会掩盖历史缺口。
    }

    fun drain(): List<T> = values.toList().also { values.clear() }
}

/** 会话内有限去重账本草案；持久恢复仍须业务存储，尚未接入生产提交入口。 */
class GameplayPendingOperations(private val capacity: Int = 4096) {
    private val pending = linkedMapOf<String, GameplayContext>()
    private val seen = hashSetOf<String>()
    private val unknown = linkedMapOf<String, GameplayOperationState.Unknown>()
    init { require(capacity > 0) }

    fun submitted(context: GameplayContext, operationId: String) {
        require(operationId.isNotBlank() && operationId !in seen) { "operationId 重复" }
        check(seen.size < capacity) { "去重账本已满，必须持久对账，不能淘汰历史后重发" }
        seen.add(operationId)
        pending[operationId] = context
    }

    fun observed(operationId: String): Boolean {
        unknown.remove(operationId)
        return pending.remove(operationId) != null
    }

    fun invalidate(reason: GameplayOperationState.UnknownReason): List<GameplayOperationState.Unknown> =
        pending.keys.filter { it !in unknown }.map { id ->
            GameplayOperationState.Unknown(id, reason).also { unknown[id] = it }
        }

    fun reload(): List<GameplayOperationState.Unknown> = invalidate(GameplayOperationState.UnknownReason.RELOADED)

    fun snapshot(): Map<String, GameplayContext> = pending.toMap()
    fun unknownSnapshot(): Map<String, GameplayOperationState.Unknown> = unknown.toMap()
}
