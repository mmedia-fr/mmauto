package fr.mmedia.claudevoiture

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Dictée transcrite par le relais (0.5.0) : le son de la voiture est gardé, compressé en Opus
 * et envoyé au relais (`POST /v1/dictee`), qui le transcrit puis le traite comme une dictée :
 * réponse à la question du carnet en attente, sinon message à Claude.
 *
 * Sans repli (choix du 2026-12-09) : la reconnaissance du téléphone n'écoute pas en
 * même temps, et le son ne part qu'au relais. Si le relais échoue, la dictée échoue : le
 * conducteur appuie de nouveau sur le micro. La capture s'arrête au second appui, ou au silence
 * mesuré par [FinDeCapture] sur le volume du son.
 *
 * [traiter] faux : le relais rend le texte sans le traiter (essai sans envoi).
 */
class ReconnaissanceRelais(
    private val ctx: Context,
    private val traiter: Boolean = true,
    private val attenteMaxMs: Int = 25_000,
) : Reconnaissance {
    private val principal = Handler(Looper.getMainLooper())
    @Volatile private var enCours = false
    private var source: SourceAudio? = null
    private var rappels: RappelsDictee? = null
    @Volatile private var connexion: HttpURLConnection? = null

    /** Numéro de la dictée en cours : le résultat d'une dictée annulée entre-temps est ignoré. */
    @Volatile private var numero = 0

    override fun demarrer(source: SourceAudio, rappels: RappelsDictee) {
        annuler()
        enCours = true
        this.source = source
        this.rappels = rappels
        val n = ++numero
        rappels.ecoute()
        thread(name = "dictee-relais") { capturerPuisEnvoyer(source, n) }
    }

    private fun capturerPuisEnvoyer(source: SourceAudio, n: Int) {
        val pcm = ByteArrayOutputStream()
        var panne: Exception? = null
        try {
            source.ouvrir()
            val tampon = ByteArray(Pcm.FREQUENCE / 10 * 2) // 100 ms au plus
            while (enCours && n == numero) {
                val lu = source.lire(tampon)
                if (lu < 0) break
                if (lu > 0) pcm.write(tampon, 0, lu)
                if (pcm.size() >= OCTETS_MAX) break
            }
        } catch (e: Exception) {
            panne = e
        } finally {
            runCatching { source.fermer() }
        }
        if (!enCours || n != numero) return
        if (panne != null && panne !is IOException) {
            Log.w(TAG, "source audio : ${panne.javaClass.simpleName} ${panne.message ?: ""}")
            val code = ReconnaissanceAndroid.ERREUR_SOURCE
            principal.post { conclure(n, IssueDictee.Echec(code, ReconnaissanceAndroid.motif(code) + " (${panne.javaClass.simpleName})")) }
            return
        }
        // Capture finie : l'écran passe à « traitement » pendant l'envoi.
        principal.post { if (enCours && n == numero) rappels?.finParole() }

        // Le relais tranche : réponse au carnet si une question attend, sinon message à Claude.
        // Des événements du trajet encore dans la file du téléphone doivent passer avant la
        // réponse : le relais rend alors le texte seul, que le téléphone met dans la file.
        val trajet = Carnet.questionEnCours(ctx)
        val texteSeul = !traiter || (trajet != null && Carnet.enAttente(ctx) > 0)
        val debut = SystemClock.elapsedRealtime()
        val son = Encodage.preparer(ctx, pcm.toByteArray(), source.frequence)
        val envoi = "${son.format} ${son.octets.size} octets"
        var cause: String
        val issue: IssueDictee = try {
            val d = Relais(Reglages(ctx)).dictee(son.octets, son.type, trajet, texteSeul, attenteMaxMs) { connexion = it }
            val transmise = when (d.voie) {
                "carnet" -> Transmise(trajet)
                "claude" -> Transmise(null)
                else -> null
            }
            cause = "${d.texte.length} caractères" + if (transmise != null) ", traité (${d.voie})" else ""
            IssueDictee.Texte(d.texte, transmise = transmise)
        } catch (e: RefusRelais) {
            cause = "HTTP ${e.code}"
            when (e.code) {
                422 -> IssueDictee.Echec(CODE_RIEN_COMPRIS, "je n'ai rien compris")
                404 -> IssueDictee.Echec(ERREUR_SANS_TRANSCRIPTION, MOTIF_SANS_TRANSCRIPTION)
                else -> IssueDictee.Echec(ERREUR_RELAIS, "transcription par le relais en échec")
            }
        } catch (e: Exception) {
            cause = if (enCours) "réseau (${e.javaClass.simpleName.removeSuffix("Exception")})" else "abandonné"
            IssueDictee.Echec(ERREUR_RELAIS, "relais injoignable pour la transcription")
        } finally {
            connexion = null
        }
        val s = String.format(Locale.ROOT, "%.1f", (SystemClock.elapsedRealtime() - debut) / 1000.0).replace('.', ',')
        principal.post {
            if (enCours && n == numero) rappels?.relais("$envoi, $cause en $s s")
            conclure(n, issue)
        }
    }

    /** Sur le fil principal : une seule issue par dictée, rien après une annulation. */
    private fun conclure(n: Int, d: IssueDictee) {
        if (!enCours || n != numero) return
        val r = rappels ?: return
        terminer()
        when (d) {
            is IssueDictee.Texte -> r.fini(d.texte, d.code, d.transmise)
            is IssueDictee.Echec -> r.echec(d.code, d.motif)
        }
    }

    override fun annuler() {
        if (!enCours) return
        terminer()
    }

    private fun terminer() {
        enCours = false
        runCatching { source?.fermer() }
        source = null
        // Abandon de l'envoi en cours : le relais voit la connexion fermée et ne traite pas la dictée.
        connexion?.let { c -> thread(name = "dictee-abandon") { runCatching { c.disconnect() } } }
        connexion = null
    }

    companion object {
        private const val TAG = "MMautoDictee"

        /** Transcription par le relais en échec (réseau, service), hors de la plage de `SpeechRecognizer`. */
        const val ERREUR_RELAIS = 105

        /**
         * Relais sans transcription (404 : pas de section `transcription` dans son profil, ou
         * relais antérieur à la 0.5.0). Défaut durable : réessayer n'y change rien.
         */
        const val ERREUR_SANS_TRANSCRIPTION = 106
        const val MOTIF_SANS_TRANSCRIPTION =
            "le relais ne transcrit pas la voix : décochez « Transcription par le relais » dans MMauto"

        /** `SpeechRecognizer.ERROR_NO_MATCH` : rien compris. */
        const val CODE_RIEN_COMPRIS = 7

        /** Une minute de PCM 16 kHz : la durée maximale de [FinDeCapture]. */
        const val OCTETS_MAX = 60 * Pcm.FREQUENCE * 2
    }
}

/** Choix de la reconnaissance d'une dictée, selon les réglages. */
object Reconnaissances {
    fun pour(ctx: Context): Reconnaissance {
        val r = Reglages(ctx)
        return if (r.dicteeRelais && r.configure) ReconnaissanceRelais(ctx) else ReconnaissanceAndroid(ctx)
    }
}

/** Issue d'une reconnaissance : un texte, ou un échec et son code. */
sealed class IssueDictee {
    data class Texte(val texte: String, val code: Int? = null, val transmise: Transmise? = null) : IssueDictee()
    data class Echec(val code: Int, val motif: String) : IssueDictee()
}

/** Son prêt à envoyer au relais. [format] : pour le relevé (« opus », ou « wav (<cause>) » si Opus a échoué). */
class SonDictee(val octets: ByteArray, val type: String, val format: String)

/**
 * Compression du son pour l'envoi : Ogg Opus à 24 kbit/s par le codeur d'Android (MediaCodec et
 * MediaMuxer, Android 10 et plus), environ onze fois plus petit que le PCM (3 Ko par seconde de
 * parole) ; à défaut, WAV. Le codeur Opus d'Android n'est pas garanti sur tous les appareils :
 * le relevé dit lequel est parti.
 */
object Encodage {
    const val DEBIT_OPUS = 24_000

    fun preparer(ctx: Context, pcm: ByteArray, frequence: Int): SonDictee = try {
        val f = File.createTempFile("dictee", ".ogg", ctx.cacheDir)
        try {
            SonDictee(opus(pcm, frequence, f), "audio/ogg", "opus")
        } finally {
            f.delete()
        }
    } catch (e: Exception) {
        Log.w("MMautoDictee", "Opus impossible : ${e.javaClass.simpleName} ${e.message ?: ""}")
        SonDictee(wav(pcm, frequence), "audio/wav", "wav (${e.javaClass.simpleName.removeSuffix("Exception")})")
    }

    /** En-tête WAV devant du PCM 16 bits mono petit-boutiste. */
    fun wav(pcm: ByteArray, frequence: Int): ByteArray {
        val n = pcm.size - pcm.size % 2
        val o = ByteArray(44 + n)
        fun ascii(i: Int, s: String) = s.forEachIndexed { k, c -> o[i + k] = c.code.toByte() }
        fun u16(i: Int, v: Int) { o[i] = v.toByte(); o[i + 1] = (v shr 8).toByte() }
        fun u32(i: Int, v: Int) { u16(i, v and 0xffff); u16(i + 2, v ushr 16) }
        ascii(0, "RIFF"); u32(4, 36 + n); ascii(8, "WAVEfmt ")
        u32(16, 16); u16(20, 1); u16(22, 1); u32(24, frequence); u32(28, frequence * 2); u16(32, 2); u16(34, 16)
        ascii(36, "data"); u32(40, n)
        System.arraycopy(pcm, 0, o, 44, n)
        return o
    }

    /** Ogg Opus, mono, [debit] bit/s. Lève une exception si le téléphone n'a pas le codeur. */
    fun opus(pcm: ByteArray, frequence: Int, fichier: File, debit: Int = DEBIT_OPUS): ByteArray {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, frequence, 1)
        format.setInteger(MediaFormat.KEY_BIT_RATE, debit)
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        var muxer: MediaMuxer? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val m = MediaMuxer(fichier.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
            muxer = m
            val info = MediaCodec.BufferInfo()
            var piste = -1
            var lu = 0
            var finEntree = false
            val limite = SystemClock.elapsedRealtime() + 10_000
            while (true) {
                if (SystemClock.elapsedRealtime() > limite) throw IOException("codeur Opus sans fin")
                if (!finEntree) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val b = codec.getInputBuffer(i) ?: throw IOException("tampon d'entrée absent")
                        b.clear()
                        val n = minOf(b.remaining() and 1.inv(), pcm.size - lu)
                        b.put(pcm, lu, n)
                        val t = (lu / 2).toLong() * 1_000_000L / frequence
                        lu += n
                        finEntree = lu >= pcm.size
                        codec.queueInputBuffer(i, 0, n, t, if (finEntree) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    piste = m.addTrack(codec.outputFormat)
                    m.start()
                } else if (o >= 0) {
                    val b = codec.getOutputBuffer(o)
                    if (b != null && piste >= 0 && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        b.position(info.offset)
                        b.limit(info.offset + info.size)
                        m.writeSampleData(piste, b, info)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            m.stop()
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { muxer?.release() }
        }
        return fichier.readBytes()
    }
}
