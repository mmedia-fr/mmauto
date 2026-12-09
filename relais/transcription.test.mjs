// Essais de la dictée par la voix (transcription par le relais), sans réseau ni vrai service :
//   node --test relais/transcription.test.mjs
// Un faux service de transcription (serveur HTTP local au format d'OpenAI) rend le texte fixé
// par l'essai ; un relais d'essai est lancé sur un port libre, avec un dossier d'état neuf et un
// faux binaire Claude, puis arrêté.
import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { creerTranscription, enWav, lireTypeAudio, preparerSon, ErreurTranscription } from './transcription.mjs';

const PROFIL = JSON.parse(fs.readFileSync(new URL('./profil.exemple.json', import.meta.url), 'utf8'));
const SON_OGG = Buffer.concat([Buffer.from('OggS'), Buffer.alloc(400, 7)]);

// --- Faux service de transcription -----------------------------------------------

// Comportement de la prochaine requête : { texte, statut, attenteMs }. Requêtes reçues gardées.
const service = { reponse: { texte: 'Bonjour.' }, recues: [] };

function champs(corps, type) {
  const limite = '--' + /boundary=([^;]+)/.exec(type)[1];
  const l = [];
  for (const partie of corps.toString('latin1').split(limite).slice(1, -1)) {
    const [tete, ...reste] = partie.split('\r\n\r\n');
    const valeur = Buffer.from(reste.join('\r\n\r\n').slice(0, -2), 'latin1');
    l.push({ nom: /name="([^"]+)"/.exec(tete)[1], fichier: /filename="([^"]+)"/.exec(tete)?.[1], type: /Content-Type: (\S+)/i.exec(tete)?.[1], valeur });
  }
  return l;
}

const faux = http.createServer((req, res) => {
  const morceaux = [];
  req.on('data', (d) => morceaux.push(d));
  req.on('end', () => {
    const r = service.reponse;
    service.recues.push({ auth: req.headers.authorization, champs: champs(Buffer.concat(morceaux), req.headers['content-type']) });
    const fin = () => {
      if (res.destroyed) return;
      res.writeHead(r.statut ?? 200, { 'content-type': 'application/json' });
      res.end(JSON.stringify(r.statut && r.statut !== 200 ? { message: 'panne du service' } : { text: r.texte }));
    };
    r.attenteMs ? setTimeout(fin, r.attenteMs) : fin();
  });
});

let URL_SERVICE;
before(async () => {
  await new Promise((ok) => faux.listen(0, '127.0.0.1', ok));
  URL_SERVICE = `http://127.0.0.1:${faux.address().port}/v1/audio/transcriptions`;
});
after(() => faux.close());

function profil(t = {}) {
  return { ...structuredClone(PROFIL), transcription: { url: URL_SERVICE, modele: 'essai-mini', langue: 'fr', delaiSecondes: 2, ...t } };
}

const valeur = (recue, nom) => recue.champs.filter((c) => c.nom === nom).map((c) => (c.fichier ? c : c.valeur.toString('utf8')));

// --- Formats ------------------------------------------------------------------------

test('formats admis : Ogg Opus, WAV, FLAC, PCM brut ; les autres refusés', () => {
  assert.deepEqual(lireTypeAudio('audio/ogg; codecs=opus'), { type: 'audio/ogg', extension: 'ogg' });
  assert.deepEqual(lireTypeAudio('audio/opus'), { type: 'audio/ogg', extension: 'ogg' });
  assert.deepEqual(lireTypeAudio('audio/wav'), { type: 'audio/wav', extension: 'wav' });
  assert.deepEqual(lireTypeAudio('audio/flac'), { type: 'audio/flac', extension: 'flac' });
  assert.deepEqual(lireTypeAudio('audio/L16; rate=16000; channels=1'), { pcm: { frequence: 16000, canaux: 1 } });
  assert.deepEqual(lireTypeAudio('audio/l16'), { pcm: { frequence: 16000, canaux: 1 } });
  assert.equal(lireTypeAudio('audio/l16; rate=500'), null);
  assert.equal(lireTypeAudio('audio/mpeg'), null);
  assert.equal(lireTypeAudio('application/json'), null);
  assert.equal(lireTypeAudio(undefined), null);
});

test('PCM brut mis en WAV : en-tête exact, dernier échantillon incomplet écarté', () => {
  const pcm = Buffer.from([1, 0, 2, 0, 3]);
  const s = preparerSon(pcm, { pcm: { frequence: 16000, canaux: 1 } });
  assert.equal(s.type, 'audio/wav');
  assert.equal(s.extension, 'wav');
  assert.equal(s.octets.length, 44 + 4);
  assert.equal(s.octets.toString('ascii', 0, 4), 'RIFF');
  assert.equal(s.octets.readUInt32LE(4), 36 + 4);
  assert.equal(s.octets.toString('ascii', 8, 16), 'WAVEfmt ');
  assert.equal(s.octets.readUInt16LE(20), 1);
  assert.equal(s.octets.readUInt16LE(22), 1);
  assert.equal(s.octets.readUInt32LE(24), 16000);
  assert.equal(s.octets.readUInt32LE(28), 32000);
  assert.equal(s.octets.readUInt16LE(34), 16);
  assert.equal(s.octets.readUInt32LE(40), 4);
  assert.deepEqual([...s.octets.subarray(44)], [1, 0, 2, 0]);
  assert.equal(enWav(Buffer.alloc(0), 8000).length, 44);
  // Un fichier passe tel quel.
  assert.equal(preparerSon(SON_OGG, { type: 'audio/ogg', extension: 'ogg' }).octets, SON_OGG);
});

// --- Appel du service ---------------------------------------------------------------

test('appel du service : modèle, langue, fichier, vocabulaire en context_bias, texte nettoyé', async () => {
  const journal = [];
  const t = creerTranscription({
    profil: profil({ vocabulaire: ['Villefranche-de-Rouergue', 'Durand Frères', ' '], champVocabulaire: 'context_bias', champs: { temperature: 0 } }),
    fichierCle: null,
    journal: (...x) => journal.push(x.join(' ')),
  });
  service.reponse = { texte: '  Retour à  Villefranche-de-Rouergue,\n c\'est perso. ' };
  service.recues = [];
  const r = await t.transcrire({ octets: SON_OGG, type: 'audio/ogg', extension: 'ogg' });
  assert.equal(r.texte, "Retour à Villefranche-de-Rouergue, c'est perso.");
  const q = service.recues[0];
  assert.equal(q.auth, undefined);
  assert.deepEqual(valeur(q, 'model'), ['essai-mini']);
  assert.deepEqual(valeur(q, 'language'), ['fr']);
  assert.deepEqual(valeur(q, 'context_bias'), ['Villefranche-de-Rouergue', 'Durand Frères']);
  assert.deepEqual(valeur(q, 'prompt'), []);
  assert.deepEqual(valeur(q, 'temperature'), ['0']);
  const f = valeur(q, 'file')[0];
  assert.equal(f.fichier, 'dictee.ogg');
  assert.equal(f.type, 'audio/ogg');
  assert.ok(f.valeur.equals(SON_OGG));
  // Journal : longueurs et durées, jamais le texte.
  assert.equal(journal.length, 1);
  assert.ok(!journal[0].includes('Villefranche'));
  assert.match(journal[0], /caractères=47/);
});

test('vocabulaire en amorce (prompt) pour Whisper', async () => {
  const t = creerTranscription({ profil: profil({ vocabulaire: ['Saint-Flour', 'Murat'], champVocabulaire: 'prompt' }), fichierCle: null, journal: () => {} });
  service.reponse = { texte: 'ok' };
  service.recues = [];
  await t.transcrire({ octets: SON_OGG, type: 'audio/ogg', extension: 'ogg' });
  assert.deepEqual(valeur(service.recues[0], 'prompt'), ['Saint-Flour, Murat.']);
  assert.deepEqual(valeur(service.recues[0], 'context_bias'), []);
});

test('vocabulaire du profil puis du fichier, relu à chaque appel, sans doublon', async () => {
  const d = fs.mkdtempSync(path.join(os.tmpdir(), 'transcription-vocabulaire-'));
  const f = path.join(d, 'vocabulaire.json');
  const journal = [];
  const t = creerTranscription({
    profil: profil({ vocabulaire: ['Saint-Flour'], champVocabulaire: 'context_bias' }),
    fichierCle: null,
    fichierVocabulaire: f,
    journal: (...x) => journal.push(x.join(' ')),
  });
  const son = { octets: SON_OGG, type: 'audio/ogg', extension: 'ogg' };
  service.reponse = { texte: 'ok' };
  fs.writeFileSync(f, JSON.stringify(['Durand Frères', ' Saint-Flour ', 'Murat', 12]));
  service.recues = [];
  await t.transcrire(son);
  assert.deepEqual(valeur(service.recues[0], 'context_bias'), ['Saint-Flour', 'Durand Frères', 'Murat']);
  // Mise à jour du fichier : servie à l'appel suivant, sans recréer la transcription.
  fs.writeFileSync(f, JSON.stringify(['Villefranche-de-Rouergue']));
  service.recues = [];
  await t.transcrire(son);
  assert.deepEqual(valeur(service.recues[0], 'context_bias'), ['Saint-Flour', 'Villefranche-de-Rouergue']);
  // Fichier absent ou illisible : la dictée part avec le vocabulaire du profil, et le journal le dit.
  for (const contenu of [null, '{"pas": "une liste"}', 'pas du JSON']) {
    if (contenu === null) fs.rmSync(f);
    else fs.writeFileSync(f, contenu);
    service.recues = [];
    journal.length = 0;
    const r = await t.transcrire(son);
    assert.equal(r.texte, 'ok');
    assert.deepEqual(valeur(service.recues[0], 'context_bias'), ['Saint-Flour']);
    assert.match(journal[0], /vocabulaire illisible/);
  }
});

test('clé lue dans un fichier en mode 600 seulement, envoyée en Bearer', async () => {
  const d = fs.mkdtempSync(path.join(os.tmpdir(), 'transcription-cle-'));
  const f = path.join(d, 'cle');
  const t = creerTranscription({ profil: profil(), fichierCle: f, journal: () => {} });
  const son = { octets: SON_OGG, type: 'audio/ogg', extension: 'ogg' };
  await assert.rejects(t.transcrire(son), (e) => e instanceof ErreurTranscription && e.statut === 503 && /absente/.test(e.message));
  fs.writeFileSync(f, 'cle-d-essai-0123456789\n', { mode: 0o644 });
  fs.chmodSync(f, 0o644);
  await assert.rejects(t.transcrire(son), (e) => e.statut === 503 && /chmod 600/.test(e.message));
  fs.chmodSync(f, 0o600);
  service.recues = [];
  service.reponse = { texte: 'ok' };
  await t.transcrire(son);
  assert.equal(service.recues[0].auth, 'Bearer cle-d-essai-0123456789');
});

test('service en panne, lent ou injoignable : erreur 502 ou 504, sans la clé ni le texte', async () => {
  const t = creerTranscription({ profil: profil({ delaiSecondes: 0.3 }), fichierCle: null, journal: () => {} });
  const son = { octets: SON_OGG, type: 'audio/ogg', extension: 'ogg' };
  service.reponse = { statut: 500 };
  await assert.rejects(t.transcrire(son), (e) => e.statut === 502 && /HTTP 500/.test(e.message));
  service.reponse = { texte: 'trop tard', attenteMs: 1000 };
  await assert.rejects(t.transcrire(son), (e) => e.statut === 504);
  const ferme = creerTranscription({ profil: profil({ url: 'http://127.0.0.1:9/v1/audio/transcriptions' }), fichierCle: null, journal: () => {} });
  await assert.rejects(ferme.transcrire(son), (e) => e.statut === 502 && /injoignable/.test(e.message));
});

// --- Relais d'essai : la route POST /v1/dictee ----------------------------------------

const JETON = 'jeton-d-essai-de-la-dictee-0123456789';

function fauxClaude(dossier) {
  const f = path.join(dossier, 'faux-claude.mjs');
  fs.writeFileSync(
    f,
    `#!/usr/bin/env node
import fs from 'node:fs';
let entree = '';
process.stdin.on('data', (d) => (entree += d));
process.stdin.on('end', () => {
  fs.appendFileSync(process.env.FAUX_CLAUDE_APPELS, JSON.stringify(entree) + '\\n');
  if (process.argv.includes('--json-schema')) {
    process.stdout.write(JSON.stringify({ num_turns: 1, structured_output: { destination: 'Lyon', motif: 'intervention',
      nature: 'pro', client: null, reprise: null, suite: null, confirmation: 'Noté : Lyon, intervention, professionnel.' } }));
  } else {
    process.stdout.write(JSON.stringify({ result: 'Réponse de Claude.', session_id: '00000000-0000-4000-8000-000000000001', num_turns: 1 }));
  }
});
`,
    { mode: 0o755 }
  );
  return f;
}

async function lancerRelais(t = {}) {
  const d = fs.mkdtempSync(path.join(os.tmpdir(), 'relais-dictee-'));
  // t null : profil d'exemple tel quel, sans transcription.
  const p = t === null ? structuredClone(PROFIL) : profil({ tailleMax: 64 * 1024, ...t });
  p.repertoire = d;
  p.premierAvisSecondes = 60;
  fs.writeFileSync(path.join(d, 'profil.json'), JSON.stringify(p));
  fs.writeFileSync(path.join(d, 'jeton.sha256'), createHash('sha256').update(JETON).digest('hex'));
  const appels = path.join(d, 'appels.txt');
  fs.writeFileSync(appels, '');
  const enfant = spawn(process.execPath, [new URL('./relais.mjs', import.meta.url).pathname], {
    env: {
      ...process.env,
      HOME: d,
      VOITURE_PROFIL: path.join(d, 'profil.json'),
      VOITURE_PORT: '0',
      VOITURE_HOTE: '127.0.0.1',
      VOITURE_ETAT: path.join(d, 'etat'),
      VOITURE_CARNET: path.join(d, 'carnet'),
      VOITURE_EMPREINTE: path.join(d, 'jeton.sha256'),
      VOITURE_CLAUDE: fauxClaude(d),
      VOITURE_TRANSCRIPTION_SECRET: path.join(d, 'transcription.secret'),
      FAUX_CLAUDE_APPELS: appels,
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let journal = '';
  const port = await new Promise((ok, ko) => {
    enfant.stdout.on('data', (x) => {
      journal += x;
      const m = /relais à l'écoute sur 127\.0\.0\.1:(\d+)/.exec(journal);
      if (m) ok(Number(m[1]));
    });
    enfant.stderr.on('data', (x) => (journal += x));
    enfant.on('exit', (c) => ko(new Error(`relais arrêté (${c}) : ${journal}`)));
  });
  const base = `http://127.0.0.1:${port}`;
  const appeler = async (chemin, { methode = 'GET', corps, type, jeton = JETON, signal } = {}) => {
    const r = await fetch(base + chemin, {
      method: methode,
      headers: { ...(jeton ? { 'x-voiture-jeton': jeton } : {}), ...(type ? { 'content-type': type } : {}) },
      body: corps,
      signal,
    });
    const texte = await r.text();
    return { statut: r.status, corps: texte ? JSON.parse(texte) : null };
  };
  const messages = async () => (await appeler('/voiture/v1/messages?apres=0')).corps.messages;
  const nbAppels = () => fs.readFileSync(appels, 'utf8').split('\n').filter(Boolean).length;
  return { enfant, appeler, messages, nbAppels, journal: () => journal, dossier: d };
}

async function attendre(cond, ms = 5000) {
  const fin = Date.now() + ms;
  while (!(await cond())) {
    if (Date.now() > fin) throw new Error('délai dépassé');
    await new Promise((ok) => setTimeout(ok, 30));
  }
}

test('relais : dictée transcrite puis traitée comme un message à Claude', async () => {
  const r = await lancerRelais();
  try {
    service.reponse = { texte: 'Quelle est la météo à Lyon ?' };
    const q = await r.appeler('/voiture/v1/dictee', { methode: 'POST', corps: SON_OGG, type: 'audio/ogg' });
    assert.equal(q.statut, 200);
    assert.equal(q.corps.voie, 'claude');
    assert.equal(q.corps.texte, 'Quelle est la météo à Lyon ?');
    await attendre(async () => (await r.messages()).some((m) => m.role === 'claude'));
    const m = await r.messages();
    assert.deepEqual(m.filter((x) => x.role !== 'etat').map((x) => [x.role, x.texte]), [
      ['moi', 'Quelle est la météo à Lyon ?'],
      ['claude', 'Réponse de Claude.'],
    ]);
    assert.equal(m.find((x) => x.role === 'moi').seq, q.corps.seq);
    // Même traitement qu'une dictée : « nouvelle conversation » ouvre un fil, sans appel à Claude.
    service.reponse = { texte: 'Nouvelle conversation.' };
    const n = await r.appeler('/voiture/v1/dictee', { methode: 'POST', corps: SON_OGG, type: 'audio/ogg' });
    assert.equal(n.corps.voie, 'claude');
    await attendre(async () => (await r.messages()).some((x) => x.texte === 'Nouvelle conversation. Je vous écoute.'));
    assert.equal(r.nbAppels(), 1);
    assert.doesNotMatch(r.journal(), /météo/, 'le journal ne porte pas le texte dicté');
  } finally {
    r.enfant.kill();
  }
});

test('relais : réponse à la question du carnet (trajet), et texte seul sur demande', async () => {
  const r = await lancerRelais();
  try {
    const id = 'trajet-essai-dictee-0001';
    const dep = await r.appeler('/v1/trajets', {
      methode: 'POST', type: 'application/json',
      corps: JSON.stringify({ type: 'depart', id, heure: new Date().toISOString(), vehicule: 'Voiture d\'essai' }),
    });
    assert.equal(dep.statut, 200);
    await attendre(async () => (await r.messages()).some((m) => m.role === 'carnet' && m.trajet === id));
    service.reponse = { texte: 'Lyon, une intervention.' };
    const q = await r.appeler(`/v1/dictee?trajet=${id}`, { methode: 'POST', corps: SON_OGG, type: 'audio/ogg' });
    assert.equal(q.statut, 200);
    assert.equal(q.corps.voie, 'carnet');
    // La confirmation peut se prolonger de la question du compteur (premier trajet du jour).
    await attendre(async () => (await r.messages()).some((m) => m.texte.startsWith('Noté : Lyon, intervention, professionnel.')));
    const carnet = JSON.parse(fs.readFileSync(path.join(r.dossier, 'carnet', 'carnet.json'), 'utf8'));
    assert.equal(carnet.trajets[0].reponses[0].texte, 'Lyon, une intervention.');
    assert.equal(carnet.trajets[0].destination, 'Lyon');
    // Rien dans la conversation avec Claude : la dictée est allée au carnet.
    assert.ok(!(await r.messages()).some((m) => m.role === 'moi'));

    // Texte seul : ni carnet, ni conversation.
    service.reponse = { texte: 'Lyon encore.' };
    const avant = (await r.messages()).length;
    const s = await r.appeler(`/v1/dictee?trajet=${id}&traiter=non`, { methode: 'POST', corps: SON_OGG, type: 'audio/ogg' });
    assert.deepEqual([s.statut, s.corps.voie, s.corps.texte], [200, 'aucune', 'Lyon encore.']);
    await new Promise((ok) => setTimeout(ok, 200));
    assert.equal((await r.messages()).length, avant);
    assert.equal(JSON.parse(fs.readFileSync(path.join(r.dossier, 'carnet', 'carnet.json'), 'utf8')).trajets[0].reponses.length, 1);
  } finally {
    r.enfant.kill();
  }
});

test('relais : refus et pannes (jeton, format, taille, rien entendu, service en panne ou lent)', async () => {
  const r = await lancerRelais({ delaiSecondes: 0.5 });
  try {
    const poster = (corps, type = 'audio/ogg', o = {}) => r.appeler('/v1/dictee', { methode: 'POST', corps, type, ...o });
    assert.equal((await poster(SON_OGG, 'audio/ogg', { jeton: 'faux-jeton-de-plus-de-vingt-car' })).statut, 401);
    assert.equal((await poster(SON_OGG, 'audio/mpeg')).statut, 415);
    assert.equal((await poster(Buffer.alloc(64 * 1024 + 1))).statut, 413);
    service.reponse = { texte: '  ' };
    assert.equal((await poster(SON_OGG)).statut, 422);
    service.reponse = { statut: 503 };
    const p = await poster(SON_OGG);
    assert.equal(p.statut, 502);
    assert.match(p.corps.erreur, /HTTP 503/);
    service.reponse = { texte: 'trop tard', attenteMs: 1500 };
    assert.equal((await poster(SON_OGG)).statut, 504);
    // Aucune de ces dictées n'a atteint la conversation.
    assert.ok(!(await r.messages()).some((m) => m.role === 'moi'));
  } finally {
    r.enfant.kill();
  }
});

test('relais : PCM brut reçu, WAV transmis au service', async () => {
  const r = await lancerRelais();
  try {
    service.recues = [];
    service.reponse = { texte: 'Essai.' };
    const pcm = Buffer.alloc(3200, 1);
    const q = await r.appeler('/v1/dictee?traiter=non', { methode: 'POST', corps: pcm, type: 'audio/L16; rate=16000; channels=1' });
    assert.equal(q.statut, 200);
    const f = valeur(service.recues[0], 'file')[0];
    assert.equal(f.fichier, 'dictee.wav');
    assert.equal(f.valeur.length, 44 + 3200);
    assert.equal(f.valeur.toString('ascii', 0, 4), 'RIFF');
  } finally {
    r.enfant.kill();
  }
});

test('relais : téléphone parti pendant la transcription, la dictée n\'est pas traitée', async () => {
  const r = await lancerRelais({ delaiSecondes: 5 });
  try {
    service.reponse = { texte: 'Message abandonné.', attenteMs: 600 };
    const abandon = new AbortController();
    setTimeout(() => abandon.abort(), 150);
    await assert.rejects(r.appeler('/v1/dictee', { methode: 'POST', corps: SON_OGG, type: 'audio/ogg', signal: abandon.signal }));
    await attendre(async () => /dictée abandonnée par le téléphone/.test(r.journal()), 3000);
    await new Promise((ok) => setTimeout(ok, 800));
    assert.ok(!(await r.messages()).some((m) => m.role === 'moi'));
    assert.equal(r.nbAppels(), 0);
  } finally {
    r.enfant.kill();
  }
});

test('relais : clé exigée par le profil et absente, 503 sans appel au service', async () => {
  const r = await lancerRelais({ cle: true });
  try {
    service.recues = [];
    const q = await r.appeler('/v1/dictee', { methode: 'POST', corps: SON_OGG, type: 'audio/ogg' });
    assert.equal(q.statut, 503);
    assert.equal(service.recues.length, 0);
    fs.writeFileSync(path.join(r.dossier, 'transcription.secret'), 'cle-du-relais-d-essai', { mode: 0o600 });
    service.reponse = { texte: 'Essai.' };
    const q2 = await r.appeler('/v1/dictee?traiter=non', { methode: 'POST', corps: SON_OGG, type: 'audio/ogg' });
    assert.equal(q2.statut, 200);
    assert.equal(service.recues[0].auth, 'Bearer cle-du-relais-d-essai');
  } finally {
    r.enfant.kill();
  }
});

test('relais sans section « transcription » (profil d\'exemple) : 404, le téléphone garde sa reconnaissance', async () => {
  assert.equal(PROFIL.transcription, null);
  const r = await lancerRelais(null);
  try {
    const q = await r.appeler('/v1/dictee', { methode: 'POST', corps: SON_OGG, type: 'audio/ogg' });
    assert.equal(q.statut, 404);
  } finally {
    r.enfant.kill();
  }
});
