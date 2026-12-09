package fr.mmedia.claudevoiture

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * Essai de « Parler » sans voiture (émulateur, `adb root`) : la même chaîne que le bouton de
 * l'écran de la voiture ([Parler] : parade du micro, focus audio, reconnaissance, envoi),
 * avec pour seule différence la source du son — une phrase dite par la synthèse vocale du
 * téléphone, ou un WAV déposé dans le dossier de l'application, au lieu de CarAudioRecord.
 * Résultat dans le journal d'Android (étiquette `MMautoDictee`) et dans le relevé.
 *
 *   am start-foreground-service -n fr.mmedia.claudevoiture/.VeilleService \
 *     -a fr.mmedia.claudevoiture.ESSAI_DICTEE --es phrase "…" [--es wav <fichier>] \
 *     [--ei silence <ms>] [--ez envoyer true] [--ez local true] [--ez relais true]
 *
 * ou, sans relancer la veille (elle garde l'état où Android l'a démarrée, comme en voiture) :
 *   am broadcast -n fr.mmedia.claudevoiture/.ReponseReceiver -a fr.mmedia.claudevoiture.ESSAI_DICTEE …
 *
 * [silence] : silence ajouté après la phrase, pour éprouver la fin de parole ; [envoyer] : le
 * texte part au relais comme une dictée ; [local] : reconnaissance sur l'appareil ; [relais] :
 * transcription par le relais (0.5.0), sans repli (sans [envoyer], le relais rend le texte
 * sans le traiter).
 */
object EssaiDictee {
    private const val TAG = "MMautoDictee"
    private var tts: TextToSpeech? = null
    private var parler: Parler? = null

    fun lancer(ctx: Context, phrase: String?, wav: String?, surAppareil: Boolean, silenceMs: Int, envoyer: Boolean, relais: Boolean = false) {
        val app = ctx.applicationContext
        if (wav != null) return reconnaitre(app, File(wav), surAppareil, silenceMs, envoyer, relais)
        val texte = phrase ?: "Note pour le bureau : rappeler le fournisseur demain matin."
        val fichier = File(app.getExternalFilesDir(null), "essai-dictee.wav")
        tts?.shutdown()
        var t: TextToSpeech? = null
        t = TextToSpeech(app) { statut ->
            val moteur = t ?: return@TextToSpeech
            if (statut != TextToSpeech.SUCCESS) {
                Log.i(TAG, "essai : synthèse vocale indisponible ($statut)")
                return@TextToSpeech
            }
            Log.i(TAG, "essai : synthèse ${moteur.defaultEngine}, français ${moteur.isLanguageAvailable(Locale.FRANCE)}")
            moteur.language = Locale.FRANCE
            moteur.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) {
                    Log.i(TAG, "essai : phrase synthétisée, ${fichier.length()} octets")
                    Handler(Looper.getMainLooper()).post { reconnaitre(app, fichier, surAppareil, silenceMs, envoyer, relais) }
                }

                @Deprecated("API 21")
                override fun onError(id: String?) {
                    Log.i(TAG, "essai : synthèse en échec")
                }
            })
            moteur.synthesizeToFile(texte, Bundle(), fichier, "essai")
        }
        tts = t
    }

    private fun reconnaitre(ctx: Context, fichier: File, surAppareil: Boolean, silenceMs: Int, envoyer: Boolean, relais: Boolean) {
        parler?.annuler()
        Log.i(TAG, "essai : ${fichier.name}, silence $silenceMs ms, envoi ${if (envoyer) "oui" else "non"}, reconnaissance " +
            if (relais) "par le relais" else if (surAppareil) "sur l'appareil" else "par défaut")
        val p = Parler(
            ctx, carApi = 0,
            fabriqueSource = { SourceWav(fichier, silenceMs) },
            rappel = { e -> Log.i(TAG, "essai : " + when (e) {
                is Parler.Etat.Envoye -> "TEXTE « ${e.texte} »" + if (e.carnet) " (réponse au carnet)" else ""
                is Parler.Etat.Echec -> "ÉCHEC ${e.motif}" + if (e.repli) " (repli sur la notification)" else ""
                is Parler.Etat.Partiel -> "partiel « ${e.texte} »"
                else -> e.javaClass.simpleName
            }) },
            fabriqueReconnaissance = {
                if (relais) ReconnaissanceRelais(ctx, traiter = envoyer)
                else ReconnaissanceAndroid(ctx, surAppareil = surAppareil)
            },
            envoyer = envoyer,
        )
        parler = p
        p.demarrer()
    }
}
