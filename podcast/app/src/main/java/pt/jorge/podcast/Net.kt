package pt.jorge.podcast

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Pedidos HTTP simples (sem dependências Android, para poder ser testado no PC). */
object Net {
    @Volatile private var current: HttpURLConnection? = null

    /** Corta já a descarga em curso. */
    fun abort() {
        try { current?.disconnect() } catch (_: Exception) {}
    }

    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** Abre o endereço seguindo os redirecionamentos (também de https para http e vice-versa). */
    fun open(url: String, lang: String = "en", readTimeoutMs: Int = 60_000): HttpURLConnection {
        var current = url
        repeat(12) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 30_000
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept-Language", "$lang;q=0.9")
            current = conn
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("Redirecionamento sem destino ($code)")
                current = URL(URL(current), loc).toString()
                return@repeat
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw HttpError(code, "Erro $code ao abrir ${URL(current).host}")
            }
            return conn
        }
        throw IOException("Demasiados redirecionamentos")
    }

    fun getText(url: String, lang: String = "en"): String {
        val conn = open(url, lang)
        try {
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** Endereço final depois dos redirecionamentos. */
    fun finalUrl(url: String): String {
        val conn = open(url)
        val u = conn.url.toString()
        conn.disconnect()
        return u
    }

    /** Descarrega para [dest]; [onProgress] recebe (bytes lidos, total ou -1). */
    fun download(url: String, dest: File, cancelled: () -> Boolean = { false }, onProgress: (Long, Long) -> Unit) {
        var lastError: Exception? = null
        for (attempt in 0 until 3) {
            try {
                val conn = open(url, readTimeoutMs = 120_000)
                try {
                    val total = conn.contentLengthLong
                    var done = 0L
                    var lastReport = 0L
                    conn.inputStream.use { input ->
                        dest.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (cancelled()) throw InterruptedException()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (done - lastReport > 512 * 1024) {
                                    lastReport = done
                                    onProgress(done, total)
                                }
                            }
                        }
                    }
                    if (total > 0 && done < total) throw IOException("Descarga incompleta")
                    onProgress(done, total)
                    return
                } finally {
                    conn.disconnect()
                }
            } catch (e: HttpError) {
                throw e
            } catch (e: IOException) {
                if (cancelled()) throw InterruptedException()
                lastError = e
                Thread.sleep(3_000L * (attempt + 1))
            }
        }
        throw IOException("Não foi possível descarregar o áudio: ${lastError?.message}")
    }
}

class HttpError(val code: Int, msg: String) : IOException(msg)
