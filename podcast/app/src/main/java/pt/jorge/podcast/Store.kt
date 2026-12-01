package pt.jorge.podcast

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("prefs", Context.MODE_PRIVATE)
    var apiKey: String
        get() = sp.getString("key", "") ?: ""
        set(v) = sp.edit().putString("key", v.trim()).apply()
    /** Vazio = escolher automaticamente. */
    var model: String
        get() = sp.getString("model", "") ?: ""
        set(v) = sp.edit().putString("model", v.trim()).apply()
}

/** Estado partilhado entre o serviço e o ecrã. */
data class UiState(
    val busy: Boolean = false,
    val recording: Boolean = false,
    val status: String = "",
    val title: String = "",
    val transcript: String = "",
    val error: Boolean = false,
)

object AppState {
    val flow = MutableStateFlow(UiState())
    fun update(f: (UiState) -> UiState) {
        flow.value = f(flow.value)
    }
}

/** Transcrições guardadas (pasta interna da app). */
object Store {
    private fun dir(ctx: Context) = File(ctx.filesDir, "transcricoes").apply { mkdirs() }

    fun save(ctx: Context, title: String, text: String, existing: File?): File {
        val f = existing ?: run {
            val stamp = SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Date())
            val safe = title.replace(Regex("[^\\p{L}\\p{N} _-]+"), "").trim().take(60).ifBlank { "transcricao" }
            File(dir(ctx), "${stamp}_$safe.txt")
        }
        f.writeText(text)
        return f
    }

    fun list(ctx: Context): List<File> =
        dir(ctx).listFiles { f -> f.name.endsWith(".txt") }?.sortedByDescending { it.name } ?: emptyList()

    fun last(ctx: Context): File? = list(ctx).firstOrNull()
}
