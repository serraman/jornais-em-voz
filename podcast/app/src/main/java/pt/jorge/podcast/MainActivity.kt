package pt.jorge.podcast

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : Activity() {

    private lateinit var link: EditText
    private lateinit var fromMin: EditText
    private lateinit var toMin: EditText
    private lateinit var btnGo: Button
    private lateinit var btnFile: Button
    private lateinit var btnRec: Button
    private lateinit var btnCancel: Button
    private lateinit var status: TextView
    private lateinit var titleView: TextView
    private lateinit var transcript: TextView
    private lateinit var actions: LinearLayout
    private var watch: Job? = null
    private val ui = CoroutineScope(Dispatchers.Main)
    private var pendingRec = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WorkService.createChannels(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        fun btn(t: String, f: () -> Unit) = Button(this).apply {
            text = t; isAllCaps = false; setOnClickListener { f() }
        }
        fun small(t: String) = TextView(this).apply { text = t; textSize = 13f; setPadding(0, dp(8), 0, dp(2)) }

        root.addView(small("No Spotify, abra o episódio e toque em Partilhar → Transcrever Podcast. Ou cole aqui o link do episódio:"))
        link = EditText(this).apply {
            hint = "https://open.spotify.com/episode/…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        root.addView(link)

        root.addView(small("Só uma parte (opcional), em minutos:"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun num(h: String) = EditText(this).apply {
            hint = h; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; minEms = 3
        }
        row.addView(TextView(this).apply { text = "de " })
        fromMin = num("início"); row.addView(fromMin)
        row.addView(TextView(this).apply { text = "  até " })
        toMin = num("fim"); row.addView(toMin)
        root.addView(row)

        btnGo = btn("Transcrever episódio") { startLink() }
        root.addView(btnGo)
        btnFile = btn("Escolher ficheiro de áudio") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*"), REQ_FILE)
        }
        root.addView(btnFile)
        btnRec = btn("Gravar pelo microfone") { toggleRec() }
        root.addView(btnRec)
        btnCancel = btn("Cancelar") { WorkService.send(this, WorkService.ACTION_CANCEL) }
        root.addView(btnCancel)

        status = TextView(this).apply { textSize = 15f; setPadding(0, dp(10), 0, dp(6)) }
        root.addView(status)

        actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(btn("Copiar") { copy() }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(btn("Partilhar") { share() }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(actions)

        titleView = TextView(this).apply { setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(8), 0, dp(4)) }
        root.addView(titleView)
        transcript = TextView(this).apply {
            setTextIsSelectable(true); textSize = 15f; setTextColor(Color.rgb(30, 30, 30))
        }
        root.addView(transcript)

        setContentView(ScrollView(this).apply { addView(root) })

        // Mostrar a última transcrição guardada, se não houver nada a decorrer.
        if (AppState.flow.value.transcript.isBlank() && !AppState.flow.value.busy) {
            Store.last(this)?.let { f -> AppState.update { it.copy(transcript = f.readText(), title = "") } }
        }
        handleIntent(intent)

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        if (Prefs(this).apiKey.isBlank()) {
            Toast.makeText(this, "Primeiro ponha a chave da API Gemini.", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val stream = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        if (stream != null) {
            startFile(stream)
        } else {
            val text = i.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            link.setText(Resolver.extractUrl(text) ?: text)
            AppState.update { it.copy(status = "Link recebido. Toque em \"Transcrever episódio\" (pode escolher só uma parte, em minutos).", error = false) }
        }
        i.action = null
    }

    override fun onStart() {
        super.onStart()
        watch = ui.launch { AppState.flow.collect { render(it) } }
    }

    override fun onStop() {
        watch?.cancel()
        super.onStop()
    }

    private fun render(s: UiState) {
        val idle = !s.busy && !s.recording
        btnGo.isEnabled = idle
        btnFile.isEnabled = idle
        btnRec.isEnabled = !s.busy
        btnRec.text = if (s.recording) "Parar gravação e transcrever" else "Gravar pelo microfone"
        btnCancel.visibility = if (s.busy || s.recording) View.VISIBLE else View.GONE
        status.text = s.status
        status.setTextColor(if (s.error) Color.rgb(180, 0, 0) else Color.rgb(60, 60, 60))
        titleView.text = s.title
        if (transcript.text.toString() != s.transcript) transcript.text = s.transcript
        actions.visibility = if (s.transcript.isNotBlank()) View.VISIBLE else View.GONE
    }

    private fun minutes(e: EditText): Double? =
        e.text.toString().replace(',', '.').trim().toDoubleOrNull()?.takeIf { it >= 0 }?.times(60)

    private fun startLink() {
        val text = link.text.toString().trim()
        if (text.isBlank()) {
            Toast.makeText(this, "Cole o link do episódio ou partilhe-o a partir do Spotify.", Toast.LENGTH_LONG).show()
            return
        }
        if (Prefs(this).apiKey.isBlank()) { startActivity(Intent(this, SettingsActivity::class.java)); return }
        val f = minutes(fromMin)
        val t = minutes(toMin)
        if (f != null && t != null && t <= f) {
            Toast.makeText(this, "O fim tem de ser depois do início.", Toast.LENGTH_LONG).show()
            return
        }
        WorkService.send(this, WorkService.ACTION_LINK) {
            putExtra(WorkService.EXTRA_ARG, text)
            f?.let { putExtra(WorkService.EXTRA_FROM, it) }
            t?.let { putExtra(WorkService.EXTRA_TO, it) }
        }
    }

    private fun startFile(uri: Uri) {
        if (Prefs(this).apiKey.isBlank()) { startActivity(Intent(this, SettingsActivity::class.java)); return }
        AppState.update { UiState(busy = true, status = "A copiar o ficheiro…") }
        val f = minutes(fromMin)
        val t = minutes(toMin)
        ui.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    var name = "audio"
                    contentResolver.query(uri, null, null, null, null)?.use { c ->
                        val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
                    }
                    val ext = name.substringAfterLast('.', "mp3").take(5)
                    val dest = File(cacheDir, "entrada.$ext")
                    cacheDir.listFiles { x -> x.name.startsWith("entrada.") }?.forEach { it.delete() }
                    contentResolver.openInputStream(uri)!!.use { input -> dest.outputStream().use { input.copyTo(it) } }
                    dest to name.substringBeforeLast('.')
                } catch (e: Exception) {
                    null
                }
            }
            if (res == null) {
                AppState.update { UiState(status = "Não consegui ler o ficheiro.", error = true) }
                return@launch
            }
            AppState.update { it.copy(busy = false) }
            WorkService.send(this@MainActivity, WorkService.ACTION_FILE) {
                putExtra(WorkService.EXTRA_ARG, res.first.absolutePath)
                putExtra(WorkService.EXTRA_TITLE, res.second)
                f?.let { putExtra(WorkService.EXTRA_FROM, it) }
                t?.let { putExtra(WorkService.EXTRA_TO, it) }
            }
        }
    }

    private fun toggleRec() {
        if (AppState.flow.value.recording) {
            WorkService.send(this, WorkService.ACTION_REC_STOP)
            return
        }
        if (Prefs(this).apiKey.isBlank()) { startActivity(Intent(this, SettingsActivity::class.java)); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingRec = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Gravar pelo microfone")
            .setMessage("Ponha o podcast a tocar no altifalante do telemóvel (sem auscultadores nem Bluetooth), perto do microfone. " +
                "Depois de começar pode voltar ao Spotify. Para parar, volte aqui ou use o botão na notificação.")
            .setPositiveButton("Começar") { _, _ -> WorkService.send(this, WorkService.ACTION_REC_START) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && pendingRec) toggleRec()
            else Toast.makeText(this, "Sem autorização para usar o microfone.", Toast.LENGTH_LONG).show()
            pendingRec = false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE && resultCode == RESULT_OK) data?.data?.let { startFile(it) }
    }

    private fun copy() {
        val text = AppState.flow.value.transcript
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Transcrição", text))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Copiado (${text.length} caracteres)", Toast.LENGTH_SHORT).show()
    }

    private fun share() {
        val text = AppState.flow.value.transcript
        val i = Intent(Intent.ACTION_SEND)
        if (text.length < 100_000) {
            i.type = "text/plain"
            i.putExtra(Intent.EXTRA_TEXT, text)
        } else {
            val f = File(cacheDir, "partilha/transcricao.txt").apply { parentFile?.mkdirs(); writeText(text) }
            val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
            i.type = "text/plain"
            i.putExtra(Intent.EXTRA_STREAM, uri)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(i, "Partilhar transcrição"))
    }

    private fun showHistory() {
        val files = Store.list(this)
        if (files.isEmpty()) {
            Toast.makeText(this, "Ainda não há transcrições guardadas.", Toast.LENGTH_SHORT).show()
            return
        }
        val names = files.map { it.nameWithoutExtension.replace('_', ' ') }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Transcrições anteriores")
            .setItems(names) { _, w ->
                val f = files[w]
                AlertDialog.Builder(this)
                    .setTitle(names[w])
                    .setItems(arrayOf("Abrir", "Apagar")) { _, op ->
                        if (op == 0) {
                            AppState.update { it.copy(transcript = f.readText(), title = "", status = "", error = false) }
                        } else {
                            confirmDelete("Apagar esta transcrição?", listOf(f))
                        }
                    }
                    .setNegativeButton("Voltar") { _, _ -> showHistory() }
                    .show()
            }
            .setNeutralButton("Apagar todas") { _, _ -> confirmDelete("Apagar as ${files.size} transcrições?", files) }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun confirmDelete(question: String, files: List<File>) {
        AlertDialog.Builder(this)
            .setMessage(question)
            .setPositiveButton("Apagar") { _, _ ->
                val shown = AppState.flow.value.transcript
                var removedShown = false
                for (f in files) {
                    if (f.exists() && f.readText() == shown) removedShown = true
                    f.delete()
                }
                if (removedShown && !AppState.flow.value.busy) {
                    AppState.update { it.copy(transcript = "", title = "", status = "Apagado.", error = false) }
                } else {
                    Toast.makeText(this, "Apagado.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Anteriores")
        menu.add(0, 2, 1, "Definições")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> showHistory()
            2 -> startActivity(Intent(this, SettingsActivity::class.java))
        }
        return true
    }

    companion object {
        private const val REQ_FILE = 10
        private const val REQ_MIC = 11
        private const val REQ_NOTIF = 12
    }
}
