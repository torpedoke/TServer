package tserver.plugins.admin

import tserver.api.Registration
import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.application.HostContext
import tserver.api.application.OperationFailure
import tserver.api.application.OperationId
import tserver.api.application.OperationLookup
import tserver.api.application.OperationSubmission
import tserver.api.application.ServerAction
import tserver.api.web.WebAccess
import tserver.api.web.WebCall
import tserver.api.web.WebResponse
import tserver.api.web.get
import tserver.api.web.post
import java.util.logging.Level

/**
 * TServer 管理面板：普通应用级插件，只注册路由和静态资源。
 *
 * 监听、认证、线程、路由前缀和操作队列都归宿主；本插件不取得任何实现对象，
 * 不启动后台任务，也不把 HTTP 202 当成房间操作完成。
 */
class AdminPanelPlugin : ApplicationPlugin {
    private val lock = Any()
    private var registrations: List<Registration> = emptyList()
    private var enabled = false

    override fun onEnable(context: ApplicationPluginContext) {
        synchronized(lock) {
            check(!enabled) { "管理面板插件已经启用" }
            val registered = ArrayList<Registration>()
            enabled = true
            try {
                registered += context.web.get(STATUS_PATH, READ_ACCESS) { call -> status(call) }
                registered += context.web.get(UNITS_PATH, READ_ACCESS) { call -> units(call) }
                registered += context.web.post(OPEN_PATH, MANAGE_ACCESS) { call ->
                    submit(call) { host, root -> ServerAction.OpenRoom(host, AdminInput.spec(root)) }
                }
                registered += context.web.post(CLOSE_PATH, MANAGE_ACCESS) { call ->
                    submit(call) { host, root -> ServerAction.CloseRoom(host, AdminInput.target(root), AdminInput.drain(root)) }
                }
                registered += context.web.post(RESTART_PATH, MANAGE_ACCESS) { call ->
                    submit(call) { host, root -> ServerAction.RestartRoom(host, AdminInput.target(root)) }
                }
                registered += context.web.post(RETURN_PATH, MANAGE_ACCESS) { call ->
                    submitReturn(call)
                }
                registered += context.web.get(OPERATION_PATH, READ_ACCESS) { call -> operation(call) }
                registered += context.web.get(DIAGNOSTICS_PATH, READ_ACCESS) { call ->
                    WebResponse.json(AdminJson.diagnostics(call.server.roomDiagnostics()))
                }
                registered += context.web.assets("/", "panel/", WebAccess.Public)
                registrations = registered.toList()
            } catch (error: Throwable) {
                enabled = false
                registrations = emptyList()
                closeAll(registered, context, "启用失败清理")
                throw error
            }
        }
    }

    override fun onDisable() {
        synchronized(lock) {
            val closing = registrations
            registrations = emptyList()
            enabled = false
            closeAll(closing, null, "停用清理")
        }
    }

    private fun status(call: WebCall): WebResponse =
        WebResponse.json(AdminJson.snapshot(call.server.snapshot()))

    private fun units(call: WebCall): WebResponse {
        val room = call.server.snapshot().room
            ?: return WebResponse.json(AdminJson.error("NO_ROOM", "当前没有房间"), status = 404)
        val snapshot = room.unitSnapshot
            ?: return WebResponse.json(
                AdminJson.error("UNIT_SNAPSHOT_UNAVAILABLE", room.unitSampleFailure ?: "单位快照尚未采样"),
                status = 409,
            )
        return WebResponse.json(AdminJson.unitSnapshot(room.context, snapshot, room.unitSampleFailure))
    }

    private fun operation(call: WebCall): WebResponse {
        val applicationId = AdminInput.pathString(call.request, "applicationId")
        val sequence = AdminInput.pathLong(call.request, "sequence")
        return when (val lookup = call.server.operation(OperationId(applicationId, sequence))) {
            is OperationLookup.Found -> WebResponse.json(AdminJson.operation(lookup.operation))
            OperationLookup.Missing -> WebResponse.json(
                AdminJson.error("NOT_FOUND", "未找到该操作"),
                status = 404,
            )

            OperationLookup.Denied -> WebResponse.json(
                AdminJson.error("NOT_AUTHORIZED", "无权查看该操作"),
                status = 403,
            )
        }
    }

    private fun submit(call: WebCall, action: (HostContext, tserver.api.web.WebJson.Object) -> ServerAction): WebResponse {
        val key = AdminInput.idempotencyKey(call.request)
        val root = AdminInput.bodyObject(call.request.body.json())
        val expectedHost = AdminInput.expectedHost(root)
        return accepted(call.server.submit(key, action(expectedHost, root)))
    }

    private fun submitReturn(call: WebCall): WebResponse {
        val key = AdminInput.idempotencyKey(call.request)
        val root = AdminInput.bodyObject(call.request.body.json())
        val expectedHost = AdminInput.expectedHost(root)
        val expectedRoom = AdminInput.expectedRoom(root)
        val delay = AdminInput.delaySeconds(root)
        return accepted(call.server.submit(key, ServerAction.ReturnToLobby(expectedHost, expectedRoom, delay)))
    }

    private fun accepted(submission: OperationSubmission): WebResponse = when (submission) {
        is OperationSubmission.Accepted -> WebResponse.json(
            AdminJson.obj("operationId" to AdminJson.operationId(submission.id)),
            status = 202,
        )

        is OperationSubmission.Rejected -> {
            val failure: OperationFailure = submission.reason
            WebResponse.json(
                AdminJson.error(failure.name, AdminInput.failureMessage(failure)),
                status = AdminInput.failureStatus(failure),
            )
        }
    }

    private fun closeAll(items: List<Registration>, context: ApplicationPluginContext?, label: String) {
        items.asReversed().forEach { registration ->
            try {
                registration.close()
            } catch (error: Exception) {
                context?.logger?.log(Level.WARNING, "$label：关闭注册失败", error)
            }
        }
    }

    private companion object {
        const val DIAGNOSTICS_PATH = "/room/diagnostics"
        const val STATUS_PATH = "/status"
        const val UNITS_PATH = "/units"
        const val OPEN_PATH = "/room/open"
        const val CLOSE_PATH = "/room/close"
        const val RESTART_PATH = "/room/restart"
        const val RETURN_PATH = "/room/return"
        const val OPERATION_PATH = "/operations/{applicationId}/{sequence}"

        val READ_ACCESS = WebAccess.Permission("server.read")
        val MANAGE_ACCESS = WebAccess.Permission("room.manage")
    }
}
