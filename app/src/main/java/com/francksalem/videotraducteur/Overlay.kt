package com.francksalem.videotraducteur

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import kotlin.math.abs

/**
 * Sous-titres flottants par-dessus la vidéo.
 *
 * - Bandeau compact : seulement la phrase en cours (1 à 4 lignes, réglable), fond transparent.
 * - Toucher le bandeau = afficher les boutons (cachés à nouveau après 4 s).
 * - Glisser le bandeau = le monter ou le descendre.
 * - Bouton « réduire » = petite bulle déplaçable ; toucher la bulle = rouvrir.
 */
class Overlay(
    private val ctx: Context,
    private val prefs: Prefs,
    private val onFermer: () -> Unit,
    private val onVoix: () -> Unit,
) {
    private val wm: WindowManager = ctx.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val inflater = LayoutInflater.from(ContextThemeWrapper(ctx, R.style.Theme_VideoTraducteur))

    @SuppressLint("InflateParams")
    private val vue: View = inflater.inflate(R.layout.overlay, null)

    @SuppressLint("InflateParams")
    private val bulle: View = inflater.inflate(R.layout.bulle, null)

    private val carte: View = vue.findViewById(R.id.carte)
    private val barre: View = vue.findViewById(R.id.barre)
    private val txtPastille: TextView = vue.findViewById(R.id.txtPastille)
    private val txtFr: TextView = vue.findViewById(R.id.txtFr)
    private val txtEn: TextView = vue.findViewById(R.id.txtEn)
    private val txtStatut: TextView = vue.findViewById(R.id.txtStatut)
    private val txtAlerteVoix: TextView = vue.findViewById(R.id.txtAlerteVoix)
    private val btnVoix: ImageView = vue.findViewById(R.id.btnVoix)
    private val btnReduire: ImageView = vue.findViewById(R.id.btnReduire)
    private val btnFermer: ImageView = vue.findViewById(R.id.btnFermer)

    private val ecran = ctx.resources.displayMetrics

    private val paramsBandeau = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        val enregistre = prefs.positionY
        y = if (enregistre >= 0) enregistre else (ecran.heightPixels * 0.62f).toInt()
    }

    private val paramsBulle = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = if (prefs.bulleX >= 0) prefs.bulleX else ecran.widthPixels - dp(76)
        y = if (prefs.bulleY >= 0) prefs.bulleY else (ecran.heightPixels * 0.3f).toInt()
    }

    private var affichee: View? = null
    private val cacherBarre = Runnable { barre.visibility = View.GONE }

    private var texteActuel = ""
    private var provisoireActuel = false
    private var finActuelle = false
    private var couleurActuelle = 0xFFFFFFFF.toInt()

    fun afficher() {
        btnFermer.setOnClickListener { onFermer() }
        btnVoix.setOnClickListener {
            onVoix()
            montrerBarre()
        }
        btnReduire.setOnClickListener { reduire() }
        carte.setOnTouchListener(DeplaceurBandeau())
        bulle.findViewById<View>(R.id.rond).setOnTouchListener(DeplaceurBulle())
        majBoutonVoix()
        appliquerReglages()
        montrer(vue, paramsBandeau)
        montrerBarre()
    }

    fun retirer() {
        main.removeCallbacks(cacherBarre)
        retirerVue()
    }

    private fun montrer(v: View, p: WindowManager.LayoutParams) {
        retirerVue()
        wm.addView(v, p)
        affichee = v
    }

    private fun retirerVue() {
        val v = affichee ?: return
        try {
            wm.removeView(v)
        } catch (_: Exception) {
        }
        affichee = null
    }

    private fun reduire() {
        main.removeCallbacks(cacherBarre)
        montrer(bulle, paramsBulle)
    }

    private fun agrandir() {
        montrer(vue, paramsBandeau)
        montrerBarre()
    }

    private fun montrerBarre() {
        barre.visibility = View.VISIBLE
        main.removeCallbacks(cacherBarre)
        main.postDelayed(cacherBarre, 4_000)
    }

    // -------------------------------------------------------------------------------------
    // Contenu
    // -------------------------------------------------------------------------------------

    /** Message d'état (chargement, aucun son…) ; null pour le cacher. */
    fun statut(texte: String?) {
        txtStatut.text = texte ?: ""
        txtStatut.visibility = if (texte.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    /** Problème de voix, affiché en permanence (null pour le cacher). */
    fun alerteVoix(texte: String?) {
        txtAlerteVoix.text = texte ?: ""
        txtAlerteVoix.visibility = if (texte.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    /** Indique le mode de traduction utilisé (visible avec les boutons). */
    fun pastille(texte: String, couleur: Int) {
        txtPastille.text = "● $texte"
        txtPastille.setTextColor(couleur)
    }

    fun anglais(texte: String) {
        txtEn.text = texte
    }

    /** Texte d'origine qui défile (interprète en direct) : on montre la fin. */
    fun origineFin(texte: String) {
        val largeur = ecran.widthPixels - dp(52)
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, (prefs.taille * 0.62f).coerceAtLeast(11f), ecran)
        val max = (largeur / (px * 0.55f)).toInt().coerceAtLeast(10)
        txtEn.text = if (texte.length <= max) texte else "…" + texte.takeLast(max - 1).trimStart()
    }

    /**
     * Affiche la phrase en cours ; [provisoire] = en cours d'écoute (jaune) ;
     * [couleur] = couleur de la personne qui parle (conversation).
     */
    fun sousTitre(texte: String, provisoire: Boolean, couleur: Int = 0xFFFFFFFF.toInt(), fin: Boolean = false) {
        texteActuel = texte
        provisoireActuel = provisoire
        couleurActuelle = couleur
        finActuelle = fin
        txtFr.setTextColor(if (provisoire) 0xFFFFE082.toInt() else couleur)
        // Phrase en cours trop longue : on montre la fin (les derniers mots entendus).
        txtFr.text = if (provisoire || fin) finVisible(texte) else texte
        if (texte.isNotBlank()) statut(null)
    }

    private fun finVisible(texte: String): String {
        val largeur = ecran.widthPixels - dp(52)
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, prefs.taille, ecran)
        val parLigne = (largeur / (px * 0.55f)).toInt().coerceAtLeast(10)
        val max = parLigne * prefs.lignesMax.coerceIn(1, 4)
        if (texte.length <= max) return texte
        val coupe = texte.takeLast(max - 1)
        val espace = coupe.indexOf(' ')
        return "…" + if (espace in 0..15) coupe.substring(espace + 1) else coupe
    }

    fun appliquerReglages() {
        txtFr.setTextSize(TypedValue.COMPLEX_UNIT_SP, prefs.taille)
        txtEn.setTextSize(TypedValue.COMPLEX_UNIT_SP, (prefs.taille * 0.62f).coerceAtLeast(11f))
        txtFr.maxLines = prefs.lignesMax.coerceIn(1, 4)
        txtEn.visibility = if (prefs.anglais) View.VISIBLE else View.GONE
        carte.background.mutate().alpha = (prefs.opacite.coerceIn(0, 95) * 255 / 100)
        if (texteActuel.isNotEmpty()) sousTitre(texteActuel, provisoireActuel, couleurActuelle, finActuelle)
    }

    fun majBoutonVoix() {
        btnVoix.setImageResource(if (prefs.voix) R.drawable.ic_volume_on else R.drawable.ic_volume_off)
    }

    private fun dp(v: Int): Int = (v * ecran.density).toInt()

    // -------------------------------------------------------------------------------------
    // Déplacements
    // -------------------------------------------------------------------------------------

    private inner class DeplaceurBandeau : View.OnTouchListener {
        private var yDepart = 0
        private var toucheY = 0f
        private var bouge = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    yDepart = paramsBandeau.y
                    toucheY = e.rawY
                    bouge = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - toucheY
                    if (abs(dy) > dp(8)) bouge = true
                    if (bouge) {
                        paramsBandeau.y = (yDepart + dy).toInt().coerceIn(0, ecran.heightPixels - dp(60))
                        if (affichee === vue) wm.updateViewLayout(vue, paramsBandeau)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (bouge) {
                        prefs.positionY = paramsBandeau.y
                    } else if (barre.visibility == View.VISIBLE) {
                        main.removeCallbacks(cacherBarre)
                        barre.visibility = View.GONE
                    } else {
                        montrerBarre()
                    }
                }
            }
            return true
        }
    }

    private inner class DeplaceurBulle : View.OnTouchListener {
        private var xDepart = 0
        private var yDepart = 0
        private var toucheX = 0f
        private var toucheY = 0f
        private var bouge = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    xDepart = paramsBulle.x
                    yDepart = paramsBulle.y
                    toucheX = e.rawX
                    toucheY = e.rawY
                    bouge = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - toucheX
                    val dy = e.rawY - toucheY
                    if (abs(dx) > dp(8) || abs(dy) > dp(8)) bouge = true
                    if (bouge) {
                        paramsBulle.x = (xDepart + dx).toInt().coerceIn(0, ecran.widthPixels - dp(62))
                        paramsBulle.y = (yDepart + dy).toInt().coerceIn(0, ecran.heightPixels - dp(62))
                        if (affichee === bulle) wm.updateViewLayout(bulle, paramsBulle)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (bouge) {
                        prefs.bulleX = paramsBulle.x
                        prefs.bulleY = paramsBulle.y
                    } else {
                        agrandir()
                    }
                }
            }
            return true
        }
    }
}
