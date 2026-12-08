package fr.mmedia.claudevoiture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BilanDicteeTest {
    @Test
    fun ligneSansContenuEtCourte() {
        val b = BilanDictee(android = 34, carApi = 7)
        b.focus = "obtenu"
        b.source = "ouverte"
        b.octets = 96_000
        b.dureeMs = 3_456
        b.debutParole = true
        b.partiels = 12
        b.longueur = 57
        b.fin = "reconnaissance (fin de parole)"
        b.envoi = "réponse au carnet"
        val l = b.ligne()
        assertTrue(l, l.contains("96000 octets en 3,5 s"))
        assertTrue(l, l.contains("texte de 57 caractères"))
        assertTrue(l, l.contains("envoi réponse au carnet"))
        // Le relais coupe chaque ligne à 300 caractères.
        assertTrue("${l.length} caractères", l.length <= 300)
    }

    @Test
    fun erreurSansTexte() {
        val b = BilanDictee(34, 7)
        b.code = 9
        b.fin = "reconnaissance (erreur)"
        assertTrue(b.ligne().contains("pas de texte, erreur 9"))
    }

    @Test
    fun texteReprisApresErreur() {
        val b = BilanDictee(34, 7)
        b.code = 7
        b.longueur = 20
        assertTrue(b.ligne().contains("texte de 20 caractères (erreur 7 après résultats partiels)"))
    }

    @Test
    fun appui() {
        val b = BilanDictee(34, 5)
        b.microAutorise = true
        assertEquals(
            "parler : appui (Android 34, Car API 5, micro autorisé oui, reconnaissance disponible non)",
            b.appui()
        )
        assertFalse(b.appui().contains("«"))
    }
}
