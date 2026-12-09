package fr.mmedia.claudevoiture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DicteeRelaisTest {
    @Test
    fun wavEnTeteExact() {
        val pcm = byteArrayOf(1, 0, 2, 0, 3)
        val o = Encodage.wav(pcm, 16_000)
        assertEquals(44 + 4, o.size)
        fun ascii(i: Int) = String(o, i, 4, Charsets.US_ASCII)
        fun u32(i: Int) = (o[i].toInt() and 0xff) or ((o[i + 1].toInt() and 0xff) shl 8) or
            ((o[i + 2].toInt() and 0xff) shl 16) or ((o[i + 3].toInt() and 0xff) shl 24)
        assertEquals("RIFF", ascii(0))
        assertEquals(40, u32(4))
        assertEquals("WAVE", ascii(8))
        assertEquals(16_000, u32(24))
        assertEquals(32_000, u32(28))
        assertEquals("data", ascii(36))
        assertEquals(4, u32(40))
        assertArrayEquals(byteArrayOf(1, 0, 2, 0), o.copyOfRange(44, 48))
        // Relu par le lecteur de WAV des essais sans voiture : même son.
        val w = Pcm.lireWav(o)
        assertEquals(16_000, w.frequence)
        assertArrayEquals(shortArrayOf(1, 2), w.echantillons)
    }

    @Test
    fun bilanAvecLeRelais() {
        val b = BilanDictee(34, 7)
        b.parRelais = true
        assertTrue(b.appui(), b.appui().endsWith(", transcription par le relais)"))
        b.octets = 320_000
        b.dureeMs = 10_000
        b.longueur = 120
        b.fin = "reconnaissance (fin de parole)"
        b.focus = "obtenu"
        b.source = "ouverte"
        b.partiels = 40
        b.envoi = "carnet, par le relais"
        b.relais = "opus 30123 octets, 120 caractères, traité (carnet) en 1,9 s"
        val l = b.ligne()
        assertTrue(l, l.endsWith("; envoi carnet, par le relais ; relais : opus 30123 octets, 120 caractères, traité (carnet) en 1,9 s"))
        assertTrue("${l.length} caractères", l.length <= 300)
        // Cas le plus long : une minute de son resté en WAV, relais sans réponse dans le délai.
        val r = BilanDictee(34, 7).apply {
            parRelais = true; focus = "obtenu"; source = "ouverte"; octets = 1_920_000; dureeMs = 60_000; debutParole = true
            longueur = 1200; fin = "capture (durée maximale atteinte)"; envoi = "carnet, par le relais"
            relais = "wav (IllegalState) 1920044 octets, réseau (SocketTimeout) en 25,0 s"
        }
        assertTrue("${r.ligne().length} caractères", r.ligne().length <= 300)
        val sans = BilanDictee(34, 7).apply { parRelais = true }
        assertTrue(sans.ligne().endsWith("; relais : sans réponse"))
    }

    @Test
    fun relaisSansTranscriptionDefautDurable() {
        // 404 : réessayer n'y change rien, le conducteur est renvoyé à la notification.
        assertTrue(ReconnaissanceRelais.ERREUR_SANS_TRANSCRIPTION in Parler.DURABLES)
        assertTrue(ReconnaissanceRelais.ERREUR_RELAIS !in Parler.DURABLES)
        assertTrue(ReconnaissanceRelais.MOTIF_SANS_TRANSCRIPTION.contains("Transcription par le relais"))
    }
}
