package pt.jorge.podcast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalTest {
    @Test
    fun mp3Split() {
        val src = File(javaClass.classLoader!!.getResource("teste.mp3")!!.toURI())
        val d = Mp3Split.duration(src)!!
        assertTrue("duração $d", d in 149.0..151.5)
        val out = Files.createTempDirectory("p").toFile()
        val pieces = Mp3Split.split(src, out, 60, null, null)!!
        assertEquals(3, pieces.size)
        assertEquals(0.0, pieces[0].startSec, 0.1)
        assertEquals(60.0, pieces[1].startSec, 0.2)
        assertEquals(pieces[1].endSec, pieces[2].startSec, 0.001)
        for (p in pieces) assertTrue(Mp3Split.duration(p.file)!! > 25)
        val part = Mp3Split.split(src, File(out, "b"), 60, 30.0, 70.0)!!
        assertEquals(1, part.size)
        assertEquals(30.0, part[0].startSec, 0.2)
        assertEquals(70.0, part[0].endSec, 0.2)
        assertEquals(null, Mp3Split.split(File(javaClass.classLoader!!.getResource("nao_mp3.txt")!!.toURI()), out, 60, null, null))
    }

    @Test
    fun times() {
        assertEquals("[20:05] Ana: olá\n[1:02:30] Rui:", Gemini.shiftTimes("[00:05] Ana: olá\n[42:30] Rui:", 1200.0))
        assertEquals(listOf("Ana", "Rui"), Gemini.speakers("[00:05] Ana: olá\n[42:30] Rui: x\n[43:00] Ana: y"))
    }

    @Test
    fun models() {
        val r = Gemini.rankModels(listOf("gemini-2.5-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite", "gemini-flash-latest",
            "gemini-2.5-flash-image", "gemini-2.5-pro", "gemini-3.6-flash-preview-tts"))
        assertEquals(listOf("gemini-3.6-flash", "gemini-2.5-flash", "gemini-flash-latest", "gemini-3.5-flash-lite"), r)
    }

    @Test
    fun similarity() {
        assertEquals(1.0, Resolver.similarity("Episódio 12: A Crise!", "episodio 12 - a crise"), 0.001)
        assertEquals("4rOoJ6Egrf8K2IrywzwOMk",
            Resolver.spotifyEpisodeId("Ouve isto https://open.spotify.com/intl-pt/episode/4rOoJ6Egrf8K2IrywzwOMk?si=1234abcd"))
    }
}
