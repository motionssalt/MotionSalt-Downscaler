package com.motionsalt.downscaler

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.motionsalt.core.Alert
import com.motionsalt.core.AlertTarget
import com.motionsalt.core.NotifAction
import com.motionsalt.core.NotifChannel
import com.motionsalt.core.NotifKind
import com.motionsalt.core.NotificationModel
import com.motionsalt.downscaler.colab.ColabHostManager
import com.motionsalt.downscaler.data.Phase
import com.motionsalt.downscaler.data.SessionRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class SessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var manager: NotificationManager
    private var wake: PowerManager.WakeLock? = null
    private var foreground = false
    private var lastRender = 0L
    private var render: Job? = null
    private var lastAlertScan = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        manager = getSystemService(NotificationManager::class.java)
        ensureChannels(this)
        SessionRepository.init(application)
        ColabHostManager.init(application)
        sync(SessionRepository.snapshot())

        scope.launch {
            SessionRepository.state.collectLatest { st ->
                val host = ColabHostManager.state.value
                val alive = st.phase == Phase.Connected || st.phase == Phase.Connecting || host.isSessionActive
                if (!alive) {
                    shutDown()
                    return@collectLatest
                }
                val active = (st.activeJob?.active == true) || st.packaging != null || st.health?.setupState == "running" || host.isSessionActive
                wakeIf(active)
                val now = System.currentTimeMillis()
                if (now - lastAlertScan >= 1000L) {
                    lastAlertScan = now
                    SessionRepository.pendingAlerts().forEach { postAlert(it) }
                }
                schedule()
            }
        }
        scope.launch {
            ColabHostManager.state.collectLatest { host ->
                val st = SessionRepository.state.value
                val alive = st.phase == Phase.Connected || st.phase == Phase.Connecting || host.isSessionActive
                if (!alive) {
                    shutDown()
                    return@collectLatest
                }
                schedule()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> SessionRepository.cancelActiveJob()
            ACTION_TOGGLE -> SessionRepository.toggleTorrent()
            ACTION_DISCONNECT -> SessionRepository.leaveSessionRunning()
            ACTION_STOP_COLAB -> SessionRepository.stopEverything()
            ACTION_REPOST -> sync(SessionRepository.snapshot())
            else -> sync(SessionRepository.snapshot())
        }
        return START_STICKY
    }

    private fun schedule() {
        val elapsed = System.currentTimeMillis() - lastRender
        if (elapsed >= 900L) {
            render?.cancel()
            sync(SessionRepository.snapshot())
        } else if (render?.isActive != true) {
            render = scope.launch {
                delay(900L - elapsed)
                sync(SessionRepository.snapshot())
            }
        }
    }

    private fun sync(snap: com.motionsalt.core.SessionSnapshot) {
        lastRender = System.currentTimeMillis()
        val host = ColabHostManager.state.value
        val withHost = snap.copy(colabHostAccountNickname = if (host.isSessionActive) host.activeAccount?.nickname else null)
        val model = NotificationModel.from(withHost)
        val notif = build(model)
        if (!foreground) {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(ID, notif)
            }
            foreground = true
        } else {
            manager.notify(ID, notif)
        }
    }

    private fun postAlert(alert: Alert) {
        val b = Notification.Builder(this, NotifChannel.Alert.id)
            .setSmallIcon(R.drawable.ic_stat_brand)
            .setColor(ACCENT)
            .setContentTitle(alert.title)
            .setContentText(alert.body)
            .setStyle(Notification.BigTextStyle().bigText(alert.body))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(targetIntent(alert.target, alertNotifId(alert.id)))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(Notification.Builder(this, NotifChannel.Alert.id).setSmallIcon(R.drawable.ic_stat_brand).setContentTitle(alert.title).build())
        manager.notify(alertNotifId(alert.id), b.build())
    }

    private fun openIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun targetIntent(target: AlertTarget, code: Int): PendingIntent {
        val i = Intent(this, MainActivity::class.java)
            .putExtra(EXTRA_ALERT_TARGET, target.encode())
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(this, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun serviceIntent(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this,
        code,
        Intent(this, SessionService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun build(m: NotificationModel): Notification {
        val b = Notification.Builder(this, m.channel.id)
            .setSmallIcon(R.drawable.ic_stat_brand)
            .setColor(ACCENT)
            .setContentTitle(m.title)
            .setContentText(m.text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(openIntent())
            .setCategory(if (m.progress != null || m.indeterminate) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_SERVICE)
        if (Build.VERSION.SDK_INT >= 34) b.setDeleteIntent(serviceIntent(ACTION_REPOST, 9))
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (m.bigText != null) b.setStyle(Notification.BigTextStyle().bigText(m.bigText))
        if (m.progress != null) b.setProgress(100, m.progress!!, false) else if (m.indeterminate) b.setProgress(0, 0, true)
        // Lock screen: the operation and the bar only, never file names or log lines.
        val public = Notification.Builder(this, m.channel.id).setSmallIcon(R.drawable.ic_stat_brand)
            .setContentTitle(m.title.substringBefore(" · "))
        if (m.progress != null) public.setProgress(100, m.progress!!, false) else if (m.indeterminate) public.setProgress(0, 0, true)
        b.setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public.build())
        for (a in m.actions) {
            val (label, intent) = when (a) {
                NotifAction.Pause -> "Pause" to serviceIntent(ACTION_TOGGLE, 5)
                NotifAction.Resume -> "Resume" to serviceIntent(ACTION_TOGGLE, 5)
                NotifAction.Open -> getString(R.string.action_open) to openIntent()
                NotifAction.Reopen -> getString(R.string.action_reopen) to openIntent()
                NotifAction.Cancel -> getString(R.string.action_cancel_job) to serviceIntent(ACTION_CANCEL, 1)
                NotifAction.Disconnect -> getString(R.string.colab_stop_short) to targetIntent(AlertTarget.ConfirmStop, 2)
                NotifAction.OpenColab -> getString(R.string.open_colab) to targetIntent(AlertTarget.ColabHost, 3)
                NotifAction.StopColab -> getString(R.string.colab_stop_short) to targetIntent(AlertTarget.ConfirmStop, 4)
            }
            b.addAction(Notification.Action.Builder(null, label, intent).build())
        }
        return b.build()
    }

    private fun wakeIf(active: Boolean) {
        if (active) {
            val lock = wake ?: getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "motionsalt:downscaler").apply {
                setReferenceCounted(false)
                wake = this
            }
            if (!lock.isHeld) lock.acquire(20 * 60 * 1000L)
        } else {
            wake?.takeIf { it.isHeld }?.release()
        }
    }

    private fun shutDown() {
        wakeIf(false)
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        runCatching { manager.cancel(ID) }
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        shutDown()
    }

    override fun onDestroy() {
        render?.cancel()
        render = null
        foreground = false
        scope.cancel()
        wakeIf(false)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SessionService"
        const val ID = 510
        const val ID_ALERT_BASE = 520
        const val ID_COLAB_DISCONNECT_ALERT = 599
        const val EXTRA_ALERT_TARGET = "alert_target"
        const val ACTION_TOGGLE = "com.motionsalt.downscaler.TOGGLE_TORRENT"
        const val ACTION_CANCEL = "com.motionsalt.downscaler.CANCEL"
        const val ACTION_DISCONNECT = "com.motionsalt.downscaler.DISCONNECT"
        const val ACTION_STOP_COLAB = "com.motionsalt.downscaler.STOP_COLAB"
        const val ACTION_REPOST = "com.motionsalt.downscaler.REPOST"
        private val ACCENT = Color.parseColor("#1FA39A")

        fun alertNotifId(id: String): Int = ID_ALERT_BASE + (id.hashCode() and 0x0FFF)

        fun ensureChannels(ctx: Context) {
            val mgr = ctx.getSystemService(NotificationManager::class.java)
            mgr.createNotificationChannel(
                NotificationChannel(NotifChannel.Idle.id, ctx.getString(R.string.chan_idle), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
            mgr.createNotificationChannel(
                NotificationChannel(NotifChannel.Progress.id, ctx.getString(R.string.chan_progress), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
            mgr.createNotificationChannel(
                NotificationChannel(NotifChannel.Alert.id, ctx.getString(R.string.chan_alert), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    enableVibration(true)
                },
            )
        }

        fun postColabDisconnectAlert(ctx: Context, reason: String, accountNickname: String?) {
            ensureChannels(ctx)
            val mgr = ctx.getSystemService(NotificationManager::class.java)
            val title = if (accountNickname.isNullOrBlank()) {
                ctx.getString(R.string.colab_disconnected_notif_title)
            } else {
                ctx.getString(R.string.colab_disconnected_notif_title_acct, accountNickname)
            }
            val openColabIntent = PendingIntent.getActivity(
                ctx,
                ID_COLAB_DISCONNECT_ALERT,
                Intent(ctx, MainActivity::class.java)
                    .putExtra(EXTRA_ALERT_TARGET, AlertTarget.ColabHost.encode())
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val b = Notification.Builder(ctx, NotifChannel.Alert.id)
                .setSmallIcon(R.drawable.ic_stat_brand)
                .setColor(ACCENT)
                .setContentTitle(title)
                .setContentText(reason)
                .setStyle(Notification.BigTextStyle().bigText(reason))
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .setContentIntent(openColabIntent)
                .addAction(Notification.Action.Builder(null, ctx.getString(R.string.open_colab), openColabIntent).build())
            mgr.notify(ID_COLAB_DISCONNECT_ALERT, b.build())
        }

        fun start(ctx: Context) {
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, SessionService::class.java)) }
                .onFailure { t -> Log.e(TAG, "startForegroundService failed: ${t.message}", t) }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, SessionService::class.java)) }
        }

        fun stopAndClearAll(ctx: Context) {
            stop(ctx)
            runCatching {
                val mgr = ctx.getSystemService(NotificationManager::class.java)
                mgr.cancel(ID)
                mgr.cancel(ID_COLAB_DISCONNECT_ALERT)
                mgr.cancelAll()
            }
        }
    }
}
