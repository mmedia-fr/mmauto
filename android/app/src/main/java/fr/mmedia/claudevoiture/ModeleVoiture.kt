package fr.mmedia.claudevoiture

import kotlin.math.sqrt

/*
 * Logique de l'écran de la voiture, sans Android : découpage des textes pour les gabarits,
 * regroupement des messages par conversation, pagination, fin de la capture du son, bilan
 * d'une dictée pour le relevé. Essais : app/src/test.
 */

/** Message du relais tel que l'écran de la voiture le montre. [heure] en ms, 0 si inconnue. */
data class MessageFil(val seq: Long, val role: String, val texte: String, val fil: String?, val heure: Long)

/** Ligne d'une liste à l'écran de la voiture (gabarit) : un titre, une ou deux lignes de texte. */
data class LigneEcran(val titre: String, val lignes: List<String>)

/**
 * Les gabarits n'affichent que deux lignes courtes par élément de liste, et coupent le reste.
 * Un message long est donc découpé en blocs de deux lignes, coupées entre deux mots.
 */
object Decoupage {
    const val LARGEUR = 60
    const val LIGNES_PAR_BLOC = 2

    fun lignes(texte: String, largeur: Int = LARGEUR): List<String> {
        require(largeur > 0)
        val l = mutableListOf<String>()
        val cour = StringBuilder()
        for (mot0 in texte.trim().split(Regex("\\s+"))) {
            var mot = mot0
            if (mot.isEmpty()) continue
            // Mot plus long qu'une ligne (adresse, identifiant) : coupé net.
            while (mot.length > largeur) {
                if (cour.isNotEmpty()) {
                    l += cour.toString()
                    cour.clear()
                }
                l += mot.take(largeur)
                mot = mot.drop(largeur)
            }
            if (mot.isEmpty()) continue
            when {
                cour.isEmpty() -> cour.append(mot)
                cour.length + 1 + mot.length <= largeur -> cour.append(' ').append(mot)
                else -> {
                    l += cour.toString()
                    cour.clear().append(mot)
                }
            }
        }
        if (cour.isNotEmpty()) l += cour.toString()
        return l
    }

    /** Blocs de [parBloc] lignes ; texte vide : aucun bloc. */
    fun blocs(texte: String, largeur: Int = LARGEUR, parBloc: Int = LIGNES_PAR_BLOC): List<List<String>> =
        lignes(texte, largeur).chunked(parBloc)

    /** Début du texte sur une ligne, fini par « … » s'il est coupé. */
    fun apercu(texte: String, largeur: Int = LARGEUR): String {
        val l = lignes(texte, largeur)
        if (l.size <= 1) return l.firstOrNull().orEmpty()
        val p = l[0]
        return if (p.length < largeur) "$p…" else p.dropLast(1) + "…"
    }
}

/** Conversations (« fils » du relais) : le relais garde ses 200 derniers messages, tous fils confondus. */
object Fils {
    /** Fil courant : celui du message le plus récent. */
    fun courant(m: List<MessageFil>): String? = m.maxByOrNull { it.seq }?.fil

    /**
     * Messages d'un fil, du plus ancien au plus récent. Un avis d'attente du relais (rôle
     * « etat ») n'y reste que s'il est le dernier : la réponse qui le suit le remplace.
     */
    fun du(m: List<MessageFil>, fil: String?): List<MessageFil> {
        val l = m.filter { it.fil == fil }.sortedBy { it.seq }
        return l.filterIndexed { i, x -> x.role != "etat" || i == l.lastIndex }
    }

    data class Resume(val fil: String, val debut: Long, val nombre: Int, val apercu: String)

    /** Fils antérieurs au fil courant, du plus récent au plus ancien. */
    fun precedents(m: List<MessageFil>): List<Resume> {
        val c = courant(m)
        return m.filter { it.fil != null && it.fil != c }
            .groupBy { it.fil!! }
            .map { (f, l) -> l.sortedBy { it.seq } to f }
            .sortedByDescending { (l, _) -> l.last().seq }
            .map { (l, f) ->
                val utiles = l.filter { it.role != "etat" }
                val premier = utiles.firstOrNull { it.role == "moi" } ?: utiles.firstOrNull() ?: l.first()
                Resume(f, l.first().heure, utiles.size, premier.texte)
            }
    }

    /**
     * Fusion des messages reçus du relais avec ceux déjà gardés, sans doublon, dans l'ordre des
     * numéros, [gardes] au plus. [dernier] : numéro du dernier message du relais ; plus petit
     * que les nôtres, le relais a été remis à zéro et ses messages remplacent les nôtres.
     */
    fun fusionner(gardes: Int, deja: List<MessageFil>, recus: List<MessageFil>, dernier: Long): List<MessageFil> {
        val max = deja.maxOfOrNull { it.seq } ?: 0
        val base = if (dernier < max) emptyList() else deja
        return (base + recus).associateBy { it.seq }.values.sortedBy { it.seq }.takeLast(gardes)
    }

    fun auteur(role: String): String = when (role) {
        "moi" -> "Vous"
        "carnet" -> "Carnet de route"
        "note" -> "Note pour le bureau"
        "erreur" -> "Relais"
        else -> "Claude"
    }

    /**
     * Relecture d'un fil : du plus récent au plus ancien, chaque message en blocs de deux
     * lignes lus dans l'ordre ; le titre porte l'auteur, l'heure et le rang du bloc.
     */
    fun relecture(m: List<MessageFil>, heure: (Long) -> String): List<LigneEcran> =
        m.sortedByDescending { it.seq }.flatMap { x ->
            val b = Decoupage.blocs(x.texte).ifEmpty { listOf(listOf("")) }
            b.mapIndexed { i, bloc ->
                LigneEcran(
                    Fils.auteur(x.role) + (if (x.heure > 0) ", " + heure(x.heure) else "") +
                        (if (b.size > 1) " (${i + 1}/${b.size})" else ""),
                    bloc
                )
            }
        }

    /**
     * Page [page] (à partir de 0) d'une liste bornée à [limite] éléments par l'hôte. S'il en
     * reste après, la dernière place va à « Plus anciens » (second élément du résultat vrai).
     */
    fun <T> page(l: List<T>, limite: Int, page: Int): Pair<List<T>, Boolean> {
        val n = maxOf(1, limite - 1)
        val debut = page * n
        if (debut >= l.size) return emptyList<T>() to false
        val reste = l.size - debut
        return if (reste <= maxOf(1, limite)) l.subList(debut, l.size) to false
        else l.subList(debut, debut + n) to true
    }
}

/** Ce que la voiture sait afficher, selon le niveau de Car API qu'elle expose. */
object Niveaux {
    /** `ConversationItem` : Car API 7. En deçà, la conversation s'affiche en lignes simples. */
    fun conversations(api: Int) = api >= 7

    /** Boutons flottants (`ListTemplate.addAction`) : Car API 6. En deçà, la barre d'actions. */
    fun boutonsFlottants(api: Int) = api >= 6

    /** `CarAudioRecord` : Car API 5. En deçà, pas de « Parler » : la notification reste. */
    fun parler(api: Int) = api >= 5

    /** En-tête de gabarit (`Header`) : Car API 7. */
    fun entete(api: Int) = api >= 7
}

/**
 * Fin de la capture du son, côté téléphone. La reconnaissance d'Android signale d'ordinaire
 * elle-même la fin de la parole ; ceci la double, au cas où elle attendrait la fin du flux :
 * - [silenceMs] de calme après de la parole ;
 * - rien entendu au bout de [attenteMs] (ni par ce détecteur, ni par la reconnaissance) ;
 * - [dureeMaxMs] en tout.
 * Le calme se juge par rapport au bruit de fond mesuré (plus faible énergie relevée).
 */
class FinDeCapture(
    private val frequence: Int = 16_000,
    private val silenceMs: Int = 2_500,
    private val attenteMs: Int = 10_000,
    private val dureeMaxMs: Int = 60_000,
) {
    enum class Fin { SILENCE, RIEN_ENTENDU, DUREE_MAX }

    @Volatile var paroleEntendue = false
        private set
    private var echantillons = 0L
    private var calme = 0L
    private var plancher = Double.MAX_VALUE

    /** La reconnaissance a entendu de la parole (début de parole, résultat partiel). */
    fun parole() {
        paroleEntendue = true
        calme = 0
    }

    /** Morceau de PCM 16 bits petit-boutiste ; rend la raison de s'arrêter, ou null. */
    fun son(pcm: ByteArray, n: Int): Fin? {
        val k = n / 2
        if (k == 0) return null
        var somme = 0.0
        for (i in 0 until k) {
            val s = ((pcm[2 * i].toInt() and 0xff) or (pcm[2 * i + 1].toInt() shl 8)).toShort().toDouble()
            somme += s * s
        }
        val rms = sqrt(somme / k)
        plancher = minOf(plancher, maxOf(rms, 30.0))
        val seuilParole = maxOf(plancher * 4, 600.0)
        val seuilCalme = maxOf(plancher * 2.5, 300.0)
        echantillons += k
        when {
            rms >= seuilParole -> {
                paroleEntendue = true
                calme = 0
            }
            rms < seuilCalme -> calme += k
            else -> calme = 0
        }
        val ms = echantillons * 1000 / frequence
        return when {
            ms >= dureeMaxMs -> Fin.DUREE_MAX
            paroleEntendue && calme * 1000 / frequence >= silenceMs -> Fin.SILENCE
            !paroleEntendue && ms >= attenteMs -> Fin.RIEN_ENTENDU
            else -> null
        }
    }
}

/**
 * Bilan d'une dictée par « Parler », pour le relevé envoyé au relais : des états, des
 * longueurs et des codes, jamais le texte dicté (rien ici ne le reçoit).
 */
class BilanDictee(private val android: Int, private val carApi: Int) {
    var microAutorise = false
    var reconnaissanceDispo = false
    var focus = "non demandé"
    var source = "non ouverte"
    @Volatile var octets = 0L
    var dureeMs = 0L
    var debutParole = false
    var partiels = 0
    var code: Int? = null
    var longueur = 0
    var fin = "?"
    var envoi = "aucun"

    /** Transcription par le relais (0.5.0) : choisie à l'appui, puis son compte rendu. */
    var parRelais = false
    var relais: String? = null

    private fun oui(b: Boolean) = if (b) "oui" else "non"

    fun appui(): String =
        "parler : appui (Android $android, Car API $carApi, micro autorisé ${oui(microAutorise)}, " +
            "reconnaissance disponible ${oui(reconnaissanceDispo)}" + (if (parRelais) ", transcription par le relais" else "") + ")"

    fun ligne(): String {
        val s = String.format(java.util.Locale.ROOT, "%.1f", dureeMs / 1000.0).replace('.', ',')
        val resultat = when {
            longueur > 0 && code != null -> "texte de $longueur caractères (erreur $code après résultats partiels)"
            longueur > 0 -> "texte de $longueur caractères"
            code != null -> "pas de texte, erreur $code"
            else -> "pas de texte"
        }
        return "parler : fin par $fin ; focus audio $focus ; source $source, $octets octets en $s s ; " +
            "parole ${oui(debutParole)}, $partiels partiels ; $resultat ; envoi $envoi" +
            (relais?.let { " ; relais : $it" } ?: if (parRelais) " ; relais : sans réponse" else "")
    }
}
