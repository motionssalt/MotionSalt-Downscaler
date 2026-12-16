package com.motionsalt.core

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class BackendClientReconnectTest {
    @Test
    fun reconnectSwitchesToNewTunnelUrlFromRendezvous() = runTest {
        val oldTunnel = MockWebServer()
        val newTunnel = MockWebServer()
        val rvServer = MockWebServer()
        oldTunnel.start()
        newTunnel.start()
        rvServer.start()
        try {
            // Old tunnel returns 502 (down), rendezvous returns new tunnel URL, new tunnel returns healthy
            oldTunnel.enqueue(MockResponse().setResponseCode(502).setBody("{}"))
            val newBase = newTunnel.url("/").toString().trimEnd('/')
            rvServer.enqueue(
                MockResponse().setResponseCode(200).setBody("""{"url":"$newBase","silent_s":2}"""),
            )
            newTunnel.enqueue(
                MockResponse().setResponseCode(200).setBody("""{"session_id":"sess1","setup":{"state":"done","percent":100}}"""),
            )

            val client = BackendClient()
            val initial = Pairing(
                url = oldTunnel.url("/").toString().trimEnd('/'),
                token = "tok_test_123456",
                id = "sess1",
                rv = rvServer.url("/").toString().trimEnd('/'),
            )

            val reconnected = client.reconnect(initial)
            assertEquals(newBase, reconnected.url)
            assertEquals("/api/v1/health", newTunnel.takeRequest().path)
        } finally {
            oldTunnel.shutdown()
            newTunnel.shutdown()
            rvServer.shutdown()
        }
    }
}
