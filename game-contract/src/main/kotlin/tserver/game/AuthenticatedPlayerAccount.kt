package tserver.game

/** Host authentication only. Never populated from a client name/fingerprint assertion. */
data class AuthenticatedPlayerAccount(val accountId: String, val provider: String, val subject: String)
