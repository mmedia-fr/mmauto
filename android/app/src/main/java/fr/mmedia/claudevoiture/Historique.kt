package fr.mmedia.claudevoiture

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Messages du relais gardés pour l'écran de la voiture (0.4.0) : conversation en cours,
 * relecture, conversations précédentes. Alimenté par la veille à chaque lecture du relais, et
 * recalé sur tout l'historique du relais à l'ouverture de l'écran. La notification de
 * messagerie garde sa propre liste ([Conversation]), inchangée.
 */
object Historique {
    private const val GARDES = 200
    private const val TEXTE_MAX = 2_000
    private val ecouteurs = CopyOnWriteArraySet<() -> Unit>()
    private val principal = Handler(Looper.getMainLooper())

    @Synchronized
    fun tous(ctx: Context): List<MessageFil> {
        val t = runCatching { JSONArray(Reglages(ctx).historiqueRelais) }.getOrElse { JSONArray() }
        return (0 until t.length()).mapNotNull { i ->
            runCatching {
                val o = t.getJSONObject(i)
                MessageFil(
                    o.getLong("seq"), o.getString("role"), o.getString("texte"),
                    o.optString("fil").ifEmpty { null }, o.optLong("heure")
                )
            }.getOrNull()
        }
    }

    /** Messages reçus du relais ; [dernier] : numéro du dernier message du relais. */
    @Synchronized
    fun ajouter(ctx: Context, recus: List<MessageRelais>, dernier: Long) {
        val deja = tous(ctx)
        val fusion = Fils.fusionner(
            GARDES, deja,
            recus.map { MessageFil(it.seq, it.role, it.texte.take(TEXTE_MAX), it.fil, it.heure) },
            dernier
        )
        if (fusion == deja) return
        val t = JSONArray()
        fusion.forEach {
            t.put(
                JSONObject().put("seq", it.seq).put("role", it.role).put("texte", it.texte)
                    .put("fil", it.fil ?: "").put("heure", it.heure)
            )
        }
        Reglages(ctx).historiqueRelais = t.toString()
        principal.post { ecouteurs.forEach { runCatching { it() } } }
    }

    fun ecouter(f: () -> Unit) {
        ecouteurs += f
    }

    fun retirer(f: () -> Unit) {
        ecouteurs -= f
    }
}
