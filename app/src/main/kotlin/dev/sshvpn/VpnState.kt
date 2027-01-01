package dev.sshvpn

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Status(val label: Int) {
    OFF(R.string.off), CONNECTING(R.string.connecting), ON(R.string.on), RECONNECTING(R.string.reconnecting)
}

/** Process-wide state shared by the service and the activity. */
object VpnState {
    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()

    @Volatile var status = Status.OFF
        private set

    /** Called on the main thread after any change. */
    @Volatile var listener: (() -> Unit)? = null

    fun set(s: Status) {
        status = s
        notifyUi()
    }

    fun log(msg: String) {
        Log.i("SshVpn", msg)
        val time = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        synchronized(lines) {
            lines.addLast("$time  $msg")
            if (lines.size > 200) lines.removeFirst()
        }
        notifyUi()
    }

    fun logText(): String = synchronized(lines) { lines.reversed().joinToString("\n") }

    private fun notifyUi() { main.post { listener?.invoke() } }
}
