package com.motionsalt.downscaler

import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Looper
import com.motionsalt.core.ActionsConnection
import com.motionsalt.core.BulkDeleteReport
import com.motionsalt.core.DownloadItem
import com.motionsalt.core.DownloadItemState
import com.motionsalt.core.GitHubClient
import com.motionsalt.core.JobRecord
import com.motionsalt.core.KeyProvider
import com.motionsalt.core.SecureCredentialStore
import com.motionsalt.core.StoreSecretState
import com.motionsalt.core.dl.DownloadMetadata
import com.motionsalt.core.dl.DownloadMetadataStore
import com.motionsalt.core.dl.DownloadSourceKind
import com.motionsalt.core.dl.DownloadStatus
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.data.AppPrefs
import com.motionsalt.downscaler.dl.DownloadNotifications
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BulkProjectDeleteTest {

    private class InMemoryAesKeyProvider : KeyProvider {
        private var key: SecretKey? = null
        override fun getOrCreateKey(): SecretKey {
            key?.let { return it }
            val gen = KeyGenerator.getInstance("AES")
            gen.init(256)
            return gen.generateKey().also { key = it }
        }
        override fun deleteKey() { key = null }
    }

    private lateinit var ctx: Context
    private lateinit var keyProvider: KeyProvider

    @Before
    fun setup() {
        ctx = RuntimeEnvironment.getApplication()
        ActionsRepository.simulateProcessKillForTest()
        ctx.getSharedPreferences("msd_prefs_v2", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("msd_secure_creds", Context.MODE_PRIVATE).edit().clear().commit()
        File(ctx.filesDir, "dl_store").deleteRecursively()
        File(ctx.filesDir, "downloads").deleteRecursively()
        ctx.getExternalFilesDir(null)?.let { File(it, "downloads").deleteRecursively() }
        keyProvider = InMemoryAesKeyProvider()
    }

    @After
    fun teardown() {
        ActionsRepository.simulateProcessKillForTest()
    }

    private fun awaitMainLatch(latch: CountDownLatch, timeoutMs: Long = 10_000L): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (latch.count > 0 && System.currentTimeMillis() < end) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        return latch.count == 0L
    }

    @Test
    fun `bulk delete removes remote projects, cancels active downloads and notifications, respects phone video toggle, and supports partial-failure retry`() {
        val jobA = "11111111-1111-4111-8111-111111111111"
        val jobB = "22222222-2222-4222-8222-222222222222"
        val jobC = "33333333-3333-4333-8333-333333333333"
        val jobD = "44444444-4444-4444-8444-444444444444"

        val releaseByJob = mapOf(
            jobA to 1001L,
            jobB to 1002L,
            jobC to 1003L,
            jobD to 1004L,
        )
        val jobByRelease = releaseByJob.entries.associate { (k, v) -> v to k }
        val deletedJobs = ConcurrentHashMap.newKeySet<String>()
        val failJobC = AtomicBoolean(true)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: "/"
                val method = request.method ?: "GET"

                if (method == "GET" && path.endsWith("/releases?per_page=100")) {
                    val arr = JSONArray()
                    for ((jid, rid) in releaseByJob) {
                        if (jid in deletedJobs) continue
                        arr.put(
                            JSONObject()
                                .put("id", rid)
                                .put("tag_name", "job-$jid")
                                .put("name", "Project $jid")
                                .put("body", "[]")
                                .put("assets", JSONArray()),
                        )
                    }
                    return MockResponse().setResponseCode(200).setBody(arr.toString())
                }

                val relIdMatch = Regex(".*/releases/(\\d+)$").find(path)
                if (relIdMatch != null) {
                    val rid = relIdMatch.groupValues[1].toLong()
                    val jid = jobByRelease[rid] ?: return MockResponse().setResponseCode(404)
                    if (jid in deletedJobs) return MockResponse().setResponseCode(404)
                    return if (method == "DELETE") {
                        if (jid == jobC && failJobC.get()) {
                            MockResponse().setResponseCode(500).setBody("""{"message":"Simulated transient failure"}""")
                        } else {
                            deletedJobs += jid
                            MockResponse().setResponseCode(204)
                        }
                    } else {
                        MockResponse().setResponseCode(200).setBody(
                            JSONObject().put("id", rid).put("tag_name", "job-$jid").toString(),
                        )
                    }
                }

                val relTagMatch = Regex(".*/releases/tags/job-([^/]+)$").find(path)
                if (relTagMatch != null) {
                    val jid = relTagMatch.groupValues[1]
                    return if (jid in deletedJobs || jid !in releaseByJob) {
                        MockResponse().setResponseCode(404)
                    } else {
                        val rid = releaseByJob[jid]!!
                        MockResponse().setResponseCode(200).setBody(
                            JSONObject().put("id", rid).put("tag_name", "job-$jid").toString(),
                        )
                    }
                }

                val refTagMatch = Regex(".*/git/refs/tags/job-([^/]+)$").find(path)
                if (refTagMatch != null) {
                    val jid = refTagMatch.groupValues[1]
                    return if (method == "DELETE") {
                        deletedJobs += jid
                        MockResponse().setResponseCode(204)
                    } else {
                        if (jid in deletedJobs || jid !in releaseByJob) MockResponse().setResponseCode(404)
                        else MockResponse().setResponseCode(200).setBody("""{"ref":"refs/tags/job-$jid"}""")
                    }
                }

                if (path.contains("/contents/jobs/") || path.contains("/contents/state/")) {
                    return MockResponse().setResponseCode(404)
                }

                if (path.contains("/actions/runs")) {
                    return MockResponse().setResponseCode(200).setBody("""{"workflow_runs":[]}""")
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val prefs = AppPrefs(ctx)
            prefs.connection = ActionsConnection(
                username = "motionssalt",
                processorOwner = "motionssalt",
                storageOwner = "motionssalt",
                storeSecretState = StoreSecretState.Configured,
            )
            SecureCredentialStore(
                ctx.getSharedPreferences("msd_secure_creds", Context.MODE_PRIVATE),
                keyProvider,
            ).savePat("github_pat_TEST_R8_12345")

            val jobs = listOf(
                JobRecord(jobId = jobA, releaseId = 1001L, createdAtMs = 400L, inputPreview = "Movie A.mkv", jobStage = "done"),
                JobRecord(jobId = jobB, releaseId = 1002L, createdAtMs = 300L, inputPreview = "Movie B.mkv", jobStage = "done"),
                JobRecord(jobId = jobC, releaseId = 1003L, createdAtMs = 200L, inputPreview = "Movie C.mkv", jobStage = "done"),
                JobRecord(jobId = jobD, releaseId = 1004L, createdAtMs = 100L, inputPreview = "Movie D.mkv", jobStage = "done"),
            )
            prefs.saveJobsCache(jobs)

            val partialDir = File(ctx.filesDir, "dl_partials").apply { mkdirs() }
            val partialA = File(partialDir, "a.part").apply { writeBytes(ByteArray(4096) { 7 }) }
            val partialD = File(partialDir, "d.part").apply { writeBytes(ByteArray(2048) { 9 }) }
            val store = DownloadMetadataStore(File(ctx.filesDir, "dl_store"))
            val dlAId = "$jobA:1"
            val dlADoneId = "$jobA:2"
            val dlBDoneId = "$jobB:3"
            val dlCDoneId = "$jobC:4"
            val dlDDoneId = "$jobD:5"
            val dlDActiveId = "$jobD:6"

            store.save(
                DownloadMetadata(
                    id = dlAId,
                    jobId = jobA,
                    sourceKind = DownloadSourceKind.GitHubReleaseAsset,
                    saveName = "Movie A part.mkv",
                    totalBytes = 10_000L,
                    bytesDownloaded = 4096L,
                    partialFilePath = partialA.absolutePath,
                    status = DownloadStatus.Paused,
                    queueOrder = 1L,
                ),
            )
            store.save(
                DownloadMetadata(
                    id = dlDActiveId,
                    jobId = jobD,
                    sourceKind = DownloadSourceKind.GitHubReleaseAsset,
                    saveName = "Movie D part.mkv",
                    totalBytes = 8_000L,
                    bytesDownloaded = 2048L,
                    partialFilePath = partialD.absolutePath,
                    status = DownloadStatus.Paused,
                    queueOrder = 2L,
                ),
            )

            val savedDir = File(ctx.filesDir, "downloads").apply { mkdirs() }
            val fileA = File(savedDir, "Movie A.mkv").apply { writeText("video-A") }
            val fileB = File(savedDir, "Movie B.mkv").apply { writeText("video-B") }
            val fileC = File(savedDir, "Movie C.mkv").apply { writeText("video-C") }
            val fileD = File(savedDir, "Movie D.mkv").apply { writeText("video-D") }

            prefs.saveDownloadsCache(
                listOf(
                    DownloadItem(id = dlAId, jobId = jobA, assetId = 1L, assetName = "a1.mkv", saveName = "Movie A part.mkv", sizeBytes = 10_000L, state = DownloadItemState.Paused, downloadedBytes = 4096L, queueOrder = 1L),
                    DownloadItem(id = dlADoneId, jobId = jobA, assetId = 2L, assetName = "a2.mkv", saveName = "Movie A.mkv", sizeBytes = 7L, state = DownloadItemState.Done, downloadedBytes = 7L, savedUri = Uri.fromFile(fileA).toString()),
                    DownloadItem(id = dlBDoneId, jobId = jobB, assetId = 3L, assetName = "b1.mkv", saveName = "Movie B.mkv", sizeBytes = 7L, state = DownloadItemState.Done, downloadedBytes = 7L, savedUri = Uri.fromFile(fileB).toString()),
                    DownloadItem(id = dlCDoneId, jobId = jobC, assetId = 4L, assetName = "c1.mkv", saveName = "Movie C.mkv", sizeBytes = 7L, state = DownloadItemState.Done, downloadedBytes = 7L, savedUri = Uri.fromFile(fileC).toString()),
                    DownloadItem(id = dlDDoneId, jobId = jobD, assetId = 5L, assetName = "d1.mkv", saveName = "Movie D.mkv", sizeBytes = 7L, state = DownloadItemState.Done, downloadedBytes = 7L, savedUri = Uri.fromFile(fileD).toString()),
                    DownloadItem(id = dlDActiveId, jobId = jobD, assetId = 6L, assetName = "d2.mkv", saveName = "Movie D part.mkv", sizeBytes = 8_000L, state = DownloadItemState.Paused, downloadedBytes = 2048L, queueOrder = 2L),
                ),
            )

            ActionsRepository.init(ctx, GitHubClient(baseUrl = server.url("/").toString()), keyProvider)

            val nm = ctx.getSystemService(NotificationManager::class.java)
            DownloadNotifications.ensureChannels(ctx)
            nm.notify(
                DownloadNotifications.NOTIF_ID_PROGRESS,
                DownloadNotifications.buildProgress(ctx, ActionsRepository.state.value.downloads)!!,
            )
            nm.notify(
                DownloadNotifications.idFor("done", dlADoneId),
                DownloadNotifications.placeholder(ctx),
            )
            assertTrue(nm.activeNotifications.any { it.id == DownloadNotifications.NOTIF_ID_PROGRESS })
            assertTrue(nm.activeNotifications.any { it.id == DownloadNotifications.idFor("done", dlADoneId) })

            // 1. Delete [jobA, jobB] with deletePhoneVideos = false (default)
            val latch1 = CountDownLatch(1)
            var report1: BulkDeleteReport? = null
            ActionsRepository.deleteProjects(listOf(jobA, jobB), deletePhoneVideos = false) { r ->
                report1 = r
                latch1.countDown()
            }
            assertTrue(awaitMainLatch(latch1))
            assertNotNull(report1)
            assertFalse(report1!!.hasFailures)
            assertEquals(listOf(jobA, jobB), report1!!.succeededIds)

            val remainingAfter1 = ActionsRepository.state.value.jobs.map { it.jobId }.toSet()
            assertEquals(setOf(jobC, jobD), remainingAfter1)
            assertFalse("Partial file for jobA must be deleted", partialA.exists())
            assertNull(store.load(dlAId))
            assertFalse(ActionsRepository.state.value.downloads.any { it.id == dlAId })
            assertFalse(
                "Done notification for deleted jobA must be cleared",
                nm.activeNotifications.any { it.id == DownloadNotifications.idFor("done", dlADoneId) },
            )
            assertTrue("Phone video A must be kept when toggle is off", fileA.exists())
            assertTrue("Phone video B must be kept when toggle is off", fileB.exists())

            // 2. Delete [jobC, jobD] with deletePhoneVideos = true while jobC fails HTTP 500
            val latch2 = CountDownLatch(1)
            var report2: BulkDeleteReport? = null
            ActionsRepository.deleteProjects(listOf(jobC, jobD), deletePhoneVideos = true) { r ->
                report2 = r
                latch2.countDown()
            }
            assertTrue(awaitMainLatch(latch2))
            assertNotNull(report2)
            assertTrue("Report must capture partial failure on jobC", report2!!.hasFailures)
            assertEquals(listOf(jobD), report2!!.succeededIds)
            assertEquals(listOf(jobC), report2!!.failedIds)

            assertEquals(listOf(jobC), ActionsRepository.state.value.jobs.map { it.jobId })
            assertFalse("Partial file for jobD must be deleted", partialD.exists())
            assertFalse("Phone video D must be deleted when toggle is on", fileD.exists())
            assertFalse(
                "Progress notification must clear once no live downloads remain",
                nm.activeNotifications.any { it.id == DownloadNotifications.NOTIF_ID_PROGRESS },
            )
            val remainingC = ActionsRepository.state.value.jobs.first { it.jobId == jobC }
            assertFalse(remainingC.deleteError.isNullOrBlank())
            assertNotNull(ActionsRepository.state.value.bulkDeleteReport)
            assertTrue("Phone video C must remain until C deletion succeeds", fileC.exists())

            // 3. Retry failed [jobC] now that server succeeds
            failJobC.set(false)
            val latch3 = CountDownLatch(1)
            var report3: BulkDeleteReport? = null
            ActionsRepository.deleteProjects(report2!!.failedIds, deletePhoneVideos = report2!!.deletePhoneVideos) { r ->
                report3 = r
                latch3.countDown()
            }
            assertTrue(awaitMainLatch(latch3))
            assertFalse(report3!!.hasFailures)
            assertEquals(listOf(jobC), report3!!.succeededIds)
            assertTrue(ActionsRepository.state.value.jobs.isEmpty())
            assertNull(ActionsRepository.state.value.bulkDeleteReport)
            assertFalse("Phone video C must be deleted on retry", fileC.exists())
        } finally {
            server.shutdown()
        }
    }
}
