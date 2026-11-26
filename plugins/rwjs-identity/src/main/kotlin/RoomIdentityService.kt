package tserver.plugins.extraction.identity

import tserver.api.io.IoValue
import tserver.api.service.PluginServiceCall
import tserver.api.service.PluginServiceCallContext
import tserver.api.service.PluginServiceHandler
import tserver.plugins.extraction.contracts.IdentityContract

/** Fail-closed provider; all identity conclusions are re-evaluated by the live room coordinator. */
class RoomIdentityService(
    private val describe: () -> IoValue = { IdentityContract.description(false, "NOT_IMPLEMENTED") },
    private val resolve: (String) -> IoValue = { IdentityContract.unavailable() },
) : PluginServiceHandler, AutoCloseable {
    @Volatile private var closed = false

    override fun handle(call: PluginServiceCall, context: PluginServiceCallContext) {
        if (closed) { context.complete(IdentityContract.error("OWNER_CLOSED")); return }
        if (context.cancellation.isCancellationRequested()) { context.complete(IdentityContract.error("CANCELLED")); return }
        if (call.service != IdentityContract.ROOM_IDENTITY || context.callerId != IdentityContract.GAMESIDE_ID) {
            context.complete(IdentityContract.error("UNTRUSTED_CALLER")); return
        }
        when (call.method) {
            IdentityContract.DESCRIBE -> {
                if ((call.payload as? IoValue.Record)?.values?.isEmpty() == true) {
                    val result = try { describe() } catch (_: Exception) { IdentityContract.description(false, "PROVIDER_UNAVAILABLE") }
                    context.complete(result)
                } else context.complete(IdentityContract.error("INVALID_ARGUMENT"))
            }
            IdentityContract.RESOLVE -> {
                val connection = IdentityContract.parseConnectionId(call.payload)
                if (connection == null) context.complete(IdentityContract.error("INVALID_ARGUMENT"))
                else {
                    val result = try { resolve(connection) } catch (_: Exception) { IdentityContract.unavailable() }
                    context.complete(result)
                }
            }
            else -> context.complete(IdentityContract.error("UNKNOWN_METHOD"))
        }
    }

    override fun close() { closed = true }
}
