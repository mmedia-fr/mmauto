package fr.mmedia.claudevoiture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class FinDeCaptureTest {
    private val f = 16_000

    /** 100 ms de son : sinusoïde d'amplitude [a] (0 : silence). */
    private fun morceau(a: Double): ByteArray =
        Pcm.versOctets(ShortArray(f / 10) { (a * sin(2 * PI * 440 * it / f)).toInt().toShort() })

    private fun pousser(d: FinDeCapture, a: Double, ms: Int): FinDeCapture.Fin? {
        var r: FinDeCapture.Fin? = null
        repeat(ms / 100) { if (r == null) r = d.son(morceau(a), f / 10 * 2) }
        return r
    }

    @Test
    fun silenceApresParole() {
        val d = FinDeCapture(f)
        assertNull(pousser(d, 50.0, 500)) // bruit de fond
        assertNull(pousser(d, 8000.0, 2000)) // parole
        assertTrue(d.paroleEntendue)
        assertNull(pousser(d, 50.0, 2000))
        assertEquals(FinDeCapture.Fin.SILENCE, pousser(d, 50.0, 1000))
    }

    @Test
    fun rienEntendu() {
        val d = FinDeCapture(f)
        assertNull(pousser(d, 50.0, 9900))
        assertEquals(FinDeCapture.Fin.RIEN_ENTENDU, pousser(d, 50.0, 200))
    }

    @Test
    fun laReconnaissanceAEntenduMemeSiLeSonEstFaible() {
        val d = FinDeCapture(f)
        d.parole()
        // Plus de « rien entendu » ; le calme qui suit arrête la capture.
        assertEquals(FinDeCapture.Fin.SILENCE, pousser(d, 50.0, 3000))
    }

    @Test
    fun dureeMaximale() {
        val d = FinDeCapture(f, dureeMaxMs = 5_000)
        assertEquals(FinDeCapture.Fin.DUREE_MAX, pousser(d, 8000.0, 6000))
    }

    @Test
    fun bruitDeVoitureSoutenuNeCoupePas() {
        // Bruit de roulement fort et constant : le plancher le suit, la parole reste au-dessus.
        val d = FinDeCapture(f)
        assertNull(pousser(d, 1500.0, 1000))
        assertNull(pousser(d, 9000.0, 1500))
        assertNull(pousser(d, 1500.0, 1000))
        assertNull(pousser(d, 9000.0, 1000))
        assertTrue(d.paroleEntendue)
    }
}
