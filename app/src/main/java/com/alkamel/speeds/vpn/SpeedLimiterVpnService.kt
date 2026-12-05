package com.alkamel.speeds.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.alkamel.speeds.AlkamelSpeedsApp
import com.alkamel.speeds.data.SpeedLimiterRuntimeState
import com.alkamel.speeds.data.SpeedPreferencesStore
import com.alkamel.speeds.model.SpeedConfig
import com.alkamel.speeds.model.TrafficStats
import com.alkamel.speeds.model.VpnServiceState
import com.alkamel.speeds.model.formatLimitKbps
import com.alkamel.speeds.model.formatLiveThroughputBps
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class SpeedLimiterVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val isTunnelRunning = AtomicBoolean(false)
    private val tunWriteLock = Any()

    private lateinit var preferencesStore: SpeedPreferencesStore
    private lateinit var notificationManager: NotificationManager
    private lateinit var connectivityManager: ConnectivityManager

    private val downloadBucket = StrictTokenBucket()
    private val uploadBucket = StrictTokenBucket()

    private var tunInterface: ParcelFileDescriptor? = null
    private var tunOutputStream: FileOutputStream? = null
    private var tunReaderThread: Thread? = null

    private var tcpForwarder: TcpForwarder? = null
    private var udpForwarder: UdpForwarder? = null

    private var configJob: Job? = null
    private var telemetryJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var activeConfig: SpeedConfig = SpeedConfig()

    override fun onCreate() {
        super.onCreate()
        preferencesStore = (application as? AlkamelSpeedsApp)?.preferencesStore
            ?: SpeedPreferencesStore(applicationContext)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpnTunnel(userInitiated = true)
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                startVpnTunnel()
            }
        }
        return START_STICKY
    }

    private fun startVpnTunnel() {
        if (!isTunnelRunning.compareAndSet(false, true)) {
            return
        }

        SpeedLimiterRuntimeState.setServiceState(VpnServiceState.STARTING)

        // Immediately enter foreground to comply with Android 12+/14+ FGS timing requirements
        startForegroundCompat(buildNotification(activeConfig, SpeedLimiterRuntimeState.trafficStats.value))

        serviceScope.launch(Dispatchers.IO) {
            try {
                val initialConfig = preferencesStore.getCurrentConfig()
                activeConfig = initialConfig
                applySpeedLimits(initialConfig)
                preferencesStore.setWasServiceEnabled(true)

                val vpnFd = establishTunInterface()
                if (vpnFd == null) {
                    Log.e(TAG, "Failed to establish VpnService TUN interface.")
                    stopVpnTunnel(userInitiated = false)
                    return@launch
                }

                tunInterface = vpnFd
                tunOutputStream = FileOutputStream(vpnFd.fileDescriptor)

                downloadBucket.reset()
                uploadBucket.reset()
                applySpeedLimits(initialConfig)

                val tcp = TcpForwarder(
                    vpnService = this@SpeedLimiterVpnService,
                    downloadBucket = downloadBucket,
                    uploadBucket = uploadBucket,
                    writeToTun = ::writePacketToTun
                )
                val udp = UdpForwarder(
                    vpnService = this@SpeedLimiterVpnService,
                    downloadBucket = downloadBucket,
                    uploadBucket = uploadBucket,
                    writeToTun = ::writePacketToTun
                )
                tcpForwarder = tcp
                udpForwarder = udp
                tcp.start()
                udp.start()

                registerNetworkCallback()
                observeLiveConfigChanges()
                startTelemetryTicker()

                SpeedLimiterRuntimeState.setServiceState(VpnServiceState.RUNNING)
                updateNotification(activeConfig, SpeedLimiterRuntimeState.trafficStats.value)

                tunReaderThread = Thread(
                    { runTunReadLoop(vpnFd, tcp, udp) },
                    "AlkamelTunReader"
                ).apply {
                    priority = Thread.MAX_PRIORITY
                    start()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error starting VPN tunnel", e)
                stopVpnTunnel(userInitiated = false)
            }
        }
    }

    private fun establishTunInterface(): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(TUN_MTU)
            .addAddress(VPN_ADDRESS, 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("8.8.8.8")
            .addDnsServer("1.1.1.1")
            .setBlocking(true)

        // Prevent own app traffic from looping back through TUN
        runCatching {
            builder.addDisallowedApplication(packageName)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        return builder.establish()
    }

    private fun runTunReadLoop(
        vpnFd: ParcelFileDescriptor,
        tcp: TcpForwarder,
        udp: UdpForwarder
    ) {
        val inputStream = FileInputStream(vpnFd.fileDescriptor)
        val buffer = ByteArray(TUN_READ_BUFFER_SIZE)

        while (isTunnelRunning.get()) {
            val length = try {
                inputStream.read(buffer)
            } catch (e: IOException) {
                if (isTunnelRunning.get()) {
                    Log.w(TAG, "TUN read stopped: ${e.message}")
                }
                break
            }

            if (length <= 0) continue

            val ipHeader = Ipv4PacketCodec.parseIpv4Header(buffer, length) ?: continue
            when (ipHeader.protocol) {
                IpProtocols.TCP -> {
                    val tcpSegment = Ipv4PacketCodec.parseTcp(buffer, ipHeader) ?: continue
                    tcp.handleOutboundTcp(ipHeader, tcpSegment)
                }
                IpProtocols.UDP -> {
                    val udpDatagram = Ipv4PacketCodec.parseUdp(buffer, ipHeader) ?: continue
                    udp.handleOutboundUdp(ipHeader, udpDatagram)
                }
            }
        }
    }

    private fun writePacketToTun(packet: ByteArray) {
        if (!isTunnelRunning.get()) return
        synchronized(tunWriteLock) {
            val out = tunOutputStream ?: return
            try {
                out.write(packet)
            } catch (e: IOException) {
                if (isTunnelRunning.get()) {
                    Log.w(TAG, "TUN write error: ${e.message}")
                }
            }
        }
    }

    private fun observeLiveConfigChanges() {
        configJob?.cancel()
        configJob = serviceScope.launch {
            preferencesStore.configFlow.collectLatest { config ->
                activeConfig = config
                applySpeedLimits(config)
                if (isTunnelRunning.get()) {
                    updateNotification(config, SpeedLimiterRuntimeState.trafficStats.value)
                }
            }
        }
    }

    private fun applySpeedLimits(config: SpeedConfig) {
        downloadBucket.updateLimitBytesPerSec(config.downloadLimitBytesPerSec)
        uploadBucket.updateLimitBytesPerSec(config.uploadLimitBytesPerSec)
    }

    private fun startTelemetryTicker() {
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch {
            var lastTimeMs = System.currentTimeMillis()
            while (isActive && isTunnelRunning.get()) {
                delay(1_000L)
                val now = System.currentTimeMillis()
                val elapsed = (now - lastTimeMs).coerceAtLeast(100L)
                lastTimeMs = now

                val stats = SpeedLimiterRuntimeState.publishTick(
                    intervalMillis = elapsed,
                    activeTcp = tcpForwarder?.activeSessionCount ?: 0,
                    activeUdp = udpForwarder?.activeSessionCount ?: 0
                )
                updateNotification(activeConfig, stats)
            }
        }
    }

    private fun registerNetworkCallback() {
        unregisterNetworkCallback()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Network changed or restored: flush stale sockets cleanly without freezing TUN
                tcpForwarder?.resetAllSessions()
                udpForwarder?.resetAllSessions()
            }

            override fun onLost(network: Network) {
                // Gracefully clear upstream connections on connectivity drop
                tcpForwarder?.resetAllSessions()
                udpForwarder?.resetAllSessions()
            }
        }
        networkCallback = callback
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            connectivityManager.registerNetworkCallback(request, callback)
        }
    }

    private fun unregisterNetworkCallback() {
        networkCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
    }

    private fun stopVpnTunnel(userInitiated: Boolean) {
        isTunnelRunning.set(false)
        downloadBucket.stop()
        uploadBucket.stop()

        configJob?.cancel()
        configJob = null
        telemetryJob?.cancel()
        telemetryJob = null
        unregisterNetworkCallback()

        tcpForwarder?.stop()
        tcpForwarder = null
        udpForwarder?.stop()
        udpForwarder = null

        synchronized(tunWriteLock) {
            runCatching { tunOutputStream?.close() }
            tunOutputStream = null
        }
        runCatching { tunInterface?.close() }
        tunInterface = null

        tunReaderThread?.interrupt()
        tunReaderThread = null

        SpeedLimiterRuntimeState.setServiceState(VpnServiceState.STOPPED)

        if (userInitiated) {
            serviceScope.launch(Dispatchers.IO) {
                preferencesStore.setWasServiceEnabled(false)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onRevoke() {
        stopVpnTunnel(userInitiated = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpnTunnel(userInitiated = false)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(config: SpeedConfig, stats: TrafficStats) {
        if (!isTunnelRunning.get()) return
        runCatching {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(config, stats))
        }
    }

    private fun buildNotification(config: SpeedConfig, stats: TrafficStats): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, SpeedLimiterVpnService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQ_STOP_VPN,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val limitText = if (config.isSplitMode) {
            "الحد: ↓ ${formatLimitKbps(config.downloadLimitKbps)} • ↑ ${formatLimitKbps(config.uploadLimitKbps)}"
        } else {
            "الحد الأقصى: ${formatLimitKbps(config.downloadLimitKbps)}"
        }

        val speedLine = "↓ ${formatLiveThroughputBps(stats.downloadBytesPerSec)}  •  ↑ ${formatLiveThroughputBps(stats.uploadBytesPerSec)}"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_speed_shield)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("$limitText | $speedLine")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$limitText\nالسرعة الحالية: $speedLine")
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPendingIntent)
            .addAction(
                R.drawable.ic_stat_speed_shield,
                getString(R.string.notif_action_stop),
                stopPendingIntent
            )
            .build()
    }

    companion object {
        private const val TAG = "SpeedLimiterVpnService"
        private const val CHANNEL_ID = "alkamel_speeds_vpn_channel"
        private const val NOTIFICATION_ID = 2048
        private const val REQ_OPEN_APP = 100
        private const val REQ_STOP_VPN = 101

        private const val VPN_ADDRESS = "10.10.0.2"
        private const val TUN_MTU = 1500
        private const val TUN_READ_BUFFER_SIZE = 32_768

        const val ACTION_START = "com.alkamel.speeds.ACTION_START_VPN"
        const val ACTION_STOP = "com.alkamel.speeds.ACTION_STOP_VPN"

        fun start(context: Context) {
            val intent = Intent(context, SpeedLimiterVpnService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, SpeedLimiterVpnService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
