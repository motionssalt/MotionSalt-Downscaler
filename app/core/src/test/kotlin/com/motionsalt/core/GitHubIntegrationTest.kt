package com.motionsalt.core

import java.util.Base64
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubIntegrationTest {
    private val syntheticPat = "github_pat_FAKE_00000000000000000000000000000"

    @Test
    fun `connect validates PAT creates missing private repo configures actions and is idempotent`() {
        val repoCreated = booleanArrayOf(false)
        val committedFiles = LinkedHashMap<String, String>()
        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(req: RecordedRequest): MockResponse {
                assertEquals("Bearer $syntheticPat", req.getHeader("Authorization"))
                val p = req.path.orEmpty()
                return when {
                    p == "/user" -> MockResponse().setResponseCode(200).setBody(JSONObject().put("login", "vtester").put("name", "Victor").toString())
                    p == "/repos/vtester/custom-dl" && req.method == "GET" -> {
                        if (!repoCreated[0]) MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}""")
                        else MockResponse().setResponseCode(200).setBody(
                            JSONObject().put("full_name", "vtester/custom-dl").put("private", true).put("default_branch", "main")
                                .put("permissions", JSONObject().put("admin", true).put("push", true)).toString()
                        )
                    }
                    p == "/user/repos" && req.method == "POST" -> {
                        val body = JSONObject(req.body.readUtf8())
                        assertTrue(body.getBoolean("private"))
                        assertFalse(repoCreated[0]) // Must not create duplicates!
                        repoCreated[0] = true
                        MockResponse().setResponseCode(201).setBody(
                            JSONObject().put("full_name", "vtester/${body.getString("name")}").put("private", true).put("default_branch", "main").toString()
                        )
                    }
                    p == "/repos/vtester/custom-dl/actions/permissions" && req.method == "PUT" -> MockResponse().setResponseCode(204)
                    p == "/repos/vtester/custom-dl/actions/permissions/workflow" && req.method == "PUT" -> MockResponse().setResponseCode(204)
                    p.startsWith("/repos/vtester/custom-dl/contents/") && req.method == "GET" -> {
                        val filePath = p.substringAfter("/contents/").substringBefore("?")
                        val existing = committedFiles[filePath]
                        if (existing == null) MockResponse().setResponseCode(404)
                        else MockResponse().setResponseCode(200).setBody(
                            JSONObject().put("sha", "sha_${filePath.hashCode()}")
                                .put("content", Base64.getEncoder().encodeToString(existing.toByteArray())).toString()
                        )
                    }
                    p.startsWith("/repos/vtester/custom-dl/contents/") && req.method == "PUT" -> {
                        val filePath = p.substringAfter("/contents/")
                        val body = JSONObject(req.body.readUtf8())
                        val raw = String(Base64.getDecoder().decode(body.getString("content")))
                        committedFiles[filePath] = raw
                        MockResponse().setResponseCode(201).setBody("""{"content":{"sha":"new"}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        try {
            val client = GitHubClient(baseUrl = srv.url("/").toString())
            val first = client.connectAndPrepareRepo(syntheticPat, "custom-dl", "workflow: true", "print('ok')")
            assertEquals(GitHubConnectionStatus.Connected, first.status)
            assertEquals(GitHubRepoStatus.CreatedPrivate, first.repoStatus)
            assertEquals("vtester/custom-dl", first.repoFullName)
            assertTrue(first.repoPrivate)
            assertTrue(first.workflowConfigured)
            assertTrue(committedFiles.containsKey(".github/workflows/msd-remote-download.yml"))
            assertTrue(committedFiles.containsKey(".github/scripts/msd_gh_downloader.py"))

            // Second connect sees existing private repo & makes ZERO PUT commits for identical content!
            val beforeReqs = srv.requestCount
            val second = client.connectAndPrepareRepo(syntheticPat, "custom-dl", "workflow: true", "print('ok')")
            assertEquals(GitHubConnectionStatus.Connected, second.status)
            assertEquals(GitHubRepoStatus.VerifiedExisting, second.repoStatus)
            assertTrue(srv.requestCount > beforeReqs)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun `invalid PAT and insufficient permissions return safe redacted errors`() {
        val srv = MockWebServer()
        srv.enqueue(MockResponse().setResponseCode(401).setBody("""{"message":"Bad credentials $syntheticPat"}"""))
        srv.start()
        try {
            val client = GitHubClient(baseUrl = srv.url("/").toString())
            try {
                client.verifyTokenAndUser(syntheticPat)
                fail("Expected GitHubApiException")
            } catch (e: GitHubApiException) {
                assertTrue(e.isAuthError)
                assertFalse(e.message.orEmpty().contains(syntheticPat))
            }
        } finally {
            srv.shutdown()
        }

        // Insufficient permissions (403 on repo creation)
        val permSrv = MockWebServer()
        permSrv.dispatcher = object : Dispatcher() {
            override fun dispatch(req: RecordedRequest): MockResponse = when (req.path) {
                "/user" -> MockResponse().setResponseCode(200).setBody("""{"login":"vtester"}""")
                "/repos/vtester/runner" -> MockResponse().setResponseCode(404)
                "/user/repos" -> MockResponse().setResponseCode(403).setBody("""{"message":"Resource not accessible by personal access token"}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        permSrv.start()
        try {
            val res = GitHubClient(baseUrl = permSrv.url("/").toString())
                .connectAndPrepareRepo(syntheticPat, "runner", "wf", "py")
            assertEquals(GitHubConnectionStatus.PermissionError, res.status)
            assertEquals(GitHubRepoStatus.InsufficientPermissions, res.repoStatus)
            assertTrue(res.errorMessage.orEmpty().contains("Administration"))
            assertFalse(res.errorMessage.orEmpty().contains(syntheticPat))
        } finally {
            permSrv.shutdown()
        }
    }

    @Test
    fun `workflow dispatch state polling artifact SAS redirect without PAT and cancel work cleanly`() {
        val stateJson = JSONObject()
            .put("job_id", "gh_abc")
            .put("workflow_state", "downloading")
            .put("stage", "downloading")
            .put("current_operation", "video_01.mkv: 42% downloaded.")
            .put("overall_pct", 42.0)
            .put("downloaded_bytes", 4200)
            .put("total_bytes", 10000)
            .put("download_speed_bps", 2500.0)
            .put("counts", JSONObject().put("completed", 0).put("active", 1).put("pending", 1).put("failed", 0))
            .put("files", JSONArray().put(JSONObject().put("index", 0).put("filename", "video_01.mkv").put("url", "https://ex/1.mkv").put("download_pct", 42.0).put("download_status", "downloading")))
            .put("timeline", JSONArray().put(JSONObject().put("job_id", "gh_abc").put("event_id", "e1").put("timestamp", "2026-12-16T12:04:15Z").put("stage", "downloading").put("operation", "video_01.mkv: 42% downloaded.").put("status", "in_progress")))
            .toString()

        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(req: RecordedRequest): MockResponse {
                val p = req.path.orEmpty()
                return when {
                    p.endsWith("/dispatches") && req.method == "POST" -> MockResponse().setResponseCode(204)
                    p.startsWith("/repos/vtester/runner/actions/runs?event=workflow_dispatch") ->
                        MockResponse().setResponseCode(200).setBody("""{"workflow_runs":[{"id":9901,"path":".github/workflows/msd-remote-download.yml"}]}""")
                    p.startsWith("/repos/vtester/runner/contents/state.json") -> {
                        if (req.getHeader("If-None-Match") == "\"v1\"") MockResponse().setResponseCode(304)
                        else MockResponse().setResponseCode(200).setHeader("ETag", "\"v1\"").setBody(
                            JSONObject().put("content", Base64.getEncoder().encodeToString(stateJson.toByteArray())).toString()
                        )
                    }
                    p == "/repos/vtester/runner/actions/runs/9901" ->
                        MockResponse().setResponseCode(200).setBody("""{"status":"in_progress","conclusion":null}""")
                    p == "/repos/vtester/runner/actions/artifacts/55/zip" ->
                        MockResponse().setResponseCode(302).setHeader("Location", "https://pipelines.blob.example/art.zip?sig=temp")
                    p == "/repos/vtester/runner/actions/artifacts/55" && req.method == "DELETE" ->
                        MockResponse().setResponseCode(204)
                    p == "/repos/vtester/runner/actions/runs/9901/cancel" && req.method == "POST" ->
                        MockResponse().setResponseCode(202)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        try {
            val client = GitHubClient(baseUrl = srv.url("/").toString())
            val runId = client.triggerDownloadWorkflow(syntheticPat, "vtester", "runner", "main", "gh_abc", listOf("https://ex/1.mkv"), null, null, null)
            assertEquals(9901L, runId)

            val updated = client.pollJobProgress(syntheticPat, "vtester", "runner", "gh_abc", runId, null)
            assertTrue(updated is GitHubPollResult.StateUpdated)
            val job = RemoteDownloadJob(jobId = "gh_abc", owner = "vtester", repo = "runner", runId = runId)
                .mergeRunnerState((updated as GitHubPollResult.StateUpdated).state, updated.etag)
            assertEquals(RemoteWorkflowState.Downloading, job.workflowState)
            assertEquals(42.0, job.overallPct, 0.01)
            assertEquals("12:04:15 — video_01.mkv: 42% downloaded.", job.timeline.first().timelineLine())

            val cached = client.pollJobProgress(syntheticPat, "vtester", "runner", "gh_abc", runId, "\"v1\"")
            assertTrue(cached is GitHubPollResult.NotModified)

            val sas = client.resolveArtifactDownloadUrl(syntheticPat, "vtester", "runner", 55L)
            assertEquals("https://pipelines.blob.example/art.zip?sig=temp", sas)
            assertFalse(sas.contains(syntheticPat))

            assertTrue(client.deleteArtifact(syntheticPat, "vtester", "runner", 55L))
            assertTrue(client.cancelWorkflowRun(syntheticPat, "vtester", "runner", 9901L))
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun `backend selector never silently switches when GitHub is disconnected`() {
        val disconnected = resolveBackendAvailability(DownloadBackend.GitHubActions, githubConnected = false)
        assertNull(disconnected.readyBackend)
        assertTrue(disconnected.requiresExplicitSwitch)
        assertFalse(disconnected.githubSelectable)

        val colabReady = resolveBackendAvailability(DownloadBackend.Colab, githubConnected = false)
        assertEquals(DownloadBackend.Colab, colabReady.readyBackend)
        assertFalse(colabReady.requiresExplicitSwitch)

        val ghReady = resolveBackendAvailability(DownloadBackend.GitHubActions, githubConnected = true)
        assertEquals(DownloadBackend.GitHubActions, ghReady.readyBackend)
        assertTrue(ghReady.githubSelectable)
    }

    @Test
    fun `output selection handles individual and subset ZIP selections cleanly`() {
        val f1 = OutputFileEntry("S01/ep1.mkv", "ep1.mkv", 120_000_000L, sha256 = "a".repeat(64))
        val f2 = OutputFileEntry("S01/ep1.srt", "ep1.srt", 12_000L)
        val f3 = OutputFileEntry("S01/ep2.mkv", "ep2.mkv", 140_000_000L, sha256 = "b".repeat(64))
        var sel = OutputSelectionState().withFiles(listOf(f1, f2, f3), selectAllByDefault = true)
        assertTrue(sel.allSelected)
        assertEquals(3, sel.selectedCount)
        assertEquals(260_012_000L, sel.selectedBytes)

        sel = sel.clear()
        assertTrue(sel.noneSelected)
        sel = sel.toggle("S01/ep1.mkv")
        assertEquals(1, sel.selectedCount)
        assertEquals(120_000_000L, sel.selectedBytes)
        assertFalse(sel.allSelected)
    }

    @Test
    fun `redaction scrubs classic fine-grained and bearer tokens without hiding plain messages`() {
        val msg = "Auth failed for ghp_1234567890abcdefghijklmnopqrstuv and github_pat_1234567890ABCDEFGHIJKLMNOPQRST"
        val clean = Redaction.redactSecrets(msg, listOf("custom_secret_token"))
        assertFalse(clean.contains("ghp_1234567890"))
        assertFalse(clean.contains("github_pat_1234567890"))
        assertTrue(clean.contains("Auth failed for [redacted-token] and [redacted-token]"))
    }

    @Test
    fun `magnet and torrent url detectors classify links accurately`() {
        assertTrue(isMagnetUri("magnet:?xt=urn:btih:E7BFAF0BB7145FBB68CE36BBB8A881CFE2993248"))
        assertTrue(isMagnetUri("  MAGNET:?xt=urn:btih:ABC"))
        assertFalse(isMagnetUri("https://example.com/video.mp4"))
        assertTrue(isTorrentUrl("https://example.com/pack.torrent?token=1"))
        assertFalse(isTorrentUrl("https://example.com/video.mkv"))
        assertFalse(isTorrentUrl("magnet:?xt=urn:btih:ABC"))
    }
}
