package tserver.runtime.application

import tserver.api.application.ServerRequestAccess
import tserver.api.application.ServerView
import tserver.api.web.WebAccess
import tserver.api.web.WebPrincipal

/** 只交给 launcher 的可信组装代码，不暴露在插件公共 API 中。 */
interface ApplicationOperationOwner : AutoCloseable {
    val pluginId: String
    val isActive: Boolean
    val server: ServerView

    fun request(
        principal: WebPrincipal?,
        access: WebAccess,
        requestActive: () -> Boolean,
        authorizationActive: () -> Boolean = { true },
    ): ServerRequestAccess
}
