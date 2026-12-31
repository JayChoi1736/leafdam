package app.leafdam.auth

/** Where a withdrawal this device started stands, until the account is [AccountState.Deleted] (docs/withdrawal.md). */
sealed interface Withdrawal {
    /** The account is proving who it is; nothing was sent and it can be stopped. Every try is an object of its own. */
    class Confirming : Withdrawal

    /**
     * The request may have reached the server, so no second one goes out. [sessionId] is the session
     * it went out with: the server tells by it whether the account was deleted.
     */
    sealed interface Sent : Withdrawal {
        val sessionId: String
    }

    data class Sending(override val sessionId: String) : Sent

    /** No answer said whether the account was deleted. Kept across restarts until one does. */
    data class Unconfirmed(override val sessionId: String) : Sent

    /** The server refused before it deleted anything. */
    data object Refused : Withdrawal
}

/** What an answer to the deletion request proves. */
internal enum class DeletionAnswer { Deleted, Refused, Unclear }

/**
 * `begin_withdrawal` checks the session and how fresh its sign-in is before it marks anything, so
 * those two refusals prove that nothing was deleted. Any other failure may come from a server
 * that had already begun, or from something in between.
 */
internal fun deletionAnswerOf(status: Int, body: String): DeletionAnswer = when {
    status == 200 && "\"deleted\"" in body || status == 202 && "\"withdrawn\"" in body -> DeletionAnswer.Deleted
    status == 401 && "account_deleted" in body -> DeletionAnswer.Deleted
    status == 401 && "session_revoked" in body -> DeletionAnswer.Refused
    status == 403 && "reauthentication_required" in body -> DeletionAnswer.Refused
    else -> DeletionAnswer.Unclear
}
