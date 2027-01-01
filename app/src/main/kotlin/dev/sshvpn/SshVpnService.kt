package dev.sshvpn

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
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import hev.htproxy.TProxyService
import net.schmizz.sshj.userauth.UserAuthException
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.Closeable
import java.io.File
import java.security.Security
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** apps -> TUN -> hev-socks5-tunnel -> SocksServer -> SSH direct-tcpip channels -> server */
class SshVpnService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private var worker: Worker? = null // main thread only

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            worker?.shutdown() ?: stopSelf()
            return START_NOT_STICKY
        }
        // Any other intent, including the system's always-on start, means "connect".
        showForeground(Status.CONNECTING)
        val current = worker
        if (current == null || current.stopping) worker = Worker(current).also { it.start() }
        return START_STICKY
    }

    override fun onRevoke() { worker?.shutdown() }

    override fun onDestroy() {
        worker?.shutdown()
        super.onDestroy()
    }

    private fun setStatus(s: Status) {
        VpnState.set(s)
        if (s != Status.OFF) main.post { if (worker?.stopping == false) showForeground(s) }
    }

    private inner class Worker(private val previous: Worker?) : Thread("vpn") {
        @Volatile var stopping = false
            private set
        @Volatile private var tunnel: SshTunnel? = null
        private var pending: Closeable? = null
        private val wake = Semaphore(0)
        private val native = TProxyService()
        private var tun: ParcelFileDescriptor? = null
        private var socks: SocksServer? = null
        private var network: Network? = null

        /** Follows the real network (Wi-Fi or mobile) under the VPN and reconnects when it changes. */
        private val netCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                // Starting our own VPN is reported as a network change too; that must not drop the link.
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || network == n) return
                val changed = network != null
                network = n
                if (changed) {
                    VpnState.log(getString(R.string.log_network_changed))
                    abortConnection()
                }
                wake.release()
            }
        }

        private fun watchNetwork(cm: ConnectivityManager) {
            if (Build.VERSION.SDK_INT >= 31) {
                // NetworkRequest excludes VPNs by default.
                val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
                cm.registerBestMatchingNetworkCallback(request, netCallback, main)
            } else cm.registerDefaultNetworkCallback(netCallback)
        }

        fun shutdown() {
            if (stopping) return
            stopping = true
            abortConnection()
            wake.release()
        }

        /** Closing a socket is network I/O, which is not allowed on the main thread. */
        private fun abortConnection() {
            val t = tunnel
            val p = synchronized(this) { pending }
            Thread { t?.close(); runCatching { p?.close() } }.start()
        }

        override fun run() {
            previous?.join()
            val cm = getSystemService(ConnectivityManager::class.java)
            try {
                watchNetwork(cm)
                loop()
            } catch (e: Throwable) {
                VpnState.log(getString(R.string.log_error, describe(e)))
            } finally {
                stopping = true
                runCatching { cm.unregisterNetworkCallback(netCallback) }
                tunnel?.close()
                socks?.close()
                if (tun != null) native.TProxyStopService()
                tun?.close()
                VpnState.log(getString(R.string.log_stopped))
                main.post {
                    if (worker === this) {
                        worker = null
                        VpnState.set(Status.OFF)
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }

        private fun loop() {
            val store = Store(this@SshVpnService)
            val picker = ServerPicker()
            var failures = 0
            while (!stopping) {
                setStatus(if (tun == null) Status.CONNECTING else Status.RECONNECTING)
                wake.drainPermits()
                // Reloaded every time, so edits apply on the next connection.
                val cfg = picker.pick(store.load()) ?: return VpnState.log(getString(R.string.log_no_servers))
                var retryNow = false
                try {
                    VpnState.log(getString(R.string.log_connecting, "${cfg.host}:${cfg.port}"))
                    val t = SshTunnel.connect(cfg, store) { synchronized(this) { pending = it } }
                    tunnel = t
                    if (stopping) return
                    if (tun == null) startTun()
                    failures = 0
                    picker.worked()
                    setStatus(Status.ON)
                    VpnState.log(getString(R.string.log_connected, cfg.host))
                    t.awaitClosed()
                    if (!stopping) VpnState.log(getString(R.string.log_lost))
                } catch (e: HostKeyChangedException) {
                    VpnState.log(getString(R.string.log_key_changed, cfg.host, e.fingerprint))
                    picker.reject(cfg)
                    retryNow = true
                } catch (e: UserAuthException) {
                    VpnState.log(getString(R.string.log_auth_failed, cfg.host))
                    picker.reject(cfg)
                    retryNow = true
                } catch (e: java.io.IOException) {
                    if (!stopping) VpnState.log(getString(R.string.log_failed, describe(e)))
                    picker.failed(cfg)
                } finally {
                    tunnel?.close()
                    tunnel = null
                    socks?.dropClients()
                }
                // TUN stays up meanwhile, so traffic waits or fails instead of leaking around the VPN.
                if (!stopping && !retryNow) {
                    setStatus(if (tun == null) Status.CONNECTING else Status.RECONNECTING)
                    wake.tryAcquire(minOf(30L, 1L shl minOf(failures++, 5)), TimeUnit.SECONDS)
                }
            }
        }

        private fun startTun() {
            val proxy = SocksServer { tunnel }.also { socks = it; it.start() }
            val fd = Builder()
                .setSession("SSH VPN")
                .setMtu(MTU)
                .addAddress("198.18.0.1", 30)
                .addAddress("fd00:5353::1", 126)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0) // captured too, so IPv6 cannot leak
                .addDnsServer(DNS)
                .addDisallowedApplication(packageName) // keeps the SSH socket itself out of the VPN
                .apply { if (Build.VERSION.SDK_INT >= 29) setMetered(false) }
                .establish() ?: error(getString(R.string.error_permission))
            tun = fd
            // mapdns answers DNS with fake addresses and passes the real name to SOCKS,
            // so names are resolved on the SSH server (like socks5h in a browser).
            val conf = File(cacheDir, "tunnel.yml")
            conf.writeText(
                """
                tunnel:
                  mtu: $MTU
                  ipv4: 198.18.0.1
                  ipv6: 'fd00:5353::1'
                socks5:
                  address: 127.0.0.1
                  port: ${proxy.port}
                  username: '${proxy.username}'
                  password: '${proxy.password}'
                  udp: 'tcp'
                mapdns:
                  address: $DNS
                  port: 53
                  network: 198.19.0.0
                  netmask: 255.255.0.0
                  cache-size: 10000
                misc:
                  connect-timeout: 20000
                  max-session-count: 1024
                  tcp-read-write-timeout: 3600000
                """.trimIndent() + "\n"
            )
            check(native.TProxyStartService(conf.path, fd.fd)) { getString(R.string.error_tunnel) }
        }
    }

    private fun showForeground(s: Status) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("vpn", "VPN", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(this, 1, stopIntent(this), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "vpn")
            .setSmallIcon(R.drawable.ic_vpn)
            .setContentTitle("SSH VPN")
            .setContentText(getString(s.label))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.disconnect), stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
    }

    companion object {
        private const val ACTION_STOP = "dev.sshvpn.STOP"
        private const val DNS = "198.18.0.2"
        private const val MTU = 8500

        init {
            // Android ships a cut-down "BC" provider without the algorithms SSH needs.
            Security.removeProvider("BC")
            Security.addProvider(BouncyCastleProvider())
        }

        fun start(ctx: Context) { ctx.startForegroundService(Intent(ctx, SshVpnService::class.java)) }
        fun stop(ctx: Context) { ctx.startService(stopIntent(ctx)) }

        private fun stopIntent(ctx: Context) = Intent(ctx, SshVpnService::class.java).setAction(ACTION_STOP)

        private fun describe(e: Throwable) = e.message ?: e.javaClass.simpleName
    }
}
