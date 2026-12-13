package com.qcenaman.nassaver.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.qcenaman.nassaver.BuildConfig
import com.qcenaman.nassaver.R
import com.qcenaman.nassaver.core.Clock
import com.qcenaman.nassaver.core.Fmt
import com.qcenaman.nassaver.core.Heartbeat
import com.qcenaman.nassaver.core.LogStore
import com.qcenaman.nassaver.core.Router
import com.qcenaman.nassaver.core.StatusPage
import com.qcenaman.nassaver.core.VpnWatch
import com.qcenaman.nassaver.core.api.Api
import com.qcenaman.nassaver.core.auth.Auth
import com.qcenaman.nassaver.core.dav.WebDav
import com.qcenaman.nassaver.core.fs.DriveNames
import com.qcenaman.nassaver.core.fs.VirtualFs
import com.qcenaman.nassaver.core.http.HttpServer
import com.qcenaman.nassaver.core.share.Shares
import com.qcenaman.nassaver.ui.MainActivity
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * The file server: stays in the foreground with a wake lock and a Wi-Fi lock, serves the drives over
 * WebDAV and a web page on port 8080, and keeps a small log that shows whether it survived standby.
 */
class KeepAliveService : Service() {
    private lateinit var log: LogStore
    private lateinit var device: DeviceState
    private lateinit var standby: StandbyFixer
    private lateinit var auth: Auth
    private lateinit var fs: VirtualFs
    private lateinit var server: HttpServer
    private lateinit var publicServer: HttpServer
    private lateinit var shares: Shares
    private lateinit var vpnWatch: VpnWatch
    private var nsd: Nsd? = null
    private var executor: ScheduledExecutorService? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var announced = false
    private var reason = "unknown"
    private var startedWall = 0L
    @Volatile private var last: Clock? = null
    @Volatile private var ticks = 0
    @Volatile private var lateTicks = 0
    @Volatile private var longestGapMs = 0L

    private val webPage: ByteArray by lazy { assets.open("web/index.html").use { it.readBytes() } }

    private val events = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            log.add(
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> "screen OFF (standby or picture off)"
                    Intent.ACTION_SCREEN_ON -> "screen ON"
                    Intent.ACTION_DREAMING_STARTED -> "screensaver started"
                    Intent.ACTION_DREAMING_STOPPED -> "screensaver stopped"
                    Intent.ACTION_SHUTDOWN -> "TV shutting down"
                    else -> return
                }
            )
        }
    }

    private val media = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            fs.invalidate()
            val what = when (intent.action) {
                Intent.ACTION_MEDIA_MOUNTED -> "drive connected"
                Intent.ACTION_MEDIA_BAD_REMOVAL -> "drive pulled out without ejecting"
                else -> "drive removed"
            }
            log.add("$what: ${intent.data?.path ?: "?"}")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        log = Logs.get(this)
        device = DeviceState(this)
        standby = StandbyFixer(this)
        auth = Logins.get(this)
        val driveNames = DriveNames(AndroidDrives(this), PrefsDriveNames(this))
        fs = VirtualFs(driveNames)
        vpnWatch = VpnWatch(Tailscale::vpnUp, { Tailscale.reconnect(this) }, { log.add(it) })
        startedWall = System.currentTimeMillis()
        goForeground()
        acquireLocks()
        registerReceivers()
        shares = ShareLinks.get(this)
        val router = Router(
            auth = auth,
            dav = WebDav(fs, log = { log.add(it) }, moved = shares.notes::moved),
            api = Api(fs, Wakers.get(this), driveNames, shares, PublicTunnel::url),
            page = { webPage },
            status = { StatusPage.render("NasSaver status", summary(), log.tail(300).asReversed()) },
            log = { log.add(it) },
            shares = shares,
            spaces = ShareLinks.spaces(this),
            folderLogins = ShareLinks.logins(this),
        )
        server = HttpServer(PORT, router::handle, onError = { log.add(it) })
        server.start()
        // Only this TV can reach it; a tunnel to the internet points here, so only share links get out.
        publicServer = HttpServer(PUBLIC_PORT, router::handlePublic, threads = 8, onError = { log.add(it) }, host = "127.0.0.1")
        publicServer.start()
        PublicTunnel.start(this, PUBLIC_PORT)
        nsd = Nsd(this, PORT).also { it.start() }
        current = this
        Watchdog.schedule(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every start is a chance to get back into the foreground: a server Android sees as background gets frozen.
        runCatching { goForeground() }.onFailure { log.add("could not go to the foreground: ${it.javaClass.simpleName} ${it.message}") }
        if (!announced) {
            announced = true
            reason = intent?.getStringExtra(EXTRA_REASON) ?: "restarted by Android"
            announceStart()
            executor = Executors.newSingleThreadScheduledExecutor().also {
                it.execute { runCatching { vpnWatch.tick() } }
                it.scheduleWithFixedDelay({ safeTick() }, Heartbeat.INTERVAL_MS, Heartbeat.INTERVAL_MS, TimeUnit.MILLISECONDS)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        log.add("service stopped")
        current = null
        executor?.shutdownNow()
        nsd?.stop()
        server.stop()
        publicServer.stop()
        runCatching { unregisterReceiver(events) }
        runCatching { unregisterReceiver(media) }
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        super.onDestroy()
    }

    fun summary(): List<Pair<String, String>> {
        val now = System.currentTimeMillis()
        val ip = device.ipv4().firstOrNull()
        val drives = runCatching { fs.drives() }.getOrDefault(emptyList())
        return listOf(
            "App" to "NasSaver ${BuildConfig.VERSION_NAME}",
            "Address" to if (ip != null) "http://$ip:$PORT  (WebDAV: http://$ip:$PORT/dav)" else "no network address",
            "Login" to (auth.user?.let { "set (user \"$it\")" } ?: "not set yet: open the address in a browser"),
            "Drives" to if (drives.isEmpty()) "none" else drives.joinToString(", ") { it.name },
            "All files access" to if (device.allFilesAccess()) "granted" else "MISSING: drives can't be read",
            "Low Power Standby" to standby.status(),
            "TV" to "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "Running since" to "${Fmt.timestamp(startedWall)} (${Fmt.duration(now - startedWall)})",
            "Started because" to reason,
            "Heartbeat" to "$ticks ticks, $lateTicks late, longest gap ${Fmt.duration(longestGapMs)}",
            "Screen" to if (device.screenOn()) "on" else "off",
            "Network" to device.describeNetwork(),
            "Battery optimisation" to if (device.batteryExempt()) "exempt" else "not exempt",
            "Locks" to "wake ${held(wakeLock?.isHeld)}, Wi-Fi ${held(wifiLock?.isHeld)}",
            "Tailscale" to when (vpnWatch.connected) { true -> "connected"; false -> "reconnecting"; null -> "checking" },
            "Wake PC" to (Wakers.get(this).mac ?: "no computer saved"),
            "Server" to if (server.isRunning) "listening on port $PORT" else "NOT running",
            "Share links" to "${runCatching { shares.list().size }.getOrDefault(0)} active; share-only listener " +
                if (publicServer.isRunning) "on 127.0.0.1:$PUBLIC_PORT" else "NOT running",
            "Public address" to PublicTunnel.state.describe(),
        )
    }

    fun resetLogin() {
        auth.reset()
        log.add("login reset on the TV")
    }

    private fun held(b: Boolean?) = if (b == true) "held" else "NOT held"

    private fun announceStart() {
        val now = readClock()
        val prev = Clock.parse(lastTickFile().takeIf { it.exists() }?.readText())
        val history = when {
            prev == null -> "first run"
            else -> Heartbeat.gap(prev, now).let { g ->
                if (g.rebooted) "TV rebooted, last tick ${Fmt.duration(g.sinceMs)} ago"
                else "last tick ${Fmt.duration(g.sinceMs)} ago"
            }
        }
        log.add("service started ($reason) | v${BuildConfig.VERSION_NAME} | $history | ${device.describeNetwork()}")
        standby.fix()?.let { log.add(it) }
        warnings().forEach { log.add(it) }
        last = now
        saveLast(now)
    }

    private fun warnings() = buildList {
        if (!device.allFilesAccess()) add("All files access is MISSING: the drives can't be read until it is granted")
    }

    private fun safeTick() {
        try {
            tick()
        } catch (e: Exception) {
            log.add("tick failed: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private fun tick() {
        val now = readClock()
        val gap = Heartbeat.gap(last ?: now, now)
        ticks++
        if (gap.late) lateTicks++
        if (gap.sinceMs > longestGapMs) longestGapMs = gap.sinceMs
        last = now
        saveLast(now)
        if (wakeLock?.isHeld == false) wakeLock?.acquire()
        if (wifiLock?.isHeld == false) wifiLock?.acquire()
        if (!server.isRunning && server.start()) log.add("server restarted")
        if (!publicServer.isRunning && publicServer.start()) log.add("share-only listener restarted")
        vpnWatch.tick()
        standby.fix()?.let { if (standby.canWrite() || ticks % 60 == 0) log.add(it) }
        // Only what matters goes in the log: late ticks, plus one "alive" line an hour.
        if (gap.late || ticks % 60 == 0) {
            log.add(
                "${if (gap.late) "tick" else "alive"} #$ticks | ${Heartbeat.describe(gap)} | screen ${if (device.screenOn()) "on" else "off"}" +
                    " | ${device.describeNetwork()}"
            )
        }
        if (ticks % 60 == 0) warnings().forEach { log.add(it) }
    }

    private fun readClock() = Clock(System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())
    private fun lastTickFile() = File(filesDir, "last_tick.txt")
    private fun saveLast(c: Clock) = runCatching { lastTickFile().writeText(c.serialize()) }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "NasSaver server", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("NasSaver is sharing your drives")
            .setContentText("Server on port $PORT")
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION_ID, n)
    }

    private fun acquireLocks() {
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NasSaver:keepalive").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        wifiLock = wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "NasSaver:wifi")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun registerReceivers() {
        val screen = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_DREAMING_STARTED)
            addAction(Intent.ACTION_DREAMING_STOPPED)
            addAction(Intent.ACTION_SHUTDOWN)
        }
        val drives = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(events, screen, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(media, drives, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(events, screen)
            registerReceiver(media, drives)
        }
    }

    companion object {
        const val PORT = 8080
        const val PUBLIC_PORT = 8081
        const val EXTRA_REASON = "reason"
        private const val CHANNEL = "server"
        private const val NOTIFICATION_ID = 1

        @Volatile var current: KeepAliveService? = null
            private set

        fun start(ctx: Context, reason: String) {
            try {
                ctx.startForegroundService(Intent(ctx, KeepAliveService::class.java).putExtra(EXTRA_REASON, reason))
            } catch (e: Exception) {
                Logs.get(ctx).add("service start failed ($reason): ${e.javaClass.simpleName} ${e.message}")
            }
        }
    }
}
