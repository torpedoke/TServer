package tserver.api.task

import tserver.api.io.IoValue

/** 输入来源显式声明；PREVIOUS 在第一步使用根输入。 */
enum class TaskInputSource { FIXED, ROOT, PREVIOUS }
data class TaskSequenceStep(val task: TaskSpec, val input: TaskInputSource = TaskInputSource.FIXED)

/** 纯公共 SDK 组合器，仍经相同的子任务准入与结果协议，不拥有额外权限。 */
object TaskDefinitions {
    fun delay(id: String, delayMillis: Long): TaskDefinition {
        require(delayMillis in 0..86_400_000L)
        return TaskDefinition(id, TaskReducer { turn -> when (val event = turn.event) {
            TaskEvent.Started -> TaskDecision.Stay(turn.input, listOf(TaskCommand.After("delay", delayMillis)))
            is TaskEvent.Timer -> if (event.key == "delay") TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS, turn.state))
                else TaskDecision.Stay(turn.state)
            TaskEvent.TimedOut -> TaskDecision.Finish(TaskResult(TaskResultKind.NEEDS_REVIEW, reason = "TASK_TIMEOUT"))
            else -> TaskDecision.Stay(turn.state)
        } })
    }

    /** 等待的信号必须使用实例当前 address；同名但旧步骤的回调不能完成任务。 */
    fun awaitSignal(id: String, name: String): TaskDefinition {
        require(name.isNotBlank() && name.length <= 128 && name.none { it.isISOControl() })
        return TaskDefinition(id, TaskReducer { turn -> when (val event = turn.event) {
            is TaskEvent.Signal -> if (event.name == name) TaskDecision.Finish(TaskResult(TaskResultKind.SUCCESS, event.value))
                else TaskDecision.Stay(turn.state)
            TaskEvent.TimedOut -> TaskDecision.Finish(TaskResult(TaskResultKind.NEEDS_REVIEW, reason = "TASK_TIMEOUT"))
            else -> TaskDecision.Stay(turn.state)
        } })
    }

    /** 前一个孩子成功才启动下一个；失败/取消/未知保留结果，不自动重试或补偿。 */
    fun sequence(id: String, steps: List<TaskSequenceStep>): TaskDefinition {
        require(steps.size in 1..32)
        val frozen = steps.toList()
        fun enter(index: Int, root: IoValue, previous: IoValue): TaskDecision {
            val step = frozen[index]
            val spec = when (step.input) {
                TaskInputSource.FIXED -> step.task
                TaskInputSource.ROOT -> step.task.copy(input = root)
                TaskInputSource.PREVIOUS -> step.task.copy(input = previous)
            }
            return TaskDecision.Goto("step.$index", IoValue.Number(index.toDouble()), listOf(TaskCommand.Spawn("step.$index", spec)))
        }
        return TaskDefinition(id, TaskReducer { turn ->
            val index = (turn.state as? IoValue.Number)?.value?.toInt() ?: 0
            when (val event = turn.event) {
                TaskEvent.Started -> enter(0, turn.input, turn.input)
                is TaskEvent.ChildFinished -> if (event.key != "step.$index") TaskDecision.Stay(turn.state)
                    else if (event.result.kind != TaskResultKind.SUCCESS || index == frozen.lastIndex)
                        TaskDecision.Finish(event.result, ChildClosePolicy.CANCEL)
                    else enter(index + 1, turn.input, event.result.value)
                is TaskEvent.ChildRejected -> if (event.key == "step.$index")
                    TaskDecision.Finish(TaskResult(TaskResultKind.FAILURE, reason = "CHILD_START_" + event.reason.name), ChildClosePolicy.CANCEL)
                    else TaskDecision.Stay(turn.state)
                TaskEvent.TimedOut -> TaskDecision.Finish(TaskResult(TaskResultKind.NEEDS_REVIEW, reason = "TASK_TIMEOUT"), ChildClosePolicy.CANCEL)
                else -> TaskDecision.Stay(turn.state)
            }
        })
    }
}
