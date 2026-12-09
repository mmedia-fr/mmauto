package fr.mmedia.claudevoiture

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock

/**
 * « Parler » : du micro de la voiture au relais, sans passer par l'assistant d'Android Auto.
 *
 * 1. micro autorisé à MMauto ; reconnaissance utilisable : par le relais (0.5.0, réglage
 *    « dicteeRelais », sans repli), ou par le téléphone seul, qui demande Android 13 au moins
 *    (il lit le son par un tube) ;
 * 2. parade au refus du micro en arrière-plan : la veille passe en service « micro » le temps
 *    de la dictée (Android peut le refuser ; le résultat va au relevé) ;
 * 3. focus audio, pour que la musique ne soit pas captée avec la voix ;
 * 4. source surveillée : octets comptés, fin de capture doublée par [FinDeCapture] ;
 * 5. texte reconnu envoyé comme une réponse dictée à la notification : réponse à la question
 *    du carnet s'il y en a une, sinon message au relais ([ReponseReceiver.envoyer]) ; transcrit
 *    par le relais, il y est déjà traité ([ReponseReceiver.transmise]).
 *
 * Le relevé (lignes `téléphone` du journal du relais) dit, sans aucun contenu, où la chaîne
 * s'est arrêtée. Tout se passe sur le fil principal, sauf la lecture du son.
 *
 * [envoyer] faux : essai sans relais, le texte n'est que rapporté.
 */
class Parler(
    private val ctx: Context,
    private val carApi: Int,
    private val fabriqueSource: () -> SourceAudio,
    private val rappel: (Etat) -> Unit,
    private val fabriqueReconnaissance: () -> Reconnaissance = { Reconnaissances.pour(ctx) },
    private val envoyer: Boolean = true,
) {
    sealed class Etat {
        object Ecoute : Etat()
        data class Partiel(val texte: String) : Etat()
        object Traitement : Etat()
        data class Envoye(val texte: String, val carnet: Boolean) : Etat()

        /** [repli] : défaut durable (autorisation, Android, service) ; la notification reste la voie. */
        data class Echec(val motif: String, val repli: Boolean) : Etat()
    }

    var actif = false
        private set
    private var bilan = BilanDictee(Build.VERSION.SDK_INT, carApi)
    private var focus: AudioFocusRequest? = null
    private var source: SourceSurveillee? = null
    private var reconnaissance: Reconnaissance? = null
    private var debut = 0L

    fun demarrer() {
        if (actif) return
        val b = BilanDictee(Build.VERSION.SDK_INT, carApi)
        bilan = b
        b.microAutorise = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        b.reconnaissanceDispo = ReconnaissanceAndroid.disponible(ctx)
        val rec = fabriqueReconnaissance()
        reconnaissance = rec
        b.parRelais = rec is ReconnaissanceRelais
        Diag.noter(ctx, b.appui())
        val empechement = rec.empechement()
        when {
            empechement == ReconnaissanceAndroid.ERREUR_ANDROID -> return refus(empechement, "android")
            !b.microAutorise -> {
                b.fin = "micro non autorisé"
                Diag.noter(ctx, b.ligne())
                return rappel(Etat.Echec("micro non autorisé à MMauto : autorisez-le sur le téléphone", repli = true))
            }
            empechement != null -> return refus(empechement, "service")
        }
        actif = true
        debut = SystemClock.elapsedRealtime()
        // Android juge le droit au micro d'un service à son démarrage : la veille démarrée avec
        // le téléphone ne l'a pas, celle démarrée écran ouvert l'a (essai du 25/11). Relancée ici,
        // pendant que le conducteur touche l'écran de la voiture, elle peut l'obtenir.
        VeilleService.demarrer(ctx)
        Diag.noter(ctx, "parler : parade du micro : " + (VeilleService.courant?.prendreMicro() ?: "veille absente"))
        b.focus = prendreFocus()

        val s = try {
            SourceSurveillee(fabriqueSource(), b)
        } catch (e: Exception) {
            b.source = "refusée (${e.javaClass.simpleName})"
            b.fin = "source refusée"
            finir()
            Diag.noter(ctx, "parler : source refusée : ${e.javaClass.simpleName} ${e.message ?: ""}".take(300))
            return rappel(Etat.Echec(ReconnaissanceAndroid.motif(ReconnaissanceAndroid.ERREUR_SOURCE), repli = true))
        }
        source = s
        rappel(Etat.Ecoute)
        // Création du service de reconnaissance ou du tube en échec : un message, pas un plantage.
        try {
            lancerReconnaissance(s, b)
        } catch (e: Exception) {
            reconnaissance?.annuler()
            b.code = ReconnaissanceAndroid.ERREUR_SERVICE
            b.fin = "reconnaissance impossible (${e.javaClass.simpleName})"
            finir()
            Diag.noter(ctx, b.ligne())
            rappel(Etat.Echec(ReconnaissanceAndroid.motif(ReconnaissanceAndroid.ERREUR_SERVICE), repli = true))
        }
    }

    private fun lancerReconnaissance(s: SourceSurveillee, b: BilanDictee) {
        val rec = reconnaissance ?: return
        rec.demarrer(s, object : RappelsDictee {
            override fun debutParole() {
                b.debutParole = true
                s.fin.parole()
            }

            override fun partiel(texte: String) {
                b.partiels++
                s.fin.parole()
                rappel(Etat.Partiel(texte))
            }

            override fun finParole() {
                s.arreter("reconnaissance (fin de parole)")
                rappel(Etat.Traitement)
            }

            override fun relais(compteRendu: String) {
                b.relais = compteRendu
            }

            override fun fini(texte: String, code: Int?, transmise: Transmise?) {
                b.code = code
                b.longueur = texte.length
                b.fin = s.cause ?: "reconnaissance (résultat)"
                finir()
                val carnet = transmise?.let { it.trajet != null } ?: (Carnet.questionEnCours(ctx) != null)
                if (transmise != null) {
                    b.envoi = if (carnet) "carnet, par le relais" else "Claude, par le relais"
                    ReponseReceiver.transmise(ctx, texte, transmise)
                } else if (envoyer) {
                    b.envoi = if (carnet) "réponse au carnet" else "relais"
                    ReponseReceiver.envoyer(ctx, texte)
                }
                Diag.noter(ctx, b.ligne())
                rappel(Etat.Envoye(texte, carnet))
            }

            override fun echec(code: Int, motif: String) {
                b.code = code
                b.fin = s.cause ?: "reconnaissance (erreur)"
                finir()
                Diag.noter(ctx, b.ligne())
                rappel(Etat.Echec(motif, repli = code in DURABLES))
            }
        })
    }

    /** Second appui : fin de la capture ; la reconnaissance rend ce qu'elle a entendu. */
    fun terminer() {
        source?.arreter("conducteur (second appui)")
        if (actif) rappel(Etat.Traitement)
    }

    /** Écran fermé : abandon sans envoi. */
    fun annuler() {
        if (!actif) return
        reconnaissance?.annuler()
        bilan.fin = "écran fermé"
        finir()
        Diag.noter(ctx, bilan.ligne())
    }

    private fun refus(code: Int, quoi: String) {
        bilan.code = code
        bilan.fin = "refus ($quoi)"
        Diag.noter(ctx, bilan.ligne())
        rappel(Etat.Echec(ReconnaissanceAndroid.motif(code), repli = true))
    }

    private fun finir() {
        actif = false
        bilan.dureeMs = if (debut > 0) SystemClock.elapsedRealtime() - debut else 0
        source?.arreter(null)
        source = null
        focus?.let { runCatching { ctx.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(it) } }
        focus = null
        VeilleService.courant?.rendreMicro()
    }

    private fun prendreFocus(): String {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return "sans gestionnaire audio"
        // Forme recommandée par la documentation de CarAudioRecord.
        val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .build()
            )
            .setOnAudioFocusChangeListener { etat ->
                if (etat == AudioManager.AUDIOFOCUS_LOSS || etat == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    source?.arreter("focus audio perdu")
                }
            }
            .build()
        focus = r
        // Focus refusé : la dictée continue (mieux vaut de la musique captée qu'un bouton muet),
        // le relevé le dit.
        return when (runCatching { am.requestAudioFocus(r) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> "obtenu"
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> "différé"
            else -> "refusé"
        }
    }

    /** Source qui compte les octets lus et s'arrête d'elle-même ([FinDeCapture]). */
    class SourceSurveillee(private val s: SourceAudio, private val b: BilanDictee) : SourceAudio {
        override val frequence = s.frequence
        val fin = FinDeCapture(frequence)
        @Volatile var cause: String? = null
            private set
        @Volatile private var arret = false

        override fun ouvrir() {
            try {
                s.ouvrir()
                b.source = "ouverte"
            } catch (e: Exception) {
                b.source = "refusée (${e.javaClass.simpleName})"
                throw e
            }
        }

        override fun lire(tampon: ByteArray): Int {
            if (arret) return -1
            val n = s.lire(tampon)
            if (n < 0) {
                if (cause == null) cause = "voiture (micro fermé ou fin du son)"
                return -1
            }
            b.octets += n
            fin.son(tampon, n)?.let {
                arreter(
                    when (it) {
                        FinDeCapture.Fin.SILENCE -> "silence"
                        FinDeCapture.Fin.RIEN_ENTENDU -> "rien entendu"
                        FinDeCapture.Fin.DUREE_MAX -> "durée maximale"
                    }
                )
            }
            return n
        }

        /** Fin de la capture ; [pourquoi] null : simple libération, sans cause à retenir. */
        fun arreter(pourquoi: String?) {
            if (pourquoi != null && cause == null) cause = pourquoi
            arret = true
            fermer()
        }

        override fun fermer() = s.fermer()
    }

    companion object {
        /** Défauts qui ne passeront pas en réessayant : la notification reste la voie. */
        val DURABLES = setOf(
            android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
            ReconnaissanceAndroid.ERREUR_ANDROID,
            ReconnaissanceAndroid.ERREUR_SERVICE,
            ReconnaissanceAndroid.ERREUR_SOURCE,
            android.speech.SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            ReconnaissanceRelais.ERREUR_SANS_TRANSCRIPTION,
        )
    }
}
