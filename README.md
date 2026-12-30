# Vidéo Traducteur

Application Android qui **écoute le son d'une vidéo en anglais** qui joue sur le téléphone,
**la traduit en français en direct** dans une fenêtre flottante (bandeau de sous-titres)
et peut **la lire à voix haute** en français.

Fonctionne avec YouTube, Facebook, le navigateur, les fichiers vidéo… sans internet une fois
les modèles téléchargés.

## Installer

1. Ouvrez l'onglet **Releases** du dépôt (version « derniere-version ») depuis le téléphone.
2. Téléchargez `VideoTraducteur.apk` et installez-le (autorisez « sources inconnues » si demandé).
3. Les versions suivantes s'installent par-dessus, sans désinstaller.

Android 10 ou plus récent est nécessaire (Android 10 est le premier à permettre de capter le son
des autres applications).

## Utiliser

1. Ouvrez l'application et appuyez sur **Démarrer la traduction**. Elle vous guide :
   - autoriser l'affichage par-dessus les autres applis ;
   - autoriser l'accès audio (Android l'appelle « Micro », mais le micro n'est pas utilisé) ;
   - télécharger les modèles une seule fois (≈ 70 Mo) ;
   - accepter « Commencer l'enregistrement ou la diffusion » → **Tout l'écran** → **Commencer**.
2. Ouvrez votre vidéo en anglais. La traduction s'affiche dans le bandeau :
   - texte **jaune** = phrase en cours (provisoire), texte **blanc** = phrase terminée ;
   - faites glisser le bandeau vers le haut ou le bas ;
   - 🔊 active ou coupe la voix française, ✕ arrête tout.

## Comment ça marche

| Étape | Technique | Internet ? |
|---|---|---|
| Capter le son de la vidéo | `MediaProjection` + `AudioPlaybackCaptureConfiguration` (Android 10+) | non |
| Reconnaître l'anglais | [Vosk](https://alphacephei.com/vosk/) (modèle `small-en-us`, ≈ 40 Mo) | non |
| Traduire en français | Google ML Kit Translation (sur le téléphone, ≈ 30 Mo) | non |
| Afficher | Fenêtre flottante `TYPE_APPLICATION_OVERLAY` | non |
| Lire à voix haute | Synthèse vocale Android (`TextToSpeech`, voix française) | non |

## Version 6

- **Interprète en direct** (Gemini Live Translate, `InterpreteDirect.kt`) : le son du film part en
  continu par WebSocket ; Gemini renvoie la voix française (24 kHz, imite les acteurs), le texte
  français et le texte d'origine avec sa langue. Plus de découpage : rien n'est sauté.
  Modèles : `gemini-4-live-translate`, puis `gemini-3.5-live-translate-preview`. Reconnexion
  automatique, son gardé pendant la reconnexion, passage en 8 kHz si la connexion est lente,
  repli automatique sur la traduction réplique par réplique si l'interprète est indisponible.
- `LecteurDirect.kt` : lecture de la voix de l'interprète (canal fort en doublage, amplification,
  légère accélération en cas de retard au lieu de sauter des phrases).
- Réplique par réplique : le son n'est plus jeté quand la reconnaissance du téléphone ne
  comprend pas la langue, plus d'abandon quand l'IA est occupée, attente du quota au plus juste,
  délais plus longs, voix qui accélère au lieu de sauter, langue reconnue plus vite.

## Version 5

- **Logo** de l'application (icône adaptative, version monochrome pour les icônes à thème).
- **Animation d'ouverture** : la caméra et la bulle s'assemblent, halo lumineux, lettres
  « A ↔ 文 », reflet brillant découpé sur le logo, nom en dégradé (≈ 2,4 s, un appui la passe).
- **Design premium** : thème sombre aux couleurs du logo, police Poppins (licence OFL, voir
  `licences/`), bouton dégradé, cartes en verre sombre.

## Version 4

- **Connexion faible** : connexion HTTP/2 gardée ouverte et préchauffée (OkHttp), audio rogné,
  16 kHz, 24 ou 12 kbit/s ; trois formes d'envoi choisies selon la vitesse mesurée (audio, audio
  économie, texte seul) ; course IA contre traduction du téléphone avec délai maximum (la voix
  n'attend jamais) ; correction silencieuse quand l'IA répond en retard ; répliques remises dans
  l'ordre ; surveillance du réseau (coupure / retour détectés tout de suite).
- **Design** : trois onglets (Traduire, Réglages, Aide) ; toutes les explications sont dans
  l'onglet Aide, en rubriques dépliables.

## Version 3

- **Doublage fort** (par défaut) : le volume média (le film) est baissé (10 % au départ, réglable),
  la voix française passe par un canal indépendant (« alarme ») à volume fort. Le son capté pour la
  traduction n'est pas touché par le volume du téléphone. Volumes remis à l'arrêt. Avec un casque ou
  une enceinte Bluetooth, l'atténuation douce est utilisée.
- **Conversations** : modèle Vosk des locuteurs (`vosk-model-spk-0.4`) → chaque personne a sa
  couleur de sous-titre et sa voix (voix/hauteur différentes ; homme/femme détecté par l'IA en ligne).
  En mode IA, chaque prise de parole part séparément pour garder « qui dit quoi ».
- **Toutes les langues** : en ligne, l'IA écoute l'extrait sonore (AAC ≈ 32 kbit/s), détecte la
  langue et traduit avec le contexte. Hors ligne : modèles Vosk + ML Kit pour anglais, espagnol,
  portugais, allemand, italien, russe, chinois, japonais, coréen, hindi, turc, néerlandais, polonais,
  ukrainien, vietnamien, persan, catalan. Arabe, swahili, lingala… : avec l'IA en ligne.

## Mode en ligne (IA)

- Option « En ligne (IA) » : chaque réplique est traduite par **Gemini** avec les répliques
  précédentes comme contexte → le sens, le ton et le tutoiement/vouvoiement sont gardés, et les
  mots mal entendus par la reconnaissance sont corrigés.
- Il faut une **clé API Gemini gratuite** (Google AI Studio : https://aistudio.google.com/apikey),
  collée une fois dans l'application. La clé reste sur le téléphone.
- Sans internet, quota atteint ou clé refusée : l'application repasse **automatiquement** en
  traduction hors ligne, et l'indique dans le bandeau.

## Bandeau de sous-titres

- Compact : seulement la phrase en cours (1 à 4 lignes), fond réglable jusqu'à invisible.
- Toucher le bandeau = afficher les boutons (voix, réduire, arrêter), cachés après 4 s.
- « — » = réduire en **bulle** déplaçable ; toucher la bulle = rouvrir.

## Mode doublage (par défaut)

- Le son du film est **baissé en permanence** (atténuation automatique d'Android) ; si la lecture
  est relancée, l'application le rebaisse.
- La voix française est **renforcée** (réglage « Force de la voix française », 0 à +15 dB).
- Le son capté pour la reconnaissance est **rehaussé automatiquement** (jusqu'à ×10), donc
  l'anglais reste bien reconnu même avec le film bas.
- Autres choix : « Bas seulement quand la voix parle » ou « Normal ».

La voix française est jouée comme « assistant », pas comme « média » : l'application ne la
recapte donc pas (pas d'écho qui se retraduit).

## Limites connues

- Netflix, Prime Video et quelques applis protégées bloquent la capture du son : rien ne s'affiche.
- C'est une traduction automatique : bonne pour suivre une vidéo, pas parfaite.
- La voix française arrive avec 1 à 3 secondes de retard ; si elle prend trop de retard,
  l'application saute les anciennes phrases pour rester proche de la vidéo.
- Musique forte ou plusieurs personnes qui parlent en même temps = reconnaissance moins bonne.
- Si la voix française est absente : bouton « Choisir / installer la voix française » dans l'appli.

## Compiler

Chaque `push` sur `main` lance **GitHub Actions** (`.github/workflows/build.yml`) qui compile
l'APK et le publie dans Releases. Localement : `gradle assembleDebug` (Gradle 8.9, JDK 17,
SDK Android 34).

Code principal : `app/src/main/java/com/francksalem/videotraducteur/`

- `MainActivity.kt` — écran d'accueil, autorisations, téléchargement des modèles, réglages
- `TraductionService.kt` — capture du son, reconnaissance, traduction, voix
- `Overlay.kt` — bandeau flottant déplaçable
- `VoskModel.kt` — téléchargement et installation du modèle anglais
- `VoixFrancaise.kt` — voix française renforcée (synthèse en fichier + amplificateur)
- `TraducteurEnLigne.kt` — IA en ligne (Gemini) : écoute le son, langue auto, contexte
- `Langues.kt`, `Locuteurs.kt`, `EncodeurAudio.kt` — langues, personnes qui parlent, compression audio
- `Aide.kt` — rubriques de l'onglet Aide
- `EcranOuverture.kt`, `RefletLogo.kt` — animation d'ouverture
