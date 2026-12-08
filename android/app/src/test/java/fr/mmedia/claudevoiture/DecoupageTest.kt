package fr.mmedia.claudevoiture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DecoupageTest {
    @Test
    fun coupeEntreDeuxMots() {
        val l = Decoupage.lignes("un deux trois quatre cinq", largeur = 9)
        assertEquals(listOf("un deux", "trois", "quatre", "cinq"), l)
        assertTrue(l.all { it.length <= 9 })
    }

    @Test
    fun motTropLongCoupeNet() {
        assertEquals(listOf("ab", "abcdefghij", "klm cd"), Decoupage.lignes("ab abcdefghijklm cd", largeur = 10))
    }

    @Test
    fun espacesEtSautsDeLigneRamenes() {
        assertEquals(listOf("a b c"), Decoupage.lignes("  a \n\n b\t c  ", largeur = 60))
    }

    @Test
    fun texteVideSansLigneNiBloc() {
        assertEquals(emptyList<String>(), Decoupage.lignes("   "))
        assertEquals(emptyList<List<String>>(), Decoupage.blocs(""))
    }

    @Test
    fun blocsDeDeuxLignes() {
        val texte = (1..25).joinToString(" ") { "mot$it" }
        val b = Decoupage.blocs(texte, largeur = 20)
        assertTrue(b.dropLast(1).all { it.size == 2 })
        assertEquals(texte, b.flatten().joinToString(" "))
    }

    @Test
    fun apercuMarqueLaCoupure() {
        assertEquals("court", Decoupage.apercu("court", largeur = 20))
        val a = Decoupage.apercu("un message bien plus long que la ligne", largeur = 12)
        assertTrue(a, a.endsWith("…"))
        assertTrue(a, a.length <= 12)
    }

    @Test
    fun messageLongDuRelaisTientDansLesLignes() {
        val reponse = "Votre prochain rendez-vous est demain à dix heures chez le client de Lyon. " +
            "Le trajet prend environ une heure et quart. Voulez-vous que je note un rappel pour le bureau ?"
        val b = Decoupage.blocs(reponse)
        assertTrue(b.flatten().all { it.length <= Decoupage.LARGEUR })
        assertEquals(reponse, b.flatten().joinToString(" "))
    }
}
