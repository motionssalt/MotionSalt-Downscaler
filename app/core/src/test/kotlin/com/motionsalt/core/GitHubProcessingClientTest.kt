package com.motionsalt.core

import java.util.Base64
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubProcessingClientTest {
    @Test fun `only storage sees sources and workflow receives only opaque ID`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"private":true}"""))
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(MockResponse().setBody("""{"default_branch":"main"}"""))
            server.enqueue(MockResponse().setResponseCode(204))
            val client = GitHubClient(server.url("/").toString())
            val manifest = JSONObject().put("sources", JSONArray().put("https://example.invalid/private.mkv"))
            client.stageProcessingJob("fake", "tester", "private-store", "local-42", manifest)
            assertNull(client.dispatchProcessingJob("fake", "tester", "public-processor", "local-42"))
            assertEquals("/repos/tester/private-store", server.takeRequest().path)
            val privateWrite = server.takeRequest()
            assertEquals("PUT", privateWrite.method)
            assertEquals("/repos/tester/private-store/contents/jobs/local-42.json", privateWrite.path)
            assertEquals(manifest.toString(), String(Base64.getDecoder().decode(JSONObject(privateWrite.body.readUtf8()).getString("content"))))
            assertEquals("/repos/tester/public-processor", server.takeRequest().path)
            val dispatch = server.takeRequest()
            assertEquals("/repos/tester/public-processor/actions/workflows/msd-process.yml/dispatches", dispatch.path)
            val data = JSONObject(dispatch.body.readUtf8())
            assertEquals(1, data.getJSONObject("inputs").length())
            assertTrue(data.getBoolean("return_run_details"))
            assertEquals("local-42", data.getJSONObject("inputs").getString("job_id"))
        }
    }

    @Test fun `public storage is rejected before writing and run matching is exact`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"private":false}"""))
            server.enqueue(MockResponse().setBody("""{"workflow_runs":[{"id":12,"display_title":"msd-unrelated"},{"id":23,"display_title":"msd-local-42"}]}"""))
            val client = GitHubClient(server.url("/").toString())
            assertThrows(GitHubApiException::class.java) {
                client.stageProcessingJob("fake", "tester", "not-private", "local-42", JSONObject())
            }
            assertEquals(1, server.requestCount)
            assertEquals(23L, client.findProcessingRun("fake", "tester", "public-processor", "local-42"))
        }
    }
    @Test fun `private asset redirect never receives PAT and bytes are verified`() {
        val requests = mutableListOf<okhttp3.Request>()
        val bytes = "synthetic output".toByteArray()
        val digest = "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request().also { requests += it }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("test").apply {
                if (request.url.host == "api.github.com") {
                    code(302).header("Location", "https://release-assets.githubusercontent.com/test?synthetic=true")
                    body("".toResponseBody())
                } else code(200).body(bytes.toResponseBody())
            }.build()
        }.build()
        val client = GitHubClient(client = transport)
        val sink = ByteArrayOutputStream()
        client.downloadProcessingAsset("fake", "tester", "private-store", 10, bytes.size.toLong(), digest, sink)
        assertArrayEquals(bytes, sink.toByteArray())
        assertEquals("Bearer fake", requests.first().header("Authorization"))
        assertEquals("application/octet-stream", requests.first().header("Accept"))
        assertNull(requests.last().header("Authorization"))
        assertThrows(IOException::class.java) {
            client.downloadProcessingAsset("fake", "tester", "private-store", 10, bytes.size.toLong() + 1, digest, ByteArrayOutputStream())
        }
        assertThrows(IOException::class.java) {
            client.downloadProcessingAsset("fake", "tester", "private-store", 10, bytes.size.toLong(), "sha256:" + "0".repeat(64), ByteArrayOutputStream())
        }
    }

    @Test fun `unexpected signed download location is not followed`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "https://githubusercontent.com.invalid/test"))
            val client = GitHubClient(server.url("/").toString())
            assertThrows(IOException::class.java) {
                client.downloadProcessingAsset("fake", "tester", "private-store", 10, 64, null, ByteArrayOutputStream())
            }
            assertEquals(1, server.requestCount)
        }
    }

}
