package dev.sshvpn

import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.connection.channel.direct.DirectConnection
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive
import net.schmizz.sshj.userauth.method.AuthMethod
import net.schmizz.sshj.userauth.method.AuthPassword
import net.schmizz.sshj.userauth.method.AuthPublickey
import net.schmizz.sshj.userauth.method.PasswordResponseProvider
import net.schmizz.sshj.userauth.password.PasswordUtils
import java.io.Closeable
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64
import java.util.concurrent.CountDownLatch

data class SshConfig(
    val host: String,
    val port: Int,
    val user: String,
    /** Account password, or the key's passphrase when [privateKey] is set. */
    val password: String,
    val privateKey: String,
) {
    /** Why this entry is unusable, or null if it is fine. */
    fun problem(): Problem? = when {
        host.isBlank() -> Problem.HOST
        port !in 1..65535 -> Problem.PORT
        user.isBlank() -> Problem.USER
        password.isEmpty() && privateKey.isBlank() -> Problem.SECRET
        else -> null
    }
}

enum class Problem { HOST, PORT, USER, SECRET }

/**
 * Random server choice. Avoids the one that just failed when there is an alternative,
 * and skips servers that refused us for good (bad login, changed key) until the VPN restarts.
 */
class ServerPicker(private val random: kotlin.random.Random = kotlin.random.Random.Default) {
    private val rejected = HashSet<SshConfig>()
    private var failed: SshConfig? = null

    fun pick(servers: List<SshConfig>): SshConfig? {
        val usable = servers.distinct().filter { it !in rejected }
        return (usable.filter { it != failed }.ifEmpty { usable }).randomOrNull(random)
    }

    fun failed(s: SshConfig) { failed = s }
    fun reject(s: SshConfig) { rejected += s }
    fun worked() { failed = null }
}

/** Remembers the key a server presented on first use. */
interface HostKeyStore {
    fun get(host: String, port: Int): String?
    fun put(host: String, port: Int, value: String)
}

class HostKeyChangedException(val fingerprint: String) : Exception("Host key changed: $fingerprint")

/** One SSH connection that opens direct-tcpip channels. No Android dependencies. */
class SshTunnel private constructor(private val client: SSHClient) : Closeable {
    private val closed = CountDownLatch(1)

    val isAlive get() = closed.count > 0 && client.isConnected

    fun open(host: String, port: Int): DirectConnection = client.newDirectConnection(host, port)

    fun awaitClosed() = closed.await()

    override fun close() {
        closed.countDown()
        runCatching { client.close() }
    }

    companion object {
        private const val TIMEOUT_MS = 15_000

        /** [onClient] receives the client before it connects, so a caller can abort by closing it. */
        fun connect(cfg: SshConfig, keys: HostKeyStore, onClient: (Closeable) -> Unit = {}): SshTunnel {
            val client = SSHClient(DefaultConfig().apply { keepAliveProvider = KeepAliveProvider.KEEP_ALIVE })
            val verifier = PinningVerifier(keys)
            client.addHostKeyVerifier(verifier)
            client.connectTimeout = TIMEOUT_MS
            client.connection.timeoutMs = TIMEOUT_MS
            client.transport.timeoutMs = TIMEOUT_MS
            (client.connection.keepAlive as? net.schmizz.keepalive.KeepAliveRunner)?.maxAliveCount = 3
            client.connection.keepAlive.keepAliveInterval = 20
            onClient(client)
            try {
                client.connect(cfg.host, cfg.port)
                client.socket.tcpNoDelay = true
                client.auth(cfg.user, authMethods(client, cfg))
                val tunnel = SshTunnel(client)
                client.transport.setDisconnectListener { _, _ -> tunnel.closed.countDown() }
                // The link may have dropped before the listener was installed.
                if (!client.transport.isRunning) tunnel.closed.countDown()
                return tunnel
            } catch (e: Exception) {
                runCatching { client.close() }
                throw verifier.mismatch?.let { HostKeyChangedException(it) } ?: e
            }
        }

        private fun authMethods(client: SSHClient, cfg: SshConfig): List<AuthMethod> {
            val secret = PasswordUtils.createOneOff(cfg.password.toCharArray())
            if (cfg.privateKey.isNotBlank()) {
                val pem = cfg.privateKey.replace("\r\n", "\n").trim() + "\n"
                return listOf(AuthPublickey(client.loadKeys(pem, null, if (cfg.password.isEmpty()) null else secret)))
            }
            return listOf(
                AuthPassword(secret),
                AuthKeyboardInteractive(PasswordResponseProvider(PasswordUtils.createOneOff(cfg.password.toCharArray()))),
            )
        }
    }
}

private class PinningVerifier(private val store: HostKeyStore) : HostKeyVerifier {
    @Volatile var mismatch: String? = null

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        val type = KeyType.fromKey(key)
        val blob = net.schmizz.sshj.common.Buffer.PlainBuffer().putPublicKey(key).compactData
        val sha = MessageDigest.getInstance("SHA-256").digest(blob)
        val seen = "$type SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(sha)
        val known = store.get(hostname, port)
        if (known == null) store.put(hostname, port, seen)
        else if (known != seen) mismatch = seen
        return mismatch == null
    }

    /** Ask for the pinned key type, so a server gaining a new key type isn't seen as a change. */
    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> {
        val type = store.get(hostname, port)?.substringBefore(' ') ?: return emptyList()
        return if (type == "ssh-rsa") listOf("rsa-sha2-512", "rsa-sha2-256", "ssh-rsa") else listOf(type)
    }
}
