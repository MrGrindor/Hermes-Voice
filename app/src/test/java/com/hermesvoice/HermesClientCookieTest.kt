package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Test

class HermesClientCookieTest {

    @Test
    fun ignoresEmptyValuesAndMaxAgeZeroDeletionCookies() {
        val headers = listOf(
            "hermes_session_at_1=\"abc123\"; Path=/; HttpOnly; SameSite=Lax",
            "hermes_deleted=; Path=/; Max-Age=0",
            "hermes_deleted_lower=oldval; Path=/; max-age=0",
            "hermes_empty=; Path=/",
            "hermes_session_rt_1=def456; Path=/; Max-Age=3600",
        )

        val cookieHeader = HermesClient.extractCookieHeader(headers)
        assertEquals(
            "hermes_session_at_1=\"abc123\"; hermes_session_rt_1=def456",
            cookieHeader,
        )
    }
}
