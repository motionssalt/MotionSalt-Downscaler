package com.motionsalt.core

import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

class GitHubApiException(
    val httpCode: Int?,
    val isAuthError: Boolean = false,
    val isPermissionError: Boolean = false,
    message: String,
) : Exception(message)

/**
 * GitHub REST API client for MotionSalt Downscaler.
 * - Job manifests (`jobs/<id>.json`), staged `.torrent` files, and output releases live exclusively
 *   in the PRIVATE storage repository.
 * - The processing workflow (`msd-process.yml`) receives ONLY an opaque `job_id`.
 * - Private release asset downloads NEVER forward the PAT on the 302 redirect.
 */
class GitHubClient(
    private val baseUrl: String = "https://api.github.com",
    client: OkHttpClient? = null,
) {
    val apiBaseUrl: String get() = baseUrl
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val repoNameRegex = Regex("[A-Za-z0-9._-]{1,100}")
    private val jobIdRegex = Regex("[A-Za-z0-9_-]{1,64}")
    private val sha256DigestRegex = Regex("sha256:[a-fA-F0-9]{64}")

    private val http: OkHttpClient = client ?: OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    // Never auto-follow redirects so the PAT is never sent to signed asset hosts.
    private val noRedirectHttp: OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private data class HttpReply(val code: Int, val body: String, val scopesHeader: String?, val location: String?)

    fun validateRepoName(raw: String): String {
        val trimmed = raw.trim()
        if (!repoNameRegex.matches(trimmed) || trimmed == "." || trimmed == "..") {
            throw GitHubApiException(null, message = "Repository or owner name may contain letters, numbers, '.', '_' or '-' only.")
        }
        return trimmed
    }

    private fun validateJobId(id: String): String {
        if (!jobIdRegex.matches(id)) {
            throw GitHubApiException(null, message = "Invalid processing job identifier.")
        }
        return id
    }

    private fun repoPath(owner: String, repo: String) = "/repos/${validateRepoName(owner)}/${validateRepoName(repo)}"

    private fun reqBuilder(pat: String, path: String): Request.Builder = Request.Builder()
        .url("${baseUrl.trimEnd('/')}$path")
        .header("Authorization", "Bearer ${pat.trim()}")
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28")
        .header("User-Agent", "MotionSalt-Downscaler-Android/2.0")

    private fun exec(pat: String, req: Request, noRedirect: Boolean = true): HttpReply {
        val clean = pat.trim()
        val caller = if (noRedirect) noRedirectHttp else http
        return try {
            caller.newCall(req).execute().use { res ->
                HttpReply(
                    code = res.code,
                    body = res.body?.string().orEmpty(),
                    scopesHeader = res.header("X-OAuth-Scopes"),
                    location = res.header("Location"),
                )
            }
        } catch (e: IOException) {
            throw GitHubApiException(
                null,
                message = Redaction.redactSecrets("Network error reaching GitHub: ${e.message ?: "offline"}", listOf(clean)),
            )
        }
    }

    private fun processingError(code: Int) = GitHubApiException(
        httpCode = code,
        isAuthError = code == 401,
        isPermissionError = code == 403 || code == 404,
        message = when (code) {
            401 -> "GitHub rejected this PAT (HTTP 401). Check that it is valid and not expired."
            403 -> "GitHub denied access (HTTP 403). Check the PAT permissions for both repositories."
            404 -> "GitHub resource not found (HTTP 404). Check repository names and PAT access."
            else -> "GitHub processing request failed (HTTP $code)."
        },
    )

    private fun requestJson(pat: String, path: String, payload: JSONObject? = null): HttpReply {
        val builder = reqBuilder(pat, path)
        if (payload == null) builder.get() else builder.post(payload.toString().toRequestBody(jsonType))
        val reply = exec(pat, builder.build(), noRedirect = true)
        if (reply.code !in 200..299) throw processingError(reply.code)
        return reply
    }

    fun verifyTokenAndUser(pat: String): Pair<JSONObject, String?> {
        val clean = pat.trim()
        if (clean.isBlank()) throw GitHubApiException(null, isAuthError = true, message = "Enter a GitHub Personal Access Token.")
        val reply = exec(clean, reqBuilder(clean, "/user").get().build(), noRedirect = false)
        if (reply.code !in 200..299) throw processingError(reply.code)
        return (runCatching { JSONObject(reply.body) }.getOrNull() ?: JSONObject()) to reply.scopesHeader
    }

    /**
     * Verify PAT, confirm (or optionally create) the PRIVATE storage repo, confirm `msd-process.yml`
     * is active on the processor repo, and check whether `MSD_STORE_TOKEN` is configured.
     */
    fun verifyAndSetup(
        pat: String,
        processorOwner: String = "",
        processorRepo: String = ActionsDefaults.PROCESSOR_REPO,
        storageOwner: String = "",
        storageRepo: String = ActionsDefaults.STORAGE_REPO,
        createStorageIfMissing: Boolean = true,
    ): ActionsConnection {
        val (user, _) = verifyTokenAndUser(pat)
        val login = user.optString("login").takeIf { it.isNotBlank() }
            ?: throw GitHubApiException(null, message = "GitHub account login missing.")
        val displayName = user.optString("name").takeIf { it.isNotBlank() && !user.isNull("name") }
        val pOwner = validateRepoName(processorOwner.ifBlank { login })
        val pRepo = validateRepoName(processorRepo.ifBlank { ActionsDefaults.PROCESSOR_REPO })
        val sOwner = validateRepoName(storageOwner.ifBlank { login })
        val sRepo = validateRepoName(storageRepo.ifBlank { ActionsDefaults.STORAGE_REPO })

        // 1. Check or create private storage repository.
        var storageCreated = false
        val storageReply = exec(pat, reqBuilder(pat, repoPath(sOwner, sRepo)).get().build())
        val storageJson = when {
            storageReply.code in 200..299 -> JSONObject(storageReply.body)
            storageReply.code == 404 && createStorageIfMissing -> {
                val createPath = if (sOwner.equals(login, ignoreCase = true)) "/user/repos" else "/orgs/$sOwner/repos"
                val createBody = JSONObject()
                    .put("name", sRepo)
                    .put("private", true)
                    .put("auto_init", true)
                    .put("description", "Private storage for MotionSalt Downscaler jobs and outputs")
                val created = exec(pat, reqBuilder(pat, createPath).post(createBody.toString().toRequestBody(jsonType)).build())
                if (created.code !in 200..299) {
                    throw GitHubApiException(
                        created.code,
                        isPermissionError = created.code == 403 || created.code == 404,
                        message = "Private storage repo $sOwner/$sRepo was not found and could not be created (HTTP ${created.code}).",
                    )
                }
                storageCreated = true
                JSONObject(created.body)
            }
            else -> throw processingError(storageReply.code)
        }
        if (!storageJson.optBoolean("private")) {
            throw GitHubApiException(null, message = "Storage repository $sOwner/$sRepo must be private. Refusing to use a public repository.")
        }

        // 2. Check processor repository and active msd-process.yml workflow.
        val procJson = JSONObject(requestJson(pat, repoPath(pOwner, pRepo)).body)
        val defaultBranch = procJson.optString("default_branch", "main").ifBlank { "main" }
        val wfJson = JSONObject(requestJson(pat, "${repoPath(pOwner, pRepo)}/actions/workflows/${ActionsDefaults.WORKFLOW_FILE}").body)
        if (wfJson.optString("state") != "active") {
            throw GitHubApiException(null, message = "Workflow ${ActionsDefaults.WORKFLOW_FILE} is not active in $pOwner/$pRepo.")
        }

        // 3. Best-effort check for MSD_STORE_TOKEN secret (403 simply means PAT doesn't have Secrets permission).
        val secretReply = exec(pat, reqBuilder(pat, "${repoPath(pOwner, pRepo)}/actions/secrets/${ActionsDefaults.STORE_SECRET_NAME}").get().build())
        val secretState = when (secretReply.code) {
            in 200..299 -> StoreSecretState.Configured
            404 -> StoreSecretState.Missing
            else -> StoreSecretState.Unknown
        }

        return ActionsConnection(
            username = login,
            displayName = displayName,
            processorOwner = pOwner,
            processorRepo = pRepo,
            storageOwner = sOwner,
            storageRepo = sRepo,
            storagePrivate = true,
            storageCreated = storageCreated,
            workflowActive = true,
            storeSecretState = secretState,
            defaultBranch = defaultBranch,
            connectedAtMs = System.currentTimeMillis(),
        )
    }

    /** Backwards-compatible helper used by unit tests. */
    fun verifyProcessingAccess(pat: String, owner: String, repo: String, storageRepo: String): String {
        val conn = verifyAndSetup(
            pat = pat,
            processorOwner = owner,
            processorRepo = repo,
            storageOwner = owner,
            storageRepo = storageRepo,
            createStorageIfMissing = false,
        )
        return conn.username
    }

    private fun putPrivateFileIdempotent(pat: String, storageOwner: String, storageRepo: String, filePath: String, rawBytes: ByteArray, message: String) {
        val store = repoPath(storageOwner, storageRepo)
        val meta = JSONObject(requestJson(pat, store).body)
        if (!meta.optBoolean("private")) {
            throw GitHubApiException(null, message = "Processing storage repository must be private.")
        }
        val encoded = Base64.getEncoder().encodeToString(rawBytes)
        val payload = JSONObject().put("message", message).put("content", encoded)
        val fullPath = "$store/contents/$filePath"
        val created = exec(pat, reqBuilder(pat, fullPath).put(payload.toString().toRequestBody(jsonType)).build())
        if (created.code in 200..299) return
        if (created.code == 409 || created.code == 422) {
            val existing = exec(pat, reqBuilder(pat, fullPath).get().build())
            if (existing.code == 200) {
                val old = JSONObject(existing.body).optString("content").filterNot { it.isWhitespace() }
                if (old == encoded) return
                throw GitHubApiException(created.code, message = "Job identifier has already been used for different inputs.")
            }
        }
        throw processingError(created.code)
    }

    /** Upload a local `.torrent` file into private storage at `jobs/<jobId>/t<index>.torrent`. */
    fun stageTorrentFile(pat: String, storageOwner: String, storageRepo: String, jobId: String, index: Int, bytes: ByteArray): String {
        val id = validateJobId(jobId)
        require(index in 0..ActionsDefaults.MAX_SOURCES) { "Invalid torrent index" }
        require(bytes.isNotEmpty() && bytes.size <= ActionsDefaults.MAX_TORRENT_BYTES) { "Torrent file must be 1 byte to 5 MiB." }
        val relPath = "jobs/$id/t$index.torrent"
        putPrivateFileIdempotent(pat, storageOwner, storageRepo, relPath, bytes, "Stage torrent for job $id")
        return relPath
    }

    /** Stage an immutable job manifest in private storage. Exact retry is idempotent. */
    fun stageProcessingJob(pat: String, storageOwner: String, storageRepo: String, jobId: String, job: JSONObject) {
        val id = validateJobId(jobId)
        putPrivateFileIdempotent(
            pat,
            storageOwner,
            storageRepo,
            "jobs/$id.json",
            job.toString().toByteArray(Charsets.UTF_8),
            "Stage processing job $id",
        )
    }

    /** Dispatch the public workflow with opaque `job_id` ONLY — never any source, filename, or token. */
    fun dispatchProcessingJob(pat: String, owner: String, repo: String, jobId: String, generation: Int? = null): Long? {
        val path = repoPath(owner, repo)
        val id = validateJobId(jobId)
        val branch = JSONObject(requestJson(pat, path).body).getString("default_branch")
        val inputs = JSONObject().put("job_id", id)
        if (generation != null && generation > 0) inputs.put("generation", generation.toString())
        val payload = JSONObject()
            .put("ref", branch)
            .put("inputs", inputs)
            .put("return_run_details", true)
        val dispatched = requestJson(pat, "$path/actions/workflows/${ActionsDefaults.WORKFLOW_FILE}/dispatches", payload)
        return if (dispatched.body.isBlank()) null else runCatching {
            JSONObject(dispatched.body).optLong("workflow_run_id").takeIf { it > 0L }
        }.getOrNull()
    }

    /** Resolve the newest run matching exact display title `msd-<jobId>` (handles retries/continuations). */
    fun findProcessingRun(pat: String, owner: String, repo: String, jobId: String): Long? {
        val id = validateJobId(jobId)
        return listProcessingRuns(pat, owner, repo, perPage = 50)
            .filter { it.optString("display_title") == "msd-$id" }
            .maxByOrNull { it.optLong("id", 0L) }
            ?.optLong("id", 0L)
            ?.takeIf { it > 0L }
    }

    fun listProcessingRuns(pat: String, owner: String, repo: String, perPage: Int = 40): List<JSONObject> {
        val path = repoPath(owner, repo)
        val count = perPage.coerceIn(1, 100)
        val arr = JSONObject(requestJson(pat, "$path/actions/workflows/${ActionsDefaults.WORKFLOW_FILE}/runs?event=workflow_dispatch&per_page=$count").body)
            .optJSONArray("workflow_runs") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    fun getProcessingRun(pat: String, owner: String, repo: String, runId: Long): JSONObject {
        require(runId > 0L)
        return JSONObject(requestJson(pat, "${repoPath(owner, repo)}/actions/runs/$runId").body)
    }

    fun cancelWorkflowRun(pat: String, owner: String, repo: String, runId: Long): Boolean {
        require(runId > 0L)
        val reply = exec(pat, reqBuilder(pat, "${repoPath(owner, repo)}/actions/runs/$runId/cancel").post("".toRequestBody(jsonType)).build())
        return reply.code == 202 || reply.code in 200..299
    }

    fun retryProcessingRun(pat: String, owner: String, repo: String, runId: Long) {
        require(runId > 0L)
        requestJson(pat, "${repoPath(owner, repo)}/actions/runs/$runId/rerun", JSONObject())
    }

    fun readProcessingRelease(pat: String, storageOwner: String, storageRepo: String, jobId: String): JSONObject? {
        val path = repoPath(storageOwner, storageRepo)
        val id = validateJobId(jobId)
        val reply = exec(pat, reqBuilder(pat, "$path/releases/tags/job-$id").get().build())
        if (reply.code == 404) return null
        if (reply.code !in 200..299) throw processingError(reply.code)
        return JSONObject(reply.body)
    }

    fun listProcessingReleases(pat: String, storageOwner: String, storageRepo: String, perPage: Int = 40): List<JSONObject> {
        val path = repoPath(storageOwner, storageRepo)
        val count = perPage.coerceIn(1, 100)
        val reply = exec(pat, reqBuilder(pat, "$path/releases?per_page=$count").get().build())
        if (reply.code == 404) return emptyList()
        if (reply.code !in 200..299) throw processingError(reply.code)
        val arr = JSONArray(reply.body)
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .filter { it.optString("tag_name").startsWith("job-") }
    }

    data class DeleteVerificationResult(
        val deleted: Boolean,
        val releaseGone: Boolean,
        val tagGone: Boolean,
        val filesGone: Boolean,
        val error: String? = null,
    )

    fun readProcessingState(pat: String, storageOwner: String, storageRepo: String, jobId: String): JSONObject? {
        val path = repoPath(storageOwner, storageRepo)
        val id = validateJobId(jobId)
        for (relPath in listOf("state/$id.json", "state/$id.prev.json")) {
            val reply = exec(pat, reqBuilder(pat, "$path/contents/$relPath").get().build())
            if (reply.code == 404) continue
            if (reply.code !in 200..299) throw processingError(reply.code)
            val parsed = runCatching {
                val content = JSONObject(reply.body).optString("content").filterNot { it.isWhitespace() }
                JSONObject(String(Base64.getDecoder().decode(content), Charsets.UTF_8))
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun deleteRepoFileIfPresent(pat: String, repoPath: String, filePath: String) {
        val getReply = exec(pat, reqBuilder(pat, "$repoPath/contents/$filePath").get().build())
        if (getReply.code == 404) return
        if (getReply.code !in 200..299) throw processingError(getReply.code)
        val arr = runCatching { JSONArray(getReply.body) }.getOrNull()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val ep = entry.optString("path")
                val sha = entry.optString("sha")
                if (ep.isNotBlank() && sha.isNotBlank()) {
                    val body = JSONObject().put("message", "Cleanup $ep").put("sha", sha)
                    val del = exec(pat, reqBuilder(pat, "$repoPath/contents/$ep").delete(body.toString().toRequestBody(jsonType)).build())
                    if (del.code !in 200..299 && del.code != 404) throw processingError(del.code)
                }
            }
            return
        }
        val sha = JSONObject(getReply.body).optString("sha").takeIf { it.isNotBlank() } ?: return
        val body = JSONObject().put("message", "Cleanup $filePath").put("sha", sha)
        val del = exec(pat, reqBuilder(pat, "$repoPath/contents/$filePath").delete(body.toString().toRequestBody(jsonType)).build())
        if (del.code !in 200..299 && del.code != 404) throw processingError(del.code)
    }

    fun deleteProcessingReleaseChecked(
        pat: String,
        storageOwner: String,
        storageRepo: String,
        jobId: String,
        expectedReleaseId: Long?,
        knownJobIds: Set<String>,
        requireUuidTag: Boolean = true,
    ): DeleteVerificationResult {
        val path = repoPath(storageOwner, storageRepo)
        val id = validateJobId(jobId)
        val expectedTag = "job-$id"
        if (id !in knownJobIds) {
            return DeleteVerificationResult(false, releaseGone = false, tagGone = false, filesGone = false, error = "Refused: job is not in app records.")
        }
        if (requireUuidTag && !ActionsDefaults.UUID_TAG_REGEX.matches(expectedTag)) {
            return DeleteVerificationResult(false, releaseGone = false, tagGone = false, filesGone = false, error = "Refused: tag does not match job-<uuid>.")
        }
        if (expectedReleaseId != null && expectedReleaseId > 0L) {
            val relReply = exec(pat, reqBuilder(pat, "$path/releases/$expectedReleaseId").get().build())
            if (relReply.code == 200) {
                val rel = JSONObject(relReply.body)
                if (rel.optLong("id", -1L) != expectedReleaseId || rel.optString("tag_name") != expectedTag) {
                    return DeleteVerificationResult(false, releaseGone = false, tagGone = false, filesGone = false, error = "Refused: release ID or tag ownership mismatch.")
                }
                val delRel = exec(pat, reqBuilder(pat, "$path/releases/$expectedReleaseId").delete().build())
                if (delRel.code !in 200..299 && delRel.code != 404) {
                    return DeleteVerificationResult(false, releaseGone = false, tagGone = false, filesGone = false, error = "Failed to delete release (HTTP ${delRel.code}).")
                }
            } else if (relReply.code != 404) {
                return DeleteVerificationResult(false, releaseGone = false, tagGone = false, filesGone = false, error = "Failed to verify release (HTTP ${relReply.code}).")
            }
        }
        val delTag = exec(pat, reqBuilder(pat, "$path/git/refs/tags/$expectedTag").delete().build())
        if (delTag.code !in 200..299 && delTag.code != 404 && delTag.code != 422) {
            return DeleteVerificationResult(false, releaseGone = false, tagGone = false, filesGone = false, error = "Failed to delete tag (HTTP ${delTag.code}).")
        }
        runCatching {
            deleteRepoFileIfPresent(pat, path, "jobs/$id")
            deleteRepoFileIfPresent(pat, path, "jobs/$id.json")
            deleteRepoFileIfPresent(pat, path, "state/$id.json")
            deleteRepoFileIfPresent(pat, path, "state/$id.prev.json")
        }.onFailure { e ->
            return DeleteVerificationResult(false, releaseGone = false, tagGone = false, filesGone = false, error = e.message ?: "Failed to delete job files.")
        }
        val relCheck = exec(pat, reqBuilder(pat, "$path/releases/tags/$expectedTag").get().build()).code == 404
        val tagCheck = exec(pat, reqBuilder(pat, "$path/git/refs/tags/$expectedTag").get().build()).code == 404
        val jobCheck = exec(pat, reqBuilder(pat, "$path/contents/jobs/$id.json").get().build()).code == 404
        val stateCheck = exec(pat, reqBuilder(pat, "$path/contents/state/$id.json").get().build()).code == 404
        val filesGone = jobCheck && stateCheck
        val ok = relCheck && tagCheck && filesGone
        return DeleteVerificationResult(
            deleted = ok,
            releaseGone = relCheck,
            tagGone = tagCheck,
            filesGone = filesGone,
            error = if (ok) null else "Re-query failed: releaseGone=$relCheck tagGone=$tagCheck filesGone=$filesGone",
        )
    }

    fun deleteProcessingRelease(pat: String, storageOwner: String, storageRepo: String, jobId: String, releaseId: Long) {
        val res = deleteProcessingReleaseChecked(
            pat, storageOwner, storageRepo, jobId,
            expectedReleaseId = releaseId.takeIf { it > 0L },
            knownJobIds = setOf(jobId),
            requireUuidTag = false,
        )
        if (!res.deleted) throw GitHubApiException(null, message = res.error ?: "Delete verification failed")
    }

    /**
     * Stream a private release asset with authentication on the API call only;
     * NEVER forwards the PAT on the 302 redirect. Verifies exact size and SHA-256 digest when present.
     */
    fun downloadProcessingAsset(
        pat: String,
        owner: String,
        repo: String,
        assetId: Long,
        size: Long,
        digest: String?,
        target: OutputStream,
        onProgress: ((downloaded: Long, total: Long, speedBps: Long) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null,
    ) {
        require(assetId > 0L && size in 0L until 2_147_483_648L)
        val path = "${repoPath(owner, repo)}/releases/assets/$assetId"
        val sha = MessageDigest.getInstance("SHA-256")
        val verify = digest?.takeIf { sha256DigestRegex.matches(it) }

        fun copy(response: okhttp3.Response) {
            if (response.code != 200) throw processingError(response.code)
            val body = response.body ?: throw IOException("Empty release asset")
            var count = 0L
            val startedNs = System.nanoTime()
            var lastEmitNs = 0L
            body.byteStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (isCancelled?.invoke() == true) throw IOException("Download cancelled")
                    val n = input.read(buffer)
                    if (n < 0) break
                    count += n
                    if (count > size) throw IOException("Release asset exceeds expected size")
                    sha.update(buffer, 0, n)
                    target.write(buffer, 0, n)
                    if (onProgress != null) {
                        val now = System.nanoTime()
                        if (now - lastEmitNs >= 250_000_000L || count == size) {
                            val elapsedSec = ((now - startedNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
                            onProgress(count, size, (count / elapsedSec).toLong())
                            lastEmitNs = now
                        }
                    }
                }
            }
            if (count != size) throw IOException("Incomplete release asset")
            val actual = "sha256:" + sha.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (verify != null && !actual.equals(verify, ignoreCase = true)) {
                throw IOException("Release asset checksum mismatch")
            }
        }

        val location = noRedirectHttp.newCall(
            reqBuilder(pat, path).header("Accept", "application/octet-stream").get().build(),
        ).execute().use { response ->
            if (response.code == 200) {
                copy(response)
                return
            }
            if (response.code != 302) throw processingError(response.code)
            response.header("Location") ?: throw IOException("Missing release asset location")
        }

        val url = location.toHttpUrl()
        val host = url.host
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            !(host == "githubusercontent.com" || host.endsWith(".githubusercontent.com") || host == "github-production-release-asset-2e65be.s3.amazonaws.com")
        ) {
            throw IOException("Unexpected release asset host")
        }
        noRedirectHttp.newCall(Request.Builder().url(url).get().build()).execute().use(::copy)
    }

    /** Stream a public HTTP(S) URL directly to [target] without any GitHub PAT (Download-only mode). */
    fun downloadPublicDirect(
        url: String,
        target: OutputStream,
        onProgress: ((downloaded: Long, total: Long, speedBps: Long) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null,
    ): Long {
        val parsed = url.toHttpUrl()
        if (parsed.scheme != "http" && parsed.scheme != "https") throw IOException("Unsupported URL scheme")
        val req = Request.Builder().url(parsed).header("User-Agent", "MotionSalt-Downscaler-Android/2.0").get().build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code}")
            val body = res.body ?: throw IOException("Empty response")
            val total = body.contentLength().coerceAtLeast(0L)
            var count = 0L
            val startedNs = System.nanoTime()
            var lastEmitNs = 0L
            body.byteStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (isCancelled?.invoke() == true) throw IOException("Download cancelled")
                    val n = input.read(buffer)
                    if (n < 0) break
                    count += n
                    target.write(buffer, 0, n)
                    if (onProgress != null) {
                        val now = System.nanoTime()
                        if (now - lastEmitNs >= 250_000_000L) {
                            val elapsedSec = ((now - startedNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
                            onProgress(count, total, (count / elapsedSec).toLong())
                            lastEmitNs = now
                        }
                    }
                }
            }
            onProgress?.invoke(count, if (total > 0L) total else count, 0L)
            return count
        }
    }

    /** Fetch a public `.torrent` URL (without any PAT) so the app can parse and select files locally. */
    fun fetchPublicBytes(url: String, maxBytes: Int = ActionsDefaults.MAX_TORRENT_BYTES): ByteArray {
        val req = Request.Builder().url(url).header("User-Agent", "MotionSalt-Downscaler-Android/2.0").get().build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code}")
            val body = res.body ?: throw IOException("Empty response")
            val out = java.io.ByteArrayOutputStream()
            body.byteStream().use { input ->
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw IOException("Torrent file exceeds ${maxBytes / (1024 * 1024)} MiB limit")
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        }
    }

    companion object {
        fun parseIsoInstantMs(iso: String?): Long? =
            iso?.takeIf { it.isNotBlank() }?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
    }
}
