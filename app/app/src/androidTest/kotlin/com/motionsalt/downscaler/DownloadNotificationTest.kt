package com.motionsalt.downscaler

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.motionsalt.core.dl.DlState
import com.motionsalt.downscaler.dl.DownloadService
import com.motionsalt.downscaler.dl.Downloads
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import kotlin.concurrent.thread
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/** Tiny slow range server so there is time to pause, drop and kill a transfer. */
private class RangeServer(private val data: ByteArray) {
    private val socket = ServerSocket(0)
    @Volatile var status = 0
    /** When true every new connection is closed at once, like a dead network. */
    @Volatile var down = false
    private val open = java.util.concurrent.CopyOnWriteArrayList<Socket>()
    val url get() = "http://127.0.0.1:${socket.localPort}/f.bin"

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val c = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { serve(c) }; runCatching { c.close() } }
            }
        }
    }

    fun drop() { down = true; open.forEach { runCatching { it.close() } }; open.clear() }
    fun close() { drop(); socket.close() }

    private fun serve(c: Socket) {
        if (down) return
        open.add(c)
        val input = c.getInputStream().bufferedReader()
        var range: String? = null
        while (true) {
            val line = input.readLine() ?: return
            if (line.isEmpty()) break
            if (line.startsWith("Range:", true)) range = line.substringAfter("bytes=").trim()
        }
        val out = c.getOutputStream()
        if (status != 0) {
            out.write("HTTP/1.1 $status No\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush(); return
        }
        val from = range?.substringBefore('-')?.toInt() ?: 0
        val to = range?.substringAfter('-')?.toIntOrNull() ?: (data.size - 1)
        val head = (if (range != null) "HTTP/1.1 206 Partial\r\nContent-Range: bytes $from-$to/${data.size}\r\n" else "HTTP/1.1 200 OK\r\n") +
            "Content-Length: ${to - from + 1}\r\nETag: \"t1\"\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray())
        var p = from
        while (p <= to && !down) {
            val n = minOf(32 * 1024, to - p + 1)
            out.write(data, p, n); out.flush(); p += n
            Thread.sleep(60)
        }
    }
}

@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class DownloadNotificationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val data = Random(7).nextBytes(12 * 1024 * 1024)
    private val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private lateinit var server: RangeServer

    @Before fun setUp() {
        server = RangeServer(data)
        Downloads.store(context).all().forEach { Downloads.store(context).remove(it.id) }
        manager.cancelAll()
    }

    @After fun tearDown() { server.close() }

    private fun grant() {
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun start(name: String): String {
        // The service may only be started from the foreground, so bring the activity up first.
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(1500)
        val r = Downloads.newRecord("batch-$name", name, name, null, server.url, data.size.toLong(), sha)
        Downloads.enqueue(context, listOf(r))
        return r.id
    }

    private fun record(id: String) = Downloads.store(context).get(id)!!

    private fun waitFor(what: String, timeoutMs: Long = 60_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (check()) return; Thread.sleep(100) }
        fail("Timed out waiting for $what. Records: ${Downloads.store(context).all()} Notifications: ${titles()}")
    }

    private fun titles() = manager.activeNotifications.map { it.notification.extras.getString(Notification.EXTRA_TITLE).orEmpty() }
    private fun posted(prefix: String) = manager.activeNotifications.firstOrNull {
        it.notification.extras.getString(Notification.EXTRA_TITLE).orEmpty().startsWith(prefix)
    }?.notification
    private fun actions(n: Notification) = n.actions.orEmpty().map { it.title.toString() }

    private fun assertIdentical(id: String) {
        val uri = Uri.parse(record(id).dest)
        // Finished files are moved into the dedicated MediaStore folder, so the record holds a content:// URI.
        val bytes = if (uri.scheme == "file") File(uri.path!!).readBytes()
        else instrumentation.targetContext.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        assertArrayEquals(data, bytes)
    }

    private fun shot(name: String) {
        val device = UiDevice.getInstance(instrumentation)
        device.openNotification()
        Thread.sleep(800)
        val pfd = instrumentation.uiAutomation.executeShellCommand("screencap -p /sdcard/Download/msd-$name.png")
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        device.pressBack()
    }

    @Test fun a_permissionDeniedStillDownloads() {
        if (Build.VERSION.SDK_INT >= 33) assertFalse(manager.areNotificationsEnabled())
        val id = start("denied.bin")
        waitFor("completion") { record(id).state == DlState.COMPLETE }
        assertIdentical(id)
    }

    @Test fun b_progressThenCompletion() {
        grant()
        assertTrue(manager.areNotificationsEnabled())
        val id = start("progress.bin")
        waitFor("progress notification") { posted("Downloading") != null }
        val p = posted("Downloading")!!
        assertEquals("downloads", p.channelId)
        assertEquals(listOf("Pause", "Cancel"), actions(p))
        assertEquals(Notification.VISIBILITY_PRIVATE, p.visibility)
        assertFalse(p.publicVersion!!.extras.toString().contains("progress.bin"))
        shot("progress")
        waitFor("completion notification") { posted("Download complete") != null }
        val done = posted("Download complete")!!
        assertEquals("session_events", done.channelId)
        assertEquals(listOf("Open"), actions(done))
        assertNotNull(done.contentIntent)
        assertIdentical(id)
        shot("complete")
    }

    @Test fun c_pauseAndResumeFromNotificationActions() {
        grant()
        val id = start("pause.bin")
        waitFor("some bytes") { record(id).doneBytes > 1_000_000 && posted("Downloading") != null }
        posted("Downloading")!!.actions.first { it.title == "Pause" }.actionIntent.send()
        waitFor("paused notification") { record(id).state == DlState.PAUSED && posted("Paused") != null }
        shot("paused")
        posted("Paused")!!.actions.first { it.title == "Resume" }.actionIntent.send()
        waitFor("completion") { record(id).state == DlState.COMPLETE }
        assertIdentical(id)
    }

    @Test fun d_networkLossThenRecovery() {
        grant()
        val id = start("network.bin")
        waitFor("some bytes") { record(id).doneBytes > 1_000_000 }
        server.drop()
        waitFor("honest offline state") { posted("Waiting for network") != null || posted("Reconnecting") != null }
        shot("offline")
        server.down = false
        waitFor("completion") { record(id).state == DlState.COMPLETE }
        assertIdentical(id)
    }

    @Test fun e_serviceStoppedThenRestored() {
        grant()
        val id = start("restart.bin")
        waitFor("some bytes") { record(id).doneBytes > 1_000_000 }
        context.stopService(Intent(context, DownloadService::class.java))
        Thread.sleep(1500)
        assertNotEquals(DlState.COMPLETE, record(id).state)
        DownloadService.send(context, DownloadService.ACTION_RUN)
        waitFor("completion after restart") { record(id).state == DlState.COMPLETE }
        assertIdentical(id)
    }

    @Test fun f_failureOffersRetry() {
        grant()
        server.status = 400
        val id = start("fail.bin")
        waitFor("failure notification") { posted("Download failed") != null }
        val n = posted("Download failed")!!
        assertEquals(listOf("Retry"), actions(n))
        shot("failed")
        server.status = 0
        n.actions.first().actionIntent.send()
        waitFor("completion after retry") { record(id).state == DlState.COMPLETE }
        assertIdentical(id)
    }

    @Test fun g_cancelRemovesProgressAndPartialFile() {
        grant()
        val id = start("cancel.bin")
        waitFor("some bytes") { record(id).doneBytes > 1_000_000 && posted("Downloading") != null }
        val dest = Uri.parse(record(id).dest).path!!
        posted("Downloading")!!.actions.first { it.title == "Cancel" }.actionIntent.send()
        waitFor("cancel notification") { posted("Download cancelled") != null }
        waitFor("progress removed") { posted("Downloading") == null }
        assertFalse(File(dest).exists())
    }

    @Test fun h_keepsDownloadingWithAppInBackground() {
        grant()
        val id = start("background.bin")
        waitFor("some bytes") { record(id).doneBytes > 500_000 }
        UiDevice.getInstance(instrumentation).pressHome()
        val before = record(id).doneBytes
        waitFor("progress in background") { record(id).doneBytes > before + 1_000_000 }
        assertNotNull(posted("Downloading"))
        waitFor("completion") { record(id).state == DlState.COMPLETE }
        assertIdentical(id)
    }

    @Test fun i_channelsAreSeparateAndQuietForProgress() {
        DownloadService.ensureChannels(context)
        val importance = manager.notificationChannels.associate { it.id to it.importance }
        assertEquals(NotificationManager.IMPORTANCE_LOW, importance["downloads"])
        assertEquals(NotificationManager.IMPORTANCE_LOW, importance["session_progress"])
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, importance["session_events"])
    }

    @Test fun j_batchGetsOneSummary() {
        grant()
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(1500)
        val records = listOf("one.bin", "two.bin").map {
            Downloads.newRecord("batch-two", it, it, null, server.url, data.size.toLong(), sha)
        }
        Downloads.enqueue(context, records)
        waitFor("summary") { posted("2 of 2 downloaded") != null }
        records.forEach { assertIdentical(it.id) }
        shot("batch")
    }
}
