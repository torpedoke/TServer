package tserver.runtime

import tserver.api.AuthenticatedAccount
import tserver.game.AuthenticatedPlayerAccount

/** A detached read-only projection of host authentication, never a client identity fallback. */
internal fun AuthenticatedPlayerAccount?.toApiAuthenticatedAccount(): AuthenticatedAccount? =
    this?.let { AuthenticatedAccount(it.accountId, it.provider, it.subject) }
