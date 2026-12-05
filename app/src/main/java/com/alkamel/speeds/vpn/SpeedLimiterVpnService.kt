package com.alkamel.speeds.vpn

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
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
import com.alkamel.speeds.receiver.ServiceRestartReceiver
import com.alkamel.speeds.R
import com.example.MainActivity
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
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

class SpeedLimiterVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val isTunnelRunning = AtomicBoolean(false)
    private val explicitUserStop = AtomicBoolean(false)
    private val tunLifecycleLock = Any()
    private val tunWriteLock = Any()

    private lateinit var preferencesStore: SpeedPreferencesStore
    private lateinit var notificationManager: NotificationManager
    private lateinit var connectivityManager: ConnectivityManager

    private val downloadBucket = StrictTokenBucket()
    private val uploadBucket = StrictTokenBucket()

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    @Volatile
    private var tunOutputStream: FileOutputStream? = null

    private var tunReaderThread: Thread? = null

    private var tcpForwarder: TcpForwarder? = null
    private var udpForwarder: UdpForwarder? = null

    private var configJob: Job? = null
    private var telemetryJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var activeConfig: SpeedConfig = SpeedConfig()

    @Volatile
    private var currentUnderlyingNetwork: Network? = null

    @Volatile
    private var currentDnsServers: List<InetAddress> = emptyList()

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
                explicitUserStop.set(true)
                stopVpnTunnel(userInitiated = true)
                return START_NOT_STICKY
            }
            ACTION_REPOST_NOTIFICATION -> {
                if (isTunnelRunning.get()) {
                    updateNotification(activeConfig, SpeedLimiterRuntimeState.trafficStats.value)
                }
                return START_STICKY
            }
            ACTION_SYNC_STATE -> {
                val running = isTunnelRunning.get() && tunInterface != null
                activeServiceRunning.set(running)
                SpeedLimiterRuntimeState.setServiceState(
                    if (running) VpnServiceState.RUNNING else VpnServiceState.STOPPED
                )
                return if (running) START_STICKY else START_NOT_STICKY
            }
            else -> {
                explicitUserStop.set(false)
                startVpnTunnel()
            }
        }
        return START_STICKY
    }

    /**
     * Survives app swipe-away from Recents: immediately schedules a sub-second AlarmManager
     * wakeup to ensure the VPN service keeps enforcing the saved DataStore speed ceiling 24/7.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!explicitUserStop.get() && (isTunnelRunning.get() || preferencesStore.isLimiterEnabledFast())) {
            scheduleImmediateRestart(delayMillis = 500L)
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun scheduleImmediateRestart(delayMillis: Long) {
        runCatching {
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val restartIntent = Intent(applicationContext, ServiceRestartReceiver::class.java).apply {
                action = ServiceRestartReceiver.ACTION_RESTART_VPN
            }
            val pendingIntent = PendingIntent.getBroadcast(
                applicationContext,
                REQ_RESTART_ALARM,
                restartIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAtMs = SystemClock.elapsedRealtime() + delayMillis
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAtMs,
                        pendingIntent
                    )
                } else {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAtMs,
                        pendingIntent
                    )
                }
            } else {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtMs,
                    pendingIntent
                )
            }
        }.onFailure { err ->
            Log.w(TAG, "Unable to schedule restart alarm: ${err.message}")
        }
    }

    private fun startVpnTunnel() {
        if (!isTunnelRunning.compareAndSet(false, true)) {
            if (tunInterface != null) {
                activeServiceRunning.set(true)
                SpeedLimiterRuntimeState.setServiceState(VpnServiceState.RUNNING)
                updateNotification(activeConfig, SpeedLimiterRuntimeState.trafficStats.value)
            }
            return
        }

        // Load fast Direct-Boot / persisted speed config immediately for the foreground notification
        activeConfig = preferencesStore.readDirectBootConfig()
        SpeedLimiterRuntimeState.setServiceState(VpnServiceState.STARTING)
        startForegroundCompat(buildNotification(activeConfig, SpeedLimiterRuntimeState.trafficStats.value))

        serviceScope.launch(Dispatchers.IO) {
            try {
                // Read authoritative persisted speed limit from DataStore (or Direct Boot mirror)
                val initialConfig = preferencesStore.getCurrentConfig()
                activeConfig = initialConfig
                if (SpeedPreferencesStore.isUserUnlocked(applicationContext)) {
                    preferencesStore.setWasServiceEnabled(true)
                }

                downloadBucket.reset()
                uploadBucket.reset()
                applySpeedLimits(initialConfig)

                // Read DNS servers dynamically from the currently connected physical network ONLY
                val activeNetwork = findActiveUnderlyingNetwork()
                val dnsServers = extractNetworkDnsServers(activeNetwork)
                currentUnderlyingNetwork = activeNetwork
                currentDnsServers = dnsServers

                val vpnFd = establishTunInterface(activeNetwork, dnsServers)
                if (vpnFd == null) {
                    Log.e(TAG, "Failed to establish VpnService TUN interface.")
                    stopVpnTunnel(userInitiated = false)
                    return@launch
                }

                synchronized(tunLifecycleLock) {
                    tunInterface = vpnFd
                    synchronized(tunWriteLock) {
                        tunOutputStream = FileOutputStream(vpnFd.fileDescriptor)
                    }
                }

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

                activeServiceRunning.set(true)
                SpeedLimiterRuntimeState.setServiceState(VpnServiceState.RUNNING)
                updateNotification(activeConfig, SpeedLimiterRuntimeState.trafficStats.value)

                startTunReaderThread(vpnFd, tcp, udp)
                registerNetworkCallback()
                if (SpeedPreferencesStore.isUserUnlocked(applicationContext)) {
                    observeLiveConfigChanges()
                }
                startTelemetryTicker()
            } catch (e: Exception) {
                Log.e(TAG, "Error starting VPN tunnel", e)
                stopVpnTunnel(userInitiated = false)
            }
        }
    }

    private fun findActiveUnderlyingNetwork(): Network? {
        val active = connectivityManager.activeNetwork
        if (active != null) {
            val caps = connectivityManager.getNetworkCapabilities(active)
            if (caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                return active
            }
        }
        @Suppress("DEPRECATION")
        return connectivityManager.allNetworks.firstOrNull { net ->
            val caps = connectivityManager.getNetworkCapabilities(net)
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }

    private fun extractNetworkDnsServers(network: Network?, linkProps: LinkProperties? = null): List<InetAddress> {
        val props = linkProps ?: network?.let { connectivityManager.getLinkProperties(it) } ?: return emptyList()
        val allDns = props.dnsServers
        if (allDns.isEmpty()) return emptyList()

        val ipv4Dns = allDns.filterIsInstance<Inet4Address>()
        return if (ipv4Dns.isNotEmpty()) ipv4Dns else allDns
    }

    private fun establishTunInterface(
        underlyingNetwork: Network?,
        dnsServers: List<InetAddress>
    ): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(TUN_MTU)
            .addAddress(VPN_ADDRESS, 32)
            .addRoute("0.0.0.0", 0)
            .setBlocking(true)
            .setMetered(false)

        // Add ONLY the DNS servers obtained dynamically from the active physical network
        dnsServers.forEach { dns ->
            runCatching { builder.addDnsServer(dns) }
        }

        if (underlyingNetwork != null) {
            runCatching { builder.setUnderlyingNetworks(arrayOf(underlyingNetwork)) }
        }

        runCatching {
            builder.addDisallowedApplication(packageName)
        }

        return builder.establish()
    }

    private fun startTunReaderThread(
        vpnFd: ParcelFileDescriptor,
        tcp: TcpForwarder,
        udp: UdpForwarder
    ) {
        tunReaderThread = Thread(
            { runTunReadLoop(vpnFd, tcp, udp) },
            "AlkamelTunReader"
        ).apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun runTunReadLoop(
        vpnFd: ParcelFileDescriptor,
        tcp: TcpForwarder,
        udp: UdpForwarder
    ) {
        val inputStream = FileInputStream(vpnFd.fileDescriptor)
        val buffer = ByteArray(TUN_READ_BUFFER_SIZE)

        while (isTunnelRunning.get() && tunInterface === vpnFd) {
            val length = try {
                inputStream.read(buffer)
            } catch (e: IOException) {
                if (isTunnelRunning.get() && tunInterface === vpnFd) {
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

    private fun writePacketToTun(packet: ByteArray, length: Int) {
        if (!isTunnelRunning.get() || length <= 0) return
        synchronized(tunWriteLock) {
            val out = tunOutputStream ?: return
            try {
                out.write(packet, 0, length)
            } catch (e: IOException) {
                if (isTunnelRunning.get()) {
                    Log.w(TAG, "TUN write error: ${e.message}")
                }
            }
        }
    }

    private fun handleNetworkOrDnsUpdate(network: Network, linkProps: LinkProperties?) {
        if (!isTunnelRunning.get()) return
        val newDns = extractNetworkDnsServers(network, linkProps)
        val networkChanged = currentUnderlyingNetwork != null && currentUnderlyingNetwork != network
        val dnsChanged = newDns.isNotEmpty() && newDns != currentDnsServers

        if (currentUnderlyingNetwork == null) {
            currentUnderlyingNetwork = network
            if (currentDnsServers.isEmpty() && newDns.isEmpty()) return
        }

        if (!networkChanged && !dnsChanged) {
            return
        }

        serviceScope.launch(Dispatchers.IO) {
            if (!isTunnelRunning.get()) return@launch
            synchronized(tunLifecycleLock) {
                if (!isTunnelRunning.get()) return@synchronized
                val resolvedDns = if (newDns.isNotEmpty()) newDns else currentDnsServers
                currentUnderlyingNetwork = network
                currentDnsServers = resolvedDns

                runCatching { setUnderlyingNetworks(arrayOf(network)) }

                if (dnsChanged) {
                    val oldFd = tunInterface
                    val newFd = establishTunInterface(network, resolvedDns)
                    if (newFd != null) {
                        tunInterface = newFd
                        synchronized(tunWriteLock) {
                            runCatching { tunOutputStream?.close() }
                            tunOutputStream = FileOutputStream(newFd.fileDescriptor)
                        }
                        runCatching { oldFd?.close() }
                        val tcp = tcpForwarder
                        val udp = udpForwarder
                        if (tcp != null && udp != null) {
                            if (networkChanged) {
                                tcp.resetAllSessions()
                                udp.resetAllSessions()
                            }
                            startTunReaderThread(newFd, tcp, udp)
                        }
                    }
                } else if (networkChanged) {
                    tcpForwarder?.resetAllSessions()
                    udpForwarder?.resetAllSessions()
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
                handleNetworkOrDnsUpdate(network, connectivityManager.getLinkProperties(network))
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                handleNetworkOrDnsUpdate(network, linkProperties)
            }

            override fun onLost(network: Network) {
                if (currentUnderlyingNetwork == network) {
                    tcpForwarder?.resetAllSessions()
                    udpForwarder?.resetAllSessions()
                }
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

        synchronized(tunLifecycleLock) {
            synchronized(tunWriteLock) {
                runCatching { tunOutputStream?.close() }
                tunOutputStream = null
            }
            runCatching { tunInterface?.close() }
            tunInterface = null
        }

        tunReaderThread?.interrupt()
        tunReaderThread = null
        currentUnderlyingNetwork = null
        currentDnsServers = emptyList()

        activeServiceRunning.set(false)
        SpeedLimiterRuntimeState.setServiceState(VpnServiceState.STOPPED)

        if (userInitiated && SpeedPreferencesStore.isUserUnlocked(applicationContext)) {
            serviceScope.launch(Dispatchers.IO) {
                preferencesStore.setWasServiceEnabled(false)
            }
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        explicitUserStop.set(true)
        stopVpnTunnel(userInitiated = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        val shouldRevive = !explicitUserStop.get() && preferencesStore.isLimiterEnabledFast()
        stopVpnTunnel(userInitiated = false)
        if (shouldRevive) {
            scheduleImmediateRestart(delayMillis = 750L)
        }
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

    private fun updateNotification(config: SpeedConfig, stats: TrafficStats) {
        if (!isTunnelRunning.get()) return
        runCatching {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(config, stats))
        }
    }

    /**
     * Persistent, non-dismissible notification showing the active enforced limit & live speed.
     * Contains NO Stop button so speed limits can only be adjusted from inside the app.
     */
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

        val repostIntent = Intent(this, SpeedLimiterVpnService::class.java).apply {
            action = ACTION_REPOST_NOTIFICATION
        }
        val repostPendingIntent = PendingIntent.getService(
            this,
            REQ_REPOST_NOTIF,
            repostIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val limitText = if (config.isSplitMode) {
            "الحد المطبق: ↓ ${formatLimitKbps(config.downloadLimitKbps)} • ↑ ${formatLimitKbps(config.uploadLimitKbps)}"
        } else {
            "السرعة المطبقة: ${formatLimitKbps(config.downloadLimitKbps)}"
        }

        val speedLine = "↓ ${formatLiveThroughputBps(stats.downloadBytesPerSec)}  •  ↑ ${formatLiveThroughputBps(stats.uploadBytesPerSec)}"

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_speed_shield)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("$limitText | $speedLine")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$limitText\nالسرعة اللحظية: $speedLine\nالتعديل متاح من داخل التطبيق فقط")
            )
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openPendingIntent)
            .setDeleteIntent(repostPendingIntent)
            .build()

        notification.flags = notification.flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
        return notification
    }

    companion object {
        private const val TAG = "SpeedLimiterVpnService"
        private const val CHANNEL_ID = "alkamel_speeds_vpn_channel"
        private const val NOTIFICATION_ID = 2048
        private const val REQ_OPEN_APP = 100
        private const val REQ_REPOST_NOTIF = 102
        private const val REQ_RESTART_ALARM = 103

        private const val VPN_ADDRESS = "10.0.0.2"
        private const val TUN_MTU = 1500
        private const val TUN_READ_BUFFER_SIZE = 32_768

        const val ACTION_START = "com.alkamel.speeds.ACTION_START_VPN"
        const val ACTION_STOP = "com.alkamel.speeds.ACTION_STOP_VPN"
        const val ACTION_SYNC_STATE = "com.alkamel.speeds.ACTION_SYNC_STATE"
        const val ACTION_REPOST_NOTIFICATION = "com.alkamel.speeds.ACTION_REPOST_NOTIF"

        private val activeServiceRunning = AtomicBoolean(false)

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

        fun syncState(context: Context) {
            val runningNow = activeServiceRunning.get()
            SpeedLimiterRuntimeState.setServiceState(
                if (runningNow) VpnServiceState.RUNNING else VpnServiceState.STOPPED
            )
        }
    }
}
