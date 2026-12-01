package pt.jorge.podcast

import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer

class Episode(
    val title: String,
    val show: String,
    val audioUrl: String,
    val durationSec: Int,
    val source: String,
)

class NotFoundError(msg: String) : Exception(msg)

/**
 * Descobre o ficheiro de áudio de um episódio a partir do link partilhado no Spotify:
 * lê o título e o nome do podcast no Spotify e procura o mesmo episódio no feed público
 * (diretório do Apple Podcasts e feed RSS do podcast).
 */
object Resolver {

    var log: (String) -> Unit = {}

    class SpotifyInfo(val title: String, val show: String, val date: String)

    private class Cand(val title: String, val show: String, val url: String, val durationSec: Int, val date: String, val source: String)

    fun extractUrl(text: String): String? =
        Regex("https?://[^\\s\"'<>]+").find(text)?.value?.trimEnd('.', ',', ')', ';')

    fun resolve(text: String): Episode {
        val url = extractUrl(text) ?: throw NotFoundError("Não encontrei nenhum link no texto partilhado.")
        val path = url.substringBefore('?').lowercase()
        if (Regex("\\.(mp3|m4a|aac|ogg|opus|wav)$").containsMatchIn(path)) {
            return Episode("Áudio", "", url, 0, "link direto")
        }
        val id = spotifyEpisodeId(url)
            ?: throw NotFoundError("O link não é de um episódio do Spotify. No Spotify, abra o episódio e use Partilhar → Copiar link (não o link do podcast).")
        val info = spotifyInfo(id)
        log("Spotify: \"${info.title}\" de \"${info.show}\" (${info.date})")
        if (info.title.isBlank()) throw NotFoundError("Não consegui ler o título do episódio no Spotify.")
        return findAudio(info)
            ?: throw NotFoundError(
                "Não encontrei o episódio \"${info.title}\" num feed público. " +
                    "Pode ser exclusivo do Spotify. Nesse caso use \"Gravar pelo microfone\" enquanto o ouve no altifalante."
            )
    }

    fun spotifyEpisodeId(url: String): String? {
        val re = Regex("open\\.spotify\\.com/(?:[a-z-]+/)?(?:embed/)?episode/([A-Za-z0-9]{10,})")
        re.find(url)?.let { return it.groupValues[1] }
        if (!url.contains("spotify")) return null
        // Links curtos (spotify.link/...): seguir o redirecionamento.
        return try {
            val fin = Net.finalUrl(url)
            re.find(fin)?.groupValues?.get(1) ?: re.find(Net.getText(url))?.groupValues?.get(1)
        } catch (e: Exception) {
            log("link curto: ${e.message}")
            null
        }
    }

    fun spotifyInfo(id: String): SpotifyInfo {
        var title = ""
        var show = ""
        var date = ""
        val epUrl = "https://open.spotify.com/episode/$id"
        try {
            val o = JSONObject(Net.getText("https://open.spotify.com/oembed?url=" + enc(epUrl)))
            title = o.optString("title").trim()
        } catch (e: Exception) {
            log("oembed: ${e.message}")
        }
        try {
            val html = Net.getText(epUrl, "en")
            if (title.isBlank()) title = meta(html, "og:title")
            val desc = meta(html, "og:description").ifBlank { meta(html, "description") }
            show = Regex("(?:episode from|episódio de|episodio de)\\s+(.+?)\\s+(?:on|no|en)\\s+Spotify", RegexOption.IGNORE_CASE)
                .find(desc)?.groupValues?.get(1)?.trim().orEmpty()
            date = meta(html, "music:release_date").take(10)
            if (show.isBlank()) {
                // Ex.: "Título | Podcast on Spotify" não tem o podcast; tentar JSON-LD.
                show = jsonString(html, "partOfSeries", "name")
            }
        } catch (e: Exception) {
            log("página: ${e.message}")
        }
        if (show.isBlank() || title.isBlank() || date.isBlank()) {
            try {
                val html = Net.getText("https://open.spotify.com/embed/episode/$id", "en")
                if (show.isBlank()) show = unescapeJson(Regex("\"subtitle\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(html)?.groupValues?.get(1).orEmpty())
                if (title.isBlank()) title = unescapeJson(Regex("\"title\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(html)?.groupValues?.get(1).orEmpty())
                if (date.isBlank()) date = Regex("\"isoString\"\\s*:\\s*\"(\\d{4}-\\d{2}-\\d{2})").find(html)?.groupValues?.get(1).orEmpty()
            } catch (e: Exception) {
                log("embed: ${e.message}")
            }
        }
        return SpotifyInfo(title, show, date)
    }

    private fun findAudio(info: SpotifyInfo): Episode? {
        val cands = mutableListOf<Cand>()
        val terms = linkedSetOf(info.title.take(100))
        if (info.show.isNotBlank()) terms.add("${info.show} ${info.title}".take(100))
        for (country in listOf("pt", "us", "br")) {
            for (t in terms) {
                cands += itunesEpisodes(t, country)
                pick(info, cands, strict = true)?.let { return it }
            }
        }
        // Procurar no feed RSS do podcast.
        if (info.show.isNotBlank()) {
            for (feed in feedsFor(info.show)) {
                cands += feedEpisodes(feed, info.show)
                pick(info, cands, strict = true)?.let { return it }
            }
        }
        return pick(info, cands, strict = false)
    }

    private fun pick(info: SpotifyInfo, cands: List<Cand>, strict: Boolean): Episode? {
        var best: Cand? = null
        var bestScore = 0.0
        for (c in cands) {
            val ts = similarity(info.title, c.title)
            val ss = if (info.show.isBlank()) 0.5 else similarity(info.show, c.show)
            val sameDay = info.date.isNotBlank() && c.date.startsWith(info.date)
            val ok = when {
                ts >= 0.99 && (ss >= 0.5 || sameDay) -> true
                ts >= 0.8 && ss >= 0.7 -> true
                !strict && ts >= 0.6 && (ss >= 0.7 || sameDay) -> true
                !strict && ts >= 0.99 -> true
                else -> false
            }
            if (!ok) continue
            val score = ts * 2 + ss + (if (sameDay) 0.5 else 0.0)
            if (score > bestScore) { bestScore = score; best = c }
        }
        return best?.let {
            log("Encontrado (${it.source}): \"${it.title}\" / \"${it.show}\"")
            Episode(it.title, it.show.ifBlank { info.show }, it.url, it.durationSec, it.source)
        }
    }

    private fun itunesEpisodes(term: String, country: String): List<Cand> = try {
        val url = "https://itunes.apple.com/search?media=podcast&entity=podcastEpisode&limit=50" +
            "&country=$country&term=" + enc(term)
        val arr = JSONObject(Net.getText(url)).optJSONArray("results")
        val out = mutableListOf<Cand>()
        if (arr != null) for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            val audio = r.optString("episodeUrl")
            if (audio.isBlank()) continue
            out += Cand(
                r.optString("trackName"), r.optString("collectionName"), audio,
                (r.optLong("trackTimeMillis") / 1000).toInt(), r.optString("releaseDate"), "Apple Podcasts"
            )
        }
        log("iTunes ($country) \"$term\": ${out.size} resultados")
        out
    } catch (e: Exception) {
        log("iTunes: ${e.message}")
        emptyList()
    }

    private fun feedsFor(show: String): List<String> {
        val feeds = linkedSetOf<String>()
        for (country in listOf("pt", "us", "br")) {
            try {
                val url = "https://itunes.apple.com/search?media=podcast&entity=podcast&limit=10&country=$country&term=" + enc(show)
                val arr = JSONObject(Net.getText(url)).optJSONArray("results") ?: continue
                for (i in 0 until arr.length()) {
                    val r = arr.getJSONObject(i)
                    if (similarity(show, r.optString("collectionName")) >= 0.7 && r.optString("feedUrl").isNotBlank()) {
                        feeds += r.optString("feedUrl")
                    }
                }
            } catch (e: Exception) {
                log("iTunes podcasts: ${e.message}")
            }
            if (feeds.isNotEmpty()) break
        }
        return feeds.take(3)
    }

    private fun feedEpisodes(feedUrl: String, show: String): List<Cand> = try {
        val xml = Net.getText(feedUrl)
        val out = mutableListOf<Cand>()
        for (item in xml.split(Regex("<item[\\s>]")).drop(1)) {
            val body = item.substringBefore("</item>")
            val title = clean(Regex("<title[^>]*>(.*?)</title>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1).orEmpty())
            val enc = Regex("<enclosure[^>]*?url\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1)
                ?: continue
            val dur = parseDuration(clean(Regex("<itunes:duration>(.*?)</itunes:duration>").find(body)?.groupValues?.get(1).orEmpty()))
            out += Cand(title, show, decodeEntities(enc), dur, "", "feed RSS")
        }
        log("Feed $feedUrl: ${out.size} episódios")
        out
    } catch (e: Exception) {
        log("feed: ${e.message}")
        emptyList()
    }

    // ---------- utilitários ----------

    fun normalize(s: String): String {
        val n = Normalizer.normalize(decodeEntities(s).lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
        return n.replace(Regex("[^a-z0-9]+"), " ").trim()
    }

    fun similarity(a: String, b: String): Double {
        val na = normalize(a)
        val nb = normalize(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        val ta = na.split(' ').toSet()
        val tb = nb.split(' ').toSet()
        val common = ta.intersect(tb).size.toDouble()
        return common / maxOf(ta.size, tb.size)
    }

    private fun parseDuration(s: String): Int {
        if (s.isBlank()) return 0
        val p = s.split(':').mapNotNull { it.trim().toDoubleOrNull() }
        return p.fold(0.0) { acc, v -> acc * 60 + v }.toInt()
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun clean(s: String): String =
        decodeEntities(s.replace("<![CDATA[", "").replace("]]>", "")).trim()

    private fun meta(html: String, key: String): String {
        val k = Regex.escape(key)
        val r1 = Regex("<meta[^>]+(?:property|name)\\s*=\\s*\"$k\"[^>]*?content\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE)
        val r2 = Regex("<meta[^>]+content\\s*=\\s*\"([^\"]*)\"[^>]*?(?:property|name)\\s*=\\s*\"$k\"", RegexOption.IGNORE_CASE)
        val v = r1.find(html)?.groupValues?.get(1) ?: r2.find(html)?.groupValues?.get(1) ?: return ""
        return decodeEntities(v).trim()
    }

    private fun jsonString(html: String, obj: String, field: String): String {
        val m = Regex("\"$obj\"\\s*:\\s*\\{[^}]*?\"$field\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(html) ?: return ""
        return unescapeJson(m.groupValues[1])
    }

    private fun unescapeJson(s: String): String = try {
        JSONObject("{\"v\":\"$s\"}").optString("v")
    } catch (e: Exception) {
        s
    }

    fun decodeEntities(s: String): String {
        var r = s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
            .replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
        r = Regex("&#x([0-9a-fA-F]+);").replace(r) { m ->
            m.groupValues[1].toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value
        }
        r = Regex("&#(\\d+);").replace(r) { m ->
            m.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value
        }
        return r
    }
}
