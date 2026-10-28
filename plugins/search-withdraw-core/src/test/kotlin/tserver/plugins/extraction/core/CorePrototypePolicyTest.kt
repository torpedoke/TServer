package tserver.plugins.extraction.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.io.IoValue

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
        assertTrue(CoreMethodAuthorization.allows("tserver-search-withdraw-web", CoreMethods.CONFIGURE_CORE))
        assertFalse(CoreMethodAuthorization.allows("third-party", CoreMethods.GET_ACCOUNT))
    }
}
