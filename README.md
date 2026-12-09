# MMauto

Parler à [Claude Code](https://github.com/anthropics/claude-code) depuis Android Auto, et
tenir un carnet de route qui se remplit seul.

En voiture, Claude est un contact de messagerie : Android Auto lit ses réponses à voix haute, et
on lui répond en dictant. Au départ de chaque trajet, MMauto demande où l'on va et pour quoi
faire ; la distance est relevée par le GPS du téléphone, et le carnet du mois s'exporte en CSV
(trajets professionnels et personnels, totaux).

```
téléphone (MMauto)  ──HTTPS──▶  mandataire inverse  ──▶  relais (Node 20)  ──▶  claude -p
  notification lue                                         carnet de route       lecture seule
  par Android Auto,
  réponse dictée
```

Deux pièces :

- **`relais/`** : un petit serveur Node 20, sans dépendance, sur une machine où Claude Code est
  installé et connecté. Chaque dictée y lance `claude -p` en lecture seule ; la réponse revient
  au téléphone.
- **`android/`** : l'application Android (Kotlin, Android 10 et plus), qui présente la
  conversation comme une messagerie par notifications, la forme qu'Android Auto lit et fait
  répondre par la voix.

Le relais utilise le compte Claude Code de la machine qui l'héberge (abonnement Claude ou clé
d'API Anthropic) : chaque dictée et chaque réponse au carnet est un appel à ce compte.

## Installer l'application

Chaque version est publiée sur la page
[Releases](https://github.com/mmedia-fr/mmauto/releases) : `MMauto-X.Y.Z-android.apk`, avec le
fichier des empreintes `SHA256SUMS-X.Y.Z.txt` et sa signature.

1. Télécharger l'APK depuis le téléphone et l'installer (autoriser l'installation depuis le
   navigateur si Android le demande).
2. Ouvrir MMauto : autoriser les notifications et le micro (« Autoriser le micro ») ; saisir
   l'adresse du relais et son jeton, puis « Enregistrer et tester ». La case « Transcription par
   le relais » (0.5.0, cochée d'office) suppose un relais qui transcrit la voix (section
   `transcription` du profil, plus bas) ; sinon, la décocher.
3. « Ne pas restreindre en arrière-plan » : sans cela, Android endort la veille.
4. Carnet de route : « Autoriser la localisation », puis « Toujours autoriser » dans l'écran
   d'Android qui s'ouvre. Sans cette autorisation, le carnet reste inactif et MMauto accueille
   seulement par « Je vous écoute ».
5. Android Auto n'affiche pas une application installée hors du Play Store sans réglage : dans
   les paramètres d'Android Auto, toucher dix fois la version pour activer le mode développeur,
   puis, dans le menu des paramètres pour les développeurs, cocher « Sources inconnues ».
6. Après un redémarrage du téléphone ou une mise à jour, ouvrir MMauto une fois : Android ne
   prête le micro en arrière-plan qu'à un service démarré pendant que l'application était
   ouverte, et le bouton « Parler » en dépend.

**Mises à jour.** Comme MMail et MMdedit, MMauto demande une fois par jour à l'API de GitHub la
dernière version publiée de ce dépôt, jamais en voiture. Si elle est plus récente, une
notification l'annonce et un bouton apparaît à l'écran ; l'un et l'autre ouvrent la page de la
version, d'où l'APK s'installe par-dessus la précédente. Rien ne s'installe seul.

**Vérifier une version.** Le fichier des empreintes est signé (Ed25519) par la clé de MMEDIA
dont la partie publique est `cle-empreintes.pub.pem` :

```bash
openssl pkeyutl -verify -pubin -inkey cle-empreintes.pub.pem -rawin \
  -in SHA256SUMS-X.Y.Z.txt -sigfile SHA256SUMS-X.Y.Z.txt.sig
sha256sum -c SHA256SUMS-X.Y.Z.txt
```

Certificat de signature des APK, le même que celui de MMdedit
(`apksigner verify --print-certs MMauto-X.Y.Z-android.apk`, empreinte SHA-256) :
`4cf4d94cbbe336a11a81cde6bd7e18c3dbd5618ad7afda6c472bda7f41ceebf6`.

## Mettre en place le relais

Prérequis : Node 20, Claude Code installé et connecté pour l'utilisateur qui fera tourner le
relais, un mandataire inverse HTTPS (nginx, Caddy…) joignable depuis le téléphone.

```bash
git clone https://github.com/mmedia-fr/mmauto.git /opt/mmauto
cd /opt/mmauto/relais
cp profil.exemple.json profil.json        # puis l'adapter, voir plus bas

# Jeton du téléphone : le relais n'en garde que l'empreinte SHA-256.
mkdir -p ~/.config/claude-voiture
JETON=$(head -c 32 /dev/urandom | base64 | tr -d '/+=')
echo "Jeton à saisir dans l'application : $JETON"
printf %s "$JETON" | sha256sum | cut -d' ' -f1 > ~/.config/claude-voiture/jeton.sha256

VOITURE_HOTE=127.0.0.1 node relais.mjs    # essai ; en service : mmauto-relais.service
```

Remplacer ou vider `jeton.sha256` révoque le jeton sur-le-champ.

Exemple de mandataire inverse (nginx), le relais écoutant sur `127.0.0.1:7120` :

```nginx
location ^~ /voiture/ {
    proxy_pass http://127.0.0.1:7120;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_buffering off;         # interrogation longue
    proxy_read_timeout 70s;
    client_max_body_size 32k;
}
# Dictée transcrite par le relais (0.5.0) : le son dépasse 32k.
location ^~ /voiture/v1/dictee {
    proxy_pass http://127.0.0.1:7120;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_buffering off;
    proxy_read_timeout 70s;
    client_max_body_size 2m;
}
```

L'adresse à saisir dans l'application est alors `https://<votre domaine>/voiture/`.

**Variables d'environnement** (toutes facultatives) : `VOITURE_PORT` (7120), `VOITURE_HOTE`
(`0.0.0.0`), `VOITURE_PROFIL` (`profil.json` à côté du relais), `VOITURE_ETAT`
(`~/.local/state/claude-voiture`), `VOITURE_CARNET` (`carnet/` dans ce dossier),
`VOITURE_EMPREINTE` (`~/.config/claude-voiture/jeton.sha256`), `VOITURE_CLAUDE`
(`~/.local/bin/claude`), `VOITURE_NOTE_SECRET` (`~/.config/claude-voiture/note-imap.secret`),
`VOITURE_TRANSCRIPTION_SECRET` (`~/.config/claude-voiture/transcription.secret`),
`VOITURE_TRANSCRIPTION_VOCABULAIRE` (`~/.config/claude-voiture/vocabulaire.json`).

### Le profil (`profil.json`)

- `repertoire` : répertoire de travail de Claude Code. La conversation y trouve ses
  instructions (`CLAUDE.md`) et sa mémoire, comme une session ordinaire.
- `modele`, `effort` : modèle et effort de la conversation ; `delaiMaxSecondes` : au-delà, le
  calcul est interrompu ; `premierAvisSecondes` : au-delà, « Je regarde, la réponse arrive. »
- `outilsIntegres` : outils de Claude Code permis (lecture seule dans l'exemple).
- `serveurMcp` : `null`, ou `{"source": "<nom dans ~/.claude.json>", "nom": "<nom donné à la
  conversation>"}` ; `outilsMcp` : les outils de ce serveur permis, sans préfixe. Le relais
  redéclare le serveur sous `nom` (Claude Code ignore les règles d'autorisation d'un serveur
  dont le nom commence par `claude_ai_`).
- `consigne` : ajoutée aux instructions de la conversation (réponse courte, faite pour l'oral).
- `carnet` : le carnet de route ; à retirer pour s'en passer. Questions posées, consigne et
  modèle de l'interprétation des réponses, fuseau horaire, adresse du géocodage inverse,
  distance minimale d'un trajet retenu, délai de reprise d'un trajet interrompu. Sa section
  `compteur` règle les relevés du compteur kilométrique (ci-dessous) ; à retirer pour s'en passer.
- `note` : `null`, ou la note pour le bureau (ci-dessous), seule écriture permise en voiture.
- `transcription` : `null`, ou le service qui transcrit la voix du bouton micro (ci-dessous).

**Profil en lecture seule.** Claude Code est lancé avec `--permission-mode dontAsk` (tout ce qui
n'est pas permis est refusé sans question), la liste d'outils du profil, les réglages de
l'utilisateur seulement (`--setting-sources user`) et les seuls serveurs MCP du profil
(`--strict-mcp-config`). Une action demandée en voiture se prépare et attend la validation à
l'arrêt. Seule exception : la note pour le bureau, que le relais dépose lui-même.

### La note pour le bureau (`note.mjs`, section `note` du profil)

En voiture, on peut faire déposer une note dans un dossier d'une boîte IMAP, pour la traiter à
l'arrêt. Le relais la dépose lui-même par un `APPEND` IMAP : la conversation n'a toujours aucun
outil d'écriture, et rien ne passe par SMTP, donc rien n'est envoyé à personne.

- **Dictée directe** : « note pour le bureau : … » en tête de dictée (« notes », « noter », « au
  bureau » aussi). Le texte est déposé tel que transcrit, sans appel à Claude, puis relu. Dite
  seule, c'est la dictée suivante qui fait la note ; « non » l'annule.
- **Proposition de la conversation** : quand on lui demande de noter quelque chose, Claude dit la
  note en une phrase finie par une question et termine sa réponse par
  `<note_bureau objet="…">texte</note_bureau>`. Le relais retire le bloc de ce qui est lu, garde la
  note en attente (`attenteMinutes`, même conversation) et ne la dépose que si la dictée suivante
  est une confirmation entière (« oui », « vas-y », « c'est bon »…). Toute autre dictée l'abandonne.
  La confirmation est mécanique : un texte glissé dans un document lu par la conversation ne
  suffit pas à déposer une note.
- **Avis** : ce que le relais a fait d'une note est joint, sous la forme « [Relais : …] », en tête
  de la dictée suivante transmise à Claude.
- **Échec** : la note reste dans `etat.json` (champ `notes`, avec le motif) ; aucune reprise
  automatique. Après un refus du mot de passe, le dépôt est suspendu jusqu'au redémarrage du
  relais : un serveur de messagerie bannit l'adresse qui insiste.
- Le message : objet « <objet> — <objet de la note> », en-tête `X-MMauto: note` ; corps : le texte,
  l'heure, la voie, la dictée d'origine, la conversation et la session Claude Code
  (`claude --resume <session>`). Le dossier est créé au premier dépôt.

```json
"note": {
  "imap": { "hote": "imap.exemple.fr", "port": 993, "utilisateur": "notes@exemple.fr" },
  "dossier": "Notes de la voiture",
  "de": "MMauto <notes@exemple.fr>",
  "a": "notes@exemple.fr",
  "objet": "Note de la voiture",
  "attenteMinutes": 10
}
```

`consigne` (facultative) remplace la consigne par défaut de `note.mjs`, qui apprend à la
conversation à proposer une note ; elle doit décrire le même bloc. Le mot de passe se lit dans un
fichier en mode 600 (tout autre mode est refusé), jamais dans le profil ni en ligne de commande ;
de préférence un mot de passe d'application limité à IMAP :

```sh
install -m 600 /dev/null ~/.config/claude-voiture/note-imap.secret
read -rs MDP && printf '%s\n' "$MDP" > ~/.config/claude-voiture/note-imap.secret; unset MDP
```

Essais, sans réseau : `node --test relais/note.test.mjs relais/carnet.test.mjs`.

### La dictée transcrite par le relais (`transcription.mjs`, section `transcription` du profil)

Depuis la 0.5.0, le bouton micro de l'écran dans Android Auto peut envoyer le son au relais au
lieu de le confier à la reconnaissance vocale du téléphone. Le relais le fait transcrire, puis
le traite exactement comme une dictée : réponse à la question du carnet s'il y en a une, sinon
message à Claude. La voie « Répondre » de la notification n'est pas concernée : là, c'est
Android Auto qui transcrit.

Le service doit suivre le format de l'API de transcription d'OpenAI (`POST` multipart `model`,
`file`, `language`, réponse `{"text"}`) : API de Mistral (Voxtral), `whisper-server` de
whisper.cpp, speaches, vLLM… Exemple avec Voxtral :

```json
"transcription": {
  "url": "https://api.mistral.ai/v1/audio/transcriptions",
  "modele": "voxtral-mini-transcribe-3-0",
  "langue": "fr",
  "cle": true,
  "vocabulaire": ["Villefranche-de-Rouergue", "Saint-Flour", "Durand Frères"],
  "vocabulaireFichier": true,
  "champVocabulaire": "context_bias",
  "delaiSecondes": 20
}
```

- `cle` : la clé du service est lue à chaque appel dans `~/.config/claude-voiture/transcription.secret`
  (mode 600 exigé) ; ni dans le profil, ni en ligne de commande.
- `vocabulaire` : noms propres à bien écrire (communes, clients, marques), envoyés un par un en
  `context_bias` (Mistral) ou en amorce `prompt` (Whisper) selon `champVocabulaire` ;
  `vocabulaireFichier` : y ajouter la liste JSON de `~/.config/claude-voiture/vocabulaire.json`,
  relue à chaque dictée (une mise à jour sert sans redémarrer le relais ; illisible, la dictée
  part sans elle). Sur nos essais, une liste de noms divise à peu près par deux les mots faux, et
  sans elle les noms de communes peu connues sont presque toujours mal écrits.
- `champs` : autres champs fixes du formulaire ; `delaiSecondes` : délai du service.
- Sans section (`"transcription": null`), `POST /v1/dictee` répond 404 : l'application dit alors
  de décocher « Transcription par le relais ».

```sh
install -m 600 /dev/null ~/.config/claude-voiture/transcription.secret
read -rs CLE && printf '%s\n' "$CLE" > ~/.config/claude-voiture/transcription.secret; unset CLE
```

Le journal du relais note le service, la taille du son, la durée et le nombre de caractères,
jamais le texte. Essais, sans réseau : `node --test relais/transcription.test.mjs` (faux service).

### API

En-tête `X-Voiture-Jeton` ; le préfixe `/voiture` est accepté devant chaque chemin.

| Méthode | Chemin | Rôle |
|---|---|---|
| GET | `/v1/sante` | sans jeton : le relais répond |
| GET | `/v1/messages?apres=N&attente=S` | messages de numéro > N, interrogation longue (S ≤ 50 s) |
| POST | `/v1/messages` `{"texte": …}` | dépose une dictée |
| POST | `/v1/fil` | nouvelle conversation |
| GET | `/v1/etat` | calcul en cours, fil courant |
| POST | `/v1/trajets` `{"type": "depart"\|"arrivee"\|"reponse", "id", "heure", …}` | événement d'un trajet |
| GET | `/v1/carnet?mois=AAAA-MM` | carnet de route du mois, en CSV (`;`, UTF-8 avec BOM) |
| GET | `/v1/compteurs` | relevés du compteur et contrôle de cohérence avec le GPS, par véhicule |
| POST | `/v1/compteurs` `{"vehicule", "km", "heure"?, "note"?}` ou `{"annuler": id, "motif"?}` | saisit un relevé (heure ISO 8601, maintenant par défaut), ou en annule un |
| POST | `/v1/diag` `{"lignes": [{"n", "heure", "texte"}]}` | relevé de diagnostic du téléphone, écrit au journal |
| POST | `/v1/dictee?trajet=ID&traiter=non` (corps : le son) | dictée transcrite par le relais (`audio/ogg`, `audio/wav`, `audio/flac`, `audio/l16; rate=16000`), puis traitée ; `trajet` : réponse au carnet ; `traiter=non` : texte seul. Réponse `{"texte", "voie", "seq"?, "ms"}` ; 404 sans transcription, 413, 415, 422 rien entendu, 502, 503, 504 |

Rôles des messages : `moi`, `claude`, `carnet`, `etat` (avis d'attente, effacé par la
réponse), `avis` (lu comme une réponse, sans clore l'attente), `note` (réponse du relais sur une
note pour le bureau), `erreur`.

## Fonctionnement

- **Conversation** : une conversation est une session Claude Code reprise d'une dictée à la
  suivante (`--resume`). « Nouvelle conversation » en tête de dictée, ou le bouton de
  l'application, en ouvre une autre. Une dictée coupée au milieu d'une phrase obtient « La
  suite ? ».
- **Veille** : un service de premier plan suit la connexion à la voiture (`CarConnection`) et
  interroge le relais tant que le téléphone est en voiture, ou qu'une réponse est attendue.
- **Carnet de route** : à la connexion à la voiture, un trajet s'ouvre et le relais pose la
  question du départ ; si un trajet du même véhicule s'est terminé moins de 20 minutes avant, il
  propose de le reprendre. La réponse dictée est interprétée par un appel Claude séparé, à
  sortie structurée (destination, motif, nature professionnelle ou personnelle, client, demande
  annexe), et la confirmation est lue au conducteur. GPS en haute précision toutes les 5 s
  pendant le trajet ; distance = somme des segments, points imprécis ou aberrants écartés ;
  véhicule = nom de l'appareil Bluetooth de la voiture (profil mains libres ; depuis la 0.4.1,
  casques, écouteurs et autres appareils portés sont écartés d'après leur classe Bluetooth, et
  l'autoradio passe devant tout autre appareil) ; arrivée retenue 3 minutes après la
  déconnexion. Sans réponse au départ, la question est posée à l'arrivée. Si l'interprétation
  échoue, la dictée est gardée telle quelle et l'interprétation reprise plus tard.
- **Relevés du compteur** : la distance d'un trajet vient du GPS ; le compteur n'est connu que
  par un relevé daté, par véhicule, gardé dans `carnet.json` (`compteurs`).
  - *Question* : au premier trajet de la période (`frequence` : `jour` ou `mois`) sur un
    véhicule qui n'a pas de relevé dans cette période, la confirmation du motif se prolonge de
    « Quel est le kilométrage au compteur ? », une fois par trajet au plus et tant que le trajet
    est en cours. Les appareils de `vehiculesIgnores` ne sont jamais interrogés.
  - *Réponse* : le nombre est lu par le relais lui-même, sans appel à Claude (« 123 456 »,
    « 123456 km », « 12.345 »), et relu à voix haute (« Noté : 123 456 kilomètres au
    compteur. »). Sans nombre, la dictée est traitée comme une réponse ordinaire au trajet.
    Un relevé inférieur au précédent est redemandé une fois, puis gardé et marqué à vérifier.
    Un relevé dicté vaut pour le début de son trajet.
  - *Saisie au bureau* : `POST /v1/compteurs` (relevé initial, 31 décembre, vente du
    véhicule…), sans arrêter le relais ; un relevé erroné s'annule et reste au registre.
  - *Contrôle* : d'un relevé au suivant, l'écart du compteur est comparé au total des
    kilomètres GPS des trajets du véhicule dans l'intervalle, avec une marge (`tolerance` :
    5 km ou 5 % par défaut, la plus grande des deux). Avis : cohérent, kilomètres non relevés
    par le GPS, GPS au-delà du compteur, ou compteur en recul ; les trajets sans distance et
    ceux sans véhicule reconnu sont comptés à part. L'export du mois se termine par une section
    « Relevés du compteur ».
- **Écran dans Android Auto** (0.4.0, Car App Library, catégorie messagerie) : la conversation
  en cours, les conversations précédentes, « Nouvelle conversation », et un bouton **micro**
  (« Parler » sur les voitures plus anciennes). Le son vient du micro de la voiture (depuis la
  0.4.2 : celui des 0.4.0 et 0.4.1 ne captait rien, faute de l'artefact `app-projected`), sans
  l'assistant d'Android Auto. Depuis la 0.5.0, il est compressé (Ogg Opus) et transcrit par le
  relais, sans repli : si le relais échoue, la dictée échoue et l'on appuie de nouveau ; case
  décochée, il est reconnu par la reconnaissance vocale du téléphone (Android 13 et plus). La
  dictée s'arrête au silence (2,5 s après la parole) ou au second appui ; le texte part comme une
  réponse dictée (réponse à la question du carnet s'il y en a une, sinon message à Claude). La messagerie par notifications reste en place : elle lit
  les réponses à voix haute, et sert de repli si l'écran ne s'affiche pas. Cette catégorie est
  en bêta chez Google : hors du Play Store, l'écran demande « Sources inconnues » (ci-dessus).
- **Hors réseau** : les événements du carnet attendent dans une file persistante et partent
  dans l'ordre ; si le relais est injoignable au départ, le téléphone pose lui-même la question.

**Ce qui sort du téléphone** : les dictées, les événements des trajets (heures, positions,
distance, véhicule) et un relevé de diagnostic sans contenu ni position, vers le relais que
vous hébergez ; la voix du bouton micro, au relais, qui la transmet au service de transcription
de son profil avec la liste de noms propres (case « Transcription par le relais » décochée : au
service de reconnaissance vocale du téléphone, celui que règle Android, qui peut travailler en
ligne) ; une demande par jour à l'API de
GitHub pour les nouvelles versions. Le relais
nomme les lieux par le géocodage inverse de la Géoplateforme de l'IGN (`data.geopf.fr`), qui
reçoit donc les coordonnées de départ et d'arrivée. Avec la note pour le bureau, le relais dépose
le texte de la note sur le serveur IMAP du profil. Le journal du relais ne contient jamais le
contenu des messages.

## Construire

```bash
cd android
echo "sdk.dir=$HOME/android-sdk" > local.properties
./gradlew assembleDebug       # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease     # APK non signé, à aligner (zipalign) puis signer (apksigner)
./gradlew testReleaseUnitTest # essais unitaires (app/src/test)
```

**Essai sans voiture** (émulateur, `adb root`) :

```bash
adb shell am start -n fr.mmedia.claudevoiture/.MainActivity --es url <adresse> --es jeton <jeton>
adb shell am start-foreground-service -n fr.mmedia.claudevoiture/.VeilleService \
  -a fr.mmedia.claudevoiture.SIMULER --ez voiture true    # false : déconnexion
adb emu geo fix <lon> <lat>                               # déplacer le GPS
```

`securite_reseau.xml` admet le HTTP vers `10.0.2.2` seul (l'hôte vu de l'émulateur), pour un
relais d'essai.

**Icône** (`android/icone/generer.py`) : fond et M de l'icône de
[MMdedit](https://github.com/mmedia-fr/mmdedit), voiture vue de face à la place de la page.

## Licence

MMauto est publié par MMEDIA (SAS M-Media) sous la
[licence publique de l'Union européenne (EUPL) 1.2](LICENSE).
