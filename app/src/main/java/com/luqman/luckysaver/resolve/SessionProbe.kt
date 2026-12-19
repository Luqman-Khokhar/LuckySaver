package com.luqman.luckysaver.resolve

/** What an authenticated account call says about the session. */
enum class SessionState {
    /** Instagram answered the call with account data. */
    ALIVE,
    /** Instagram definitely refused the session: it has to be logged in again. */
    REJECTED,
    /** No verdict: offline, timed out, soft-blocked or a server error. Never treat this as signed out. */
    UNKNOWN,
}

object SessionProbe {
    /** Reads one reply from the account endpoint. Pure, so every outcome can be unit tested. */
    fun classify(code: Int, body: String): SessionState {
        val json = body.trimStart().startsWith("{")
        val ok = code in 200..299
        return when {
            code == 429 || body.contains("wait a few minutes", ignoreCase = true) -> SessionState.UNKNOWN
            ok && json && body.contains("\"user\"") -> SessionState.ALIVE
            code == 401 || code == 403 || body.contains("login_required") || body.contains("checkpoint_required") ->
                SessionState.REJECTED
            // A 200 that is a page, not data, is the login page being served instead.
            ok && !json -> SessionState.REJECTED
            else -> SessionState.UNKNOWN
        }
    }
}
