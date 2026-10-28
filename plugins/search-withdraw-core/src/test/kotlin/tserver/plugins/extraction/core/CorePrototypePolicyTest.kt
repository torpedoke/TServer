package tserver.plugins.extraction.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.io.CallbackTargetFailure
import tserver.api.io.CallbackTargetResult
import tserver.api.io.CallbackTargets
import tserver.api.io.CancellationSignal
import tserver.api.io.IoValue
import tserver.api.service.PluginServiceCall
import tserver.api.service.PluginServiceCallContext
import tserver.api.storage.PluginStorage

class CorePrototypePolicyTest {
    @Test
    fun `wire response forbids production takeover and reports pending-only rewards`() {
        val reply = CoreWire.encodeRejected(CoreErrorCode.REVIEW_REQUIRED) as IoValue.Record

        assertEquals(
            false,
            (reply.values["productionTakeoverAllowed"] as IoValue.Bool).value,
        )
        assertEquals(
            "PENDING_ONLY",
            (reply.values["rewardDestination"] as IoValue.Text).value,
        )
        assertFalse(SearchWithdrawCorePrototypePolicy.PRODUCTION_TAKEOVER_ALLOWED)
    }

    @Test
    fun `service authorization limits sensitive methods by trusted caller`() {
        assertFalse(CoreMethodAuthorization.allows("tserver-search-withdraw", CoreMethods.CONFIGURE_CORE))
        assertFalse(CoreMethodAuthorization.allows("tserver-search-withdraw", CoreMethods.REGISTER_ACCOUNT))
        assertFalse(CoreMethodAuthorization.allows("tserver-search-withdraw", CoreMethods.LOGIN))
        assertTrue(CoreMethodAuthorization.allows("tserver-search-withdraw", CoreMethods.SETTLE_SETTLEMENT))
        assertFalse(CoreMethodAuthorization.allows("tserver-search-withdraw-web", CoreMethods.CONFIGURE_CORE))
        assertFalse(CoreMethodAuthorization.allows("tserver-search-withdraw-web", CoreMethods.SETTLE_SETTLEMENT))
        assertFalse(CoreMethodAuthorization.allows("tserver-search-withdraw-web", CoreMethods.CHARGE_MATCH))
        assertTrue(CoreMethodAuthorization.allows("tserver-search-withdraw-web", CoreMethods.REGISTER_ACCOUNT))
        assertTrue(CoreMethodAuthorization.allows("tserver-search-withdraw-web", CoreMethods.SETTLE_PENDING))
        assertTrue(CoreMethodAuthorization.allows("tserver-search-withdraw-admin", CoreMethods.CONFIGURE_CORE))
        assertTrue(CoreMethodAuthorization.allows("tserver-search-withdraw-admin", CoreMethods.GET_ACCOUNT))
        assertFalse(CoreMethodAuthorization.allows("tserver-search-withdraw-admin", CoreMethods.PREPARE_SETTLEMENT))
        assertFalse(CoreMethodAuthorization.allows("third-party", CoreMethods.GET_ACCOUNT))
    }

    @Test
    fun `service handler returns not authorized before decoding a forbidden method`() {
        val target = TestTargets().target
        val handler = SearchWithdrawCoreServiceHandler(
            DefaultSearchWithdrawCoreApi(PluginStorage.Unsupported, target),
            target,
        )

        fun assertDenied(callerId: String, method: String) {
            var reply: IoValue? = null
            handler.handle(
                PluginServiceCall(SEARCH_WITHDRAW_CORE_SERVICE, method),
                object : PluginServiceCallContext {
                    override val callerId = callerId
                    override val cancellation = CancellationSignal { false }

                    override fun complete(value: IoValue): Boolean {
                        reply = value
                        return true
                    }

                    override fun fail(reason: tserver.api.io.IoFailure): Boolean = false
                },
            )
            val (ok, error) = CoreWire.decodeResultStatus(requireNotNull(reply))
            assertFalse(ok)
            assertEquals(CoreErrorCode.NOT_AUTHORIZED.name, error)
        }

        assertDenied("tserver-search-withdraw", CoreMethods.CONFIGURE_CORE)
        assertDenied("tserver-search-withdraw-web", CoreMethods.SETTLE_SETTLEMENT)
        assertDenied("tserver-search-withdraw-admin", CoreMethods.PREPARE_SETTLEMENT)
        assertDenied("third-party", CoreMethods.GET_ACCOUNT)
    }

    private class TestTargets : CallbackTargets() {
        val target = issueTarget()
        override fun application() = CallbackTargetResult.Captured(target)
        override fun currentRoom() = CallbackTargetResult.Rejected(CallbackTargetFailure.NO_ROOM)
        override fun currentMatch() = CallbackTargetResult.Rejected(CallbackTargetFailure.NO_MATCH)
    }
}
