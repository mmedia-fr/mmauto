// Carnet de route.
//
// Le téléphone signale chaque trajet : départ, arrivée, distance relevée par le GPS,
// véhicule. Il rattache à son trajet la réponse dictée à la question du motif. Le relais
// tient le registre, nomme les lieux par géocodage inverse et fait interpréter la réponse
// par un appel Claude séparé, sans session, à sortie structurée.
//
// L'enregistrement ne dépend pas du modèle : si l'interprétation échoue, la dictée est
// gardée telle quelle et l'interprétation reprise plus tard.
//
// Relevés du compteur (section « compteur » du profil, 08/12/2026) : la distance de chaque
// trajet vient du GPS du téléphone ; le compteur du véhicule n'est connu que par un relevé,
// dicté en réponse à la question du carnet ou saisi au bureau. Le contrôle compare, entre
// deux relevés successifs d'un même véhicule, l'écart du compteur et le cumul GPS des trajets.
//
//   POST /v1/trajets  {"type": "depart"|"arrivee"|"reponse", "id": "...", "heure": ISO, ...}
//   GET  /v1/carnet?mois=AAAA-MM   export CSV (séparateur « ; », UTF-8 avec BOM)
//   GET  /v1/compteurs             relevés et contrôle, par véhicule (JSON)
//   POST /v1/compteurs {"vehicule", "km", "heure"?, "note"?} | {"annuler": id, "motif"?}

import fs from 'node:fs';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';

const SCHEMA = {
  type: 'object',
  properties: {
    destination: { type: ['string', 'null'] },
    motif: { type: ['string', 'null'] },
    nature: { enum: ['pro', 'perso', null] },
    client: {
      type: ['object', 'null'],
      properties: { id: { type: ['integer', 'string'] }, nom: { type: 'string' } },
      required: ['nom'],
    },
    reprise: { type: ['boolean', 'null'] },
    suite: { type: ['string', 'null'] },
    confirmation: { type: 'string' },
  },
  required: ['destination', 'motif', 'nature', 'client', 'reprise', 'suite', 'confirmation'],
  additionalProperties: false,
};

const ID = /^[0-9A-Za-z-]{8,64}$/;
const TENTATIVES_MAX = 3;
const KM_MAX = 2_000_000;

// Kilométrage lu dans une dictée : « 123 456 », « 123456 km », « 12.345 », « on est à
// 45 000 kilomètres ». La reconnaissance vocale rend les nombres en chiffres ; le plus grand
// nombre de la phrase est retenu (« le 8, 123 456 » → 123456). null sans nombre plausible.
export function lireKilometrage(texte) {
  const t = String(texte ?? '').replace(/[\u00a0\u202f]/g, ' ');
  let max = null;
  for (const m of t.matchAll(/\d{1,3}(?:[ .]\d{3})+(?!\d)|\d+/g)) {
    const n = Number(m[0].replace(/[ .]/g, ''));
    if (Number.isSafeInteger(n) && (max === null || n > max)) max = n;
  }
  return max !== null && max >= 1 && max <= KM_MAX ? max : null;
}

export function creerCarnet({ dossier, profil, claude, poser, transmettre, journal }) {
  const P = profil.carnet;
  fs.mkdirSync(dossier, { recursive: true, mode: 0o700 });
  const FICHIER = path.join(dossier, 'carnet.json');

  let carnet = { trajets: [] };
  try {
    carnet = JSON.parse(fs.readFileSync(FICHIER, 'utf8'));
  } catch {
    /* premier usage */
  }
  if (!Array.isArray(carnet.compteurs)) carnet.compteurs = [];
  const C = P.compteur ?? null;

  function sauver() {
    const tmp = FICHIER + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(carnet, null, 1), { mode: 0o600 });
    fs.renameSync(tmp, FICHIER);
  }

  const trouver = (id) => carnet.trajets.find((t) => t.id === id);

  // --- Dates, nombres, lieux ------------------------------------------------

  // « 2026-11-22 09:40 » à l'heure locale du conducteur.
  const local = (iso) =>
    iso ? new Date(iso).toLocaleString('sv-SE', { timeZone: P.fuseau }).slice(0, 16) : '';

  const kmDit = (km) => (km >= 10 ? String(Math.round(km)) : String(Math.round(km * 10) / 10).replace('.', ','));

  function position(p) {
    if (!p || typeof p.lat !== 'number' || typeof p.lon !== 'number') return null;
    return { lat: p.lat, lon: p.lon, precision: typeof p.precision === 'number' ? Math.round(p.precision) : null };
  }

  async function nommer(p) {
    if (!p || p.adresse !== undefined) return;
    const url = P.geocodage.replace('{lat}', p.lat).replace('{lon}', p.lon);
    try {
      const r = await fetch(url, { signal: AbortSignal.timeout(8000) });
      const f = (await r.json()).features?.[0]?.properties;
      p.adresse = f?.label ?? null;
      p.commune = f?.city ?? null;
      if (typeof f?.distance === 'number') p.ecart = Math.round(f.distance);
    } catch (e) {
      journal('géocodage impossible', e.message);
    }
  }

  // --- Questions -------------------------------------------------------------

  function demander(t, nature, texte) {
    t.question = nature;
    t.questionTexte = texte;
    sauver();
    poser(texte, { trajet: t.id, question: nature });
  }

  // Trajet terminé peu avant, avec le même véhicule : on propose de le continuer.
  function precedent(t) {
    const debut = Date.parse(t.debut);
    return carnet.trajets
      .filter((p) => p.id !== t.id && p.fin && (p.destination || p.motif))
      .filter((p) => !t.vehicule || !p.vehicule || p.vehicule === t.vehicule)
      .filter((p) => debut - Date.parse(p.fin) >= 0 && debut - Date.parse(p.fin) <= P.repriseMinutes * 60_000)
      .sort((a, b) => Date.parse(b.fin) - Date.parse(a.fin))[0];
  }

  // --- Interprétation de la réponse --------------------------------------------

  const file = [];
  let interpretationEnCours = null; // identifiant du trajet en cours d'interprétation

  function planifier(t) {
    if (!file.includes(t.id)) file.push(t.id);
    pomper();
  }

  function pomper() {
    if (interpretationEnCours || file.length === 0) return;
    const t = trouver(file.shift());
    if (!t) return pomper();
    interpretationEnCours = t.id;
    interpreter(t).finally(() => {
      interpretationEnCours = null;
      pomper();
    });
  }

  function lieu(p) {
    if (!p) return 'position inconnue';
    return p.adresse ? `${p.adresse}${p.ecart > 300 ? ` (à ${p.ecart} m près)` : ''}` : `${p.lat.toFixed(4)}, ${p.lon.toFixed(4)}`;
  }

  function enonce(t) {
    const l = [];
    l.push(
      `Trajet : départ le ${local(t.debut)} de ${lieu(t.depart)}` +
        (t.fin ? `, arrivée le ${local(t.fin)} à ${lieu(t.arrivee)}` : ', en cours') +
        (t.km != null ? `, ${kmDit(t.km)} km` : '') +
        `. Véhicule : ${t.vehicule || 'inconnu'}.`
    );
    const p = t.precedent && trouver(t.precedent);
    if (p) {
      l.push(
        `Trajet précédent, terminé le ${local(p.fin)} : destination ${p.destination ?? 'inconnue'}, ` +
          `motif ${p.motif ?? 'inconnu'}, nature ${p.nature ?? 'inconnue'}` +
          (p.client ? `, client ${p.client.nom}` : '') + '.'
      );
    }
    for (const r of t.reponses) {
      l.push(`Question posée : « ${r.questionTexte || 'aucune'} »`);
      l.push(`Réponse dictée à ${local(r.heure).slice(11)} : « ${r.texte} »`);
    }
    if (t.destination || t.motif) {
      l.push(`Déjà noté : destination ${t.destination ?? 'inconnue'}, motif ${t.motif ?? 'inconnu'}. Complétez ou corrigez.`);
    }
    return l.join('\n');
  }

  function interpreter(t) {
    return new Promise((fini) => {
      const prefixe = `mcp__${claude.serveurMcp}__`;
      let args;
      try {
        args = [
          '-p',
          '--output-format', 'json',
          '--json-schema', JSON.stringify(SCHEMA),
          '--no-session-persistence',
          '--permission-mode', 'dontAsk',
          '--permission-prompts', 'none',
          '--setting-sources', 'user',
          '--strict-mcp-config',
          '--mcp-config', claude.configMcp(),
          '--tools', 'ToolSearch',
          '--allowedTools', ['ToolSearch', ...(claude.serveurMcp ? P.outilsMcp ?? [] : []).map((o) => prefixe + o)].join(','),
          '--append-system-prompt', P.consigne,
          '--model', P.modele,
          '--effort', P.effort,
        ];
      } catch (e) {
        journal('carnet : préparation impossible', e.message);
        return echec(t, fini);
      }
      const debut = Date.now();
      // Répertoire du carnet : ni CLAUDE.md de dépôt, ni réglages de projet.
      let sortie = '';
      let erreurs = '';
      const enfant = spawn(claude.binaire, args, { cwd: dossier, env: { ...process.env, HOME: claude.home }, stdio: ['pipe', 'pipe', 'pipe'] });
      enfant.on('error', (e) => (erreurs += `lancement impossible : ${e.message} `));
      enfant.stdin.on('error', () => {});
      enfant.stdin.end(enonce(t));
      enfant.stdout.on('data', (d) => (sortie += d));
      enfant.stderr.on('data', (d) => (erreurs += d));
      const coupe = setTimeout(() => enfant.kill('SIGTERM'), P.delaiSecondes * 1000);
      enfant.on('close', (code) => {
        clearTimeout(coupe);
        const duree = Math.round((Date.now() - debut) / 1000);
        let r = null;
        let brut = {};
        try {
          brut = JSON.parse(sortie);
          r = brut.structured_output ?? (brut.is_error ? null : JSON.parse(brut.result));
        } catch {
          /* sortie illisible */
        }
        if (!r || typeof r.confirmation !== 'string') {
          journal('carnet : interprétation en échec', `trajet=${t.id}`, `durée=${duree}s`, `code=${code}`,
            (erreurs || sortie).replace(/\s+/g, ' ').slice(0, 300));
          return echec(t, fini);
        }
        appliquer(t, r);
        journal('carnet : interprété', `trajet=${t.id}`, `durée=${duree}s`, `tours=${brut.num_turns ?? '?'}`,
          `refus=${brut.permission_denials?.length ?? 0}`, `client=${r.client ? 'oui' : 'non'}`);
        fini();
      });
    });
  }

  function echec(t, fini) {
    t.tentatives = (t.tentatives ?? 0) + 1;
    t.interpretation = 'echec';
    sauver();
    if (t.tentatives === 1) poser(P.messages.echec);
    fini();
  }

  function appliquer(t, r) {
    const p = t.precedent && trouver(t.precedent);
    const derniere = t.reponses.at(-1)?.question;
    if (derniere === 'reprise' && r.reprise === true && p) {
      t.reprise = p.id;
      for (const k of ['destination', 'motif', 'nature', 'client']) t[k] = p[k] ?? null;
    }
    for (const k of ['destination', 'motif', 'nature', 'client']) {
      if (r[k] !== null && r[k] !== undefined && r[k] !== '') t[k] = r[k];
    }
    t.interpretation = 'faite';
    t.tentatives = (t.tentatives ?? 0) + 1;
    const manque = !t.destination && !t.motif;
    if (manque) {
      demander(t, 'complement', r.confirmation);
    } else if (compteurAttendu(t)) {
      // Une seule fois par trajet : sans nombre dans la réponse, on redemandera au suivant.
      t.compteurDemande = true;
      demander(t, 'compteur', `${r.confirmation} ${C.question}`);
    } else {
      sauver();
      poser(r.confirmation);
    }
    if (r.suite && r.suite.trim()) transmettre(r.suite.trim());
  }

  // Reprise des interprétations en échec : au démarrage, puis toutes les trente minutes.
  // Un trajet en cours d'interprétation n'est pas replanifié : il serait interprété deux
  // fois, et sa confirmation lue deux fois (essai du 22/11).
  function reprendre() {
    for (const t of carnet.trajets) {
      if (t.id === interpretationEnCours) continue;
      if (t.reponses?.length && t.interpretation !== 'faite' && (t.tentatives ?? 0) < TENTATIVES_MAX) planifier(t);
    }
  }
  setTimeout(reprendre, 10_000).unref();
  setInterval(reprendre, 30 * 60_000).unref();

  // --- Relevés du compteur ------------------------------------------------------
  //
  // Un relevé : { id, vehicule, km, heure (ISO, UTC), trajet (id ou null), source
  // (« dictee » | « bureau »), texte (dictée) ou note, aVerifier, annule, motifAnnulation }.
  // Un relevé dicté vaut pour le début de son trajet (la question suit de peu le départ) :
  // c'est son instant de référence pour l'ordre et pour le contrôle ; un relevé saisi au
  // bureau vaut à son heure.

  const reference = (r) => (r.trajet && trouver(r.trajet)?.debut) || r.heure;
  const instant = (r) => Date.parse(reference(r));
  const actifs = (vehicule) =>
    carnet.compteurs.filter((r) => r.vehicule === vehicule && !r.annule).sort((a, b) => instant(a) - instant(b));
  // Période de la question : le mois (« 2026-12 ») ou le jour (« 2026-12-08 »), à l'heure locale.
  const periode = (iso) => local(iso).slice(0, C?.frequence === 'jour' ? 10 : 7);
  const ignore = (vehicule) => (C?.vehiculesIgnores ?? []).includes(vehicule);
  const kmLu = (n) => n.toLocaleString('fr-FR');
  const dateLue = (iso) => new Date(iso).toLocaleDateString('fr-FR', { timeZone: P.fuseau, day: 'numeric', month: 'long' });
  const dixieme = (x) => Math.round(x * 10) / 10;

  // Question due : trajet en cours, véhicule connu et suivi, aucun relevé de ce véhicule
  // dans la période du départ (premier trajet du mois, ou du jour, sur ce véhicule).
  function compteurAttendu(t) {
    if (!C || !t.vehicule || t.fin || t.compteurDemande || ignore(t.vehicule)) return false;
    return !actifs(t.vehicule).some((r) => periode(reference(r)) === periode(t.debut));
  }

  // Relevé voisin d'un instant, pour un véhicule : le dernier avant, ou le premier après.
  function voisin(vehicule, ms, sens, sauf) {
    const l = actifs(vehicule).filter((r) => r !== sauf && (sens < 0 ? instant(r) <= ms : instant(r) > ms));
    return sens < 0 ? l.at(-1) : l[0];
  }

  function ajouterReleve(r) {
    const releve = { id: randomUUID(), ...r };
    const ms = Date.parse((releve.trajet && trouver(releve.trajet)?.debut) || releve.heure);
    const avant = voisin(releve.vehicule, ms, -1);
    const apres = voisin(releve.vehicule, ms, +1);
    if (avant && releve.km < avant.km) releve.aVerifier = `inférieur au relevé du ${local(reference(avant))} (${avant.km} km)`;
    else if (apres && releve.km > apres.km) releve.aVerifier = `supérieur au relevé du ${local(reference(apres))} (${apres.km} km)`;
    carnet.compteurs.push(releve);
    sauver();
    journal('carnet : relevé du compteur', releve.vehicule, `${releve.km} km`, releve.source, releve.aVerifier ? 'à vérifier' : '');
    return releve;
  }

  // Rend vrai si la dictée a été prise pour un relevé (ou pour sa seconde chance).
  function releveDicte(t, texte, heure) {
    const km = lireKilometrage(texte);
    if (km === null) return false;
    const avant = voisin(t.vehicule, Date.parse(t.debut), -1);
    if (avant && km < avant.km && !t.compteurRecul) {
      // Probable erreur d'écoute : on redemande une fois, en disant pourquoi.
      t.compteurRecul = { km, heure, texte };
      demander(t, 'compteur',
        `J'ai compris ${kmLu(km)} kilomètres, c'est moins que le relevé du ${dateLue(reference(avant))}, ` +
        `${kmLu(avant.km)}. ${C.question}`);
      journal('carnet : relevé du compteur en recul, redemandé', t.vehicule);
      return true;
    }
    t.question = null;
    const r = ajouterReleve({ vehicule: t.vehicule, km, heure, trajet: t.id, source: 'dictee', texte });
    poser(`Noté : ${kmLu(km)} kilomètres au compteur.${r.aVerifier ? ' Je le marque à vérifier.' : ''}`);
    return true;
  }

  // Saisie au bureau : relevé initial, relevé au 31 décembre, cession d'un véhicule, ou
  // annulation d'un relevé erroné (gardé, marqué annulé). Rend { code, corps }.
  function saisirReleve(corps) {
    if (corps?.annuler !== undefined) {
      const r = carnet.compteurs.find((x) => x.id === corps.annuler);
      if (!r) return { code: 404, corps: { erreur: 'relevé inconnu' } };
      if (!r.annule) {
        r.annule = new Date().toISOString();
        r.motifAnnulation = typeof corps.motif === 'string' ? corps.motif.trim().slice(0, 300) : null;
        sauver();
        journal('carnet : relevé du compteur annulé', r.vehicule, `${r.km} km`);
      }
      return { code: 200, corps: { releve: r, controle: controle(r.vehicule) } };
    }
    const vehicule = typeof corps?.vehicule === 'string' ? corps.vehicule.trim().slice(0, 80) : '';
    if (!vehicule) return { code: 400, corps: { erreur: 'véhicule attendu' } };
    if (!Number.isInteger(corps.km) || corps.km < 0 || corps.km > KM_MAX) {
      return { code: 400, corps: { erreur: `km attendu : entier de 0 à ${KM_MAX}` } };
    }
    const ms = corps.heure === undefined ? Date.now() : Date.parse(corps.heure);
    if (Number.isNaN(ms) || ms > Date.now() + 5 * 60_000) return { code: 400, corps: { erreur: 'heure illisible ou à venir' } };
    const r = ajouterReleve({
      vehicule,
      km: corps.km,
      heure: new Date(ms).toISOString(),
      trajet: null,
      source: 'bureau',
      note: typeof corps.note === 'string' && corps.note.trim() ? corps.note.trim().slice(0, 300) : null,
    });
    return {
      code: 200,
      corps: { releve: r, connu: carnet.trajets.some((t) => t.vehicule === vehicule), controle: controle(vehicule) },
    };
  }

  // Contrôle de cohérence, d'un relevé au suivant : écart du compteur contre cumul GPS des
  // trajets du véhicule commencés dans l'intervalle. Le GPS ne voit pas un trajet que le
  // téléphone n'a pas relevé (téléphone absent, carnet inactif, véhicule mal reconnu) : un
  // écart au-delà de la marge le signale.
  function controle(vehicule) {
    const rs = actifs(vehicule);
    const tolerance = { km: 5, pourcent: 5, ...(C?.tolerance ?? {}) };
    const out = [];
    for (let i = 1; i < rs.length; i++) {
      const a = rs[i - 1];
      const b = rs[i];
      const de = instant(a);
      const jusqua = instant(b);
      const dans = (t) => Date.parse(t.debut) >= de && Date.parse(t.debut) < jusqua;
      const trajets = carnet.trajets.filter((t) => t.vehicule === vehicule && dans(t));
      const gps = { total: 0, pro: 0, perso: 0, aPreciser: 0 };
      for (const t of trajets) {
        gps.total += t.km ?? 0;
        gps[t.nature === 'pro' || t.nature === 'perso' ? t.nature : 'aPreciser'] += t.km ?? 0;
      }
      for (const k of Object.keys(gps)) gps[k] = dixieme(gps[k]);
      const autres = carnet.trajets.filter((t) => (!t.vehicule || ignore(t.vehicule)) && dans(t));
      const ecart = b.km - a.km;
      const difference = dixieme(ecart - gps.total);
      const marge = dixieme(Math.max(tolerance.km, (Math.abs(ecart) * tolerance.pourcent) / 100));
      out.push({
        de: a.id,
        a: b.id,
        debut: reference(a),
        fin: reference(b),
        ecart,
        gps,
        difference,
        marge,
        trajets: trajets.length,
        sansDistance: trajets.filter((t) => t.km === null || t.km === undefined).length,
        autresAppareils: { trajets: autres.length, km: dixieme(autres.reduce((s, t) => s + (t.km ?? 0), 0)) },
        avis:
          ecart < 0 ? 'compteur en recul'
            : Math.abs(difference) <= marge ? 'cohérent'
              : difference > 0 ? 'kilomètres non relevés par le GPS'
                : 'GPS au-delà du compteur',
      });
    }
    return out;
  }

  function releves() {
    const vehicules = [...new Set(carnet.compteurs.map((r) => r.vehicule))];
    return {
      releves: carnet.compteurs,
      controle: Object.fromEntries(vehicules.map((v) => [v, controle(v)])),
    };
  }

  // --- Événements du téléphone ---------------------------------------------------

  function nouveau(id, corps) {
    const t = {
      id,
      vehicule: typeof corps.vehicule === 'string' && corps.vehicule.trim() ? corps.vehicule.trim().slice(0, 80) : null,
      debut: corps.debut || corps.heure,
      fin: null,
      depart: null,
      arrivee: null,
      km: null,
      points: 0,
      reponses: [],
      destination: null,
      motif: null,
      nature: null,
      client: null,
      reprise: null,
      precedent: null,
      question: null,
      interpretation: null,
    };
    carnet.trajets.push(t);
    return t;
  }

  async function depart(id, corps) {
    let t = trouver(id);
    if (t) return; // déjà reçu (renvoi de la file du téléphone)
    t = nouveau(id, corps);
    t.depart = position(corps.position);
    sauver();
    journal('carnet : départ', id, t.vehicule ?? 'véhicule inconnu');
    if (corps.questionPosee) {
      // Question déjà posée par le téléphone, faute de relais, ou trajet trop court.
      t.question = 'depart';
      t.questionTexte = P.questions.depart;
      sauver();
    } else {
      const p = precedent(t);
      if (p) {
        t.precedent = p.id;
        demander(t, 'reprise', P.questions.reprise.replace('{destination}', p.destination ?? p.motif));
      } else {
        demander(t, 'depart', P.questions.depart);
      }
    }
    await nommer(t.depart);
    sauver();
  }

  async function arrivee(id, corps) {
    const t = trouver(id) ?? nouveau(id, corps);
    if (t.fin) return;
    // Le nom du véhicule peut arriver après le départ (Bluetooth lent à répondre).
    if (!t.vehicule && typeof corps.vehicule === 'string' && corps.vehicule.trim()) t.vehicule = corps.vehicule.trim().slice(0, 80);
    t.fin = corps.heure;
    t.arrivee = position(corps.position);
    t.km = typeof corps.km === 'number' ? Math.round(corps.km * 10) / 10 : null;
    t.points = Number(corps.points) || 0;
    sauver();
    journal('carnet : arrivée', id, `${t.km ?? '?'} km`);
    await nommer(t.arrivee);
    await nommer(t.depart);
    sauver();
    if (t.reponses.length === 0) {
      if (t.km !== null && t.km < P.kmMinimum) {
        t.sansDeplacement = true;
        sauver();
        return;
      }
      const ou = t.arrivee?.commune ? ` à ${t.arrivee.commune}` : '';
      const trajet = t.km === null ? 'Trajet terminé' : `Trajet de ${kmDit(t.km)} ${t.km < 2 ? 'kilomètre' : 'kilomètres'} terminé`;
      demander(t, 'arrivee', `${trajet}${ou}. ${P.questions.arrivee}`);
    } else if (t.interpretation !== 'faite') {
      planifier(t);
    }
  }

  function reponse(id, corps) {
    const texte = typeof corps.texte === 'string' ? corps.texte.trim().slice(0, 2000) : '';
    if (!texte) return;
    const t = trouver(id) ?? nouveau(id, corps);
    if (t.reponses.some((r) => r.heure === corps.heure && r.texte === texte)) return;
    // Renvoi par la file du téléphone d'une réponse déjà prise pour un relevé.
    if (carnet.compteurs.some((r) => r.trajet === t.id && r.heure === corps.heure)) return;
    if (t.compteurRecul?.heure === corps.heure) return;
    // Réponse à la question du compteur : sans nombre, elle est traitée comme une réponse
    // ordinaire (correction du motif, par exemple), et le compteur redemandé au trajet suivant.
    if (t.question === 'compteur' && releveDicte(t, texte, corps.heure)) return;
    t.reponses.push({ heure: corps.heure, texte, question: t.question, questionTexte: t.questionTexte });
    t.interpretation = 'a_faire';
    t.tentatives = 0;
    t.sansDeplacement = false;
    sauver();
    journal('carnet : réponse', id);
    planifier(t);
  }

  // Rend le code HTTP. Le traitement lent (géocodage, question) suit la réponse.
  function evenement(corps) {
    const id = corps?.id;
    if (typeof id !== 'string' || !ID.test(id)) return 400;
    if (typeof corps.heure !== 'string' || Number.isNaN(Date.parse(corps.heure))) return 400;
    const action = { depart, arrivee, reponse }[corps.type];
    if (!action) return 400;
    Promise.resolve(action(id, corps)).catch((e) => journal('carnet : erreur', corps.type, e.message));
    return 200;
  }

  // --- Export ------------------------------------------------------------------

  function champ(v) {
    const s = v === null || v === undefined ? '' : String(v);
    return /[;"\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  }

  function exporter(mois) {
    const km = (x) => (x === null || x === undefined ? '' : String(x).replace('.', ','));
    const lignes = [
      ['Date', 'Départ', 'Arrivée', 'Véhicule', 'Lieu de départ', "Lieu d'arrivée", 'Km', 'Destination',
        'Motif', 'Nature', 'Client', 'Réponse dictée', 'Suite du trajet du'],
    ];
    const totaux = { pro: 0, perso: 0, aucune: 0 };
    const liste = carnet.trajets
      .filter((t) => local(t.debut).startsWith(mois) && !t.sansDeplacement)
      .sort((a, b) => Date.parse(a.debut) - Date.parse(b.debut));
    for (const t of liste) {
      totaux[t.nature ?? 'aucune'] += t.km ?? 0;
      const p = t.reprise && trouver(t.reprise);
      lignes.push([
        local(t.debut).slice(0, 10), local(t.debut).slice(11), local(t.fin).slice(11), t.vehicule ?? '',
        t.depart?.adresse ?? '', t.arrivee?.adresse ?? '', km(t.km), t.destination ?? '', t.motif ?? '',
        t.nature ?? 'à préciser', t.client?.nom ?? '', t.reponses.map((r) => r.texte).join(' / '),
        p ? local(p.debut) : '',
      ]);
    }
    lignes.push([]);
    const arrondi = (x) => km(Math.round(x * 10) / 10);
    lignes.push(['Total professionnel', '', '', '', '', '', arrondi(totaux.pro)]);
    lignes.push(['Total personnel', '', '', '', '', '', arrondi(totaux.perso)]);
    lignes.push(['Nature à préciser', '', '', '', '', '', arrondi(totaux.aucune)]);
    const duMois = carnet.compteurs
      .filter((r) => local(reference(r)).startsWith(mois))
      .sort((a, b) => instant(a) - instant(b));
    if (duMois.length) {
      const intervalles = new Map(
        [...new Set(duMois.map((r) => r.vehicule))].flatMap((v) => controle(v).map((c) => [c.a, c]))
      );
      lignes.push([]);
      lignes.push(['Relevés du compteur']);
      lignes.push(['Date', 'Heure', 'Véhicule', 'Compteur (km)', 'Source', 'Relevé précédent', 'Écart du compteur',
        'Km GPS', 'Différence', 'Marge', 'Trajets sans distance', 'Trajets sans véhicule reconnu', 'Avis']);
      for (const r of duMois) {
        const c = intervalles.get(r.id);
        const avis = r.annule
          ? `annulé${r.motifAnnulation ? ` : ${r.motifAnnulation}` : ''}`
          : [c ? c.avis : 'premier relevé', r.aVerifier ? `à vérifier : ${r.aVerifier}` : ''].filter(Boolean).join(' — ');
        lignes.push([
          local(r.heure).slice(0, 10), local(r.heure).slice(11), r.vehicule, r.km,
          r.source === 'bureau' ? 'saisi au bureau' : 'dicté', c ? local(c.debut) : '',
          c ? c.ecart : '', c ? km(c.gps.total) : '', c ? km(c.difference) : '', c ? km(c.marge) : '',
          c ? c.sansDistance : '', c ? c.autresAppareils.trajets : '', avis,
        ]);
      }
    }
    return '﻿' + lignes.map((l) => l.map(champ).join(';')).join('\r\n') + '\r\n';
  }

  return { evenement, exporter, releves, saisirReleve, fichier: FICHIER, dossier };
}
