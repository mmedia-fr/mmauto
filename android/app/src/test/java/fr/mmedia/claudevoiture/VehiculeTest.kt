package fr.mmedia.claudevoiture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Choix du véhicule parmi les appareils mains libres connectés (classes Bluetooth en clair). */
class VehiculeTest {
    private val autoradio = "Autoradio" to 0x0420
    private val mainsLibres = "Kit mains libres" to 0x0408
    private val casque = "Casque" to 0x0404
    private val ecouteurs = "Écouteurs" to 0x0418
    private val montre = "Montre" to 0x0704
    private val inconnu = "Appareil sans classe" to null

    @Test
    fun casqueAvantLaVoitureEstEcarte() {
        assertEquals("Autoradio", Carnet.choisirVehicule(listOf(casque, autoradio)))
        assertEquals("Kit mains libres", Carnet.choisirVehicule(listOf(ecouteurs, montre, mainsLibres)))
    }

    @Test
    fun casqueSeulDonneUnVehiculeInconnu() {
        assertNull(Carnet.choisirVehicule(listOf(casque)))
        assertNull(Carnet.choisirVehicule(listOf(casque, ecouteurs, montre)))
        assertNull(Carnet.choisirVehicule(emptyList()))
    }

    @Test
    fun autoradioAvantUnAppareilQuelconque() {
        assertEquals("Autoradio", Carnet.choisirVehicule(listOf(inconnu, autoradio)))
        assertEquals("Appareil sans classe", Carnet.choisirVehicule(listOf(inconnu, casque)))
        // À rang égal, l'ordre d'Android est gardé.
        assertEquals("Kit mains libres", Carnet.choisirVehicule(listOf(mainsLibres, autoradio)))
    }

    @Test
    fun appareilSansNomNEstPasRetenu() {
        assertEquals("Autoradio", Carnet.choisirVehicule(listOf(null to 0x0420, autoradio)))
    }

    @Test
    fun descriptionPourLeDiagnostic() {
        assertEquals(
            "« Casque » 0x0404 écarté, « Autoradio » 0x0420, « ? » classe ?",
            Carnet.decrireAppareils(listOf(casque, autoradio, null to null)),
        )
    }
}
