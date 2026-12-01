package pt.jorge.podcast

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class SettingsActivity : Activity() {

    private lateinit var key: EditText
    private lateinit var model: EditText

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = Prefs(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        fun label(t: String) = TextView(this).apply {
            text = t; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(14), 0, dp(2))
        }
        fun hint(t: String) = TextView(this).apply { text = t; textSize = 13f }
        fun btn(t: String, f: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { f() } }

        root.addView(label("Chave da API Gemini"))
        key = EditText(this).apply {
            setText(prefs.apiKey)
            hint = "AIza…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        root.addView(key)
        root.addView(hint("Pode usar a mesma chave da app Jornais em Voz."))
        root.addView(btn("Obter chave grátis (Google AI Studio)") {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
        })

        root.addView(label("Modelo Gemini"))
        model = EditText(this).apply { setText(prefs.model); hint = "automático" }
        root.addView(model)
        root.addView(hint("Deixe vazio para escolher automaticamente o melhor modelo \"flash\" disponível (se o limite diário acabar, passa para outro)."))
        root.addView(btn("Testar chave e ver modelos") { test() })

        root.addView(btn("Guardar") { save(); finish() })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun save() {
        val p = Prefs(this)
        p.apiKey = key.text.toString()
        p.model = model.text.toString()
    }

    override fun onPause() {
        save()
        super.onPause()
    }

    private fun test() {
        val k = key.text.toString().trim()
        if (k.isBlank()) { Toast.makeText(this, "Escreva a chave primeiro.", Toast.LENGTH_SHORT).show(); return }
        Toast.makeText(this, "A testar…", Toast.LENGTH_SHORT).show()
        thread {
            val res = try {
                Result.success(Gemini.rankModels(Gemini(k, "").listModels()))
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                res.onSuccess { list ->
                    if (list.isEmpty()) {
                        Toast.makeText(this, "A chave funciona, mas não há modelos flash.", Toast.LENGTH_LONG).show()
                        return@onSuccess
                    }
                    val items = (listOf("Automático (recomendado)") + list).toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle("Chave válida. Escolha o modelo:")
                        .setItems(items) { _, w -> model.setText(if (w == 0) "" else list[w - 1]) }
                        .show()
                }.onFailure {
                    Toast.makeText(this, it.message ?: "Erro", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
