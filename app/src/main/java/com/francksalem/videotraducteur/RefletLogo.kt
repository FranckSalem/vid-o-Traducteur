package com.francksalem.videotraducteur

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Reflet brillant qui traverse le logo en diagonale.
 * Il est découpé selon la forme exacte du logo : il ne brille que sur le logo, pas autour.
 */
class RefletLogo @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val logo: Bitmap? = try {
        BitmapFactory.decodeResource(resources, R.drawable.logo_complet)
    } catch (_: Exception) {
        null
    }
    private val peintureReflet = Paint(Paint.ANTI_ALIAS_FLAG)
    private val peintureMasque = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val cadre = RectF()
    private val matrice = Matrix()
    private var degrade: LinearGradient? = null

    /** 0 = reflet à gauche, hors du logo ; 1 = reflet sorti à droite. */
    var progression: Float = -1f
        set(v) {
            field = v
            invalidate()
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val bande = w * 0.28f
        degrade = LinearGradient(
            0f, 0f, bande, 0f,
            intArrayOf(0x00FFFFFF, 0xB3FFFFFF.toInt(), 0x00FFFFFF),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
        peintureReflet.shader = degrade
    }

    override fun onDraw(canvas: Canvas) {
        val bmp = logo ?: return
        if (progression < 0f || progression > 1f) return
        val w = width.toFloat()
        val h = height.toFloat()
        // Le logo est dessiné « centré, sans déformation » comme dans les ImageView.
        val echelle = minOf(w / bmp.width, h / bmp.height)
        val lw = bmp.width * echelle
        val lh = bmp.height * echelle
        cadre.set((w - lw) / 2, (h - lh) / 2, (w + lw) / 2, (h + lh) / 2)

        val couche = canvas.saveLayer(0f, 0f, w, h, null)
        val bande = w * 0.28f
        val x = -bande + (w + 2 * bande) * progression
        matrice.reset()
        matrice.postTranslate(x, 0f)
        matrice.postSkew(-0.35f, 0f, x, h / 2)
        degrade?.setLocalMatrix(matrice)
        canvas.drawRect(0f, 0f, w, h, peintureReflet)
        canvas.drawBitmap(bmp, null, cadre, peintureMasque)
        canvas.restoreToCount(couche)
    }
}
