package com.luqman.luckysaver.resolve

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionProbeTest {
    private fun state(code: Int, body: String) = SessionProbe.classify(code, body)

    @Test fun accountDataMeansAlive() =
        assertEquals(SessionState.ALIVE, state(200, """{"user":{"pk":"1"},"status":"ok"}"""))

    @Test fun unauthorizedMeansRejected() =
        assertEquals(SessionState.REJECTED, state(401, """{"message":"login_required","require_login":true}"""))

    @Test fun forbiddenMeansRejected() = assertEquals(SessionState.REJECTED, state(403, "{}"))

    @Test fun checkpointMeansRejected() =
        assertEquals(SessionState.REJECTED, state(400, """{"message":"checkpoint_required"}"""))

    @Test fun loginPageServedWithOkMeansRejected() =
        assertEquals(SessionState.REJECTED, state(200, "<!DOCTYPE html><html>"))

    /** The case the false-positive fix is about: a soft block must never read as a dead session. */
    @Test fun tooManyRequestsIsUnknown() = assertEquals(SessionState.UNKNOWN, state(429, "{}"))

    @Test fun softBlockOn401IsUnknown() = assertEquals(
        SessionState.UNKNOWN,
        state(401, """{"message":"Please wait a few minutes before you try again.","require_login":true}"""),
    )

    @Test fun serverErrorIsUnknown() = assertEquals(SessionState.UNKNOWN, state(503, "Service Unavailable"))

    @Test fun okJsonWithoutUserIsUnknown() = assertEquals(SessionState.UNKNOWN, state(200, """{"status":"ok"}"""))
}
