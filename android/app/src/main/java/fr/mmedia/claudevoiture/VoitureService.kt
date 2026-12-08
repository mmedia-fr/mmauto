package fr.mmedia.claudevoiture

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.messaging.model.CarMessage
import androidx.car.app.messaging.model.ConversationCallback
import androidx.car.app.messaging.model.ConversationItem
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarText
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import androidx.core.app.Person
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Écran de MMauto dans Android Auto (0.4.0) : application de messagerie à gabarits
 * (catégorie MESSAGING), en plus de la messagerie par notifications, qui reste la voie de
 * repli et lit toujours les réponses à voix haute.
 *
 * - conversation en cours (`ConversationItem`, Car API 7 ; en deçà, lignes simples) ;
 * - « Parler » : micro de la voiture et reconnaissance vocale du téléphone ([Parler]) ;
 * - « Nouvelle conversation » (`POST /v1/fil`) ;
 * - relecture de la conversation et des conversations précédentes.
 *
 * Chaque étape utile au diagnostic va au relevé (`Diag`), sans contenu.
 */
class VoitureService : CarAppService() {
    // Tout hôte peut se lier ; la session vérifie l'hôte contre la liste de la bibliothèque
    // (signatures d'Android Auto) et le note au relevé, ce qu'un refus ici ne permettrait pas.
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(): Session {
        val h = hostInfo
        val reconnu = h != null && runCatching {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
                .isValidHost(h)
        }.getOrDefault(false)
        return VoitureSession(h?.packageName ?: "inconnu", reconnu)
    }
}

class VoitureSession(private val hote: String, private val reconnu: Boolean) : Session() {
    override fun onCreateScreen(intent: Intent): Screen {
        val api = carContext.carAppApiLevel
        Diag.noter(
            carContext,
            "voiture : écran à gabarits ouvert, hôte $hote ${if (reconnu) "reconnu" else "NON reconnu"}, " +
                "Car API $api, Android ${Build.VERSION.SDK_INT}" + when {
                    !Niveaux.parler(api) -> ", sans « Parler » (Car API 5 requise)"
                    !Niveaux.conversations(api) -> ", conversation en lignes simples (Car API 7 requise)"
                    else -> ""
                }
        )
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = Diag.noter(carContext, "voiture : écran à gabarits fermé")
        })
        // Veille relancée à l'ouverture de l'écran : elle peut y gagner le droit au micro (voir Parler).
        VeilleService.demarrer(carContext)
        return if (reconnu) EcranConversation(carContext) else EcranRefus(carContext)
    }
}

/** Hôte inconnu : rien de la conversation ne lui est montré. */
class EcranRefus(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template =
        MessageTemplate.Builder("Cet écran n'est proposé qu'à Android Auto.")
            .setTitle("MMauto")
            .setHeaderAction(Action.APP_ICON)
            .build()
}

private val HEURE = SimpleDateFormat("HH 'h' mm", Locale.FRANCE)
private val DATE = SimpleDateFormat("dd/MM 'à' HH 'h' mm", Locale.FRANCE)
internal fun heure(ms: Long): String = synchronized(HEURE) { HEURE.format(Date(ms)) }
internal fun date(ms: Long): String = synchronized(DATE) { DATE.format(Date(ms)) }

/** Nombre d'éléments de liste admis par l'hôte (Car API 2), 6 à défaut. */
internal fun limiteListe(c: CarContext): Int =
    if (c.carAppApiLevel >= 2) runCatching {
        c.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
    }.getOrDefault(6) else 6

/** [teinte] : couleur choisie par l'hôte (jour, nuit) ; null pour une icône sur fond coloré. */
internal fun icone(c: CarContext, res: Int, teinte: CarColor? = CarColor.DEFAULT): CarIcon =
    CarIcon.Builder(IconCompat.createWithResource(c, res)).apply { teinte?.let { setTint(it) } }.build()

internal fun Row.Builder.lignes(l: List<String>): Row.Builder {
    l.filter { it.isNotBlank() }.take(Decoupage.LIGNES_PAR_BLOC).forEach { addText(it) }
    return this
}

class EcranConversation(carContext: CarContext) : Screen(carContext) {
    private val api = carContext.carAppApiLevel
    private val principal = Handler(Looper.getMainLooper())
    private var statut = "Appuyez sur le micro pour parler à Claude."
    private var premierRendu = true
    private var prevu = false
    private var dernierRendu = 0L
    private val replisAnnonces = mutableSetOf<String>()
    private val surChangement: () -> Unit = { rafraichir() }
    private val parler = Parler(carContext, api, { SourceVoiture(carContext) }, ::etat)

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                Historique.ecouter(surChangement)
                synchroniser()
            }

            override fun onStop(owner: LifecycleOwner) = Historique.retirer(surChangement)

            // Pas d'arrêt de la dictée à onStop : l'hôte peut couvrir l'écran pendant la capture.
            override fun onDestroy(owner: LifecycleOwner) = parler.annuler()
        })
    }

    /** Recalage sur tout l'historique du relais (200 derniers messages, tous fils confondus). */
    private fun synchroniser() {
        val ctx = carContext.applicationContext
        val r = Reglages(ctx)
        if (!r.configure) {
            statut = "MMauto n'est pas configurée : adresse du relais et jeton à régler sur le téléphone."
            rafraichir(true)
            return
        }
        thread {
            val res = runCatching { Relais(r).messages(0, 0) }
            res.onSuccess { Historique.ajouter(ctx, it.messages, it.dernier) }
            if (res.isFailure) principal.post {
                statut = "Relais injoignable : messages gardés sur le téléphone."
                rafraichir(true)
            }
        }
        VeilleService.ecouter(ctx)
    }

    private fun rafraichir(immediat: Boolean = false) {
        if (prevu) return
        prevu = true
        // L'hôte limite les mises à jour d'écran : une par seconde au plus.
        val attente = if (immediat) 0L else maxOf(0L, dernierRendu + 1_000 - SystemClock.uptimeMillis())
        principal.postDelayed({
            prevu = false
            dernierRendu = SystemClock.uptimeMillis()
            invalidate()
        }, attente)
    }

    private fun etat(e: Parler.Etat) {
        statut = when (e) {
            Parler.Etat.Ecoute -> "À l'écoute : parlez."
            is Parler.Etat.Partiel -> "« ${e.texte} »"
            Parler.Etat.Traitement -> "Reconnaissance en cours…"
            is Parler.Etat.Envoye -> (if (e.carnet) "Réponse au carnet : « " else "Envoyé : « ") + e.texte + " »"
            is Parler.Etat.Echec -> "Échec : ${e.motif}." +
                if (e.repli) " Répondez par la notification." else " Appuyez de nouveau sur le micro."
        }
        if (e is Parler.Etat.Echec) {
            runCatching { CarToast.makeText(carContext, statut.take(120), CarToast.LENGTH_LONG).show() }
            // Défaut durable : un message lu à voix haute par la notification, qui garde « Répondre ».
            if (e.repli && replisAnnonces.add(e.motif)) {
                Conversation.ajouter(
                    carContext.applicationContext, deMoi = false, alerter = true,
                    texte = "Le bouton Parler n'a pas pu servir : ${e.motif}. Répondez à ce message pour dicter."
                )
            }
        }
        rafraichir(e !is Parler.Etat.Partiel)
    }

    private fun appuiParler() {
        if (parler.actif) return parler.terminer()
        val ctx = carContext
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Diag.noter(ctx, "parler : micro non autorisé, demande affichée sur le téléphone")
            statut = "Autorisez le micro à MMauto sur l'écran du téléphone, à l'arrêt."
            rafraichir(true)
            runCatching {
                ctx.requestPermissions(listOf(Manifest.permission.RECORD_AUDIO)) { accordees, _ ->
                    Diag.noter(ctx, "parler : micro ${if (accordees.isNotEmpty()) "accordé" else "refusé"} depuis la voiture")
                    if (accordees.isNotEmpty()) parler.demarrer()
                }
            }.onFailure { Diag.noter(ctx, "parler : demande du micro impossible : ${it.javaClass.simpleName}") }
            return
        }
        parler.demarrer()
    }

    private fun nouvelle() {
        parler.annuler()
        statut = "Ouverture d'une nouvelle conversation…"
        rafraichir(true)
        val ctx = carContext.applicationContext
        thread {
            val r = runCatching { Relais(Reglages(ctx)).nouveauFil() }
            Diag.noter(ctx, "voiture : nouvelle conversation " + if (r.isSuccess) "ouverte" else "en échec (${r.exceptionOrNull()?.javaClass?.simpleName})")
            principal.post {
                statut = if (r.isSuccess) "Nouvelle conversation ouverte. Appuyez sur le micro pour parler."
                else "Relais injoignable : nouvelle conversation non ouverte."
                rafraichir(true)
            }
            VeilleService.ecouter(ctx)
        }
    }

    override fun onGetTemplate(): Template = try {
        gabarit().also {
            if (premierRendu) {
                premierRendu = false
                Diag.noter(carContext, "voiture : premier gabarit rendu (conversation ${if (Niveaux.conversations(api)) "ConversationItem" else "en lignes"})")
            }
        }
    } catch (e: Exception) {
        Diag.noter(carContext, "voiture : gabarit refusé : ${e.javaClass.simpleName} ${e.message ?: ""}".take(300))
        MessageTemplate.Builder("L'écran de MMauto n'a pas pu s'afficher. Répondez par la notification.")
            .setTitle("MMauto")
            .setHeaderAction(Action.APP_ICON)
            .build()
    }

    private fun gabarit(): Template {
        val tous = Historique.tous(carContext)
        val fil = Fils.courant(tous)
        val duFil = Fils.du(tous, fil)
        val liste = ItemList.Builder()

        if (Niveaux.conversations(api) && duFil.isNotEmpty()) {
            liste.addItem(conversation(duFil))
        } else {
            val d = duFil.lastOrNull()
            liste.addItem(
                Row.Builder()
                    .setTitle(d?.let { Fils.auteur(it.role) + if (it.heure > 0) ", " + heure(it.heure) else "" } ?: "Claude")
                    .lignes(d?.let { Decoupage.blocs(it.texte).firstOrNull() } ?: listOf("Aucun message pour l'instant."))
                    .build()
            )
        }
        liste.addItem(Row.Builder().setTitle("Dictée").lignes(Decoupage.blocs(statut).firstOrNull() ?: listOf("…")).build())
        liste.addItem(
            Row.Builder()
                .setTitle("Relire la conversation")
                .addText(
                    if (duFil.isEmpty()) "Aucun message"
                    else "${duFil.size} message${if (duFil.size > 1) "s" else ""}" +
                        (duFil.last().heure.takeIf { it > 0 }?.let { ", le dernier à " + heure(it) } ?: "")
                )
                .setBrowsable(true)
                .setOnClickListener { screenManager.push(EcranMessages(carContext, fil, "Conversation en cours", 0)) }
                .build()
        )
        val precedents = Fils.precedents(tous)
        liste.addItem(
            Row.Builder()
                .setTitle("Conversations précédentes")
                .addText(if (precedents.isEmpty()) "Aucune" else "${precedents.size} gardée${if (precedents.size > 1) "s" else ""} par le relais")
                .setBrowsable(true)
                .setOnClickListener { screenManager.push(EcranFils(carContext, 0)) }
                .build()
        )

        val t = ListTemplate.Builder().setSingleList(liste.build())
        val nouvelle = Action.Builder()
            .setTitle("Nouvelle conversation")
            .setIcon(icone(carContext, R.drawable.ic_nouvelle))
            .setOnClickListener { nouvelle() }
            .build()
        val micro = Action.Builder()
            .setIcon(icone(carContext, if (parler.actif) R.drawable.ic_arret else R.drawable.ic_micro, if (Niveaux.entete(api)) null else CarColor.DEFAULT))
            .setOnClickListener { appuiParler() }
        when {
            Niveaux.entete(api) -> {
                // Car API 7 : en-tête avec « Nouvelle conversation », micro en bouton flottant (icône seule).
                t.setHeader(
                    Header.Builder().setTitle("Claude").setStartHeaderAction(Action.APP_ICON)
                        .addEndHeaderAction(nouvelle).build()
                )
                t.addAction(micro.setBackgroundColor(CarColor.BLUE).build())
            }
            Niveaux.parler(api) -> {
                @Suppress("DEPRECATION")
                t.setTitle("Claude").setHeaderAction(Action.APP_ICON)
                    .setActionStrip(
                        ActionStrip.Builder()
                            .addAction(micro.setTitle(if (parler.actif) "Terminer" else "Parler").build())
                            .addAction(Action.Builder().setIcon(icone(carContext, R.drawable.ic_nouvelle)).setOnClickListener { nouvelle() }.build())
                            .build()
                    )
            }
            else -> {
                @Suppress("DEPRECATION")
                t.setTitle("Claude").setHeaderAction(Action.APP_ICON)
                    .setActionStrip(ActionStrip.Builder().addAction(nouvelle).build())
            }
        }
        return t.build()
    }

    private fun conversation(m: List<MessageFil>): ConversationItem {
        val moi = Person.Builder().setName("Moi").setKey("moi").build()
        val claude = Person.Builder().setName("Claude").setKey("claude").setBot(true).build()
        val maintenant = System.currentTimeMillis()
        val messages = m.takeLast(MESSAGES_CONVERSATION).map { x ->
            CarMessage.Builder()
                .setSender(if (x.role == "moi") null else claude)
                .setBody(CarText.create(x.texte.ifBlank { "…" }))
                .setReceivedTimeEpochMillis(if (x.heure > 0) x.heure else maintenant)
                // Tout est marqué lu : la notification lit déjà les réponses à voix haute.
                .setRead(true)
                .build()
        }
        return ConversationItem.Builder()
            .setId("claude")
            .setTitle(CarText.create("Claude"))
            .setSelf(moi)
            .setGroupConversation(false)
            .setMessages(messages)
            .setConversationCallback(object : ConversationCallback {
                override fun onMarkAsRead() = Conversation.marquerLu(carContext.applicationContext)

                // Réponse dictée par l'hôte (son assistant), comme « Répondre » sur la notification.
                override fun onTextReply(replyText: String) {
                    val ctx = carContext.applicationContext
                    Diag.noter(ctx, "voiture : réponse dictée par l'hôte (ConversationItem), ${replyText.length} caractères")
                    if (replyText.isNotBlank()) ReponseReceiver.envoyer(ctx, replyText.trim())
                }
            })
            .build()
    }

    companion object {
        private const val MESSAGES_CONVERSATION = 10
    }
}

/** Relecture d'une conversation, du plus récent au plus ancien, par pages. */
class EcranMessages(
    carContext: CarContext,
    private val fil: String?,
    private val titre: String,
    private val page: Int,
) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val lignes = Fils.relecture(Fils.du(Historique.tous(carContext), fil), ::heure)
        val (vues, plus) = Fils.page(lignes, limiteListe(carContext), page)
        val l = ItemList.Builder().setNoItemsMessage("Aucun message")
        vues.forEach { e -> l.addItem(Row.Builder().setTitle(e.titre).lignes(e.lignes).build()) }
        if (plus) {
            l.addItem(
                Row.Builder().setTitle("Plus anciens").setBrowsable(true)
                    .setOnClickListener { screenManager.push(EcranMessages(carContext, fil, titre, page + 1)) }
                    .build()
            )
        }
        @Suppress("DEPRECATION")
        return ListTemplate.Builder().setSingleList(l.build())
            .setTitle(if (page == 0) titre else "$titre, suite ${page + 1}")
            .setHeaderAction(Action.BACK)
            .build()
    }
}

/** Conversations précédentes gardées par le relais. */
class EcranFils(carContext: CarContext, private val page: Int) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val fils = Fils.precedents(Historique.tous(carContext))
        val (vues, plus) = Fils.page(fils, limiteListe(carContext), page)
        val l = ItemList.Builder().setNoItemsMessage("Aucune conversation précédente")
        vues.forEach { r ->
            val t = if (r.debut > 0) "Conversation du " + date(r.debut) else "Conversation"
            l.addItem(
                Row.Builder().setTitle(t)
                    .lignes(listOf(Decoupage.apercu(r.apercu), "${r.nombre} message${if (r.nombre > 1) "s" else ""}"))
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(EcranMessages(carContext, r.fil, t, 0)) }
                    .build()
            )
        }
        if (plus) {
            l.addItem(
                Row.Builder().setTitle("Plus anciennes").setBrowsable(true)
                    .setOnClickListener { screenManager.push(EcranFils(carContext, page + 1)) }
                    .build()
            )
        }
        @Suppress("DEPRECATION")
        return ListTemplate.Builder().setSingleList(l.build())
            .setTitle("Conversations précédentes")
            .setHeaderAction(Action.BACK)
            .build()
    }
}
