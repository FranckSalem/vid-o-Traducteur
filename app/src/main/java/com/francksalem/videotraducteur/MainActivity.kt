package com.francksalem.videotraducteur

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.View
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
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
    }

    private fun initTraduction() {
        val grp: MaterialButtonToggleGroup = findViewById(R.id.grpTraduction)
        val zone: View = findViewById(R.id.zoneEnLigne)
        val explication: TextView = findViewById(R.id.txtExplicationTraduction)
        val edtCle: TextInputEditText = findViewById(R.id.edtCle)
        val txtTestCle: TextView = findViewById(R.id.txtTestCle)

        fun afficherMode(enLigne: Boolean) {
            zone.visibility = if (enLigne) View.VISIBLE else View.GONE
            explication.text = if (enLigne) {
                "L'IA Gemini traduit chaque réplique en tenant compte des répliques précédentes : " +
                    "le sens et le ton sont gardés, et les mots mal entendus sont corrigés. " +
                    "Il faut internet et une clé gratuite (une seule fois). Sans internet, " +
                    "l'application repasse seule en hors ligne."
            } else {
                "Traduction sur le téléphone, sans internet. Rapide, mais plus « mot à mot »."
            }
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
                runOnUiThread {
                    txtTestCle.text = if (r.etat == TraducteurEnLigne.Etat.OK) {
                        "✅ Ça marche ! Exemple : « ${r.texte} »"
                    } else {
                        "⚠️ " + TraducteurEnLigne.messageEtat(r)
                    }
                }
            }
        }
    }

    private fun initVoix() {
        val swVoix: MaterialSwitch = findViewById(R.id.swVoix)
        swVoix.isChecked = prefs.voix
        swVoix.setOnCheckedChangeListener { _, coche -> prefs.voix = coche }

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
        grpVideo.check(
            when (prefs.modeVideo) {
                Prefs.VIDEO_NORMAL -> R.id.rbNormal
                Prefs.VIDEO_BAS_PENDANT_VOIX -> R.id.rbBasPendantVoix
                else -> R.id.rbToujoursBas
            }
        )
        grpVideo.setOnCheckedChangeListener { _, id ->
            prefs.modeVideo = when (id) {
                R.id.rbNormal -> Prefs.VIDEO_NORMAL
                R.id.rbBasPendantVoix -> Prefs.VIDEO_BAS_PENDANT_VOIX
                else -> Prefs.VIDEO_TOUJOURS_BAS
            }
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
        verifierTraduction()
        majEtat()
    }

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
        RemoteModelManager.getInstance()
            .isModelDownloaded(TranslateRemoteModel.Builder(TranslateLanguage.FRENCH).build())
            .addOnSuccessListener { ok ->
                traductionPrete = ok == true
                majEtat()
            }
    }

    private fun majEtat() {
        val overlay = Settings.canDrawOverlays(this)
        val audio = aLAudio()
        val vosk = VoskModel.estPret(this)
        val toutPret = overlay && audio && vosk && traductionPrete

        txtPermissions.text =
            "${coche(overlay)}  Sous-titres par-dessus les autres applis\n" +
                "${coche(audio)}  Accès au son de la vidéo"
        txtModeles.text =
            "${coche(vosk)}  Reconnaissance de l'anglais (≈ 40 Mo)\n" +
                "${coche(traductionPrete)}  Traduction hors ligne (≈ 30 Mo)"
        btnTelecharger.visibility = if (vosk && traductionPrete) View.GONE else View.VISIBLE
        // Quand tout est prêt, la carte « Préparation » disparaît pour alléger l'écran.
        cartePreparation.visibility = if (toutPret && !telechargementEnCours) View.GONE else View.VISIBLE
        btnTelecharger.isEnabled = !telechargementEnCours

        if (TraductionService.enMarche) {
            btnDemarrer.text = "Arrêter la traduction"
            btnDemarrer.setIconResource(R.drawable.ic_stop)
            txtPuce.text = "● Traduction active"
            txtEtat.text = "Ouvrez votre film : les sous-titres et la voix suivent."
        } else {
            btnDemarrer.text = "Démarrer la traduction"
            btnDemarrer.setIconResource(R.drawable.ic_lecture)
            txtPuce.text = when {
                !toutPret -> "● Préparation à terminer"
                prefs.enLigne && prefs.cleApi.isNotBlank() -> "● Prêt · IA en ligne"
                else -> "● Prêt · hors ligne"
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

        if (!VoskModel.estPret(this) || !traductionPrete) {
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

    /** Télécharge les deux modèles hors ligne (une seule fois). */
    private fun telechargerModeles() {
        if (telechargementEnCours) return
        telechargementEnCours = true
        progression.visibility = View.VISIBLE
        progression.isIndeterminate = true
        txtEtat.text = "Téléchargement des modèles… gardez l'application ouverte."
        majEtat()

        var voskFini = VoskModel.estPret(this)
        var tradFini = false
        var erreur: String? = null

        fun verifierFin() {
            if (!voskFini || !tradFini) return
            telechargementEnCours = false
            progression.visibility = View.GONE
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

        val tr = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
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

        if (!voskFini) {
            val appCtx = applicationContext
            Thread {
                var echec: String? = null
                try {
                    VoskModel.telecharger(appCtx) { p ->
                        runOnUiThread {
                            if (p < 0) {
                                progression.isIndeterminate = true
                                txtEtat.text = "Installation du modèle anglais…"
                            } else {
                                progression.isIndeterminate = false
                                progression.setProgressCompat(p, true)
                                txtEtat.text = "Téléchargement du modèle anglais : $p %"
                            }
                        }
                    }
                } catch (e: Exception) {
                    echec = "Modèle anglais : ${e.message ?: e.javaClass.simpleName}"
                }
                runOnUiThread {
                    echec?.let { erreur = (erreur?.let { a -> "$a\n" } ?: "") + it }
                    voskFini = true
                    verifierFin()
                }
            }.start()
        }
    }
}
