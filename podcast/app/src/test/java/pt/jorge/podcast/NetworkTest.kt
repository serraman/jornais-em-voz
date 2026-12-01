package pt.jorge.podcast

import org.junit.Test
import java.io.File

/** Teste com rede (só para diagnóstico no GitHub): escreve o resultado em build/resolver.txt. */
class NetworkTest {
    @Test
    fun resolveRealEpisodes() {
        val out = StringBuilder()
        Resolver.log = { out.append("  ").append(it).append('\n') }
        val ids = mutableListOf<String>()
        for (show in listOf("3IM0lmZxpFAY7CwMuv9H4g", "2MAi0BvDc6GTFvKFPXnkCL")) {
            try {
                val html = Net.getText("https://open.spotify.com/show/$show")
                Regex("/episode/([A-Za-z0-9]{22})").findAll(html).map { it.groupValues[1] }.distinct().take(2).forEach { ids += it }
                out.append("show $show: ${ids.size} episódios encontrados\n")
            } catch (e: Exception) {
                out.append("show $show: ${e.message}\n")
            }
        }
        for (id in ids) {
            out.append("EPISÓDIO $id\n")
            try {
                val ep = Resolver.resolve("https://open.spotify.com/episode/$id?si=x")
                out.append("  OK: ${ep.title} | ${ep.show} | ${ep.durationSec}s | ${ep.source} | ${ep.audioUrl.take(120)}\n")
                val conn = Net.open(ep.audioUrl)
                out.append("  áudio: ${conn.contentType} ${conn.contentLengthLong} bytes, final ${conn.url.host}\n")
                conn.disconnect()
            } catch (e: Exception) {
                out.append("  FALHOU: ${e.javaClass.simpleName}: ${e.message}\n")
            }
        }
        println(out)
        File("build/resolver.txt").apply { parentFile?.mkdirs(); writeText(out.toString()) }
    }
}
