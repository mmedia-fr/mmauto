package fr.mmedia.claudevoiture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class PcmTest {
    private fun wav(frequence: Int, canaux: Int, echantillons: ShortArray, tailleDonnees: Int? = null): ByteArray {
        val donnees = Pcm.versOctets(echantillons)
        val o = ByteArrayOutputStream()
        fun u32(v: Int) = o.write(byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte()))
        fun u16(v: Int) = o.write(byteArrayOf(v.toByte(), (v shr 8).toByte()))
        o.write("RIFF".toByteArray()); u32(36 + donnees.size); o.write("WAVE".toByteArray())
        o.write("LIST".toByteArray()); u32(4); o.write("INFO".toByteArray()) // morceau à sauter
        o.write("fmt ".toByteArray()); u32(16); u16(1); u16(canaux); u32(frequence)
        u32(frequence * canaux * 2); u16(canaux * 2); u16(16)
        o.write("data".toByteArray()); u32(tailleDonnees ?: donnees.size); o.write(donnees)
        return o.toByteArray()
    }

    @Test
    fun monoLuTelQuel() {
        val s = shortArrayOf(0, 1000, -1000, 32767, -32768)
        val w = Pcm.lireWav(wav(24_000, 1, s))
        assertEquals(24_000, w.frequence)
        assertArrayEquals(s, w.echantillons)
    }

    @Test
    fun stereoRameneEnMono() {
        val w = Pcm.lireWav(wav(16_000, 2, shortArrayOf(100, 300, -200, -400)))
        assertArrayEquals(shortArrayOf(200, -300), w.echantillons)
    }

    @Test
    fun tailleDeDonneesInconnueBorneeAuFichier() {
        val w = Pcm.lireWav(wav(16_000, 1, shortArrayOf(1, 2, 3), tailleDonnees = -1))
        assertArrayEquals(shortArrayOf(1, 2, 3), w.echantillons)
    }

    @Test(expected = IOException::class)
    fun pasUnWav() {
        Pcm.lireWav("bonjour, ceci n'est pas un son".toByteArray())
    }

    @Test
    fun reechantillonnage24kVers16k() {
        val s = ShortArray(24_000) { (it % 100).toShort() }
        val r = Pcm.reechantillonner(s, 24_000, 16_000)
        assertEquals(16_000, r.size)
        assertEquals(s[0], r[0])
        assertEquals(s[3], r[2]) // 2 × 1,5 = 3
    }

    @Test
    fun octetsPetitBoutistes() {
        assertArrayEquals(byteArrayOf(0x34, 0x12, 0xff.toByte(), 0xff.toByte()), Pcm.versOctets(shortArrayOf(0x1234, -1)))
    }
}
