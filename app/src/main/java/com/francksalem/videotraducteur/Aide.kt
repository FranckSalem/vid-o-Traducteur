package com.francksalem.videotraducteur

/** Rubriques de l'onglet « Aide » (titre, texte). */
object Aide {

    val rubriques: List<Pair<String, String>> = listOf(
        "Démarrer en 3 étapes" to
            "1. Dans l'onglet Traduire, choisissez la langue du film (ou « Détection automatique » " +
            "avec l'IA en ligne).\n\n" +
            "2. Touchez « Démarrer la traduction ». La première fois, l'application demande les " +
            "autorisations et télécharge les modèles.\n\n" +
            "3. Quand Android demande de « commencer l'enregistrement ou la diffusion », choisissez " +
            "« Tout l'écran » puis « Commencer ». Rien n'est enregistré : l'application écoute " +
            "seulement le son du film. Ouvrez ensuite votre film (Moviebox, YouTube, navigateur…).",

        "Interprète en direct (recommandé)" to
            "• En mode En ligne, l'application utilise l'interprète en direct de Google " +
            "(Gemini Live Translate), fait pour l'interprétation simultanée. Il écoute TOUT le film " +
            "en continu et dit tout en français, dans l'ordre, sans sauter de répliques.\n\n" +
            "• Il reconnaît la langue tout seul (plus de 70 langues, dont le chinois), dès les " +
            "premiers mots. Inutile de la choisir dans la liste. Si le film parle déjà français, il se tait.\n\n" +
            "• Sa voix française imite celle des acteurs (homme, femme, ton). Pour la voix du " +
            "téléphone à la place : Réglages › Voix.\n\n" +
            "• Il demande une bonne connexion (4G ou Wi-Fi) : environ 250 Mo par heure de film, " +
            "un peu moins avec Réglages › Connexion › Économie.\n\n" +
            "• S'il n'est pas disponible avec votre clé, l'application passe toute seule en " +
            "traduction réplique par réplique (le bandeau l'indique). Le bouton « Tester » dit s'il marche.",

        "Le bandeau de sous-titres" to
            "• Il montre seulement la phrase en cours : en jaune pendant l'écoute, en couleur quand " +
            "la phrase est terminée.\n\n" +
            "• Touchez le bandeau pour voir ses boutons (voix, réduire, arrêter). Ils se cachent " +
            "tout seuls après 4 secondes.\n\n" +
            "• Glissez le bandeau pour le monter ou le descendre.\n\n" +
            "• Le bouton « — » le réduit en petite bulle que vous placez où vous voulez ; touchez " +
            "la bulle pour le rouvrir. La voix continue pendant ce temps.\n\n" +
            "• Taille du texte, nombre de lignes et transparence : onglet Réglages › Sous-titres.\n\n" +
            "• Le petit texte en haut du bandeau indique le mode : « IA » en vert (en ligne), en " +
            "jaune (connexion lente, mode économie), en orange (secours hors ligne).",

        "Doublage fort : film bas, voix forte" to
            "• Pendant la traduction, l'application baisse le volume du film (10 % au départ) et " +
            "fait parler la voix française par une sortie séparée, à volume fort.\n\n" +
            "• La traduction n'est pas gênée : l'application capte le son du film en entier, même " +
            "quand vous l'entendez très bas.\n\n" +
            "• Pendant le film, les touches de volume règlent le film ; la voix garde son volume " +
            "(Réglages › Son du film).\n\n" +
            "• Vos volumes habituels reviennent à l'arrêt.\n\n" +
            "• Avec un casque ou une enceinte Bluetooth, l'application utilise l'atténuation douce " +
            "(sinon la voix sortirait aussi du haut-parleur du téléphone).",

        "Conversations à plusieurs" to
            "• L'application reconnaît les différentes personnes qui parlent.\n\n" +
            "• Chaque personne a sa couleur de sous-titre (blanc, bleu, vert, rose) et sa voix " +
            "(voix ou hauteur différente). En ligne, l'IA reconnaît aussi si c'est un homme ou une " +
            "femme.\n\n" +
            "• En ligne, chaque prise de parole est traduite avec les répliques précédentes : « qui " +
            "dit quoi », le tu et le vous sont gardés.\n\n" +
            "• Avec de la musique forte, deux voix proches peuvent parfois être confondues.",

        "Langues" to
            "• En ligne (IA) : toutes les langues, détectées automatiquement.\n\n" +
            "• Hors ligne (un modèle à télécharger par langue) : anglais, espagnol, portugais, " +
            "allemand, italien, russe, chinois, japonais, coréen, hindi, turc, néerlandais, " +
            "polonais, ukrainien, vietnamien, persan, catalan.\n\n" +
            "• Arabe, swahili, lingala, indonésien, thaï : seulement avec l'IA en ligne.\n\n" +
            "• Si le film est déjà en français, il n'y a pas de doublage.\n\n" +
            "• Conseil : quand vous connaissez la langue du film, choisissez-la plutôt que la détection " +
            "automatique : la traduction est plus juste dès la première réplique.",

        "Mode en ligne (IA) et clé Gemini" to
            "• L'IA Gemini de Google écoute le son du film : elle comprend mieux les paroles, " +
            "reconnaît la langue et traduit en gardant le sens de la conversation.\n\n" +
            "• Il faut une clé gratuite, une seule fois : onglet Traduire › En ligne (IA) › " +
            "« Obtenir une clé ». Connectez-vous avec Google, touchez « Create API key », copiez la " +
            "clé et collez-la dans le champ, puis touchez « Tester ».\n\n" +
            "• La clé reste uniquement sur votre téléphone.\n\n" +
            "• La clé gratuite a une limite de demandes : pendant un film très bavard, elle peut " +
            "être atteinte. L'application passe alors seule en hors ligne pendant une minute.",

        "Connexion faible : comment l'application s'adapte" to
            "• La connexion à l'IA reste ouverte et est préparée dès le démarrage : chaque réplique " +
            "part sans attente.\n\n" +
            "• L'application mesure la vitesse de la connexion. Bonne connexion : l'IA écoute le " +
            "son. Connexion moyenne : son plus léger (mode économie). Connexion faible : seulement " +
            "la phrase reconnue sur le téléphone est envoyée (quelques centaines d'octets).\n\n" +
            "• Course contre la montre : le téléphone traduit aussi chaque réplique. Si l'IA tarde " +
            "trop, la voix parle avec la traduction du téléphone, puis la version de l'IA corrige " +
            "le sous-titre sans reparler. Le film n'attend jamais.\n\n" +
            "• Réseau coupé : l'application le voit tout de suite et passe en hors ligne ; elle " +
            "revient en ligne dès que le réseau revient.\n\n" +
            "• Choix possible dans Réglages › Connexion : Automatique (conseillé), Économie, ou " +
            "Qualité maximale.\n\n" +
            "• Consommation : environ 5 à 10 Mo par heure de film en mode normal, beaucoup moins " +
            "en économie.",

        "Si la traduction ne correspond pas au film" to
            "• Vérifiez que « Interprète en direct » est activé (onglet Traduire, mode En ligne) : " +
            "c'est le mode le plus fidèle. Le bandeau affiche « Interprète en direct » quand il marche.\n\n" +
            "• En traduction réplique par réplique : choisissez la vraie langue du film dans l'onglet Traduire (par exemple « Chinois » pour " +
            "un film chinois en version originale). C'est le réglage le plus important : l'IA et la " +
            "reconnaissance du téléphone écoutent alors la bonne langue.\n\n" +
            "• « Détection automatique » marche aussi, mais il faut quelques répliques pour que la " +
            "langue soit reconnue avec certitude : au début, l'application attend l'IA au lieu de " +
            "deviner. La langue reconnue s'affiche en haut du bandeau (touchez-le).\n\n" +
            "• Si le film est déjà en français (« Version française », VF), il n'y a rien à doubler : " +
            "l'application l'indique et reste silencieuse.\n\n" +
            "• Quand la musique ou les bruits couvrent les paroles, l'IA préfère se taire plutôt que " +
            "de dire autre chose.\n\n" +
            "• Pour voir ce que l'IA a entendu : Réglages › Sous-titres › « Afficher aussi la langue " +
            "d'origine ».\n\n" +
            "• Enregistrement d'écran : Android ne permet qu'une seule capture du son à la fois. " +
            "Lancer l'enregistreur d'écran arrête Vidéo Traducteur ; pour montrer l'application, " +
            "filmez l'écran avec un autre téléphone.",

        "Si la voix ne parle pas" to
            "• Réglages › Voix française › « Tester la voix française ».\n\n" +
            "• Si un message dit qu'aucune voix française n'est utilisable : touchez « Installer / " +
            "choisir la voix française » et téléchargez « Français (France) », puis refaites le " +
            "test.\n\n" +
            "• Vérifiez que l'interrupteur « Lire la traduction à voix haute » est activé, et que " +
            "le bouton haut-parleur du bandeau n'est pas barré.\n\n" +
            "• Montez le volume du téléphone.",

        "Si rien ne s'affiche" to
            "• Le message « Aucun son reçu » veut dire que l'application du film bloque la capture " +
            "du son (c'est le cas de Netflix, Prime Video et quelques autres).\n\n" +
            "• Vérifiez que vous avez choisi « Tout l'écran » à la question d'Android.\n\n" +
            "• Vérifiez la langue du film choisie dans l'onglet Traduire.",

        "Données et confidentialité" to
            "• Hors ligne, tout reste sur le téléphone.\n\n" +
            "• En ligne, le son du film est envoyé à l'IA de Google pour être traduit : en continu " +
            "avec l'interprète en direct, ou par courts extraits en traduction réplique par réplique.\n\n" +
            "• Le micro n'est jamais utilisé : seul le son interne du téléphone est écouté.\n\n" +
            "• Rien n'est enregistré par l'application.",
    )
}
