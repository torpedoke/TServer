package tserver.room

/** Host-decoded client declarations, never an account or proof of authentication. */
data class ConnectionIdentity(val name: String, val clientFingerprint: String?)
