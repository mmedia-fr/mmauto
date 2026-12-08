package fr.mmedia.claudevoiture

import org.junit.Assert.assertEquals
import org.junit.Test

class NiveauxTest {
    @Test
    fun selonLaCarApi() {
        // Car API -> (conversations, en-tête, boutons flottants, « Parler »)
        val attendu = mapOf(
            4 to listOf(false, false, false, false),
            5 to listOf(false, false, false, true),
            6 to listOf(false, false, true, true),
            7 to listOf(true, true, true, true),
            8 to listOf(true, true, true, true),
        )
        attendu.forEach { (api, v) ->
            assertEquals(
                "Car API $api", v,
                listOf(Niveaux.conversations(api), Niveaux.entete(api), Niveaux.boutonsFlottants(api), Niveaux.parler(api))
            )
        }
    }
}
