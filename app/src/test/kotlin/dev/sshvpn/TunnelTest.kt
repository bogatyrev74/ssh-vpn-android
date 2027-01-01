package dev.sshvpn

import net.schmizz.sshj.userauth.UserAuthException
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class TunnelTest {
    private lateinit var sshd: SshServer
    private lateinit var target: ServerSocket
    private lateinit var tunnel: SshTunnel
    private lateinit var socks: SocksServer
    private val keys = object : HostKeyStore {
        val map = HashMap<String, String>()
        override fun get(host: String, port: Int) = map["$host:$port"]
        override fun put(host: String, port: Int, value: String) { map["$host:$port"] = value }
    }

    private fun cfg(pw: String = "secret") = SshConfig("127.0.0.1", sshd.port, "u", pw, "")

    @Before fun up() {
        sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            keyPairProvider = SimpleGeneratorHostKeyProvider()
            setPasswordAuthenticator { u, p, _ -> u == "u" && p == "secret" }
            forwardingFilter = AcceptAllForwardingFilter.INSTANCE
            start()
        }
        // Protocol: 'E' echoes until EOF; 'F' floods forever.
        target = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (true) {
                val s = try { target.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    runCatching {
                        s.use {
                            if (it.getInputStream().read() == 'F'.code) {
                                val b = ByteArray(65536)
                                while (true) it.getOutputStream().write(b)
                            }
                            it.getInputStream().copyTo(it.getOutputStream())
                        }
                    }
                }
            }
        }
        tunnel = SshTunnel.connect(cfg(), keys)
        socks = SocksServer(target.localPort) { tunnel }.also { it.start() }
    }

    @After fun down() {
        socks.close(); tunnel.close(); target.close(); sshd.stop(true)
    }

    private fun dial(port: Int, pass: String = socks.password, cmd: Int = 1): Pair<Socket, Int> {
        val s = Socket("127.0.0.1", socks.port).apply { soTimeout = 15_000 }
        val o = s.getOutputStream()
        val i = DataInputStream(s.getInputStream())
        o.write(byteArrayOf(5, 1, 2)); i.readUnsignedShort()
        o.write(byteArrayOf(1, 32) + socks.username.toByteArray() + byteArrayOf(32) + pass.toByteArray())
        i.readUnsignedByte()
        if (i.readUnsignedByte() != 0) return s to -1
        val h = "localhost".toByteArray()
        o.write(byteArrayOf(5, cmd.toByte(), 0, 3, h.size.toByte()) + h + byteArrayOf((port shr 8).toByte(), port.toByte()))
        i.readUnsignedByte()
        val code = i.readUnsignedByte()
        i.readFully(ByteArray(8))
        return s to code
    }

    private fun echo(data: ByteArray): ByteArray {
        val (s, code) = dial(target.localPort)
        assertEquals(0, code)
        s.use {
            thread { it.getOutputStream().write(byteArrayOf('E'.code.toByte()) + data); it.shutdownOutput() }
            return it.getInputStream().readBytes()
        }
    }

    @Test(timeout = 60_000) fun carriesDataAndHalfClose() {
        val data = ByteArray(5_000_000) { (it * 31).toByte() }
        assertArrayEquals(data, echo(data))
    }

    @Test(timeout = 60_000) fun stalledConnectionDoesNotBlockOthers() {
        val (slow, code) = dial(target.localPort)
        assertEquals(0, code)
        slow.getOutputStream().write('F'.code) // flood we never read
        Thread.sleep(2000)
        val data = ByteArray(1_000_000) { it.toByte() }
        assertArrayEquals(data, echo(data))
        slow.close()
    }

    @Test(timeout = 60_000) fun rejectsWrongLoginUdpAndClosedPort() {
        assertEquals(-1, dial(target.localPort, pass = "0".repeat(32)).second)
        assertEquals(7, dial(target.localPort, cmd = 3).second)
        val closedPort = ServerSocket(0).use { it.localPort }
        assertEquals(5, dial(closedPort).second)
    }

    @Test(timeout = 60_000) fun wrongPasswordIsAuthError() {
        assertThrows(UserAuthException::class.java) { SshTunnel.connect(cfg("nope"), keys) }
    }

    @Test(timeout = 60_000) fun changedHostKeyIsRejected() {
        val k = keys.map.keys.single()
        keys.map[k] = keys.map[k]!!.dropLast(3) + "xxx"
        assertThrows(HostKeyChangedException::class.java) { SshTunnel.connect(cfg(), keys) }
    }

    @Test(timeout = 60_000) fun udpStreamGoesToRelay() {
        val (s, code) = dial(port = 9, cmd = 5) // the requested address is irrelevant
        assertEquals(0, code)
        s.use {
            it.getOutputStream().write("Eframes".toByteArray())
            it.shutdownOutput()
            assertEquals("frames", String(it.getInputStream().readBytes()))
        }
    }

    @Test fun pickerIsRandomAndAvoidsBadServers() {
        val (a, b, c) = listOf("a", "b", "c").map { SshConfig(it, 22, "u", "p", "") }
        val all = listOf(a, b, c)
        val p = ServerPicker()
        assertEquals(all.toSet(), List(200) { p.pick(all) }.toSet())
        p.failed(a)
        assertEquals(setOf(b, c), List(200) { p.pick(all) }.toSet())
        assertEquals(a, p.pick(listOf(a))) // the only one: retry it
        p.reject(b)
        assertEquals(setOf(c), List(50) { p.pick(all) }.toSet())
        assertNull(p.pick(listOf(b)))
    }

    @Test(timeout = 60_000) fun serverDropIsNoticed() {
        val t = thread { tunnel.awaitClosed() }
        sshd.stop(true)
        t.join(TimeUnit.SECONDS.toMillis(15))
        assertFalse(t.isAlive)
    }
}
