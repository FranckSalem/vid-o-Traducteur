package com.francksalem.videotraducteur

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.ActivityOptions
import android.content.Intent
import android.graphics.LinearGradient
import android.graphics.Shader
import android.os.Bundle
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Animation d'ouverture (≈ 2,4 s) :
 * 1. la caméra arrive de la gauche et la bulle de la droite, elles s'assemblent ;
 * 2. un halo lumineux s'allume, les lettres « A ↔ 文 » apparaissent ;
 * 3. un reflet brillant traverse le logo ;
 * 4. le nom et le slogan apparaissent, puis l'application s'ouvre en fondu.
 * Un appui sur l'écran passe l'animation.
 */
class EcranOuverture : AppCompatActivity() {

    private var partie = false
    private var animation: AnimatorSet? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ouverture)

        val dp = resources.displayMetrics.density
        val camera: View = findViewById(R.id.imgCamera)
        val bulle: View = findViewById(R.id.imgBulle)
        val lettres: View = findViewById(R.id.imgLettres)
        val reflet: RefletLogo = findViewById(R.id.reflet)
        val halo: View = findViewById(R.id.halo)
        val nom: TextView = findViewById(R.id.txtNom)
        val ligne: View = findViewById(R.id.ligne)
        val slogan: View = findViewById(R.id.txtSlogan)

        // Nom en dégradé aux couleurs du logo
        nom.post {
            nom.paint.shader = LinearGradient(
                0f, 0f, nom.width.toFloat(), 0f,
                intArrayOf(0xFF60A5FA.toInt(), 0xFFA78BFA.toInt(), 0xFFF472B6.toInt(), 0xFFFDBA74.toInt()),
                null, Shader.TileMode.CLAMP,
            )
            nom.invalidate()
        }

        val douce = PathInterpolator(0.2f, 0f, 0f, 1f)

        // 1. Assemblage
        camera.translationX = -160 * dp
        camera.rotation = -10f
        camera.scaleX = 0.8f
        camera.scaleY = 0.8f
        bulle.translationX = 160 * dp
        bulle.rotation = 10f
        bulle.scaleX = 0.8f
        bulle.scaleY = 0.8f
        val arriveeCamera = ObjectAnimator.ofPropertyValuesHolder(
            camera,
            PropertyValuesHolder.ofFloat(View.TRANSLATION_X, 0f),
            PropertyValuesHolder.ofFloat(View.ROTATION, 0f),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f),
        ).setDuration(750)
        arriveeCamera.interpolator = douce
        val arriveeBulle = ObjectAnimator.ofPropertyValuesHolder(
            bulle,
            PropertyValuesHolder.ofFloat(View.TRANSLATION_X, 0f),
            PropertyValuesHolder.ofFloat(View.ROTATION, 0f),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f),
        ).setDuration(750)
        arriveeBulle.interpolator = douce

        // Petit « choc » quand les deux moitiés se rejoignent
        val scene: View = findViewById(R.id.scene)
        val choc = ObjectAnimator.ofPropertyValuesHolder(
            scene,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.06f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.06f, 1f),
        ).setDuration(380)
        choc.startDelay = 680

        // 2. Halo + lettres
        halo.scaleX = 0.5f
        halo.scaleY = 0.5f
        val allumageHalo = ObjectAnimator.ofPropertyValuesHolder(
            halo,
            PropertyValuesHolder.ofFloat(View.ALPHA, 0f, 1f, 0.75f),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.5f, 1.15f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.5f, 1.15f, 1f),
        ).setDuration(900)
        allumageHalo.startDelay = 600
        allumageHalo.interpolator = DecelerateInterpolator()

        lettres.scaleX = 0.2f
        lettres.scaleY = 0.2f
        lettres.rotation = -25f
        val popLettres = ObjectAnimator.ofPropertyValuesHolder(
            lettres,
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f),
            PropertyValuesHolder.ofFloat(View.ROTATION, 0f),
        ).setDuration(520)
        popLettres.startDelay = 720
        popLettres.interpolator = OvershootInterpolator(2.2f)

        // 3. Reflet
        val balayage = ObjectAnimator.ofFloat(reflet, "progression", 0f, 1f).setDuration(750)
        balayage.startDelay = 1150
        balayage.interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)

        // 4. Nom, ligne, slogan
        nom.translationY = 26 * dp
        val montreNom = ObjectAnimator.ofPropertyValuesHolder(
            nom,
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f),
            PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, 0f),
        ).setDuration(600)
        montreNom.startDelay = 1050
        montreNom.interpolator = douce
        val traceLigne = ObjectAnimator.ofFloat(ligne, View.SCALE_X, 0f, 1f).setDuration(650)
        traceLigne.startDelay = 1300
        traceLigne.interpolator = douce
        slogan.translationY = 14 * dp
        val montreSlogan = ObjectAnimator.ofPropertyValuesHolder(
            slogan,
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f),
            PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, 0f),
        ).setDuration(550)
        montreSlogan.startDelay = 1450
        montreSlogan.interpolator = douce

        animation = AnimatorSet().apply {
            playTogether(
                arriveeCamera, arriveeBulle, choc, allumageHalo, popLettres,
                balayage, montreNom, traceLigne, montreSlogan,
            )
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) {
                    findViewById<View>(R.id.racine).postDelayed({ ouvrirApplication() }, 450)
                }
            })
            start()
        }

        findViewById<View>(R.id.racine).setOnClickListener { ouvrirApplication() }
    }

    private fun ouvrirApplication() {
        if (partie || isFinishing) return
        partie = true
        val options = ActivityOptions.makeCustomAnimation(this, android.R.anim.fade_in, android.R.anim.fade_out)
        startActivity(Intent(this, MainActivity::class.java), options.toBundle())
        finish()
    }

    override fun onDestroy() {
        animation?.removeAllListeners()
        animation?.cancel()
        super.onDestroy()
    }
}
