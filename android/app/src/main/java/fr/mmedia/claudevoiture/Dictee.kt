package fr.mmedia.claudevoiture

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.car.app.CarContext
import androidx.car.app.media.CarAudioRecord
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Dictée : une source de son et une reconnaissance, séparées pour pouvoir changer l'une sans
 * l'autre. Source : le micro de la voiture (CarAudioRecord). Reconnaissance : le service
 * d'Android sur le téléphone ([ReconnaissanceAndroid]) ou, depuis la 0.5.0, le relais, qui
 * transcrit le son lui-même ([ReconnaissanceRelais], sans repli sur celle du téléphone).
 */

/** Source de son : PCM 16 bits, mono, petit-boutiste, à [frequence] Hz. */
interface SourceAudio {
    val frequence: Int

    /** Prépare la lecture (prise du micro, ouverture du fichier), sur le fil de lecture. Peut lever une exception. */
    fun ouvrir()

    /** Lit au plus [tampon].size octets ; rend le nombre lu, ou -1 à la fin du flux. Bloquant. */
    fun lire(tampon: ByteArray): Int

    /** Rend le micro ou ferme le fichier ; débloque une lecture en cours. Sans effet si déjà fait. */
    fun fermer()
}

/** Ce que la reconnaissance rapporte, toujours sur le fil principal. */
interface RappelsDictee {
    fun ecoute() {}
    fun debutParole() {}
    fun partiel(texte: String) {}

    /** La reconnaissance juge la parole finie : la source peut être fermée. */
    fun finParole() {}

    /**
     * Texte reconnu ; [code] : erreur survenue après des résultats partiels, dont le texte est repris.
     * [transmise] non nulle : le relais a déjà traité la dictée (message à Claude ou réponse au
     * carnet) ; il ne reste au téléphone qu'à mettre son propre état à jour, sans rien renvoyer.
     */
    fun fini(texte: String, code: Int? = null, transmise: Transmise? = null)

    /** [code] : erreur de `SpeechRecognizer`, ou l'une des erreurs propres de [ReconnaissanceAndroid]. */
    fun echec(code: Int, motif: String)

    /** Compte rendu de la transcription par le relais, pour le relevé (sans contenu). */
    fun relais(compteRendu: String) {}
}

/** Dictée déjà traitée par le relais : [trajet] non nul si c'était la réponse à la question du carnet. */
data class Transmise(val trajet: String?)

/** Transforme le son d'une [SourceAudio] en texte. Une seule dictée à la fois. */
interface Reconnaissance {
    fun demarrer(source: SourceAudio, rappels: RappelsDictee)

    /** Abandon : aucun rappel ne suit. */
    fun annuler()

    /** Code de l'erreur qui empêche cette reconnaissance de servir sur ce téléphone, null si elle le peut. */
    fun empechement(): Int? = null
}

/** Micro de la voiture, par Android Auto (Car API 5). Créée sur le fil principal. */
class SourceVoiture(carContext: CarContext) : SourceAudio {
    override val frequence = CarAudioRecord.AUDIO_CONTENT_SAMPLING_RATE
    private val enregistrement = CarAudioRecord.create(carContext)
    @Volatile private var ferme = false

    override fun ouvrir() = enregistrement.startRecording()

    override fun lire(tampon: ByteArray): Int {
        if (ferme) return -1
        // Lectures d'au plus AUDIO_CONTENT_BUFFER_SIZE octets (documentation de CarAudioRecord).
        // -1 : le conducteur a fermé le micro à l'écran de la voiture.
        return enregistrement.read(tampon, 0, minOf(tampon.size, CarAudioRecord.AUDIO_CONTENT_BUFFER_SIZE))
    }

    override fun fermer() {
        if (ferme) return
        ferme = true
        runCatching { enregistrement.stopRecording() }
    }
}

/**
 * Son d'un fichier WAV (PCM 16 bits), ramené en mono 16 kHz et servi au rythme de la parole :
 * essais sans voiture. [silenceMs] : silence ajouté à la fin, pour éprouver la fin de parole.
 */
class SourceWav(private val fichier: File, private val silenceMs: Int = 0) : SourceAudio {
    override val frequence = Pcm.FREQUENCE
    private var octets: ByteArray = ByteArray(0)
    private var pos = 0
    @Volatile private var ferme = false

    override fun ouvrir() {
        val wav = Pcm.lireWav(fichier.readBytes())
        val son = Pcm.versOctets(Pcm.reechantillonner(wav.echantillons, wav.frequence, Pcm.FREQUENCE))
        octets = son + ByteArray((silenceMs.toLong() * Pcm.FREQUENCE * 2 / 1000).toInt())
        pos = 0
    }

    override fun lire(tampon: ByteArray): Int {
        if (ferme || pos >= octets.size) return -1
        val n = minOf(tampon.size, octets.size - pos)
        System.arraycopy(octets, pos, tampon, 0, n)
        pos += n
        Thread.sleep(n * 1000L / (Pcm.FREQUENCE * 2))
        return n
    }

    override fun fermer() {
        ferme = true
    }
}

/**
 * Reconnaissance par le service d'Android du téléphone (`SpeechRecognizer`), alimenté par
 * [SourceAudio] grâce à `EXTRA_AUDIO_SOURCE` (Android 13 et plus) : le service ne prend pas
 * le micro du téléphone, il lit le son qu'on lui passe par un tube.
 *
 * Essai du 2026-11-25 (émulateur, Android 14) : texte français correct quand l'application
 * est au premier plan ; en arrière-plan, Android refuse (`ERROR_INSUFFICIENT_PERMISSIONS`,
 * « caller without permission RECORD_AUDIO ») alors que le micro est accordé « pendant
 * l'utilisation ». Le résultat final peut revenir vide : le dernier résultat partiel le remplace.
 *
 * [surAppareil] : reconnaissance sur l'appareil (`createOnDeviceSpeechRecognizer`), sinon le
 * service choisi dans les réglages d'Android.
 */
class ReconnaissanceAndroid(
    private val ctx: Context,
    private val langue: String = "fr-FR",
    private val surAppareil: Boolean = false,
) : Reconnaissance {
    private val principal = Handler(Looper.getMainLooper())
    private var sr: SpeechRecognizer? = null
    private var source: SourceAudio? = null
    private var tuyau: Array<ParcelFileDescriptor>? = null
    private var garde: Runnable? = null
    @Volatile private var enCours = false

    override fun demarrer(source: SourceAudio, rappels: RappelsDictee) {
        annuler()
        if (Build.VERSION.SDK_INT < 33) return rappels.echec(ERREUR_ANDROID, motif(ERREUR_ANDROID))
        if (!disponible(ctx, surAppareil)) return rappels.echec(ERREUR_SERVICE, motif(ERREUR_SERVICE))

        val t = ParcelFileDescriptor.createPipe()
        tuyau = t
        this.source = source
        enCours = true
        val r = if (surAppareil) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
        else SpeechRecognizer.createSpeechRecognizer(ctx)
        sr = r
        var dernierPartiel = ""
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                Log.i(TAG, "prêt")
                if (enCours) rappels.ecoute()
            }

            override fun onBeginningOfSpeech() {
                Log.i(TAG, "début de parole")
                if (enCours) rappels.debutParole()
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                Log.i(TAG, "fin de parole")
                if (enCours) rappels.finParole()
            }

            override fun onError(error: Int) {
                Log.i(TAG, "erreur $error (${motif(error)})")
                if (!enCours) return
                terminer()
                // Erreur après des résultats partiels (fin du flux, réseau) : garder ce qui a été entendu.
                if (dernierPartiel.isNotBlank()) rappels.fini(dernierPartiel, error)
                else rappels.echec(error, motif(error))
            }

            override fun onResults(results: Bundle?) {
                val texte = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                Log.i(TAG, "résultat : ${texte.length} caractères")
                if (!enCours) return
                terminer()
                if (texte.isBlank() && dernierPartiel.isBlank()) {
                    rappels.echec(SpeechRecognizer.ERROR_NO_MATCH, motif(SpeechRecognizer.ERROR_NO_MATCH))
                } else {
                    rappels.fini(texte.ifBlank { dernierPartiel })
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val texte = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (texte.isNotBlank() && enCours) {
                    dernierPartiel = texte
                    rappels.partiel(texte)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, langue)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, t[0])
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, source.frequence)
        r.startListening(intent)

        // Le son passe de la source au tube sur un fil à part : la lecture est bloquante.
        thread(name = "dictee-pompe") {
            val sortie = ParcelFileDescriptor.AutoCloseOutputStream(t[1])
            var panne: Exception? = null
            try {
                source.ouvrir()
                val tampon = ByteArray(Pcm.FREQUENCE / 10 * 2) // 100 ms au plus
                while (enCours) {
                    val n = source.lire(tampon)
                    if (n < 0) break
                    if (n > 0) sortie.write(tampon, 0, n)
                }
            } catch (e: Exception) {
                // Tube fermé par l'arrêt de la dictée (IOException), ou micro refusé.
                panne = e
            } finally {
                runCatching { source.fermer() }
                runCatching { sortie.close() }
            }
            principal.post {
                if (!enCours) return@post
                val p = panne
                if (p != null && p !is IOException) {
                    Log.w(TAG, "source audio : ${p.javaClass.simpleName} ${p.message ?: ""}")
                    terminer()
                    rappels.echec(ERREUR_SOURCE, motif(ERREUR_SOURCE) + " (${p.javaClass.simpleName})")
                    return@post
                }
                // Flux fini : la reconnaissance doit rendre son texte. Sinon, ne pas rester muet.
                val g = Runnable {
                    if (enCours) {
                        terminer()
                        if (dernierPartiel.isNotBlank()) rappels.fini(dernierPartiel, ERREUR_SANS_REPONSE)
                        else rappels.echec(ERREUR_SANS_REPONSE, motif(ERREUR_SANS_REPONSE))
                    }
                }
                garde = g
                principal.postDelayed(g, DELAI_REPONSE_MS)
            }
        }
    }

    override fun empechement(): Int? = when {
        Build.VERSION.SDK_INT < 33 -> ERREUR_ANDROID
        !disponible(ctx, surAppareil) -> ERREUR_SERVICE
        else -> null
    }

    override fun annuler() {
        if (sr == null && tuyau == null) return
        enCours = false
        runCatching { sr?.cancel() }
        terminer()
    }

    private fun terminer() {
        enCours = false
        garde?.let { principal.removeCallbacks(it) }
        garde = null
        runCatching { source?.fermer() }
        source = null
        runCatching { sr?.destroy() }
        sr = null
        tuyau?.forEach { runCatching { it.close() } }
        tuyau = null
    }

    companion object {
        private const val TAG = "MMautoDictee"
        private const val DELAI_REPONSE_MS = 15_000L

        // Erreurs propres, hors de la plage des codes de SpeechRecognizer.
        const val ERREUR_ANDROID = 101
        const val ERREUR_SERVICE = 102
        const val ERREUR_SOURCE = 103
        const val ERREUR_SANS_REPONSE = 104

        fun disponible(ctx: Context, surAppareil: Boolean = false): Boolean =
            Build.VERSION.SDK_INT >= 33 &&
                if (surAppareil) SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
                else SpeechRecognizer.isRecognitionAvailable(ctx)

        fun motif(code: Int): String = when (code) {
            ERREUR_ANDROID -> "la dictée par la voiture demande Android 13 au moins"
            ERREUR_SERVICE -> "aucun service de reconnaissance vocale sur le téléphone"
            ERREUR_SOURCE -> "micro de la voiture indisponible"
            ERREUR_SANS_REPONSE -> "la reconnaissance vocale ne répond pas"
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "je n'ai rien compris"
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "reconnaissance vocale sans réseau"
            SpeechRecognizer.ERROR_AUDIO -> "son illisible pour la reconnaissance vocale"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                "le téléphone refuse le micro à MMauto ; à l'arrêt, ouvrez MMauto une fois sur le téléphone"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "reconnaissance vocale occupée"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "français indisponible pour la reconnaissance vocale"
            SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "service de reconnaissance vocale en échec"
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "reconnaissance vocale saturée"
            else -> "reconnaissance vocale en échec (code $code)"
        }
    }
}

/** Calculs sur le son, sans Android : essais unitaires possibles. */
object Pcm {
    const val FREQUENCE = 16_000

    class Wav(val frequence: Int, val echantillons: ShortArray)

    /** WAV PCM 16 bits, mono ou stéréo (ramené en mono). */
    fun lireWav(o: ByteArray): Wav {
        fun u16(i: Int) = (o[i].toInt() and 0xff) or ((o[i + 1].toInt() and 0xff) shl 8)
        fun u32(i: Int) = u16(i) or (u16(i + 2) shl 16)
        fun id(i: Int) = String(o, i, 4, Charsets.US_ASCII)
        if (o.size < 12 || id(0) != "RIFF" || id(8) != "WAVE") throw IOException("pas un fichier WAV")
        var i = 12
        var canaux = 0
        var frequence = 0
        var bits = 0
        while (i + 8 <= o.size) {
            val nom = id(i)
            val taille = u32(i + 4)
            val debut = i + 8
            when (nom) {
                "fmt " -> {
                    if (u16(debut) != 1) throw IOException("WAV non PCM")
                    canaux = u16(debut + 2)
                    frequence = u32(debut + 4)
                    bits = u16(debut + 14)
                }
                "data" -> {
                    if (bits != 16 || canaux !in 1..2) throw IOException("WAV : 16 bits mono ou stéréo attendus")
                    // Taille parfois fausse (flux écrit sans la connaître) : bornée au fichier.
                    val fin = if (taille <= 0) o.size else minOf(o.size, debut + taille)
                    val n = (fin - debut) / (2 * canaux)
                    val s = ShortArray(n) { k ->
                        var somme = 0
                        for (c in 0 until canaux) somme += u16(debut + (k * canaux + c) * 2).toShort().toInt()
                        (somme / canaux).toShort()
                    }
                    return Wav(frequence, s)
                }
            }
            if (taille < 0) break
            i = debut + taille + (taille and 1)
        }
        throw IOException("WAV sans données")
    }

    /** Rééchantillonnage linéaire : suffisant pour la parole. */
    fun reechantillonner(s: ShortArray, de: Int, vers: Int): ShortArray {
        if (de == vers || s.isEmpty()) return s
        val n = (s.size.toLong() * vers / de).toInt()
        return ShortArray(n) { k ->
            val x = k.toDouble() * de / vers
            val i = x.toInt()
            val f = x - i
            val a = s[minOf(i, s.size - 1)]
            val b = s[minOf(i + 1, s.size - 1)]
            (a + (b - a) * f).toInt().toShort()
        }
    }

    fun versOctets(s: ShortArray): ByteArray {
        val o = ByteArray(s.size * 2)
        for (k in s.indices) {
            o[2 * k] = (s[k].toInt() and 0xff).toByte()
            o[2 * k + 1] = ((s[k].toInt() shr 8) and 0xff).toByte()
        }
        return o
    }
}
