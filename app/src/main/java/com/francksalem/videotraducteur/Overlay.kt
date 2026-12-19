package com.francksalem.videotraducteur

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * Fenêtre flottante (bandeau de sous-titres) affichée par-dessus la vidéo.
 * On la déplace en la faisant glisser vers le haut ou le bas.
 */
class Overlay(
    private val ctx: Context,
    private val prefs: Prefs,
    private val onFermer: () -> Unit,
    private val onVoix: () -> Unit,
) {
    private val wm: WindowManager = ctx.getSystemService(WindowManager::class.java)

    @SuppressLint("InflateParams")
    private val vue: View = LayoutInflater.from(ContextThemeWrapper(ctx, R.style.Theme_VideoTraducteur))
        .inflate(R.layout.overlay, null)

    private val carte: View = vue.findViewById(R.id.carte)
    private val txtFr: TextView = vue.findViewById(R.id.txtFr)
    private val txtEn: TextView = vue.findViewById(R.id.txtEn)
    private val txtStatut: TextView = vue.findViewById(R.id.txtStatut)
    private val txtAlerteVoix: TextView = vue.findViewById(R.id.txtAlerteVoix)
    private val btnVoix: TextView = vue.findViewById(R.id.btnVoix)
    private val btnFermer: TextView = vue.findViewById(R.id.btnFermer)

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        val enregistre = prefs.positionY
        y = if (enregistre >= 0) enregistre else (ctx.resources.displayMetrics.heightPixels * 0.55f).toInt()
    }

    private var ajoutee = false

    fun afficher() {
        btnFermer.setOnClickListener { onFermer() }
        btnVoix.setOnClickListener { onVoix() }
        majBoutonVoix()
        appliquerTaille()
        appliquerAnglais()
        carte.setOnTouchListener(Deplaceur())
        wm.addView(vue, params)
        ajoutee = true
    }

    fun retirer() {
        if (!ajoutee) return
        try {
            wm.removeView(vue)
        } catch (_: Exception) {
        }
        ajoutee = false
    }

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

    fun anglais(texte: String) {
        txtEn.text = if (texte.length > 140) "…" + texte.takeLast(140) else texte
    }

    /** Affiche les dernières phrases traduites + la phrase en cours (en ambre). */
    fun francais(finales: List<String>, enCours: String) {
        val sb = SpannableStringBuilder()
        val aMontrer = if (enCours.isNotBlank()) finales.takeLast(1) else finales.takeLast(2)
        aMontrer.forEachIndexed { i, phrase ->
            if (sb.isNotEmpty()) sb.append("\n")
            val debut = sb.length
            sb.append(phrase)
            val ancienne = i < aMontrer.size - 1 || enCours.isNotBlank()
            val couleur = if (ancienne) 0xB3FFFFFF.toInt() else Color.WHITE
            sb.setSpan(ForegroundColorSpan(couleur), debut, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (enCours.isNotBlank()) {
            if (sb.isNotEmpty()) sb.append("\n")
            val debut = sb.length
            sb.append(enCours)
            sb.setSpan(ForegroundColorSpan(0xFFFFE082.toInt()), debut, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        txtFr.text = sb
        if (sb.isNotEmpty()) statut(null)
    }

    fun appliquerTaille() {
        txtFr.textSize = prefs.taille
        txtEn.textSize = prefs.taille * 0.65f
    }

    fun appliquerAnglais() {
        txtEn.visibility = if (prefs.anglais) View.VISIBLE else View.GONE
    }

    fun majBoutonVoix() {
        btnVoix.text = if (prefs.voix) "🔊" else "🔇"
    }

    private inner class Deplaceur : View.OnTouchListener {
        private var yDepart = 0
        private var toucheY = 0f

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    yDepart = params.y
                    toucheY = e.rawY
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.y = (yDepart + (e.rawY - toucheY)).toInt().coerceAtLeast(0)
                    if (ajoutee) wm.updateViewLayout(vue, params)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    prefs.positionY = params.y
                    return true
                }
            }
            return false
        }
    }
}
