package com.olympus.iptv.playlist

import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderAuthTest {
    @Test
    fun rejectsUnauthorizedXtreamLogin() {
        assertEquals(ProviderLoginState.INVALID, ProviderAuth.classifyXtream(401, """{"error":"Unauthorized"}"""))
        assertEquals(ProviderLoginState.INVALID, ProviderAuth.classifyXtream(403, """{"error":"Unauthorized or stream not found"}"""))
        assertEquals(
            ProviderLoginState.INVALID,
            ProviderAuth.classifyXtream(200, """{"user_info":{"auth":0,"status":"Disabled"}}""")
        )
    }

    @Test
    fun acceptsActiveXtreamLogin() {
        assertEquals(
            ProviderLoginState.OK,
            ProviderAuth.classifyXtream(200, """{"user_info":{"auth":1,"status":"Active"}}""")
        )
    }

    @Test
    fun treatsProviderOutageAsUnreachable() {
        assertEquals(ProviderLoginState.UNREACHABLE, ProviderAuth.classifyXtream(500, "nope"))
        assertEquals(ProviderLoginState.UNREACHABLE, ProviderAuth.classifyHttp(502))
        assertEquals(ProviderLoginState.INVALID, ProviderAuth.classifyHttp(401))
    }
}
