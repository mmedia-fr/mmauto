// Essais du carnet de route et des relevés du compteur, sans réseau ni vrai Claude :
//   node --test relais/carnet.test.mjs
// Un faux binaire Claude rend l'interprétation fixée par FAUX_CLAUDE_SORTIE et compte ses appels.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { creerCarnet, lireKilometrage } from './carnet.mjs';

const PROFIL = JSON.parse(fs.readFileSync(new URL('./profil.exemple.json', import.meta.url), 'utf8'));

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
  process.stdout.write(JSON.stringify({ structured_output: JSON.parse(process.env.FAUX_CLAUDE_SORTIE), num_turns: 1 }));
});
`,
    { mode: 0o755 }
  );
  return f;
}

const INTERPRETATION = {
  destination: 'Lyon',
  motif: 'intervention',
  nature: 'pro',
  client: null,
  reprise: null,
  suite: null,
  confirmation: 'Noté : Lyon, intervention, professionnel.',
};

// Carnet d'essai : dossier neuf, carnet.json initial facultatif, profil modifiable.
function banc({ trajets = [], compteurs, compteur } = {}) {
  const dossier = fs.mkdtempSync(path.join(os.tmpdir(), 'carnet-essai-'));
  if (trajets.length || compteurs) {
    const c = { trajets };
    if (compteurs) c.compteurs = compteurs;
    fs.writeFileSync(path.join(dossier, 'carnet.json'), JSON.stringify(c));
  }
  const appels = path.join(dossier, 'appels.txt');
  fs.writeFileSync(appels, '');
  process.env.FAUX_CLAUDE_APPELS = appels;
  process.env.FAUX_CLAUDE_SORTIE = JSON.stringify(INTERPRETATION);
  const profil = structuredClone(PROFIL);
  // Les essais raisonnent au mois, quelle que soit la fréquence du profil d'exemple.
  if (compteur === null) delete profil.carnet.compteur;
  else Object.assign(profil.carnet.compteur, { frequence: 'mois' }, compteur ?? {});
  const poses = [];
  const journal = [];
  const carnet = creerCarnet({
    dossier,
    profil,
    claude: { binaire: fauxClaude(dossier), home: dossier, serveurMcp: null, configMcp: () => '{}' },
    poser: (texte, extra = {}) => poses.push({ texte, ...extra }),
    transmettre: () => {},
    journal: (...x) => journal.push(x.join(' ')),
  });
  const lire = () => JSON.parse(fs.readFileSync(path.join(dossier, 'carnet.json'), 'utf8'));
  const nbAppels = () => fs.readFileSync(appels, 'utf8').split('\n').filter(Boolean).length;
  return { carnet, poses, journal, lire, nbAppels, dossier };
}

async function attendre(cond, ms = 5000) {
  const fin = Date.now() + ms;
  while (!cond()) {
    if (Date.now() > fin) throw new Error('délai dépassé');
    await new Promise((ok) => setTimeout(ok, 20));
  }
}

const ID = (n) => `trajet-essai-${String(n).padStart(4, '0')}`;

// Départ puis réponse au motif ; rend la dernière question posée après interprétation.
async function departEtMotif(b, n, debut, vehicule = 'Ma voiture') {
  assert.equal(b.carnet.evenement({ type: 'depart', id: ID(n), heure: debut, debut, vehicule }), 200);
  await attendre(() => b.poses.some((p) => p.trajet === ID(n)));
  const avant = b.poses.length;
  const heure = new Date(Date.parse(debut) + 60_000).toISOString();
  assert.equal(b.carnet.evenement({ type: 'reponse', id: ID(n), heure, texte: 'à Lyon pour une intervention' }), 200);
  await attendre(() => b.poses.length > avant);
  return b.poses.at(-1);
}

async function repondre(b, n, texte, decalage = 120_000) {
  const t = b.lire().trajets.find((x) => x.id === ID(n));
  const avant = b.poses.length;
  const heure = new Date(Date.parse(t.debut) + decalage).toISOString();
  assert.equal(b.carnet.evenement({ type: 'reponse', id: ID(n), heure, texte }), 200);
  await attendre(() => b.poses.length > avant);
  return { pose: b.poses.at(-1), heure };
}

test('kilométrage lu dans une dictée', () => {
  assert.equal(lireKilometrage('123 456'), 123456);
  assert.equal(lireKilometrage('123456 km'), 123456);
  assert.equal(lireKilometrage('12.345'), 12345);
  assert.equal(lireKilometrage('on est à 45 000 kilomètres'), 45000);
  assert.equal(lireKilometrage('le 8 décembre, 123 456'), 123456);
  assert.equal(lireKilometrage('123 456,7'), 123456);
  assert.equal(lireKilometrage('123 456'), 123456);
  assert.equal(lireKilometrage('cent vingt-trois mille'), null);
  assert.equal(lireKilometrage('je ne sais pas'), null);
  assert.equal(lireKilometrage(''), null);
  assert.equal(lireKilometrage('0'), null);
  assert.equal(lireKilometrage('99999999'), null);
});

test('premier trajet du mois : question du compteur après le motif, relevé dicté', async () => {
  const b = banc();
  const q = await departEtMotif(b, 1, '2026-12-08T08:00:00Z');
  assert.equal(q.texte, 'Noté : Lyon, intervention, professionnel. Quel est le kilométrage au compteur ?');
  assert.equal(q.trajet, ID(1));
  assert.equal(q.question, 'compteur');
  const { pose, heure } = await repondre(b, 1, '123 456 kilomètres');
  assert.equal(pose.texte, 'Noté : 123 456 kilomètres au compteur.');
  assert.equal(pose.trajet, undefined, 'plus de question en attente');
  const c = b.lire();
  assert.equal(c.compteurs.length, 1);
  assert.deepEqual(
    { vehicule: c.compteurs[0].vehicule, km: c.compteurs[0].km, heure: c.compteurs[0].heure, trajet: c.compteurs[0].trajet, source: c.compteurs[0].source },
    { vehicule: 'Ma voiture', km: 123456, heure, trajet: ID(1), source: 'dictee' }
  );
  assert.equal(c.trajets[0].question, null);
  assert.equal(c.trajets[0].reponses.length, 1, 'le relevé n’est pas une réponse au motif');
  assert.equal(b.nbAppels(), 1, 'aucun appel à Claude pour le nombre');
  // Renvoi du même événement par la file du téléphone : ignoré.
  b.carnet.evenement({ type: 'reponse', id: ID(1), heure, texte: '123 456 kilomètres' });
  await new Promise((ok) => setTimeout(ok, 200));
  assert.equal(b.lire().compteurs.length, 1);
  assert.equal(b.lire().trajets[0].reponses.length, 1);
});

test('même mois, même véhicule : pas de seconde question ; autre véhicule : question', async () => {
  const b = banc();
  await departEtMotif(b, 1, '2026-12-08T08:00:00Z');
  await repondre(b, 1, '123456');
  b.carnet.evenement({ type: 'arrivee', id: ID(1), heure: '2026-12-08T08:30:00Z', km: 20 });
  const q2 = await departEtMotif(b, 2, '2026-12-20T08:00:00Z');
  assert.equal(q2.texte, 'Noté : Lyon, intervention, professionnel.');
  assert.equal(q2.question, undefined);
  const q3 = await departEtMotif(b, 3, '2026-12-21T08:00:00Z', 'Autre voiture');
  assert.equal(q3.question, 'compteur');
  // Mois suivant : de nouveau la question pour le premier véhicule.
  const q4 = await departEtMotif(b, 4, '2027-01-02T08:00:00Z');
  assert.equal(q4.question, 'compteur');
});

test('fréquence au jour', async () => {
  const b = banc({ compteur: { frequence: 'jour' } });
  await departEtMotif(b, 1, '2026-12-08T08:00:00Z');
  await repondre(b, 1, '123456');
  const q2 = await departEtMotif(b, 2, '2026-12-08T15:00:00Z');
  assert.equal(q2.question, undefined);
  const q3 = await departEtMotif(b, 3, '2026-12-09T07:00:00Z');
  assert.equal(q3.question, 'compteur');
});

test('pas de question : appareil ignoré, véhicule inconnu, trajet terminé, compteur absent du profil', async () => {
  const b = banc({ compteur: { vehiculesIgnores: ['Casque'] } });
  assert.equal((await departEtMotif(b, 1, '2026-12-08T08:00:00Z', 'Casque')).question, undefined);
  assert.equal((await departEtMotif(b, 2, '2026-12-08T09:00:00Z', '')).question, undefined);
  // Réponse donnée après l'arrivée : la question ne sert plus, la voiture est quittée.
  b.carnet.evenement({ type: 'depart', id: ID(3), heure: '2026-12-08T10:00:00Z', debut: '2026-12-08T10:00:00Z', vehicule: 'Ma voiture', questionPosee: true });
  b.carnet.evenement({ type: 'arrivee', id: ID(3), heure: '2026-12-08T10:20:00Z', debut: '2026-12-08T10:00:00Z', km: 12 });
  await attendre(() => b.poses.some((p) => p.trajet === ID(3)));
  const avant = b.poses.length;
  b.carnet.evenement({ type: 'reponse', id: ID(3), heure: '2026-12-08T10:25:00Z', texte: 'Lyon, intervention' });
  await attendre(() => b.poses.length > avant);
  assert.equal(b.poses.at(-1).question, undefined);
  const sans = banc({ compteur: null });
  assert.equal((await departEtMotif(sans, 1, '2026-12-08T08:00:00Z')).question, undefined);
});

test('réponse sans nombre : réponse ordinaire, interprétée, compteur non redemandé dans le trajet', async () => {
  const b = banc();
  await departEtMotif(b, 1, '2026-12-08T08:00:00Z');
  const { pose } = await repondre(b, 1, 'non, finalement on va chez Dupont');
  assert.equal(b.nbAppels(), 2);
  assert.equal(pose.texte, 'Noté : Lyon, intervention, professionnel.');
  assert.equal(pose.question, undefined);
  const t = b.lire().trajets[0];
  assert.equal(t.reponses.length, 2);
  assert.equal(t.reponses[1].question, 'compteur');
  assert.equal(b.lire().compteurs.length, 0);
  // Trajet suivant du même mois : la question revient, faute de relevé.
  assert.equal((await departEtMotif(b, 2, '2026-12-08T14:00:00Z')).question, 'compteur');
});

test('relevé en recul : redemandé une fois, puis gardé à vérifier', async () => {
  const b = banc({ compteurs: [{ id: 'r0', vehicule: 'Ma voiture', km: 123400, heure: '2026-11-30T10:00:00Z', trajet: null, source: 'bureau' }] });
  await departEtMotif(b, 1, '2026-12-08T08:00:00Z');
  const { pose: p1 } = await repondre(b, 1, '23 456');
  assert.equal(p1.question, 'compteur');
  assert.match(p1.texte, /^J'ai compris 23 456 kilomètres, c'est moins que le relevé du 30 novembre, 123 400\. Quel est le kilométrage au compteur \?$/);
  assert.equal(b.lire().compteurs.length, 1);
  const { pose: p2 } = await repondre(b, 1, '123 456', 180_000);
  assert.equal(p2.texte, 'Noté : 123 456 kilomètres au compteur.');
  assert.equal(b.lire().compteurs.at(-1).aVerifier, undefined);

  const c = banc({ compteurs: [{ id: 'r0', vehicule: 'Ma voiture', km: 123400, heure: '2026-11-30T10:00:00Z', trajet: null, source: 'bureau' }] });
  await departEtMotif(c, 1, '2026-12-08T08:00:00Z');
  await repondre(c, 1, '23 456');
  const { pose: p3 } = await repondre(c, 1, '23 456', 180_000);
  assert.equal(p3.texte, 'Noté : 23 456 kilomètres au compteur. Je le marque à vérifier.');
  assert.match(c.lire().compteurs.at(-1).aVerifier, /^inférieur au relevé du 2026-11-30 11:00 \(123400 km\)$/);
});

test('saisie au bureau : validation, relevé, annulation', () => {
  const b = banc();
  assert.equal(b.carnet.saisirReleve({ km: 1000 }).code, 400);
  assert.equal(b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: 12.5 }).code, 400);
  assert.equal(b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: -1 }).code, 400);
  assert.equal(b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: 1000, heure: 'hier' }).code, 400);
  assert.equal(b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: 1000, heure: new Date(Date.now() + 3_600_000).toISOString() }).code, 400);
  const r = b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: 100000, heure: '2026-12-01T07:00:00Z', note: 'relevé initial' });
  assert.equal(r.code, 200);
  assert.equal(r.corps.connu, false);
  assert.equal(r.corps.releve.source, 'bureau');
  assert.equal(r.corps.releve.note, 'relevé initial');
  const r2 = b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: 100300, heure: '2026-12-05T07:00:00Z' });
  assert.equal(r2.corps.controle.length, 1);
  assert.equal(b.carnet.saisirReleve({ annuler: 'inconnu' }).code, 404);
  const a = b.carnet.saisirReleve({ annuler: r2.corps.releve.id, motif: 'erreur de saisie' });
  assert.equal(a.code, 200);
  assert.equal(a.corps.controle.length, 0, 'un relevé annulé sort du contrôle');
  const l = b.carnet.releves();
  assert.equal(l.releves.length, 2, 'le relevé annulé reste au registre');
  assert.equal(l.releves[1].motifAnnulation, 'erreur de saisie');
  // Saisie antérieure à un relevé plus faible : signalée.
  const r3 = b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: 101000, heure: '2026-11-20T07:00:00Z' });
  assert.match(r3.corps.releve.aVerifier, /^supérieur au relevé du 2026-12-01 08:00 \(100000 km\)$/);
});

test('contrôle de cohérence : écart du compteur contre cumul GPS', () => {
  const t = (n, debut, km, nature, vehicule = 'Ma voiture') => ({
    id: ID(n), vehicule, debut, fin: debut, km, nature, reponses: [], points: 10,
  });
  const b = banc({
    trajets: [
      t(1, '2026-10-31T09:00:00Z', 50, 'pro'), // avant le premier relevé
      t(2, '2026-11-01T09:00:00Z', 120, 'pro'),
      t(3, '2026-11-03T09:00:00Z', 100, 'perso'),
      t(4, '2026-11-04T09:00:00Z', null, null),
      t(5, '2026-11-05T09:00:00Z', 15, null, 'Casque'),
      t(6, '2026-11-06T09:00:00Z', 7, null, null),
      t(7, '2026-11-11T09:00:00Z', 30, 'pro'), // après le second relevé
    ],
    compteur: { vehiculesIgnores: ['Casque'] },
  });
  b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: 100000, heure: '2026-11-01T07:00:00Z' });
  const r = b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: 100250, heure: '2026-11-10T07:00:00Z' });
  const [c] = r.corps.controle;
  assert.equal(c.ecart, 250);
  assert.deepEqual(c.gps, { total: 220, pro: 120, perso: 100, aPreciser: 0 });
  assert.equal(c.difference, 30);
  assert.equal(c.marge, 12.5);
  assert.equal(c.trajets, 3);
  assert.equal(c.sansDistance, 1);
  assert.deepEqual(c.autresAppareils, { trajets: 2, km: 22 });
  assert.equal(c.avis, 'kilomètres non relevés par le GPS');
  const r3 = b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: 100280, heure: '2026-11-12T07:00:00Z' });
  assert.equal(r3.corps.controle[1].avis, 'cohérent'); // 30 km d'écart, 30 km de GPS
  const r4 = b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: 100270, heure: '2026-11-13T07:00:00Z' });
  assert.equal(r4.corps.controle[2].avis, 'compteur en recul');

  // Export du mois : la section des relevés suit les totaux.
  const csv = b.carnet.exporter('2026-11');
  const lignes = csv.split('\r\n');
  const i = lignes.indexOf('Relevés du compteur');
  assert.ok(i > 0, 'section présente');
  assert.match(lignes[i + 1], /^Date;Heure;Véhicule;Compteur \(km\);Source;Relevé précédent;Écart du compteur;Km GPS;Différence;Marge;/);
  assert.equal(lignes[i + 2], '2026-11-01;08:00;Ma voiture;100000;saisi au bureau;;;;;;;;premier relevé');
  assert.equal(lignes[i + 3], '2026-11-10;08:00;Ma voiture;100250;saisi au bureau;2026-11-01 08:00;250;220;30;12,5;1;2;kilomètres non relevés par le GPS');
  assert.match(lignes[i + 5], /;compteur en recul — à vérifier : inférieur au relevé du 2026-11-12 08:00 \(100280 km\)$/);
  // Mois sans relevé : pas de section.
  assert.ok(!b.carnet.exporter('2026-10').includes('Relevés du compteur'));
});

test('carnet existant sans relevés : chargé, trajets intacts', async () => {
  const ancien = { id: ID(9), vehicule: 'Ma voiture', debut: '2026-11-20T09:00:00Z', fin: '2026-11-20T09:30:00Z', km: 25, nature: 'pro', reponses: [] };
  const b = banc({ trajets: [ancien] });
  assert.deepEqual(b.carnet.releves(), { releves: [], controle: {} });
  b.carnet.saisirReleve({ vehicule: 'Ma voiture', km: 5000, heure: '2026-12-01T07:00:00Z' });
  const c = b.lire();
  assert.deepEqual(c.trajets[0], ancien);
  assert.equal(c.compteurs.length, 1);
});
