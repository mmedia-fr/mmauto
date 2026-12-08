package fr.mmedia.claudevoiture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilsTest {
    private fun m(seq: Long, role: String, texte: String, fil: String?, heure: Long = seq * 1000) =
        MessageFil(seq, role, texte, fil, heure)

    private val messages = listOf(
        m(1, "moi", "bonjour", "A"),
        m(2, "etat", "Je regarde, la réponse arrive.", "A"),
        m(3, "claude", "Bonjour.", "A"),
        m(4, "etat", "Nouvelle conversation. Je vous écoute.", "B"),
        m(5, "moi", "quelle heure est-il", "B"),
        m(6, "claude", "Dix heures.", "B"),
        m(7, "etat", "Nouvelle conversation. Je vous écoute.", "C"),
    )

    @Test
    fun filCourantEstCeluiDuDernierMessage() {
        assertEquals("C", Fils.courant(messages))
        assertNull(Fils.courant(emptyList()))
    }

    @Test
    fun avisDAttenteSeulementEnDernier() {
        assertEquals(listOf(1L, 3L), Fils.du(messages, "A").map { it.seq })
        // Fil qui ne porte que l'avis d'ouverture : il reste, c'est l'état présent.
        assertEquals(listOf(7L), Fils.du(messages, "C").map { it.seq })
    }

    @Test
    fun conversationsPrecedentesDuPlusRecentAuPlusAncien() {
        val p = Fils.precedents(messages)
        assertEquals(listOf("B", "A"), p.map { it.fil })
        assertEquals(2, p[0].nombre)
        assertEquals("quelle heure est-il", p[0].apercu)
        assertEquals(4000L, p[0].debut)
    }

    @Test
    fun relectureDuPlusRecentEtBlocsDansLOrdre() {
        val long = (1..30).joinToString(" ") { "mot$it" }
        val l = Fils.relecture(listOf(m(1, "moi", "court", "A"), m(2, "claude", long, "A")), heure = { "H$it" })
        assertTrue(l[0].titre, l[0].titre.startsWith("Claude, H2000 (1/"))
        assertEquals("Vous, H1000", l.last().titre)
        assertEquals(long, l.dropLast(1).flatMap { it.lignes }.joinToString(" "))
    }

    @Test
    fun pagesAvecPlusAnciens() {
        val l = (1..10).toList()
        assertEquals((1..5).toList() to true, Fils.page(l, limite = 6, page = 0))
        assertEquals((6..10).toList() to false, Fils.page(l, limite = 6, page = 1))
        assertEquals(emptyList<Int>() to false, Fils.page(l, limite = 6, page = 2))
        // Tout tient : pas de « Plus anciens ».
        assertEquals((1..6).toList() to false, Fils.page((1..6).toList(), limite = 6, page = 0))
    }

    @Test
    fun fusionSansDoublonDansLOrdreEtBornee() {
        val deja = listOf(m(1, "moi", "a", "A"), m(2, "claude", "b", "A"))
        val f = Fils.fusionner(3, deja, listOf(m(2, "claude", "b", "A"), m(4, "moi", "d", "A"), m(3, "claude", "c", "A")), dernier = 4)
        assertEquals(listOf(2L, 3L, 4L), f.map { it.seq })
    }

    @Test
    fun relaisRemisAZeroRemplaceTout() {
        val deja = listOf(m(40, "moi", "ancien", "A"))
        val f = Fils.fusionner(200, deja, listOf(m(1, "etat", "neuf", "Z")), dernier = 1)
        assertEquals(listOf(1L), f.map { it.seq })
        assertFalse(f.any { it.texte == "ancien" })
    }

    @Test
    fun auteurs() {
        assertEquals("Vous", Fils.auteur("moi"))
        assertEquals("Claude", Fils.auteur("avis"))
        assertEquals("Carnet de route", Fils.auteur("carnet"))
    }
}
