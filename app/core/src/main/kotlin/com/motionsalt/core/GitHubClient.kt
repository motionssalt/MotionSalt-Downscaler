package com.motionsalt.core

import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

sealed class GitHubPollResult {
    data class NotModified(val runStatus: String? = null, val runConclusion: String? = null) : GitHubPollResult()
    data class StateUpdated(val state: JSONObject, val etag: String?, val runStatus: String? = null) : GitHubPollResult()
    data class RunnerStatusOnly(val workflowState: RemoteWorkflowState, val operation: String, val runStatus: String, val runConclusion: String? = null, val error: String? = null) : GitHubPollResult()
}

data class DiscoveredArtifact(
    val id: Long,
    val name: String,
    val sizeBytes: Long,
    val expired: Boolean,
)

class GitHubApiException(
    val httpCode: Int?,
    val isAuthError: Boolean = false,
    val isPermissionError: Boolean = false,
    message: String,
) : Exception(message)

class GitHubClient(
    private val baseUrl: String = "https://api.github.com",
    client: OkHttpClient? = null,
) {
    private val http: OkHttpClient = client ?: OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    // Separate client with followRedirects=false so we extract only the short-lived Azure SAS URL without sending the PAT there.
    private val noRedirectHttp: OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val repoSlugRe = Regex("^[A-Za-z0-9._-]{1,100}$")

    fun validateRepoName(raw: String): String {
        val trimmed = raw.trim()
        if (!repoSlugRe.matches(trimmed) || trimmed == "." || trimmed == "..") {
            throw GitHubApiException(null, message = "Repository name must contain letters, numbers, '.', '_' or '-' only.")
        }
        return trimmed
    }

    private fun reqBuilder(pat: String, path: String): Request.Builder = Request.Builder()
        .url("${baseUrl.trimEnd('/')}$path")
        .header("Authorization", "Bearer ${pat.trim()}")
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28")
        .header("User-Agent", "MotionSalt-Downscaler-Android/1.0")

    private data class HttpReply(val code: Int, val body: String, val scopesHeader: String?, val etag: String?, val location: String?)

    private fun exec(pat: String, req: Request, allowRedirectClient: Boolean = false): HttpReply {
        val cleanPat = pat.trim()
        val caller = if (allowRedirectClient) noRedirectHttp else http
        return try {
            caller.newCall(req).execute().use { res ->
                HttpReply(
                    code = res.code,
                    body = res.body?.string().orEmpty(),
                    scopesHeader = res.header("X-OAuth-Scopes"),
                    etag = res.header("ETag"),
                    location = res.header("Location"),
                )
            }
        } catch (e: IOException) {
            throw GitHubApiException(null, message = Redaction.redactSecrets("Network error reaching GitHub: ${e.message ?: "offline"}", listOf(cleanPat)))
        }
    }

    private fun parseErr(body: String, code: Int, pat: String): String {
        val rawMsg = runCatching { JSONObject(body).optString("message") }.getOrNull().orEmpty().ifBlank { "GitHub API HTTP $code" }
        return Redaction.redactSecrets(rawMsg, listOf(pat.trim()))
    }

    fun verifyTokenAndUser(pat: String): Pair<JSONObject, String?> {
        val cleanPat = pat.trim()
        if (cleanPat.isBlank()) throw GitHubApiException(null, isAuthError = true, message = "Enter a GitHub Personal Access Token.")
        val reply = exec(cleanPat, reqBuilder(cleanPat, "/user").get().build())
        if (reply.code == 401) {
            throw GitHubApiException(401, isAuthError = true, message = "GitHub rejected this PAT (401 Unauthorized). Check that it is valid and not expired.")
        }
        if (reply.code == 403) {
            throw GitHubApiException(403, isPermissionError = true, message = "Token lacks access to read your GitHub user profile: ${parseErr(reply.body, 403, cleanPat)}")
        }
        if (reply.code !in 200..299) {
            throw GitHubApiException(reply.code, message = parseErr(reply.body, reply.code, cleanPat))
        }
        val user = runCatching { JSONObject(reply.body) }.getOrNull() ?: JSONObject()
        return user to reply.scopesHeader
    }

    fun connectAndPrepareRepo(
        pat: String,
        requestedRepoName: String,
        workflowYaml: String,
        runnerScript: String,
    ): GitHubConnectionSummary {
        val cleanPat = pat.trim()
        val repoName = validateRepoName(requestedRepoName)
        val (user, scopesHeader) = verifyTokenAndUser(cleanPat)
        val login = user.optString("login").takeIf { it.isNotBlank() }
            ?: throw GitHubApiException(null, message = "GitHub account login missing from API reply.")
        val displayName = user.optString("name").takeIf { it.isNotBlank() && !user.isNull("name") }

        var repoJson: JSONObject? = null
        var repoStatus = GitHubRepoStatus.VerifiedExisting
        val getRepo = exec(cleanPat, reqBuilder(cleanPat, "/repos/$login/$repoName").get().build())
        when {
            getRepo.code in 200..299 -> {
                repoJson = JSONObject(getRepo.body)
                repoStatus = if (repoJson.optBoolean("private", false)) GitHubRepoStatus.VerifiedExisting else GitHubRepoStatus.PublicWarning
            }
            getRepo.code == 404 -> {
                val createPayload = JSONObject()
                    .put("name", repoName)
                    .put("private", true)
                    .put("auto_init", true)
                    .put("description", "MotionSalt Downscaler ephemeral download runner")
                val createReq = reqBuilder(cleanPat, "/user/repos").post(createPayload.toString().toRequestBody(jsonType)).build()
                val created = exec(cleanPat, createReq)
                when {
                    created.code in 200..299 -> {
                        repoJson = JSONObject(created.body)
                        repoStatus = GitHubRepoStatus.CreatedPrivate
                    }
                    created.code == 422 -> {
                        // Never duplicate: race/alias — fetch existing repo
                        val retryGet = exec(cleanPat, reqBuilder(cleanPat, "/repos/$login/$repoName").get().build())
                        if (retryGet.code in 200..299) {
                            repoJson = JSONObject(retryGet.body)
                            repoStatus = if (repoJson.optBoolean("private", false)) GitHubRepoStatus.VerifiedExisting else GitHubRepoStatus.PublicWarning
                        } else {
                            return GitHubConnectionSummary(
                                status = GitHubConnectionStatus.PermissionError,
                                username = login,
                                displayName = displayName,
                                repoName = repoName,
                                repoFullName = "$login/$repoName",
                                repoStatus = GitHubRepoStatus.Error,
                                scopesHeader = scopesHeader,
                                errorMessage = parseErr(created.body, created.code, cleanPat),
                            )
                        }
                    }
                    created.code == 403 -> {
                        return GitHubConnectionSummary(
                            status = GitHubConnectionStatus.PermissionError,
                            username = login,
                            displayName = displayName,
                            repoName = repoName,
                            repoFullName = "$login/$repoName",
                            repoStatus = GitHubRepoStatus.InsufficientPermissions,
                            scopesHeader = scopesHeader,
                            errorMessage = "PAT cannot auto-create a private repository. Grant 'Administration: Read & Write' (fine-grained) or 'repo' (classic), or create private repo '$login/$repoName' first.",
                        )
                    }
                    else -> {
                        return GitHubConnectionSummary(
                            status = GitHubConnectionStatus.Error,
                            username = login,
                            displayName = displayName,
                            repoName = repoName,
                            repoFullName = "$login/$repoName",
                            repoStatus = GitHubRepoStatus.Error,
                            scopesHeader = scopesHeader,
                            errorMessage = parseErr(created.body, created.code, cleanPat),
                        )
                    }
                }
            }
            getRepo.code == 403 -> {
                return GitHubConnectionSummary(
                    status = GitHubConnectionStatus.PermissionError,
                    username = login,
                    displayName = displayName,
                    repoName = repoName,
                    repoFullName = "$login/$repoName",
                    repoStatus = GitHubRepoStatus.InsufficientPermissions,
                    scopesHeader = scopesHeader,
                    errorMessage = "PAT lacks permission to read '$login/$repoName'. Grant Contents, Actions, and Workflows Read & Write.",
                )
            }
            else -> {
                return GitHubConnectionSummary(
                    status = GitHubConnectionStatus.Error,
                    username = login,
                    displayName = displayName,
                    repoName = repoName,
                    repoFullName = "$login/$repoName",
                    repoStatus = GitHubRepoStatus.Error,
                    scopesHeader = scopesHeader,
                    errorMessage = parseErr(getRepo.body, getRepo.code, cleanPat),
                )
            }
        }

        val fullName = repoJson.optString("full_name", "$login/$repoName")
        val isPrivate = repoJson.optBoolean("private", true)
        val defaultBranch = repoJson.optString("default_branch", "main").ifBlank { "main" }
        val perms = repoJson.optJSONObject("permissions")
        if (perms != null && !perms.optBoolean("push", false) && !perms.optBoolean("admin", false)) {
            return GitHubConnectionSummary(
                status = GitHubConnectionStatus.PermissionError,
                username = login,
                displayName = displayName,
                repoName = repoName,
                repoFullName = fullName,
                repoPrivate = isPrivate,
                repoStatus = GitHubRepoStatus.InsufficientPermissions,
                scopesHeader = scopesHeader,
                defaultBranch = defaultBranch,
                errorMessage = "PAT has read-only access to '$fullName'. Grant Contents Read & Write + Actions Read & Write + Workflows Read & Write.",
            )
        }

        // Configure Actions enabled + workflow write permissions (so GITHUB_TOKEN can update msd-state progress branch).
        val actEnabled = exec(
            cleanPat,
            reqBuilder(cleanPat, "/repos/$fullName/actions/permissions")
                .put(JSONObject().put("enabled", true).put("allowed_actions", "all").toString().toRequestBody(jsonType))
                .build(),
        )
        if (actEnabled.code == 403) {
            return GitHubConnectionSummary(
                status = GitHubConnectionStatus.PermissionError,
                username = login,
                displayName = displayName,
                repoName = repoName,
                repoFullName = fullName,
                repoPrivate = isPrivate,
                repoStatus = GitHubRepoStatus.InsufficientPermissions,
                scopesHeader = scopesHeader,
                defaultBranch = defaultBranch,
                errorMessage = "PAT lacks permission to configure GitHub Actions on '$fullName' (grant Actions + Administration Read & Write or classic 'repo' + 'workflow').",
            )
        }
        val actWfPerm = exec(
            cleanPat,
            reqBuilder(cleanPat, "/repos/$fullName/actions/permissions/workflow")
                .put(JSONObject().put("default_workflow_permissions", "write").put("can_approve_pull_request_workflows", false).toString().toRequestBody(jsonType))
                .build(),
        )
        if (actWfPerm.code == 403) {
            return GitHubConnectionSummary(
                status = GitHubConnectionStatus.PermissionError,
                username = login,
                displayName = displayName,
                repoName = repoName,
                repoFullName = fullName,
                repoPrivate = isPrivate,
                repoStatus = GitHubRepoStatus.InsufficientPermissions,
                scopesHeader = scopesHeader,
                defaultBranch = defaultBranch,
                errorMessage = "PAT cannot set workflow write permissions on '$fullName' (needed so Actions can broadcast live progress).",
            )
        }

        // Sync runner script and workflow template idempotently
        val scriptRes = upsertRepoFile(cleanPat, fullName, defaultBranch, ".github/scripts/msd_gh_downloader.py", runnerScript, "Sync MotionSalt remote downloader")
        if (scriptRes != null) {
            return GitHubConnectionSummary(
                status = GitHubConnectionStatus.PermissionError,
                username = login,
                displayName = displayName,
                repoName = repoName,
                repoFullName = fullName,
                repoPrivate = isPrivate,
                repoStatus = GitHubRepoStatus.InsufficientPermissions,
                scopesHeader = scopesHeader,
                defaultBranch = defaultBranch,
                errorMessage = scriptRes,
            )
        }
        val wfRes = upsertRepoFile(cleanPat, fullName, defaultBranch, ".github/workflows/msd-remote-download.yml", workflowYaml, "Sync MotionSalt remote workflow")
        if (wfRes != null) {
            return GitHubConnectionSummary(
                status = GitHubConnectionStatus.PermissionError,
                username = login,
                displayName = displayName,
                repoName = repoName,
                repoFullName = fullName,
                repoPrivate = isPrivate,
                repoStatus = GitHubRepoStatus.InsufficientPermissions,
                scopesHeader = scopesHeader,
                defaultBranch = defaultBranch,
                errorMessage = wfRes,
            )
        }

        return GitHubConnectionSummary(
            status = GitHubConnectionStatus.Connected,
            username = login,
            displayName = displayName,
            repoName = repoName,
            repoFullName = fullName,
            repoPrivate = isPrivate,
            repoStatus = repoStatus,
            workflowConfigured = true,
            permissionsSummary = "Actions enabled · Workflow write access · Scripts synced",
            scopesHeader = scopesHeader,
            defaultBranch = defaultBranch,
            connectedAtMs = System.currentTimeMillis(),
        )
    }

    private fun upsertRepoFile(pat: String, fullName: String, branch: String, path: String, content: String, message: String): String? {
        val get = exec(pat, reqBuilder(pat, "/repos/$fullName/contents/$path?ref=$branch").get().build())
        var existingSha: String? = null
        if (get.code in 200..299) {
            val obj = JSONObject(get.body)
            existingSha = obj.optString("sha").takeIf { it.isNotBlank() }
            val encodedExisting = obj.optString("content").replace("\n", "").replace("\r", "")
            val decoded = runCatching { String(Base64.getDecoder().decode(encodedExisting), Charsets.UTF_8) }.getOrNull()
            if (decoded == content) return null
        } else if (get.code != 404) {
            return "Could not check $path: ${parseErr(get.body, get.code, pat)}"
        }

        val b64 = Base64.getEncoder().encodeToString(content.toByteArray(Charsets.UTF_8))
        val body = JSONObject()
            .put("message", message)
            .put("content", b64)
            .put("branch", branch)
        if (existingSha != null) body.put("sha", existingSha)
        val put = exec(pat, reqBuilder(pat, "/repos/$fullName/contents/$path").put(body.toString().toRequestBody(jsonType)).build())
        if (put.code == 403 || put.code == 404) {
            val hint = if (path.contains(".github/workflows")) "Workflows Read & Write (or classic 'workflow' scope)" else "Contents Read & Write"
            return "Insufficient token permission to install $path ($hint required): ${parseErr(put.body, put.code, pat)}"
        }
        if (put.code !in 200..299) {
            return "Failed to install $path: ${parseErr(put.body, put.code, pat)}"
        }
        return null
    }

    /** Read-only checks: authentication, private storage visibility and an active workflow. */
    fun verifyProcessingConnection(pat: String, owner: String, repo: String, storageRepo: String): String {
        val user = verifyTokenAndUser(pat).first.getString("login")
        val storage = JSONObject(processingRequest(pat, processingRepoPath(owner, storageRepo)).body)
        if (!storage.optBoolean("private")) throw GitHubApiException(null, message = "Processing storage must be private.")
        val workflow = JSONObject(processingRequest(pat, "${processingRepoPath(owner, repo)}/actions/workflows/msd-process.yml").body)
        if (workflow.optString("state") != "active") throw GitHubApiException(null, message = "The processing workflow is not active.")
        return user
    }

    fun getProcessingRun(pat: String, owner: String, repo: String, runId: Long): JSONObject {
        require(runId > 0)
        return JSONObject(processingRequest(pat, "${processingRepoPath(owner, repo)}/actions/runs/$runId").body)
    }

    fun retryProcessingRun(pat: String, owner: String, repo: String, runId: Long) {
        require(runId > 0)
        processingRequest(pat, "${processingRepoPath(owner, repo)}/actions/runs/$runId/rerun", JSONObject())
    }

    /** Stream only through the private release asset API; never forward the PAT on a redirect. */
    fun downloadProcessingAsset(pat: String, owner: String, repo: String, assetId: Long, size: Long,
                                digest: String?, target: OutputStream) {
        require(assetId > 0 && size in 0 until 2_147_483_648L)
        val path = "${processingRepoPath(owner, repo)}/releases/assets/$assetId"
        val sha = MessageDigest.getInstance("SHA-256")
        val verify = digest?.takeIf { Regex("sha256:[a-fA-F0-9]{64}").matches(it) }
        fun copy(response: okhttp3.Response) {
            if (response.code != 200) throw processingError(response.code)
            val body = response.body ?: throw IOException("Empty release asset")
            var count = 0L
            body.byteStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    count += n
                    if (count > size) throw IOException("Release asset exceeds expected size")
                    sha.update(buffer, 0, n)
                    target.write(buffer, 0, n)
                }
            }
            if (count != size) throw IOException("Incomplete release asset")
            val actual = "sha256:" + sha.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (verify != null && !actual.equals(verify, ignoreCase = true)) throw IOException("Release asset checksum mismatch")
        }
        val location = noRedirectHttp.newCall(reqBuilder(pat, path).header("Accept", "application/octet-stream").build())
            .execute().use { response ->
                if (response.code == 200) { copy(response); return }
                if (response.code != 302) throw processingError(response.code)
                response.header("Location") ?: throw IOException("Missing release asset location")
            }
        val url = location.toHttpUrl()
        val host = url.host
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            !(host == "githubusercontent.com" || host.endsWith(".githubusercontent.com") || host == "github-production-release-asset-2e65be.s3.amazonaws.com")) {
            throw IOException("Unexpected release asset host")
        }
        noRedirectHttp.newCall(Request.Builder().url(url).build()).execute().use(::copy)
    }

    /** Stage an immutable job manifest in private storage. An exact retry is safe. */
    fun stageProcessingJob(pat: String, storageOwner: String, storageRepo: String, jobId: String, job: JSONObject) {
        val store = processingRepoPath(storageOwner, storageRepo)
        val id = processingJobId(jobId)
        val meta = processingRequest(pat, store)
        if (!JSONObject(meta.body).optBoolean("private")) {
            throw GitHubApiException(null, message = "Processing storage repository must be private.")
        }
        val path = "$store/contents/jobs/$id.json"
        val manifest = job.toString()
        val encoded = Base64.getEncoder().encodeToString(manifest.toByteArray(Charsets.UTF_8))
        val payload = JSONObject().put("message", "Stage processing job $id").put("content", encoded)
        val request = reqBuilder(pat, path).put(payload.toString().toRequestBody(jsonType)).build()
        val created = exec(pat, request, allowRedirectClient = true)
        if (created.code in 200..299) return
        if (created.code == 409 || created.code == 422) {
            val existing = exec(pat, reqBuilder(pat, path).get().build(), allowRedirectClient = true)
            if (existing.code == 200) {
                val old = JSONObject(existing.body).optString("content").filterNot { it.isWhitespace() }
                if (old == encoded) return
                throw GitHubApiException(created.code, message = "Job identifier has already been used for different inputs.")
            }
        }
        throw processingError(created.code)
    }

    /** The public workflow receives an opaque ID only, not any source or token. */
    fun dispatchProcessingJob(pat: String, owner: String, repo: String, jobId: String): Long? {
        val path = processingRepoPath(owner, repo)
        val id = processingJobId(jobId)
        val branch = JSONObject(processingRequest(pat, path).body).getString("default_branch")
        val payload = JSONObject().put("ref", branch).put("inputs", JSONObject().put("job_id", id))
            .put("return_run_details", true)
        val dispatched = processingRequest(pat, "$path/actions/workflows/msd-process.yml/dispatches", payload)
        return if (dispatched.body.isBlank()) null else JSONObject(dispatched.body)
            .optLong("workflow_run_id").takeIf { it > 0 }
    }

    /** Resolve only an exact run title. Never fall back to the most recent unrelated run. */
    fun findProcessingRun(pat: String, owner: String, repo: String, jobId: String): Long? {
        val path = processingRepoPath(owner, repo)
        val id = processingJobId(jobId)
        val runs = JSONObject(processingRequest(pat, "$path/actions/workflows/msd-process.yml/runs?event=workflow_dispatch&per_page=100").body)
            .getJSONArray("workflow_runs")
        return (0 until runs.length()).mapNotNull { runs.optJSONObject(it) }
            .filter { it.optString("display_title") == "msd-$id" }
            .map { it.optLong("id") }.filter { it > 0 }.singleOrNull()
    }

    fun readProcessingRelease(pat: String, storageOwner: String, storageRepo: String, jobId: String): JSONObject? {
        val path = processingRepoPath(storageOwner, storageRepo)
        val id = processingJobId(jobId)
        val reply = exec(pat, reqBuilder(pat, "$path/releases/tags/job-$id").get().build(), allowRedirectClient = true)
        if (reply.code == 404) return null
        if (reply.code !in 200..299) throw processingError(reply.code)
        return JSONObject(reply.body)
    }

    private fun processingRepoPath(owner: String, repo: String) = "/repos/${validateRepoName(owner)}/${validateRepoName(repo)}"

    private fun processingJobId(id: String): String {
        if (!Regex("[A-Za-z0-9_-]{1,64}").matches(id)) throw GitHubApiException(null, message = "Invalid processing job identifier.")
        return id
    }

    private fun processingRequest(pat: String, path: String, payload: JSONObject? = null): HttpReply {
        val builder = reqBuilder(pat, path)
        if (payload == null) builder.get() else builder.post(payload.toString().toRequestBody(jsonType))
        val reply = exec(pat, builder.build(), allowRedirectClient = true)
        if (reply.code !in 200..299) throw processingError(reply.code)
        return reply
    }

    // Do not show GitHub response bodies for operations on private source data.
    private fun processingError(code: Int) = GitHubApiException(code, isAuthError = code == 401,
        isPermissionError = code == 403 || code == 404, message = "GitHub processing request failed (HTTP $code).")

    fun triggerDownloadWorkflow(
        pat: String,
        owner: String,
        repo: String,
        defaultBranch: String,
        jobId: String,
        urls: List<String>,
        transferId: String?,
        colabUrl: String?,
        transferToken: String?,
        transferMode: String = "auto",
        connections: Int = 4,
    ): Long? {
        val cleanPat = pat.trim()
        val inputs = JSONObject()
            .put("job_id", jobId)
            .put("urls_json", JSONArray(urls).toString())
            .put("transfer_id", transferId.orEmpty())
            .put("colab_url", colabUrl.orEmpty())
            .put("transfer_token", transferToken.orEmpty())
            .put("transfer_mode", transferMode)
            .put("connections", connections.coerceIn(1, 8).toString())
        val payload = JSONObject().put("ref", defaultBranch).put("inputs", inputs)
        val res = exec(
            cleanPat,
            reqBuilder(cleanPat, "/repos/$owner/$repo/actions/workflows/msd-remote-download.yml/dispatches")
                .post(payload.toString().toRequestBody(jsonType))
                .build(),
        )
        if (res.code !in 200..299) {
            throw GitHubApiException(
                res.code,
                isAuthError = res.code == 401,
                isPermissionError = res.code == 403,
                message = "Could not dispatch download workflow: ${parseErr(res.body, res.code, cleanPat)}",
            )
        }
        // Best-effort lookup of newly created workflow run ID
        val runs = exec(cleanPat, reqBuilder(cleanPat, "/repos/$owner/$repo/actions/runs?event=workflow_dispatch&per_page=8").get().build())
        if (runs.code in 200..299) {
            val arr = JSONObject(runs.body).optJSONArray("workflow_runs") ?: JSONArray()
            val candidate = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .firstOrNull { it.optString("path").endsWith("msd-remote-download.yml") || it.optString("name").contains("MotionSalt", ignoreCase = true) }
            if (candidate != null) return candidate.optLong("id")
        }
        return null
    }

    fun pollJobProgress(
        pat: String,
        owner: String,
        repo: String,
        jobId: String,
        runId: Long?,
        lastEtag: String?,
    ): GitHubPollResult {
        val cleanPat = pat.trim()
        val reqB = reqBuilder(cleanPat, "/repos/$owner/$repo/contents/state.json?ref=msd-state/$jobId").get()
        if (!lastEtag.isNullOrBlank()) reqB.header("If-None-Match", lastEtag)
        val res = exec(cleanPat, reqB.build())
        var runStatus: String? = null
        var runConclusion: String? = null
        if (runId != null && (res.code == 404 || res.code == 304)) {
            val rRes = exec(cleanPat, reqBuilder(cleanPat, "/repos/$owner/$repo/actions/runs/$runId").get().build())
            if (rRes.code in 200..299) {
                val rObj = JSONObject(rRes.body)
                runStatus = rObj.optString("status")
                runConclusion = rObj.optString("conclusion").takeIf { it.isNotBlank() && !rObj.isNull("conclusion") }
            }
        }
        if (res.code == 304) {
            if (runStatus == "completed" && runConclusion == "cancelled") {
                return GitHubPollResult.RunnerStatusOnly(RemoteWorkflowState.Cancelled, "Workflow cancelled on GitHub.", runStatus, runConclusion)
            }
            if (runStatus == "completed" && runConclusion != null && runConclusion != "success") {
                return GitHubPollResult.RunnerStatusOnly(RemoteWorkflowState.Failed, "GitHub Actions run ended ($runConclusion).", runStatus, runConclusion, error = "Workflow concluded: $runConclusion")
            }
            return GitHubPollResult.NotModified(runStatus, runConclusion)
        }
        if (res.code in 200..299) {
            val obj = JSONObject(res.body)
            val enc = obj.optString("content").replace("\n", "").replace("\r", "")
            val decoded = String(Base64.getDecoder().decode(enc), Charsets.UTF_8)
            return GitHubPollResult.StateUpdated(JSONObject(decoded), res.etag, runStatus)
        }
        if (res.code == 404) {
            return when {
                runStatus == "queued" || runStatus == "waiting" -> GitHubPollResult.RunnerStatusOnly(
                    RemoteWorkflowState.WaitingForRunner,
                    "Workflow queued — waiting for an available GitHub runner.",
                    runStatus,
                )
                runStatus == "in_progress" -> GitHubPollResult.RunnerStatusOnly(
                    RemoteWorkflowState.RunnerInitializing,
                    "Runner allocated — initializing download environment.",
                    runStatus,
                )
                runStatus == "completed" && runConclusion == "cancelled" -> GitHubPollResult.RunnerStatusOnly(
                    RemoteWorkflowState.Cancelled,
                    "Workflow cancelled.",
                    runStatus,
                    runConclusion,
                )
                runStatus == "completed" && runConclusion != "success" -> GitHubPollResult.RunnerStatusOnly(
                    RemoteWorkflowState.Failed,
                    "GitHub Actions run failed before writing state ($runConclusion).",
                    runStatus,
                    runConclusion,
                    error = "Workflow ended with status: ${runConclusion ?: "failure"}",
                )
                else -> GitHubPollResult.RunnerStatusOnly(
                    RemoteWorkflowState.WaitingForRunner,
                    "Waiting for GitHub runner.",
                    runStatus ?: "queued",
                )
            }
        }
        throw GitHubApiException(res.code, isAuthError = res.code == 401, message = parseErr(res.body, res.code, cleanPat))
    }

    fun listArtifacts(pat: String, owner: String, repo: String, runId: Long? = null): List<DiscoveredArtifact> {
        val cleanPat = pat.trim()
        val path = if (runId != null) "/repos/$owner/$repo/actions/runs/$runId/artifacts" else "/repos/$owner/$repo/actions/artifacts"
        val res = exec(cleanPat, reqBuilder(cleanPat, path).get().build())
        if (res.code !in 200..299) return emptyList()
        val arr = JSONObject(res.body).optJSONArray("artifacts") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            DiscoveredArtifact(
                id = o.optLong("id"),
                name = o.optString("name"),
                sizeBytes = o.optLong("size_in_bytes", 0L),
                expired = o.optBoolean("expired", false),
            )
        }
    }

    /** Captures ONLY the temporary signed Azure Blob SAS URL via 302 Location without exposing the PAT downstream. */
    fun resolveArtifactDownloadUrl(pat: String, owner: String, repo: String, artifactId: Long): String {
        val cleanPat = pat.trim()
        val res = exec(cleanPat, reqBuilder(cleanPat, "/repos/$owner/$repo/actions/artifacts/$artifactId/zip").get().build(), allowRedirectClient = true)
        if (res.code in 300..399 && !res.location.isNullOrBlank()) {
            return res.location
        }
        throw GitHubApiException(res.code, message = "Could not obtain temporary artifact download link: ${parseErr(res.body, res.code, cleanPat)}")
    }

    fun deleteArtifact(pat: String, owner: String, repo: String, artifactId: Long): Boolean {
        val cleanPat = pat.trim()
        val res = exec(cleanPat, reqBuilder(cleanPat, "/repos/$owner/$repo/actions/artifacts/$artifactId").delete().build())
        return res.code in 200..299 || res.code == 404
    }

    fun deleteStateBranch(pat: String, owner: String, repo: String, jobId: String): Boolean {
        val cleanPat = pat.trim()
        val res = exec(cleanPat, reqBuilder(cleanPat, "/repos/$owner/$repo/git/refs/heads/msd-state/$jobId").delete().build())
        return res.code in 200..299 || res.code == 404 || res.code == 422
    }

    fun cancelWorkflowRun(pat: String, owner: String, repo: String, runId: Long): Boolean {
        val cleanPat = pat.trim()
        val res = exec(cleanPat, reqBuilder(cleanPat, "/repos/$owner/$repo/actions/runs/$runId/cancel").post("".toRequestBody(jsonType)).build())
        return res.code in 200..299 || res.code == 409
    }
}
