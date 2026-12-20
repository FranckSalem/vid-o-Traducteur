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
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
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
    }

    private lateinit var prefs: Prefs
    private lateinit var btnDemarrer: MaterialButton
    private lateinit var txtEtat: TextView
    private lateinit var txtPermissions: TextView
    private lateinit var txtModeles: TextView
    private lateinit var progression: LinearProgressIndicator
    private lateinit var btnTelecharger: MaterialButton

    private var voixTest: VoixFrancaise? = null
    private var traductionPrete = false
    private var telechargementEnCours = false
    private var demarrerApresPreparation = false

    private val lanceurProjection =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val data = r.data
            if (r.resultCode == RESULT_OK && data != null) {
                val i = Intent(this, TraductionService::class.java)
                    .setAction(TraductionService.ACTION_START)
                    .putExtra(TraductionService.EXTRA_CODE, r.resultCode)
                    .putExtra(TraductionService.EXTRA_DATA, data)
                ContextCompat.startForegroundService(this, i)
                Toast.makeText(this, "C'est parti ! Ouvrez votre vidéo en anglais.", Toast.LENGTH_LONG).show()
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        btnDemarrer = findViewById(R.id.btnDemarrer)
        txtEtat = findViewById(R.id.txtEtat)
        txtPermissions = findViewById(R.id.txtPermissions)
        txtModeles = findViewById(R.id.txtModeles)
        progression = findViewById(R.id.progression)
        btnTelecharger = findViewById(R.id.btnTelecharger)

        btnDemarrer.setOnClickListener {
            if (TraductionService.enMarche) {
                arreterService()
            } else {
                demarrerApresPreparation = true
                demarrer()
            }
        }
        btnTelecharger.setOnClickListener { telechargerModeles() }

        val swVoix: MaterialSwitch = findViewById(R.id.swVoix)
        swVoix.isChecked = prefs.voix
        swVoix.setOnCheckedChangeListener { _, coche -> prefs.voix = coche }

        val swAnglais: MaterialSwitch = findViewById(R.id.swAnglais)
        swAnglais.isChecked = prefs.anglais
        swAnglais.setOnCheckedChangeListener { _, coche -> prefs.anglais = coche }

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

        val lblTaille: TextView = findViewById(R.id.lblTaille)
        val slTaille: Slider = findViewById(R.id.slTaille)
        val taille = prefs.taille.roundToInt().coerceIn(14, 36)
        slTaille.value = taille.toFloat()
        lblTaille.text = "Taille du texte : $taille"
        slTaille.addOnChangeListener { _, valeur, _ ->
            prefs.taille = valeur
            lblTaille.text = "Taille du texte : ${valeur.roundToInt()}"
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

    override fun onDestroy() {
        voixTest?.fermer()
        voixTest = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        verifierTraduction()
        majEtat()
    }

    private fun libelleForce(db: Int): String =
        if (db == 0) "Force de la voix française : normale" else "Force de la voix française : +$db dB"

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
        txtPermissions.text =
            "${coche(overlay)} Fenêtre flottante par-dessus les autres applis\n" +
                "${coche(audio)} Accès au son de la vidéo"
        txtModeles.text =
            "${coche(vosk)} Reconnaissance de l'anglais (≈ 40 Mo)\n" +
                "${coche(traductionPrete)} Traduction anglais → français (≈ 30 Mo)"
        btnTelecharger.visibility = if (vosk && traductionPrete) View.GONE else View.VISIBLE
        btnTelecharger.isEnabled = !telechargementEnCours

        if (TraductionService.enMarche) {
            btnDemarrer.text = "■  Arrêter la traduction"
            txtEtat.text = "La traduction est active : ouvrez votre vidéo en anglais."
        } else {
            btnDemarrer.text = "▶  Démarrer la traduction"
            if (!telechargementEnCours) {
                txtEtat.text = if (overlay && audio && vosk && traductionPrete) {
                    "Tout est prêt."
                } else {
                    "Appuyez sur Démarrer : l'application vous guide pour les étapes manquantes."
                }
            }
        }
    }

    private fun coche(ok: Boolean) = if (ok) "✅" else "⬜"

    /** Vérifie chaque étape dans l'ordre, puis lance la capture. */
    private fun demarrer() {
        if (!Settings.canDrawOverlays(this)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Fenêtre flottante")
                .setMessage(
                    "Pour afficher la traduction par-dessus la vidéo, autorisez « Vidéo Traducteur » " +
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

    /** Télécharge les deux modèles (une seule fois). */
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

        // Traduction (ML Kit)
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

        // Reconnaissance de l'anglais (Vosk)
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
