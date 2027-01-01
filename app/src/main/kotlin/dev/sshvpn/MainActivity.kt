package dev.sshvpn

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var store: Store
    private lateinit var status: TextView
    private lateinit var toggle: Button
    private lateinit var list: LinearLayout
    private lateinit var log: TextView
    private var servers = emptyList<SshConfig>()
    private var openKeyField: EditText? = null

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        store = Store(this)
        setContentView(buildUi())
        servers = store.load()
        renderServers()
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
    }

    override fun onStart() {
        super.onStart()
        VpnState.listener = ::render
        render()
    }

    override fun onStop() {
        VpnState.listener = null
        super.onStop()
    }

    private fun render() {
        status.text = VpnState.status.label
        toggle.text = if (VpnState.status == Status.OFF) "Подключить" else "Отключить"
        log.text = VpnState.logText()
    }

    private fun renderServers() {
        list.removeAllViews()
        servers.forEachIndexed { i, s ->
            list.addView(Button(this).apply {
                text = "${s.user}@${s.host}:${s.port}"
                isAllCaps = false
                setOnClickListener { editServer(i) }
            })
        }
    }

    private fun update(new: List<SshConfig>) {
        servers = new
        store.save(new)
        renderServers()
    }

    private fun onToggle() {
        if (VpnState.status != Status.OFF) return SshVpnService.stop(this)
        if (servers.isEmpty()) return toast("Добавьте сервер или импортируйте конфиг")
        val consent = VpnService.prepare(this)
        if (consent == null) SshVpnService.start(this) else startActivityForResult(consent, REQ_VPN)
    }

    /** Edits server [index], or adds a new one when it is null. */
    private fun editServer(index: Int?) {
        val old = index?.let { servers[it] }
        val box = column()
        val host = box.field("Сервер", PLAIN or InputType.TYPE_TEXT_VARIATION_URI, old?.host)
        val port = box.field("Порт", InputType.TYPE_CLASS_NUMBER, (old?.port ?: 22).toString())
        val user = box.field("Логин", PLAIN, old?.user)
        val password = box.field(
            "Пароль (или пароль от ключа)",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, old?.password,
        )
        val key = box.field("Приватный ключ (необязательно)", PLAIN or InputType.TYPE_TEXT_FLAG_MULTI_LINE, old?.privateKey)
        key.maxLines = 4
        key.textSize = 11f
        box.button("Ключ из файла") { pickFile(REQ_KEY) }
        if (old != null) box.button("Сбросить ключ сервера") { resetHostKey(old) }
        openKeyField = key

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (old == null) "Новый сервер" else "Сервер")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Сохранить", null)
            .setNegativeButton("Отмена", null)
            .apply { if (index != null) setNeutralButton("Удалить") { _, _ -> update(servers.filterIndexed { i, _ -> i != index }) } }
            .setOnDismissListener { openKeyField = null }
            .show()
        // Set here rather than in the builder, so an invalid form keeps the dialog open.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val s = SshConfig(
                host.text.toString().trim(), port.text.toString().toIntOrNull() ?: 0, user.text.toString().trim(),
                password.text.toString(), key.text.toString().trim(),
            )
            val problem = s.problem()
            if (problem != null) return@setOnClickListener toast(problem)
            update(if (index == null) servers + s else servers.mapIndexed { i, o -> if (i == index) s else o })
            dialog.dismiss()
        }
    }

    private fun resetHostKey(s: SshConfig) {
        AlertDialog.Builder(this)
            .setTitle("Сбросить ключ сервера?")
            .setMessage("Сейчас: ${store.get(s.host, s.port) ?: "не сохранён"}\n\nПри следующем подключении приложение примет любой ключ. Сбрасывайте, только если сервер действительно переустановлен.")
            .setPositiveButton("Сбросить") { _, _ -> store.forgetHostKey(s.host, s.port) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun importConfig(text: String) {
        val new = try {
            Store.parse(text)
        } catch (e: Exception) {
            return toast("Ошибка в конфиге: ${e.message}")
        }
        AlertDialog.Builder(this)
            .setTitle("Импорт конфига")
            .setMessage("Серверов в файле: ${new.size}. Текущий список (${servers.size}) будет заменён.")
            .setPositiveButton("Заменить") { _, _ -> update(new) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun pickFile(request: Int) = startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), request
    )

    /** Reads at most 1 MB, in case a huge file is picked by mistake. */
    private fun readText(uri: Uri): String? = runCatching {
        contentResolver.openInputStream(uri)!!.use { s ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (out.size() < 1_000_000) {
                val n = s.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.toString("UTF-8")
        }
    }.getOrNull()

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, result: Int, data: Intent?) {
        if (result != RESULT_OK) return
        if (req == REQ_VPN) return SshVpnService.start(this)
        val text = data?.data?.let(::readText) ?: return toast("Не удалось прочитать файл")
        when (req) {
            REQ_CONFIG -> importConfig(text)
            REQ_KEY -> if ("PRIVATE KEY" in text) openKeyField?.setText(text) else toast("Это не приватный ключ")
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun column() = LinearLayout(this).apply {
        val pad = (16 * resources.displayMetrics.density).toInt()
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad, pad, pad)
    }

    private fun LinearLayout.field(hint: String, type: Int, value: String?) = EditText(context).also {
        it.hint = hint
        it.inputType = type
        it.setText(value.orEmpty())
        it.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        addView(it)
    }

    private fun LinearLayout.button(text: String, action: () -> Unit) = Button(context).also {
        it.text = text
        it.setOnClickListener { action() }
        addView(it)
    }

    private fun buildUi(): View {
        val box = column()
        status = TextView(this).apply { textSize = 24f; box.addView(this) }
        toggle = box.button("Подключить", ::onToggle)
        box.addView(TextView(this).apply { text = "Серверы (выбирается случайный)" })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; box.addView(this) }
        box.button("Добавить сервер") { editServer(null) }
        box.button("Импорт конфига (JSON)") { pickFile(REQ_CONFIG) }
        log = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            box.addView(this)
        }
        return ScrollView(this).apply {
            clipToPadding = false
            addView(box)
            if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { v, i ->
                val b = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                WindowInsets.CONSUMED
            }
        }
    }

    private companion object {
        const val REQ_VPN = 1
        const val REQ_KEY = 2
        const val REQ_CONFIG = 3
        const val PLAIN = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    }
}
