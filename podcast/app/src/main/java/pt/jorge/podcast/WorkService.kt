package pt.jorge.podcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

class WorkService : Service() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null
    private var timerJob: Job? = null
    @Volatile private var cancelFlag = false
    @Volatile private var gemini: Gemini? = null
    @Volatile private var token = 0
    private var recorder: MediaRecorder? = null
    private var recFile: File? = null
    private var recStart = 0L
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REC_START -> startRecording()
            ACTION_REC_STOP -> stopRecording()
            ACTION_CANCEL -> cancelAll()
            ACTION_LINK, ACTION_FILE -> {
                goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, "A preparar…")
                if (job?.isActive == true) return START_NOT_STICKY
                val arg = intent.getStringExtra(EXTRA_ARG) ?: return START_NOT_STICKY
                val from = intent.getDoubleExtra(EXTRA_FROM, -1.0).takeIf { it >= 0 }
                val to = intent.getDoubleExtra(EXTRA_TO, -1.0).takeIf { it > 0 }
                runJob(intent.action == ACTION_LINK, arg, intent.getStringExtra(EXTRA_TITLE).orEmpty(), from, to)
            }
            else -> if (job?.isActive != true && recorder == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------- gravação pelo microfone ----------

    private fun startRecording() {
        if (recorder != null || job?.isActive == true) return
        try {
            goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, "A gravar pelo microfone…")
        } catch (e: Exception) {
            AppState.update { it.copy(status = "Não foi possível usar o microfone: ${e.message}", error = true) }
            stopSelf()
            return
        }
        val f = File(cacheDir, "gravacao.ogg")
        f.delete()
        try {
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.OGG)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(48000)
            r.setAudioEncodingBitRate(32000)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            recFile = f
            recStart = System.currentTimeMillis()
        } catch (e: Exception) {
            AppState.update { it.copy(status = "Erro ao gravar: ${e.message}", error = true) }
            stopForegroundNow()
            return
        }
        acquireWake()
        AppState.update { it.copy(recording = true, busy = false, error = false, status = "A gravar 00:00") }
        timerJob = scope.launch {
            while (isActive) {
                val s = (System.currentTimeMillis() - recStart) / 1000.0
                val t = "A gravar ${Gemini.fmt(s)} - ponha o podcast a tocar no altifalante"
                AppState.update { it.copy(status = t) }
                notifyProgress("A gravar ${Gemini.fmt(s)}")
                delay(1000)
            }
        }
    }

    private fun stopRecording() {
        val r = recorder ?: return
        timerJob?.cancel()
        recorder = null
        try { r.stop() } catch (_: Exception) {}
        r.release()
        releaseWake()
        AppState.update { it.copy(recording = false) }
        val f = recFile ?: return
        if (f.length() < 2000) {
            AppState.update { it.copy(status = "A gravação ficou vazia.", error = true) }
            stopForegroundNow()
            return
        }
        val stamp = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US).format(java.util.Date(recStart))
        runJob(false, f.absolutePath, "Gravação de $stamp", null, null)
    }

    // ---------- transcrição ----------

    private fun runJob(isLink: Boolean, arg: String, givenTitle: String, from: Double?, to: Double?) {
        cancelFlag = false
        val myToken = ++token
        AppState.update { UiState(busy = true, status = "A começar…") }
        job = scope.launch {
            acquireWake()
            var lastText = "A começar…"
            var lastTime = System.currentTimeMillis()
            // Mostra há quanto tempo está à espera, para se ver que a app não parou.
            val ticker = launch {
                while (isActive) {
                    delay(5000)
                    val secs = (System.currentTimeMillis() - lastTime) / 1000
                    if (secs >= 15 && token == myToken && !cancelFlag) {
                        val t = "$lastText\n(à espera há ${if (secs >= 60) "${secs / 60} min ${secs % 60} s" else "$secs s"})"
                        AppState.update { it.copy(status = t) }
                    }
                }
            }
            var saved: File? = null
            var header = ""
            val body = StringBuilder()
            var title = givenTitle
            fun status(s: String) {
                if (token != myToken || cancelFlag) return
                lastText = s
                lastTime = System.currentTimeMillis()
                AppState.update { it.copy(status = s) }
                notifyProgress(s)
            }
            fun publish() {
                val full = header + body.toString().trim()
                if (token == myToken) AppState.update { it.copy(transcript = full, title = title) }
                if (body.isNotBlank()) saved = Store.save(this@WorkService, title, full, saved)
            }
            try {
                val prefs = Prefs(this@WorkService)
                if (prefs.apiKey.isBlank()) throw FatalError("Falta a chave da API Gemini (Definições).")
                val work = File(cacheDir, "trabalho").apply { deleteRecursively(); mkdirs() }

                // 1. Obter o áudio
                val audio: File
                var show = ""
                if (isLink) {
                    status("A procurar o episódio…")
                    Resolver.log = { android.util.Log.i("Resolver", it) }
                    val ep = Resolver.resolve(arg)
                    title = ep.title
                    show = ep.show
                    AppState.update { it.copy(title = title) }
                    val ext = ep.audioUrl.substringBefore('?').substringAfterLast('.', "mp3").lowercase().take(4)
                    audio = File(work, "episodio.$ext")
                    Net.download(ep.audioUrl, audio, { cancelFlag }) { done, total ->
                        val mb = "%.1f".format(done / 1_048_576.0)
                        status(if (total > 0) "A descarregar o episódio: $mb MB de ${"%.1f".format(total / 1_048_576.0)} MB" else "A descarregar o episódio: $mb MB")
                    }
                } else {
                    audio = File(arg)
                    if (title.isBlank()) title = audio.nameWithoutExtension
                }
                val mime = mimeOf(audio)
                header = buildString {
                    if (show.isNotBlank()) append("Podcast: $show\n")
                    append("Episódio: $title\n")
                    if (from != null || to != null) {
                        append("Excerto: ${Gemini.fmt(from ?: 0.0)} a ${to?.let { Gemini.fmt(it) } ?: "fim"}\n")
                    }
                    append("(Transcrição automática feita com o Gemini; pode ter erros.)\n\n")
                }
                val context = if (show.isNotBlank() || title.isNotBlank())
                    "Este áudio é de um podcast. Podcast: \"$show\". Episódio: \"$title\"." else "Este áudio é de um podcast."

                // 2. Preparar o Gemini
                status("A ligar ao Gemini…")
                val g = Gemini(prefs.apiKey, prefs.model)
                g.onStatus = { status(it) }
                g.cancelled = { cancelFlag }
                gemini = g
                g.prepare()

                // 3. Transcrever
                val pieces = if (mime == "audio/mpeg") {
                    status("A dividir o áudio em partes…")
                    Mp3Split.split(audio, File(work, "partes"), PIECE_SEC, from, to)
                } else null

                if (pieces != null) {
                    if (pieces.isEmpty()) throw FatalError("O intervalo escolhido está fora da duração do episódio.")
                    for ((i, p) in pieces.withIndex()) {
                        if (cancelFlag) throw InterruptedException()
                        val label = "Parte ${i + 1} de ${pieces.size} (${Gemini.fmt(p.startSec)}-${Gemini.fmt(p.endSec)})"
                        status("$label: a enviar para o Gemini…")
                        val (uri, name) = g.upload(p.file, mime, label)
                        status("$label: a transcrever…")
                        val txt = g.transcribe(uri, mime, label, context, Gemini.speakers(body.toString()).joinToString(", "),
                            p.startSec, null, null)
                        g.delete(name)
                        p.file.delete()
                        body.append(txt).append("\n\n")
                        publish()
                    }
                } else {
                    val dur = durationOf(audio)
                    status("A enviar o áudio para o Gemini…")
                    val (uri, name) = g.upload(audio, mime, "Áudio")
                    val a = from ?: 0.0
                    val b = to ?: dur
                    if ((b == null || b - a <= PIECE_SEC * 1.25) && from == null && to == null) {
                        status("A transcrever…")
                        body.append(g.transcribe(uri, mime, "Áudio", context, "", 0.0, null, null))
                        publish()
                    } else {
                        val end = b ?: (a + PIECE_SEC)
                        var s = a
                        val n = Math.ceil((end - a) / PIECE_SEC).toInt().coerceAtLeast(1)
                        var i = 1
                        while (s < end - 1) {
                            val e = if (end - (s + PIECE_SEC) < PIECE_SEC * 0.25) end else minOf(end, s + PIECE_SEC)
                            val label = "Parte $i de $n (${Gemini.fmt(s)}-${Gemini.fmt(e)})"
                            status("$label: a transcrever…")
                            body.append(g.transcribe(uri, mime, label, context, Gemini.speakers(body.toString()).joinToString(", "), 0.0, s, e))
                                .append("\n\n")
                            publish()
                            s = e
                            i++
                        }
                    }
                    g.delete(name)
                }
                if (body.isBlank()) throw FatalError("O Gemini não devolveu nenhum texto.")
                publish()
                AppState.update { it.copy(busy = false, error = false, status = "Pronto. Toque em Copiar ou Partilhar.") }
                notifyDone("Transcrição pronta", title)
            } catch (e: InterruptedException) {
                // O estado "Cancelado" já foi mostrado ao carregar no botão.
            } catch (e: kotlinx.coroutines.CancellationException) {
            } catch (e: Exception) {
                if (cancelFlag || token != myToken) return@launch
                val msg = when (e) {
                    is FatalError, is NotFoundError -> e.message
                    else -> "Erro: ${e.message ?: e.javaClass.simpleName}"
                }.orEmpty() + if (body.isNotBlank()) "\n(Ficou a parte já transcrita.)" else ""
                AppState.update { it.copy(busy = false, error = true, status = msg) }
                notifyDone("A transcrição falhou", msg.take(120))
            } finally {
                ticker.cancel()
                gemini = null
                if (body.isNotBlank()) publish()
                // Apagar o áudio descarregado/gravado (só fica o texto).
                File(cacheDir, "trabalho").deleteRecursively()
                cacheDir.listFiles { x -> x.name.startsWith("entrada.") || x.name == "gravacao.ogg" }?.forEach { it.delete() }
                releaseWake()
                stopForegroundNow()
            }
        }
    }

    private fun cancelAll() {
        cancelFlag = true
        if (job?.isActive == true) {
            gemini?.abort()
            Net.abort()
            val partial = AppState.flow.value.transcript.isNotBlank()
            AppState.update { it.copy(busy = false, error = false, status = "Cancelado." + if (partial) " Ficou a parte já transcrita." else "") }
        }
        if (recorder != null) {
            timerJob?.cancel()
            try { recorder?.stop() } catch (_: Exception) {}
            recorder?.release()
            recorder = null
            releaseWake()
            AppState.update { it.copy(recording = false, status = "Gravação cancelada.") }
            stopForegroundNow()
        }
    }

    private fun mimeOf(f: File): String {
        val head = ByteArray(12)
        f.inputStream().use { it.read(head) }
        val s = String(head, Charsets.ISO_8859_1)
        return when {
            s.startsWith("ID3") || ((head[0].toInt() and 0xFF) == 0xFF && (head[1].toInt() and 0xE0) == 0xE0) -> "audio/mpeg"
            s.startsWith("OggS") -> "audio/ogg"
            s.substring(4, 8) == "ftyp" -> "audio/mp4"
            s.startsWith("RIFF") -> "audio/wav"
            s.startsWith("fLaC") -> "audio/flac"
            s.startsWith("FORM") -> "audio/aiff"
            else -> when (f.extension.lowercase()) {
                "m4a", "mp4", "aac" -> "audio/mp4"
                "ogg", "opus" -> "audio/ogg"
                "wav" -> "audio/wav"
                else -> "audio/mpeg"
            }
        }
    }

    private fun durationOf(f: File): Double? = try {
        val r = MediaMetadataRetriever()
        r.setDataSource(f.absolutePath)
        val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        r.release()
        ms?.let { it / 1000.0 }
    } catch (e: Exception) {
        null
    }

    // ---------- notificações / primeiro plano ----------

    private fun goForeground(type: Int, text: String) {
        createChannels(this)
        ServiceCompat.startForeground(this, PROGRESS_ID, progressNotif(text), type)
    }

    private fun stopForegroundNow() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun progressNotif(text: String): Notification =
        NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Transcrever Podcast")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .apply {
                if (recorder != null) {
                    val stop = PendingIntent.getService(
                        this@WorkService, 1, Intent(this@WorkService, WorkService::class.java).setAction(ACTION_REC_STOP),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    addAction(R.drawable.ic_notif, "Parar e transcrever", stop)
                }
            }
            .build()

    private var lastNotif = 0L
    private fun notifyProgress(text: String) {
        val now = System.currentTimeMillis()
        if (now - lastNotif < 900) return
        lastNotif = now
        try {
            getSystemService(NotificationManager::class.java).notify(PROGRESS_ID, progressNotif(text))
        } catch (_: Exception) {}
    }

    private fun notifyDone(title: String, text: String) {
        try {
            val n = NotificationCompat.Builder(this, CH_DONE)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openApp())
                .build()
            getSystemService(NotificationManager::class.java).notify(DONE_ID, n)
        } catch (_: Exception) {}
    }

    private fun acquireWake() {
        if (wake?.isHeld == true) return
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "podcast:trabalho").apply { acquire(4 * 3600_000L) }
    }

    private fun releaseWake() {
        try { if (wake?.isHeld == true) wake?.release() } catch (_: Exception) {}
        wake = null
    }

    override fun onDestroy() {
        cancelFlag = true
        scope.cancel()
        recorder?.release()
        releaseWake()
        super.onDestroy()
    }

    companion object {
        const val ACTION_LINK = "link"
        const val ACTION_FILE = "file"
        const val ACTION_REC_START = "rec_start"
        const val ACTION_REC_STOP = "rec_stop"
        const val ACTION_CANCEL = "cancel"
        const val EXTRA_ARG = "arg"
        const val EXTRA_TITLE = "title"
        const val EXTRA_FROM = "from"
        const val EXTRA_TO = "to"
        private const val PIECE_SEC = 20 * 60
        private const val CH_PROGRESS = "progresso"
        private const val CH_DONE = "pronto"
        private const val PROGRESS_ID = 1
        private const val DONE_ID = 2

        fun createChannels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Progresso", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CH_DONE, "Transcrição pronta", NotificationManager.IMPORTANCE_DEFAULT))
        }

        fun send(ctx: Context, action: String, fill: Intent.() -> Unit = {}) {
            val i = Intent(ctx, WorkService::class.java).setAction(action).apply(fill)
            if (action == ACTION_CANCEL || action == ACTION_REC_STOP) ctx.startService(i)
            else ContextCompat.startForegroundService(ctx, i)
        }
    }
}
