@file:JvmName("TaskReplies")

package tserver.api.task

import tserver.api.io.IoValue

/**
 * 向本次 effect 捕获的步骤地址回投结果，原样返回准入结果，不保证消息已被 reducer 消费。
 * 不刷新地址、不重试、不转线程；仍须在宿主允许的线程/回调中调用。
 * 业务自行区分 STALE_STEP、QUEUE_FULL 等拒绝；回投失败不能作为重做副作用的理由。
 * Java 可调用 TaskReplies.reply(tasks, effect, name, value)。
 */
@JvmOverloads
fun PluginTasks.reply(effect: TaskEffect, name: String, value: IoValue = IoValue.Null): TaskAction =
    signal(effect.address, name, value)
