package dev.sshvpn

import java.io.Closeable
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * SOCKS5 proxy on loopback; every connection becomes an SSH channel.
 * Besides CONNECT it accepts hev's FWD_UDP, where datagrams are framed inside the TCP stream.
 * SSH cannot carry UDP, so that stream goes unchanged to the relay service on the server.
 * Any app on the phone can reach loopback, so a random per-session login is required.
 */
class SocksServer(
    /** Port on the server's loopback where server/udp_relay.py listens. */
    private val udpRelayPort: Int = 7313,
    private val tunnel: () -> SshTunnel?,
) : Closeable {
    val username = token()
    val password = token()
    private val server = ServerSocket(0, 256, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort

    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "socks").apply { isDaemon = true } }

    fun start() {
        pool.execute {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                clients += s
                try { pool.execute { serve(s) } } catch (_: Exception) { drop(s) }
            }
        }
    }

    /** Drops live connections, e.g. when the SSH link under them is gone. */
    fun dropClients() = clients.forEach(::drop)

    override fun close() {
        runCatching { server.close() }
        dropClients()
        pool.shutdown()
    }

    private fun drop(s: Socket) {
        clients -= s
        runCatching { s.close() }
    }

    private fun serve(s: Socket) {
        try {
            s.tcpNoDelay = true
            s.soTimeout = 10_000
            val inp = DataInputStream(s.getInputStream())
            val out = s.getOutputStream()
            if (!authenticate(inp, out)) return

            inp.readUnsignedByte() // version
            val cmd = inp.readUnsignedByte()
            inp.readUnsignedByte() // reserved
            var host = when (inp.readUnsignedByte()) {
                1 -> InetAddress.getByAddress(inp.bytes(4)).hostAddress!!
                3 -> String(inp.bytes(inp.readUnsignedByte()), Charsets.US_ASCII)
                4 -> InetAddress.getByAddress(inp.bytes(16)).hostAddress!!
                else -> return reply(out, 8)
            }
            var port = inp.readUnsignedShort()
            if (cmd == FWD_UDP) {
                host = "127.0.0.1"
                port = udpRelayPort
            } else if (cmd != CONNECT) return reply(out, 7)
            else if (host.startsWith("198.18.") || host.startsWith("198.19.")) return reply(out, 4) // our own fake range

            val channel = try {
                (tunnel() ?: return reply(out, 1)).open(host, port)
            } catch (_: Exception) {
                return reply(out, 5)
            }
            channel.use {
                reply(out, 0)
                s.soTimeout = 0
                val up = pool.submit {
                    try {
                        pump(inp, it.outputStream)
                        it.outputStream.close() // half-close: sends EOF
                    } catch (_: Exception) {
                        runCatching { it.close() }
                    }
                }
                pump(it.inputStream, out)
                s.shutdownOutput()
                up.get()
            }
        } catch (_: Exception) {
            // A broken connection only concerns its own client.
        } finally {
            drop(s)
        }
    }

    private fun authenticate(inp: DataInputStream, out: OutputStream): Boolean {
        if (inp.readUnsignedByte() != 5) return false
        val methods = inp.bytes(inp.readUnsignedByte())
        if (2.toByte() !in methods) {
            out.write(byteArrayOf(5, -1))
            return false
        }
        out.write(byteArrayOf(5, 2))
        inp.readUnsignedByte()
        val u = String(inp.bytes(inp.readUnsignedByte()), Charsets.US_ASCII)
        val p = String(inp.bytes(inp.readUnsignedByte()), Charsets.US_ASCII)
        val ok = u == username && p == password
        out.write(byteArrayOf(1, if (ok) 0 else 1))
        return ok
    }

    private fun reply(out: OutputStream, code: Int) = out.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))

    private fun DataInputStream.bytes(n: Int) = ByteArray(n).also { readFully(it) }

    private fun pump(from: InputStream, to: OutputStream) {
        val buf = ByteArray(32 * 1024)
        while (true) {
            val n = from.read(buf)
            if (n < 0) return
            to.write(buf, 0, n)
            to.flush()
        }
    }

    private companion object {
        const val CONNECT = 1
        const val FWD_UDP = 5
    }

    private fun token() = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
}
