package pt.jorge.podcast

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/** Erro que não vale a pena repetir. */
class FatalError(msg: String) : Exception(msg)

private class BadRequest(msg: String) : Exception(msg)
private class DailyLimit(msg: String) : Exception(msg)

class Gemini(private val apiKey: String, preferredModel: String) {

    var onStatus: (String) -> Unit = {}
    var cancelled: () -> Boolean = { false }

    /** Ligação em curso, para poder ser cortada quando se cancela. */
    @Volatile private var current: HttpURLConnection? = null

    /** Corta já o pedido em curso (chamado de outra thread ao cancelar). */
    fun abort() {
        try { current?.disconnect() } catch (_: Exception) {}
    }

    private val base = "https://generativelanguage.googleapis.com/v1beta"
    private val models = mutableListOf<String>()
    private var thinking = 0 // 0 = thinkingLevel, 1 = thinkingBudget, 2 = nada
    private var maxTokens = 65536

    init {
        if (preferredModel.isNotBlank()) models += preferredModel.trim()
    }

    val model: String get() = models.firstOrNull() ?: "?"

    /** Escolhe os modelos a usar (o preferido primeiro e alternativas para quando se esgota o limite). */
    fun prepare() {
        val avail = listModels()
        val ranked = rankModels(avail)
        if (models.isEmpty() && ranked.isEmpty()) throw FatalError("Não há modelos Gemini disponíveis com esta chave.")
        for (m in ranked) if (m !in models) models += m
    }

    fun listModels(): List<String> {
        val conn = open("$base/models?pageSize=200", "GET")
        try {
            val code = conn.responseCode
            val body = readBody(conn, code)
            if (code != 200) throw FatalError(describeError(code, body))
            val arr = JSONObject(body).optJSONArray("models") ?: JSONArray()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                val methods = m.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
                if (methods.contains("generateContent")) out += m.optString("name").removePrefix("models/")
            }
            return out
        } finally {
            conn.disconnect()
        }
    }

    // ---------- ficheiros ----------

    /** Envia o ficheiro para o Gemini (Files API). Devolve (uri, nome). */
    fun upload(file: File, mime: String, label: String): Pair<String, String> {
        var last: Exception? = null
        for (attempt in 0 until 3) {
            try {
                return uploadOnce(file, mime, label)
            } catch (e: FatalError) {
                throw e
            } catch (e: IOException) {
                last = e
                onStatus("$label: erro no envio (${e.message}), nova tentativa")
                Thread.sleep(5_000L * (attempt + 1))
            }
        }
        throw IOException("Não foi possível enviar o áudio: ${last?.message}")
    }

    private fun uploadOnce(file: File, mime: String, label: String): Pair<String, String> {
        val size = file.length()
        val start = open("https://generativelanguage.googleapis.com/upload/v1beta/files", "POST")
        val uploadUrl: String
        try {
            start.doOutput = true
            start.setRequestProperty("X-Goog-Upload-Protocol", "resumable")
            start.setRequestProperty("X-Goog-Upload-Command", "start")
            start.setRequestProperty("X-Goog-Upload-Header-Content-Length", size.toString())
            start.setRequestProperty("X-Goog-Upload-Header-Content-Type", mime)
            start.setRequestProperty("Content-Type", "application/json")
            start.outputStream.use {
                it.write(JSONObject().put("file", JSONObject().put("display_name", file.name)).toString().toByteArray())
            }
            val code = start.responseCode
            if (code !in 200..299) throw FatalError(describeError(code, readBody(start, code)))
            uploadUrl = start.getHeaderField("X-Goog-Upload-URL") ?: throw IOException("Sem endereço de envio")
        } finally {
            start.disconnect()
        }
        val up = URL(uploadUrl).openConnection() as HttpURLConnection
        current = up
        val json: JSONObject
        try {
            up.requestMethod = "POST"
            up.doOutput = true
            up.connectTimeout = 30_000
            up.readTimeout = 300_000
            up.setFixedLengthStreamingMode(size)
            up.setRequestProperty("X-Goog-Upload-Offset", "0")
            up.setRequestProperty("X-Goog-Upload-Command", "upload, finalize")
            up.outputStream.use { out ->
                file.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = 0L
                    while (true) {
                        if (cancelled()) throw InterruptedException()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - last > 1_000_000) {
                            last = done
                            onStatus("$label: a enviar para o Gemini ${done * 100 / size}%")
                        }
                    }
                }
            }
            val code = up.responseCode
            val body = readBody(up, code)
            if (code !in 200..299) throw IOException("envio: erro $code ${shortMessage(body)}")
            json = JSONObject(body).getJSONObject("file")
        } finally {
            up.disconnect()
        }
        val name = json.getString("name")
        val uri = json.getString("uri")
        var state = json.optString("state")
        val t0 = System.currentTimeMillis()
        while (state == "PROCESSING") {
            if (System.currentTimeMillis() - t0 > 10 * 60_000) throw IOException("O Gemini demorou demasiado a preparar o áudio")
            if (cancelled()) throw InterruptedException()
            onStatus("$label: o Gemini está a preparar o áudio…")
            Thread.sleep(3_000)
            val c = open("$base/$name", "GET")
            try {
                val code = c.responseCode
                val body = readBody(c, code)
                if (code == 200) state = JSONObject(body).optString("state")
            } finally {
                c.disconnect()
            }
        }
        if (state == "FAILED") throw FatalError("O Gemini não conseguiu ler este ficheiro de áudio.")
        return uri to name
    }

    fun delete(name: String) {
        try {
            val c = open("$base/$name", "DELETE")
            c.responseCode
            c.disconnect()
        } catch (_: Exception) {
        }
    }

    // ---------- transcrição ----------

    /**
     * Transcreve um áudio já enviado. Os tempos devolvidos são somados a [offsetSec].
     * Se [winFrom]/[winTo] forem dados (segundos desde o início do ficheiro), só transcreve esse intervalo.
     */
    fun transcribe(
        fileUri: String, mime: String, label: String, context: String, speakers: String,
        offsetSec: Double, winFrom: Double?, winTo: Double?,
    ): String {
        val result = StringBuilder()
        var from = winFrom
        for (round in 0 until 8) {
            if (cancelled()) throw InterruptedException()
            val prompt = prompt(context, speakers, from, winTo)
            val (text, finish) = generate(fileUri, mime, prompt, label)
            val shifted = shiftTimes(text.trim(), offsetSec)
            if (finish != "MAX_TOKENS") {
                result.append(shifted)
                break
            }
            // Resposta cortada: guardar até ao último parágrafo completo e continuar a partir dele.
            val lastTs = Regex("\\[(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\]").findAll(text).lastOrNull()
            val lastSec = lastTs?.let { tsToSec(it) }
            if (lastTs == null || lastSec == null || (from != null && lastSec <= from + 5)) {
                result.append(shifted)
                break
            }
            val keep = text.substring(0, lastTs.range.first).trim()
            result.append(shiftTimes(keep, offsetSec)).append("\n\n")
            from = lastSec
            onStatus("$label: resposta longa, a continuar a partir de ${fmt(lastSec + offsetSec)}")
        }
        return result.toString().trim()
    }

    private fun prompt(context: String, speakers: String, from: Double?, to: Double?): String {
        val range = when {
            from != null && to != null -> "Transcreve APENAS a parte entre ${fmt(from)} e ${fmt(to)} deste áudio (começa na primeira frase que começa a partir de ${fmt(from)} e pára na última frase que começa antes de ${fmt(to)}). Os tempos são contados desde o início do ficheiro.\n"
            from != null -> "Transcreve APENAS a parte a partir de ${fmt(from)} até ao fim deste áudio (começa na primeira frase que começa a partir de ${fmt(from)}). Os tempos são contados desde o início do ficheiro.\n"
            else -> ""
        }
        val sp = if (speakers.isNotBlank()) "Oradores já identificados em partes anteriores: $speakers. Usa os mesmos nomes quando forem as mesmas pessoas.\n" else ""
        return """
$context
${range}Transcreve integralmente o que é dito, palavra a palavra, na língua em que é falado. Não resumas, não saltes partes, não corrijas o que as pessoas dizem e não acrescentes comentários teus.
Faz um parágrafo novo sempre que muda o orador ou o assunto. No início de cada parágrafo põe o tempo em que começa, no formato [mm:ss] (ou [h:mm:ss] depois de uma hora), contado desde o início deste ficheiro.
Quando muda o orador, escreve o nome dele a seguir ao tempo: o nome verdadeiro, se for dito no áudio, senão "Orador 1", "Orador 2", etc. Exemplo: [03:15] Ana: ...
Ignora música e silêncios. Se houver publicidade, escreve só [Publicidade].
$sp
Responde só com a transcrição.
""".trim()
    }

    private fun generate(fileUri: String, mime: String, prompt: String, label: String): Pair<String, String> {
        while (true) {
            val gen = JSONObject().apply {
                put("maxOutputTokens", maxTokens)
                put("temperature", 0.2)
                when (thinking) {
                    0 -> put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
                    1 -> put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                }
            }
            val body = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray()
                        .put(JSONObject().put("file_data", JSONObject().put("mime_type", mime).put("file_uri", fileUri)))
                        .put(JSONObject().put("text", prompt)))
                }))
                put("generationConfig", gen)
            }
            try {
                val resp = postWithRetry(body.toString(), label)
                val cand = resp.optJSONArray("candidates")?.optJSONObject(0)
                    ?: throw IOException("Resposta vazia do Gemini" +
                        (resp.optJSONObject("promptFeedback")?.optString("blockReason")?.let { " ($it)" } ?: ""))
                val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
                val sb = StringBuilder()
                for (i in 0 until parts.length()) {
                    val p = parts.getJSONObject(i)
                    if (p.optBoolean("thought", false)) continue
                    sb.append(p.optString("text"))
                }
                return sb.toString() to cand.optString("finishReason")
            } catch (e: BadRequest) {
                val m = e.message.orEmpty()
                when {
                    thinking < 2 && m.contains("think", true) -> thinking++
                    maxTokens > 8192 && (m.contains("max_output_tokens", true) || m.contains("maxOutputTokens", true) || m.contains("output token", true)) -> maxTokens = 8192
                    else -> throw FatalError("O Gemini recusou o pedido: $m")
                }
            } catch (e: DailyLimit) {
                if (models.size > 1) {
                    val old = models.removeAt(0)
                    onStatus("Limite diário do $old atingido, a mudar para ${models[0]}")
                    thinking = 0
                    maxTokens = 65536
                } else if (e.message == "modelo inexistente") {
                    throw FatalError("O modelo $model não existe. Deixe o campo Modelo vazio nas Definições.")
                } else {
                    throw FatalError("Atingiu o limite diário gratuito do Gemini. Tente amanhã.")
                }
            }
        }
    }

    private fun postWithRetry(body: String, label: String): JSONObject {
        var lastError = "erro desconhecido"
        var busy = 0
        for (attempt in 0 until 10) {
            if (cancelled()) throw InterruptedException()
            val useModel = if (busy >= 2 && busy % 2 == 0 && models.size > 1) models[1] else model
            if (attempt > 0) onStatus("$label: tentativa ${attempt + 1} com $useModel, à espera do Gemini…")
            val conn = open("$base/models/$useModel:generateContent", "POST")
            try {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val text = readBody(conn, code)
                when {
                    code == 200 -> return JSONObject(text)
                    code == 429 -> {
                        if (text.contains("PerDay", true) || text.contains("per day", true)) throw DailyLimit(text)
                        val secs = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull()
                            ?: (30L * (attempt + 1))
                        lastError = "limite por minuto"
                        onStatus("$label: limite por minuto do Gemini, a aguardar ${secs + 2} s")
                        sleepChecked((secs + 2) * 1000)
                    }
                    code == 404 -> throw DailyLimit("modelo inexistente") // passa para o modelo seguinte
                    code >= 500 -> {
                        busy++
                        lastError = "Gemini indisponível ($code)"
                        onStatus("$label: Gemini ocupado ($code), nova tentativa")
                        sleepChecked(10_000L * busy.coerceAtMost(4))
                    }
                    code == 400 -> {
                        if (text.contains("API key", true) || text.contains("API_KEY", true)) {
                            throw FatalError("A chave da API Gemini não é válida. Verifique-a nas Definições.")
                        }
                        throw BadRequest(shortMessage(text))
                    }
                    else -> throw FatalError(describeError(code, text))
                }
            } catch (e: SocketTimeoutException) {
                if (cancelled()) throw InterruptedException()
                lastError = "o Gemini não respondeu a tempo"
                onStatus("$label: o Gemini demorou demasiado, nova tentativa")
            } catch (e: IOException) {
                if (cancelled()) throw InterruptedException()
                lastError = e.message ?: "erro de rede"
                onStatus("$label: erro de rede ($lastError), nova tentativa")
                sleepChecked(5_000L * (attempt + 1))
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("Falhou após várias tentativas: $lastError")
    }

    private fun sleepChecked(ms: Long) {
        var left = ms
        while (left > 0) {
            if (cancelled()) throw InterruptedException()
            Thread.sleep(minOf(left, 1000))
            left -= 1000
        }
    }

    private fun describeError(code: Int, text: String): String = when (code) {
        401, 403 -> "A chave da API Gemini não é válida ou não tem permissão. Verifique-a nas Definições."
        else -> "Erro $code do Gemini: ${shortMessage(text)}"
    }

    private fun shortMessage(text: String): String = try {
        JSONObject(text).optJSONObject("error")?.optString("message")?.take(300) ?: text.take(300)
    } catch (e: Exception) {
        text.take(300)
    }

    private fun open(url: String, method: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 30_000
        conn.readTimeout = 600_000
        conn.setRequestProperty("x-goog-api-key", apiKey)
        current = conn
        return conn
    }

    private fun readBody(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
    }

    companion object {
        /** Ordena os modelos: "flash" mais recente primeiro, depois "flash-lite". */
        fun rankModels(avail: List<String>): List<String> {
            fun ver(m: String) = Regex("gemini-(\\d+(?:\\.\\d+)?)").find(m)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            val bad = listOf("image", "tts", "live", "audio", "embedding", "thinking", "exp", "computer", "robotics", "8b")
            val ok = avail.filter { m -> m.startsWith("gemini") && m.contains("flash") && bad.none { m.contains(it) } }
            val flash = ok.filter { Regex("^gemini-[\\d.]+-flash$").matches(it) }.sortedByDescending { ver(it) }
            val latest = ok.filter { it == "gemini-flash-latest" }
            val lite = ok.filter { Regex("^gemini-[\\d.]+-flash-lite$").matches(it) }.sortedByDescending { ver(it) }
            val liteLatest = ok.filter { it == "gemini-flash-lite-latest" }
            val rest = ok.filter { it !in flash && it !in latest && it !in lite && it !in liteLatest && !it.contains("preview") }
            return (flash + latest + lite + liteLatest + rest).distinct()
        }

        fun fmt(sec: Double): String {
            val s = sec.toLong().coerceAtLeast(0)
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
            else "%02d:%02d".format(s / 60, s % 60)
        }

        private fun tsToSec(m: MatchResult): Double? {
            val a = m.groupValues[1].toIntOrNull() ?: return null
            val b = m.groupValues[2].toIntOrNull() ?: return null
            val c = m.groupValues[3]
            return if (c.isEmpty()) (a * 60 + b).toDouble() else (a * 3600 + b * 60 + (c.toIntOrNull() ?: 0)).toDouble()
        }

        /** Soma [offset] segundos a todos os tempos [mm:ss] / [h:mm:ss] do texto. */
        fun shiftTimes(text: String, offset: Double): String =
            Regex("\\[(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\]").replace(text) { m ->
                val s = tsToSec(m) ?: return@replace m.value
                "[" + fmt(s + offset) + "]"
            }

        /** Nomes dos oradores que aparecem na transcrição ("[mm:ss] Nome: ..."). */
        fun speakers(text: String): List<String> =
            Regex("\\]\\s*([^:\\n\\[\\]]{2,40}):").findAll(text).map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() && it != "Publicidade" }.distinct().take(12).toList()
    }
}
