package tserver.api

/** Read-only host-verified identity. Null on unsupported/unauthenticated connections. */
data class AuthenticatedAccount(val accountId: String, val provider: String, val subject: String)
