package com.motionsalt.core

import java.util.Base64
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
}
