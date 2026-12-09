// Transcription de la voix par le relais (section « transcription » du profil).
//
// Le bouton micro de l'écran de MMauto dans Android Auto envoie le son de la dictée au relais
// (POST /v1/dictee, relais.mjs) au lieu de le confier à la reconnaissance vocale du téléphone.
// Le relais le fait transcrire par un service au format de l'API de transcription d'OpenAI
// (POST multipart : `model`, `file`, `language` ; réponse `{"text": …}`), que suivent l'API de
// Mistral (Voxtral), whisper.cpp (`whisper-server`), speaches ou vLLM ; le texte est ensuite
// traité comme une dictée.
//
// Formats admis : Ogg Opus (ce qu'envoie l'application), WAV, FLAC, et PCM brut 16 bits
// (`audio/l16; rate=16000; channels=1`, le format de CarAudioRecord), mis en WAV par le relais :
// les services de transcription veulent un fichier, pas un flux brut.
//
// Secret : la clé du service, s'il en faut une (`fichierCle` du profil), est lue à chaque appel
// dans un fichier en mode 600 ; ni dans le profil, ni dans le code, ni en ligne de commande.
//
// Vocabulaire : les noms propres du profil (`vocabulaire`), suivis de ceux d'un fichier tenu hors
// du dépôt (`fichierVocabulaire`, liste JSON : noms des clients, communes du carnet), relu à
// chaque appel pour qu'une mise à jour serve sans redémarrer le relais.

import fs from 'node:fs';

export class ErreurTranscription extends Error {
  // statut : code HTTP que le relais rend au téléphone (503 configuration, 504 délai, 502 service).
  constructor(message, statut) {
    super(message);
    this.statut = statut;
  }
}

const CONTENEURS = {
  'audio/ogg': 'ogg',
  'audio/opus': 'ogg',
  'audio/wav': 'wav',
  'audio/wave': 'wav',
  'audio/x-wav': 'wav',
  'audio/flac': 'flac',
  'audio/x-flac': 'flac',
};

/**
 * Lit l'en-tête Content-Type d'une dictée. Rend `{ type, extension }` pour un fichier, ou
 * `{ pcm: { frequence, canaux } }` pour du PCM brut ; null pour un format non pris en charge.
 */
export function lireTypeAudio(entete) {
  const [base, ...params] = String(entete ?? '').toLowerCase().split(';').map((s) => s.trim());
  if (CONTENEURS[base]) return { type: base === 'audio/opus' ? 'audio/ogg' : base, extension: CONTENEURS[base] };
  if (base !== 'audio/l16') return null;
  const p = Object.fromEntries(params.map((x) => x.split('=').map((s) => s.trim())));
  const frequence = Number(p.rate ?? 16000);
  const canaux = Number(p.channels ?? 1);
  if (!Number.isInteger(frequence) || frequence < 8000 || frequence > 48000 || ![1, 2].includes(canaux)) return null;
  return { pcm: { frequence, canaux } };
}

/** En-tête WAV devant du PCM 16 bits petit-boutiste. */
export function enWav(pcm, frequence, canaux = 1) {
  const t = Buffer.alloc(44);
  t.write('RIFF', 0, 'ascii');
  t.writeUInt32LE(36 + pcm.length, 4);
  t.write('WAVEfmt ', 8, 'ascii');
  t.writeUInt32LE(16, 16);
  t.writeUInt16LE(1, 20); // PCM
  t.writeUInt16LE(canaux, 22);
  t.writeUInt32LE(frequence, 24);
  t.writeUInt32LE(frequence * canaux * 2, 28);
  t.writeUInt16LE(canaux * 2, 32);
  t.writeUInt16LE(16, 34);
  t.write('data', 36, 'ascii');
  t.writeUInt32LE(pcm.length, 40);
  return Buffer.concat([t, pcm]);
}

/** Son reçu → fichier à transmettre au service : `{ octets, type, extension }`. */
export function preparerSon(octets, format) {
  if (!format.pcm) return { octets, type: format.type, extension: format.extension };
  const pair = octets.length - (octets.length % (2 * format.pcm.canaux));
  return { octets: enWav(octets.subarray(0, pair), format.pcm.frequence, format.pcm.canaux), type: 'audio/wav', extension: 'wav' };
}

export function creerTranscription({ profil, fichierCle, fichierVocabulaire = null, journal, fetch = globalThis.fetch }) {
  const T = profil.transcription;
  const delaiMs = (T.delaiSecondes ?? 20) * 1000;
  const tailleMax = T.tailleMax ?? 2 * 1024 * 1024;
  const nom = `${new URL(T.url).hostname}:${T.modele ?? '-'}`;

  function lireCle() {
    if (!fichierCle) return null;
    let st;
    try {
      st = fs.statSync(fichierCle);
    } catch {
      throw new ErreurTranscription(`clé du service de transcription absente (${fichierCle})`, 503);
    }
    if (st.mode & 0o077) throw new ErreurTranscription(`clé du service de transcription lisible par d'autres comptes : chmod 600 ${fichierCle}`, 503);
    const s = fs.readFileSync(fichierCle, 'utf8').trim();
    if (!s) throw new ErreurTranscription(`clé du service de transcription vide (${fichierCle})`, 503);
    return s;
  }

  /** Termes du profil puis du fichier, sans doublon ; un fichier illisible n'empêche pas la dictée. */
  function lireVocabulaire() {
    const termes = [...(T.vocabulaire ?? [])];
    if (fichierVocabulaire) {
      try {
        const l = JSON.parse(fs.readFileSync(fichierVocabulaire, 'utf8'));
        if (!Array.isArray(l)) throw new Error('pas une liste JSON');
        termes.push(...l);
      } catch (e) {
        journal('transcription', `vocabulaire illisible (${fichierVocabulaire}) : ${e.code ?? e.message}`);
      }
    }
    return [...new Set(termes.filter((v) => typeof v === 'string' && v.trim()).map((v) => v.trim()))];
  }

  /**
   * Transcrit `son` (`{ octets, type, extension }`). `signal` : abandon par l'appelant (le
   * téléphone a raccroché). Rend `{ texte, ms }` ; lève ErreurTranscription.
   */
  async function transcrire(son, { signal } = {}) {
    const cle = lireCle();
    const form = new FormData();
    if (T.modele) form.append('model', T.modele);
    form.append('file', new Blob([son.octets], { type: son.type }), `dictee.${son.extension}`);
    if (T.langue) form.append('language', T.langue);
    // Noms propres à bien écrire (communes, clients, marques). Mistral : un champ
    // `context_bias` par terme ; Whisper : une amorce (`prompt`) qui les cite.
    const termes = lireVocabulaire();
    if (termes.length && T.champVocabulaire === 'prompt') form.append('prompt', termes.join(', ') + '.');
    else if (termes.length && T.champVocabulaire === 'context_bias') for (const v of termes) form.append('context_bias', v);
    for (const [k, v] of Object.entries(T.champs ?? {})) form.append(k, String(v));

    const delai = AbortSignal.timeout(delaiMs);
    const debut = Date.now();
    let r;
    let corps;
    try {
      r = await fetch(T.url, {
        method: 'POST',
        headers: cle ? { authorization: `Bearer ${cle}` } : {},
        body: form,
        signal: signal ? AbortSignal.any([signal, delai]) : delai,
      });
      corps = await r.text();
    } catch (e) {
      if (signal?.aborted) throw new ErreurTranscription('abandonnée par le téléphone', 499);
      if (delai.aborted) throw new ErreurTranscription(`service de transcription sans réponse en ${delaiMs / 1000} s`, 504);
      throw new ErreurTranscription(`service de transcription injoignable : ${e.cause?.code ?? e.message}`, 502);
    }
    const ms = Date.now() - debut;
    // Le corps d'une erreur peut reprendre la requête : on n'en garde que le début, sans retour à la ligne.
    if (!r.ok) throw new ErreurTranscription(`service de transcription : HTTP ${r.status} ${corps.replace(/\s+/g, ' ').slice(0, 160)}`, 502);
    let texte;
    try {
      texte = JSON.parse(corps).text;
    } catch {
      throw new ErreurTranscription('service de transcription : réponse illisible', 502);
    }
    if (typeof texte !== 'string') throw new ErreurTranscription('service de transcription : réponse sans texte', 502);
    texte = texte.replace(/\s+/g, ' ').trim();
    journal('transcription', `service=${nom}`, `octets=${son.octets.length}`, `durée=${ms}ms`, `caractères=${texte.length}`);
    return { texte, ms };
  }

  return { transcrire, tailleMax, nom };
}
