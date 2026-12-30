package com.francksalem.videotraducteur

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.graphics.LinearGradient
import android.graphics.Shader
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.speech.tts.TextToSpeech
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PHRASE_TEST = "Bonjour ! La voix française de Vidéo Traducteur fonctionne."
        private const val LIEN_CLE = "https://aistudio.google.com/apikey"

        /** Le test de l'interprète n'a besoin de rien recevoir. */
        private val ECOUTEUR_VIDE = object : InterpreteDirect.Ecouteur {
            override fun surEtat(etat: InterpreteDirect.Etat, detail: String?) {}
            override fun surOriginal(texte: String, langue: String?) {}
            override fun surTraduction(texte: String) {}
            override fun surVoix(pcm: ByteArray) {}
            override fun surFinTour() {}
        }
    }

    private lateinit var prefs: Prefs
    private lateinit var btnDemarrer: MaterialButton
    private lateinit var txtEtat: TextView
    private lateinit var txtPuce: TextView
    private lateinit var txtPermissions: TextView
    private lateinit var txtModeles: TextView
    private lateinit var progression: LinearProgressIndicator
    private lateinit var btnTelecharger: MaterialButton
    private lateinit var cartePreparation: View

    private var voixTest: VoixFrancaise? = null
    private var testeurCle: TraducteurEnLigne? = null
    private var traductionPrete = false
    private var locuteursEchec = false
    private var telechargementEnCours = false
    private var demarrerApresPreparation = false

    // -------------------------------------------------------------------------------------
    // Retours des écrans système
    // -------------------------------------------------------------------------------------

    private val lanceurProjection =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val data = r.data
            if (r.resultCode == RESULT_OK && data != null) {
                val i = Intent(this, TraductionService::class.java)
                    .setAction(TraductionService.ACTION_START)
                    .putExtra(TraductionService.EXTRA_CODE, r.resultCode)
                    .putExtra(TraductionService.EXTRA_DATA, data)
                ContextCompat.startForegroundService(this, i)
                Toast.makeText(this, "C'est parti ! Ouvrez votre film en anglais.", Toast.LENGTH_LONG).show()
                btnDemarrer.postDelayed({
                    majEtat()
                    moveTaskToBack(true)
                }, 700)
            } else {
                Toast.makeText(
                    this,
                    "Sans cette autorisation, l'application ne peut pas entendre la vidéo.",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }

    private val lanceurPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            majEtat()
            if (aLAudio()) {
                if (demarrerApresPreparation) demarrer()
            } else {
                demarrerApresPreparation = false
                MaterialAlertDialogBuilder(this)
                    .setTitle("Autorisation audio nécessaire")
                    .setMessage(
                        "Android appelle cette autorisation « Micro », mais l'application ne se sert " +
                            "pas du micro : elle en a besoin pour entendre le son de la vidéo.\n\n" +
                            "Ouvrez les paramètres de l'application › Autorisations › Micro › Autoriser."
                    )
                    .setPositiveButton("Ouvrir les paramètres") { _, _ ->
                        startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                        )
                    }
                    .setNegativeButton("Annuler", null)
                    .show()
            }
        }

    private val lanceurOverlay =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            majEtat()
            if (Settings.canDrawOverlays(this) && demarrerApresPreparation) demarrer()
        }

    // -------------------------------------------------------------------------------------
    // Écran
    // -------------------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        btnDemarrer = findViewById(R.id.btnDemarrer)
        txtEtat = findViewById(R.id.txtEtat)
        txtPuce = findViewById(R.id.txtPuce)
        txtPermissions = findViewById(R.id.txtPermissions)
        txtModeles = findViewById(R.id.txtModeles)
        progression = findViewById(R.id.progression)
        btnTelecharger = findViewById(R.id.btnTelecharger)
        cartePreparation = findViewById(R.id.cartePreparation)

        btnDemarrer.setOnClickListener {
            if (TraductionService.enMarche) {
                arreterService()
            } else {
                demarrerApresPreparation = true
                demarrer()
            }
        }
        btnTelecharger.setOnClickListener { telechargerModeles() }

        initTraduction()
        initVoix()
        initSonFilm()
        initSousTitres()
        initConnexion()
        initAide()
        initNavigation()
        titreEnDegrade()
    }

    /** Onglets du bas : Traduire, Réglages, Aide. */
    private fun initNavigation() {
        val nav: BottomNavigationView = findViewById(R.id.navigation)
        val pages = mapOf(
            R.id.nav_traduire to findViewById<View>(R.id.pageTraduire),
            R.id.nav_reglages to findViewById<View>(R.id.pageReglages),
            R.id.nav_aide to findViewById<View>(R.id.pageAide),
        )
        // Retour : depuis Réglages ou Aide, on revient d'abord à Traduire.
        val retour = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                nav.selectedItemId = R.id.nav_traduire
            }
        }
        onBackPressedDispatcher.addCallback(this, retour)
        nav.setOnItemSelectedListener { item ->
            pages.forEach { (id, page) -> page.visibility = if (id == item.itemId) View.VISIBLE else View.GONE }
            retour.isEnabled = item.itemId != R.id.nav_traduire
            if (item.itemId == R.id.nav_traduire) majEtat()
            true
        }
        findViewById<MaterialButton>(R.id.btnVoirAide).setOnClickListener { nav.selectedItemId = R.id.nav_aide }
    }

    /** Onglet Aide : rubriques qu'on touche pour les ouvrir. */
    private fun initAide() {
        val liste: LinearLayout = findViewById(R.id.listeAide)
        for ((titre, texte) in Aide.rubriques) {
            val v = layoutInflater.inflate(R.layout.item_aide, liste, false)
            v.findViewById<TextView>(R.id.titreAide).text = titre
            val corps = v.findViewById<TextView>(R.id.texteAide)
            corps.text = texte
            val chevron = v.findViewById<ImageView>(R.id.chevronAide)
            v.setOnClickListener {
                val ouvert = corps.visibility == View.VISIBLE
                corps.visibility = if (ouvert) View.GONE else View.VISIBLE
                chevron.animate().rotation(if (ouvert) 0f else 180f).setDuration(150).start()
            }
            liste.addView(v)
        }
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        findViewById<TextView>(R.id.txtVersion).text = "Vidéo Traducteur · version $version"
    }

    /** Réglages › Connexion : automatique, économie ou qualité maximale. */
    private fun initConnexion() {
        val grp: RadioGroup = findViewById(R.id.grpQualite)
        grp.check(
            when (prefs.qualiteEnLigne) {
                Prefs.QUALITE_ECONOMIE -> R.id.rbQualiteEco
                Prefs.QUALITE_MAX -> R.id.rbQualiteMax
                else -> R.id.rbQualiteAuto
            }
        )
        grp.setOnCheckedChangeListener { _, id ->
            prefs.qualiteEnLigne = when (id) {
                R.id.rbQualiteEco -> Prefs.QUALITE_ECONOMIE
                R.id.rbQualiteMax -> Prefs.QUALITE_MAX
                else -> Prefs.QUALITE_AUTO
            }
        }
    }

    private fun initTraduction() {
        val grp: MaterialButtonToggleGroup = findViewById(R.id.grpTraduction)
        val zone: View = findViewById(R.id.zoneEnLigne)
        val explication: TextView = findViewById(R.id.txtExplicationTraduction)
        val edtCle: TextInputEditText = findViewById(R.id.edtCle)
        val txtTestCle: TextView = findViewById(R.id.txtTestCle)

        fun afficherMode(enLigne: Boolean) {
            zone.visibility = if (enLigne) View.VISIBLE else View.GONE
            val l = Langues.parCode(prefs.langue)
            explication.text = when {
                enLigne -> "L'IA écoute le son du film, reconnaît la langue toute seule et garde le sens de chaque réplique."
                !l.horsLignePossible -> "⚠️ « ${l.nom} » demande le mode En ligne (IA)."
                else -> "Sans internet : ${l.nom.lowercase()} → français, directement sur le téléphone."
            }
        }

        val choixLangue: MaterialAutoCompleteTextView = findViewById(R.id.choixLangue)
        val noms = Langues.liste.map { it.nom }.toTypedArray()
        choixLangue.setSimpleItems(noms)
        choixLangue.setText(Langues.parCode(prefs.langue).nom, false)
        choixLangue.setOnItemClickListener { _, _, position, _ ->
            val l = Langues.liste[position]
            prefs.langue = l.code
            if (l.code == Langues.AUTO && !prefs.enLigne) {
                prefs.enLigne = true
                grp.check(R.id.btnEnLigne)
            }
            afficherMode(prefs.enLigne)
            verifierTraduction()
            majEtat()
        }

        grp.check(if (prefs.enLigne) R.id.btnEnLigne else R.id.btnHorsLigne)
        afficherMode(prefs.enLigne)
        grp.addOnButtonCheckedListener { _, id, coche ->
            if (!coche) return@addOnButtonCheckedListener
            prefs.enLigne = id == R.id.btnEnLigne
            afficherMode(prefs.enLigne)
        }

        edtCle.setText(prefs.cleApi)
        edtCle.doAfterTextChanged { prefs.cleApi = it?.toString()?.trim() ?: "" }

        val swDirect: MaterialSwitch = findViewById(R.id.swDirect)
        swDirect.isChecked = prefs.modeDirect
        swDirect.setOnCheckedChangeListener { _, coche -> prefs.modeDirect = coche }

        findViewById<MaterialButton>(R.id.btnObtenirCle).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Clé Gemini gratuite")
                .setMessage(
                    "1. Connectez-vous avec votre compte Google.\n" +
                        "2. Touchez « Create API key » (Créer une clé API).\n" +
                        "3. Copiez la clé, revenez ici et collez-la dans le champ.\n\n" +
                        "La clé reste uniquement sur votre téléphone."
                )
                .setPositiveButton("Ouvrir la page") { _, _ ->
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(LIEN_CLE)))
                    } catch (_: Exception) {
                        Toast.makeText(this, LIEN_CLE, Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Annuler", null)
                .show()
        }

        findViewById<MaterialButton>(R.id.btnTesterCle).setOnClickListener {
            if (prefs.cleApi.isBlank()) {
                txtTestCle.text = "⚠️ Collez d'abord votre clé dans le champ."
                return@setOnClickListener
            }
            txtTestCle.text = "Test en cours…"
            val testeur = testeurCle ?: TraducteurEnLigne(prefs).also { testeurCle = it }
            testeur.tester { r ->
                val repliques = if (r.etat == TraducteurEnLigne.Etat.OK) {
                    val s = String.format(Locale.FRANCE, "%.1f", r.dureeMs / 1000f)
                    "✅ Ça marche (${prefs.modele}, réponse en $s s). Exemple : « ${r.texte} »"
                } else {
                    "⚠️ " + TraducteurEnLigne.messageEtat(r)
                }
                runOnUiThread { txtTestCle.text = "$repliques\nInterprète en direct : test en cours…" }
                // Deuxième test : l'interprète en direct (Gemini Live Translate).
                Thread {
                    val essai = InterpreteDirect(prefs, ECOUTEUR_VIDE)
                    val (modele, raison) = try {
                        essai.tester()
                    } catch (e: Exception) {
                        Pair(null, e.message ?: "erreur")
                    } finally {
                        essai.arreter()
                    }
                    runOnUiThread {
                        txtTestCle.text = repliques + "\n" + if (modele != null) {
                            "✅ Interprète en direct disponible ($modele)."
                        } else {
                            "⚠️ Interprète en direct indisponible ($raison) : la traduction réplique par réplique sera utilisée."
                        }
                    }
                }.start()
            }
        }
    }

    private fun initVoix() {
        val swVoix: MaterialSwitch = findViewById(R.id.swVoix)
        swVoix.isChecked = prefs.voix
        swVoix.setOnCheckedChangeListener { _, coche -> prefs.voix = coche }

        val swVoixPersonne: MaterialSwitch = findViewById(R.id.swVoixPersonne)
        swVoixPersonne.isChecked = prefs.voixParPersonne
        swVoixPersonne.setOnCheckedChangeListener { _, coche -> prefs.voixParPersonne = coche }

        val swVoixIA: MaterialSwitch = findViewById(R.id.swVoixIA)
        swVoixIA.isChecked = prefs.voixIA
        swVoixIA.setOnCheckedChangeListener { _, coche -> prefs.voixIA = coche }

        val lblForce: TextView = findViewById(R.id.lblForce)
        val slForce: Slider = findViewById(R.id.slForce)
        val force = prefs.forceVoix.coerceIn(0, 15)
        slForce.value = force.toFloat()
        lblForce.text = libelleForce(force)
        slForce.addOnChangeListener { _, valeur, _ ->
            val f = valeur.roundToInt()
            prefs.forceVoix = f
            lblForce.text = libelleForce(f)
        }

        val lblDebit: TextView = findViewById(R.id.lblDebit)
        val slDebit: Slider = findViewById(R.id.slDebit)
        val dixiemes = (prefs.debit * 10).roundToInt().coerceIn(7, 18)
        slDebit.value = dixiemes.toFloat()
        lblDebit.text = "Vitesse de la voix : ${formatDebit(dixiemes)}"
        slDebit.addOnChangeListener { _, valeur, _ ->
            val d = valeur.roundToInt()
            prefs.debit = d / 10f
            lblDebit.text = "Vitesse de la voix : ${formatDebit(d)}"
        }

        val txtTestVoix: TextView = findViewById(R.id.txtTestVoix)
        findViewById<MaterialButton>(R.id.btnTesterVoix).setOnClickListener {
            // On repart de zéro à chaque test (utile après avoir installé une voix).
            voixTest?.fermer()
            voixTest = null
            txtTestVoix.text = "Recherche d'une voix française sur le téléphone…"
            voixTest = VoixFrancaise(
                this, prefs,
                surErreur = { msg -> txtTestVoix.text = "⚠️ $msg" },
                surPret = { msg ->
                    txtTestVoix.text = "✅ $msg. Écoutez… (montez le volume si vous n'entendez rien)"
                    voixTest?.parler(PHRASE_TEST, forcer = true)
                },
            ).also { it.demarrer() }
        }

        findViewById<MaterialButton>(R.id.btnReglagesVoix).setOnClickListener {
            val essais = listOf(
                // Écran « Installer des données vocales » de Google : choisir Français (France)
                Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).setPackage("com.google.android.tts"),
                Intent("com.android.settings.TTS_SETTINGS"),
                Intent(Settings.ACTION_SETTINGS),
            )
            for (i in essais) {
                try {
                    startActivity(i)
                    break
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun initSonFilm() {
        val grpVideo: RadioGroup = findViewById(R.id.grpVideo)
        val zoneVolumes: View = findViewById(R.id.zoneVolumes)
        grpVideo.check(
            when (prefs.modeVideo) {
                Prefs.VIDEO_NORMAL -> R.id.rbNormal
                Prefs.VIDEO_BAS_PENDANT_VOIX -> R.id.rbBasPendantVoix
                Prefs.VIDEO_TOUJOURS_BAS -> R.id.rbToujoursBas
                else -> R.id.rbDoublageFort
            }
        )
        zoneVolumes.visibility = if (prefs.modeVideo == Prefs.VIDEO_DOUBLAGE_FORT) View.VISIBLE else View.GONE
        grpVideo.setOnCheckedChangeListener { _, id ->
            prefs.modeVideo = when (id) {
                R.id.rbNormal -> Prefs.VIDEO_NORMAL
                R.id.rbBasPendantVoix -> Prefs.VIDEO_BAS_PENDANT_VOIX
                R.id.rbToujoursBas -> Prefs.VIDEO_TOUJOURS_BAS
                else -> Prefs.VIDEO_DOUBLAGE_FORT
            }
            zoneVolumes.visibility = if (prefs.modeVideo == Prefs.VIDEO_DOUBLAGE_FORT) View.VISIBLE else View.GONE
        }

        val lblFilm: TextView = findViewById(R.id.lblVolumeFilm)
        val slFilm: Slider = findViewById(R.id.slVolumeFilm)
        val film = ((prefs.volumeFilm.coerceIn(5, 60) + 2) / 5) * 5
        slFilm.value = film.toFloat()
        lblFilm.text = "Volume du film : $film %"
        slFilm.addOnChangeListener { _, valeur, _ ->
            val v = valeur.roundToInt()
            prefs.volumeFilm = v
            lblFilm.text = "Volume du film : $v %"
        }

        val lblVoix: TextView = findViewById(R.id.lblVolumeVoix)
        val slVoix: Slider = findViewById(R.id.slVolumeVoix)
        val vx = ((prefs.volumeVoix.coerceIn(30, 100) + 2) / 5) * 5
        slVoix.value = vx.toFloat()
        lblVoix.text = "Volume de la voix française : $vx %"
        slVoix.addOnChangeListener { _, valeur, _ ->
            val v = valeur.roundToInt()
            prefs.volumeVoix = v
            lblVoix.text = "Volume de la voix française : $v %"
        }
    }

    private fun initSousTitres() {
        val swAnglais: MaterialSwitch = findViewById(R.id.swAnglais)
        swAnglais.isChecked = prefs.anglais
        swAnglais.setOnCheckedChangeListener { _, coche -> prefs.anglais = coche }

        val lblTaille: TextView = findViewById(R.id.lblTaille)
        val slTaille: Slider = findViewById(R.id.slTaille)
        val taille = prefs.taille.roundToInt().coerceIn(12, 32)
        slTaille.value = taille.toFloat()
        lblTaille.text = "Taille du texte : $taille"
        slTaille.addOnChangeListener { _, valeur, _ ->
            prefs.taille = valeur
            lblTaille.text = "Taille du texte : ${valeur.roundToInt()}"
        }

        val lblLignes: TextView = findViewById(R.id.lblLignes)
        val slLignes: Slider = findViewById(R.id.slLignes)
        val lignes = prefs.lignesMax.coerceIn(1, 4)
        slLignes.value = lignes.toFloat()
        lblLignes.text = libelleLignes(lignes)
        slLignes.addOnChangeListener { _, valeur, _ ->
            val l = valeur.roundToInt()
            prefs.lignesMax = l
            lblLignes.text = libelleLignes(l)
        }

        val lblOpacite: TextView = findViewById(R.id.lblOpacite)
        val slOpacite: Slider = findViewById(R.id.slOpacite)
        val opacite = ((prefs.opacite.coerceIn(0, 95) + 2) / 5) * 5
        slOpacite.value = opacite.toFloat()
        lblOpacite.text = libelleOpacite(opacite)
        slOpacite.addOnChangeListener { _, valeur, _ ->
            val o = valeur.roundToInt()
            prefs.opacite = o
            lblOpacite.text = libelleOpacite(o)
        }
    }

    override fun onDestroy() {
        voixTest?.fermer()
        voixTest = null
        testeurCle?.fermer()
        testeurCle = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // Si la traduction s'est arrêtée brutalement, on remet les volumes habituels.
        if (!TraductionService.enMarche) TraductionService.restaurerVolumes(this, prefs)
        verifierTraduction()
        majEtat()
    }

    /** Langue source de la traduction hors ligne pour la langue du film choisie. */
    private fun sourceHorsLigne(): String {
        val l = Langues.parCode(prefs.langue)
        return if (l.horsLignePossible) l.mlkit ?: TranslateLanguage.ENGLISH else TranslateLanguage.ENGLISH
    }

    /** Modèles Vosk prêts pour la langue choisie ? */
    private fun reconnaissancePrete(): Boolean {
        val l = Langues.parCode(prefs.langue)
        val anglais = VoskModel.estPret(this, "en")
        val propre = !l.horsLignePossible || l.code == "en" || VoskModel.estPret(this, l.code)
        return anglais && propre
    }

    private fun locuteursPrets(): Boolean = VoskModel.estPret(this, VoskModel.LOCUTEURS) || locuteursEchec

    private fun libelleForce(db: Int): String =
        if (db == 0) "Force de la voix : normale" else "Force de la voix : +$db dB"

    private fun libelleLignes(l: Int): String =
        if (l == 1) "Lignes maximum : 1 (le plus discret)" else "Lignes maximum : $l"

    private fun libelleOpacite(o: Int): String =
        if (o == 0) "Fond du bandeau : invisible" else "Fond du bandeau : $o %"

    private fun formatDebit(dixiemes: Int): String =
        String.format(Locale.FRANCE, "%.1f×", dixiemes / 10f)

    private fun aLAudio(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun verifierTraduction() {
        val gestion = RemoteModelManager.getInstance()
        val source = sourceHorsLigne()
        gestion.isModelDownloaded(TranslateRemoteModel.Builder(TranslateLanguage.FRENCH).build())
            .addOnSuccessListener { frOk ->
                if (frOk != true || source == TranslateLanguage.ENGLISH) {
                    traductionPrete = frOk == true
                    majEtat()
                } else {
                    gestion.isModelDownloaded(TranslateRemoteModel.Builder(source).build())
                        .addOnSuccessListener { srcOk ->
                            traductionPrete = srcOk == true
                            majEtat()
                        }
                }
            }
    }

    private fun majEtat() {
        val overlay = Settings.canDrawOverlays(this)
        val audio = aLAudio()
        val vosk = reconnaissancePrete()
        val personnes = locuteursPrets()
        val modelesPrets = vosk && traductionPrete && personnes
        val toutPret = overlay && audio && modelesPrets
        val l = Langues.parCode(prefs.langue)
        val nomReco = if (l.horsLignePossible) l.nom.lowercase() else "anglais (secours)"

        txtPermissions.text =
            "${coche(overlay)}  Sous-titres par-dessus les autres applis\n" +
                "${coche(audio)}  Accès au son de la vidéo"
        txtModeles.text =
            "${coche(vosk)}  Reconnaissance hors ligne : $nomReco\n" +
                "${coche(personnes)}  Reconnaissance des personnes qui parlent (≈ 13 Mo)\n" +
                "${coche(traductionPrete)}  Traduction hors ligne vers le français"
        btnTelecharger.visibility = if (modelesPrets) View.GONE else View.VISIBLE
        // Quand tout est prêt, la carte « Préparation » disparaît pour alléger l'écran.
        cartePreparation.visibility = if (toutPret && !telechargementEnCours) View.GONE else View.VISIBLE
        btnTelecharger.isEnabled = !telechargementEnCours

        if (TraductionService.enMarche) {
            btnDemarrer.text = "Arrêter la traduction"
            btnDemarrer.setIconResource(R.drawable.ic_stop)
            puce("Traduction active", 0xFFF472B6.toInt())
            txtEtat.text = "Ouvrez votre film : les sous-titres et la voix suivent."
        } else {
            btnDemarrer.text = "Démarrer la traduction"
            btnDemarrer.setIconResource(R.drawable.ic_lecture)
            when {
                !toutPret -> puce("Préparation à terminer", 0xFFFBBF24.toInt())
                prefs.enLigne && prefs.cleApi.isNotBlank() -> puce("Prêt · IA en ligne", 0xFF4ADE80.toInt())
                else -> puce("Prêt · hors ligne", 0xFF4ADE80.toInt())
            }
            if (!telechargementEnCours) {
                txtEtat.text = if (toutPret) {
                    "Touchez Démarrer, puis lancez votre film."
                } else {
                    "Touchez Démarrer : l'application vous guide pour les étapes manquantes."
                }
            }
        }
    }

    private fun coche(ok: Boolean) = if (ok) "✅" else "⬜"

    /** Pastille d'état de l'en-tête, avec un point de couleur. */
    private fun puce(texte: String, couleur: Int) {
        val sp = SpannableString("●  $texte")
        sp.setSpan(ForegroundColorSpan(couleur), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        txtPuce.text = sp
    }

    /** Titre de l'en-tête en dégradé aux couleurs du logo. */
    private fun titreEnDegrade() {
        val titre: TextView = findViewById(R.id.txtTitre)
        titre.post {
            titre.paint.shader = LinearGradient(
                0f, 0f, titre.width.toFloat(), 0f,
                intArrayOf(0xFF60A5FA.toInt(), 0xFFA78BFA.toInt(), 0xFFF472B6.toInt(), 0xFFFDBA74.toInt()),
                null, Shader.TileMode.CLAMP,
            )
            titre.invalidate()
        }
    }

    /** Vérifie chaque étape dans l'ordre, puis lance la capture. */
    private fun demarrer() {
        if (!Settings.canDrawOverlays(this)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Sous-titres flottants")
                .setMessage(
                    "Pour afficher la traduction par-dessus le film, autorisez « Vidéo Traducteur » " +
                        "à s'afficher par-dessus les autres applications."
                )
                .setPositiveButton("Autoriser") { _, _ ->
                    lanceurOverlay.launch(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                    )
                }
                .setNegativeButton("Annuler") { _, _ -> demarrerApresPreparation = false }
                .show()
            return
        }

        if (!aLAudio()) {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
            lanceurPermissions.launch(perms.toTypedArray())
            return
        }

        if (!reconnaissancePrete() || !traductionPrete || !locuteursPrets()) {
            telechargerModeles()
            return
        }

        demarrerApresPreparation = false
        if (!prefs.infoCaptureVue) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Dernière étape")
                .setMessage(
                    "Android va demander de « commencer l'enregistrement ou la diffusion ».\n\n" +
                        "Rien n'est enregistré ni envoyé : c'est seulement pour entendre le son de la vidéo.\n\n" +
                        "Choisissez « Tout l'écran » si on vous le demande, puis « Commencer »."
                )
                .setPositiveButton("Compris") { _, _ ->
                    prefs.infoCaptureVue = true
                    lancerCapture()
                }
                .show()
        } else {
            lancerCapture()
        }
    }

    private fun lancerCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        lanceurProjection.launch(intent)
    }

    private fun arreterService() {
        startService(Intent(this, TraductionService::class.java).setAction(TraductionService.ACTION_STOP))
        btnDemarrer.postDelayed({ majEtat() }, 500)
    }

    /** Télécharge les modèles hors ligne qui manquent (une seule fois). */
    private fun telechargerModeles() {
        if (telechargementEnCours) return
        telechargementEnCours = true
        progression.visibility = View.VISIBLE
        progression.isIndeterminate = true
        txtEtat.text = "Téléchargement des modèles… gardez l'application ouverte."
        majEtat()

        val l = Langues.parCode(prefs.langue)
        var voskFini = false
        var tradFini = false
        var erreur: String? = null

        fun verifierFin() {
            if (!voskFini || !tradFini) return
            telechargementEnCours = false
            progression.visibility = View.GONE
            verifierTraduction()
            majEtat()
            val e = erreur
            if (e != null) {
                demarrerApresPreparation = false
                MaterialAlertDialogBuilder(this)
                    .setTitle("Téléchargement interrompu")
                    .setMessage("$e\n\nVérifiez la connexion internet puis réessayez.")
                    .setPositiveButton("OK", null)
                    .show()
            } else if (demarrerApresPreparation) {
                demarrer()
            }
        }

        // Traduction hors ligne (ML Kit) : langue du film → français
        val tr = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(sourceHorsLigne())
                .setTargetLanguage(TranslateLanguage.FRENCH)
                .build()
        )
        tr.downloadModelIfNeeded().addOnCompleteListener { tache ->
            if (tache.isSuccessful) {
                traductionPrete = true
            } else {
                erreur = (erreur?.let { "$it\n" } ?: "") +
                    "Traduction : ${tache.exception?.message ?: "erreur inconnue"}"
            }
            tr.close()
            tradFini = true
            verifierFin()
        }

        // Reconnaissance (Vosk) : anglais (secours), langue du film, personnes qui parlent
        val appCtx = applicationContext
        Thread {
            var echec: String? = null
            fun etape(nom: String, action: ((Int) -> Unit) -> Unit) {
                action { p ->
                    runOnUiThread {
                        if (p < 0) {
                            progression.isIndeterminate = true
                            txtEtat.text = "Installation : $nom…"
                        } else {
                            progression.isIndeterminate = false
                            progression.setProgressCompat(p, true)
                            txtEtat.text = "Téléchargement : $nom ($p %)"
                        }
                    }
                }
            }
            try {
                if (!VoskModel.estPret(appCtx, "en")) {
                    etape("reconnaissance anglaise") { VoskModel.telecharger(appCtx, Langues.anglais, it) }
                }
                if (l.horsLignePossible && l.code != "en" && !VoskModel.estPret(appCtx, l.code)) {
                    etape("reconnaissance ${l.nom.lowercase()}") { VoskModel.telecharger(appCtx, l, it) }
                }
            } catch (e: Exception) {
                echec = "Reconnaissance : ${e.message ?: e.javaClass.simpleName}"
            }
            var locEchec = false
            if (echec == null && !VoskModel.estPret(appCtx, VoskModel.LOCUTEURS)) {
                try {
                    etape("reconnaissance des personnes") { VoskModel.telechargerLocuteurs(appCtx, it) }
                } catch (e: Exception) {
                    // Pas bloquant : la traduction marche aussi sans.
                    locEchec = true
                }
            }
            runOnUiThread {
                if (locEchec) locuteursEchec = true
                echec?.let { erreur = (erreur?.let { a -> "$a\n" } ?: "") + it }
                voskFini = true
                verifierFin()
            }
        }.start()
    }
}
