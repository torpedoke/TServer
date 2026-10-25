package tserver.api.web

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.Registration
import tserver.api.application.ServerRequestAccess
import java.util.concurrent.ExecutionException

class WebHandlerTest {
    @Test
    fun `convenience routes preserve synchronous input errors as failed stages`() {
        var registered: WebHandler? = null
        val web = object : PluginWeb {
            override fun register(route: WebRoute, handler: WebHandler): Registration {
                registered = handler
                return Registration { }
            }
            override fun assets(path: String, resourceRoot: String, access: WebAccess): Registration =
                error("not used")
        }
        val call = object : WebCall {
            override val request: WebRequest get() = error("not used")
            override val principal: WebPrincipal? = null
            override val access: WebAccess = WebAccess.Public
            override val server: ServerRequestAccess get() = error("not used")
        }
        val failure = WebInputException(WebInputFailure.INVALID_JSON)
        val registrations = listOf<() -> Registration>(
            { web.get("/probe", WebAccess.Public) { throw failure } },
            { web.post("/probe", WebAccess.Public) { throw failure } },
            { web.getAsync("/probe", WebAccess.Public) { throw failure } },
            { web.postAsync("/probe", WebAccess.Public) { throw failure } },
        )
        registrations.forEach { register ->
            register()
            val stage = assertDoesNotThrow<java.util.concurrent.CompletionStage<WebResponse>> {
                requireNotNull(registered).handle(call)
            }
            val error = assertThrows(ExecutionException::class.java) { stage.toCompletableFuture().get() }
            assertSame(failure, error.cause)
        }
    }
}
