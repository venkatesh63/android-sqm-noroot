package com.venkatesh.androidsqm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.ceil
import kotlin.math.max

class ThroughputGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val capacity = 120 // 30 seconds at 250ms tick
    private val dlHistory = DoubleArray(capacity)
    private val ulHistory = DoubleArray(capacity)
    private var writeIndex = 0

    private val bgPaint = Paint().apply { color = Color.parseColor("#131C2E") }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2D3A4E")
        strokeWidth = 2f
    }
    private val dlLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#10B981")
        strokeWidth = 5f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val ulLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        strokeWidth = 5f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dlFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ulFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 28f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val path = Path()

    fun pushSample(dlMbps: Double, ulMbps: Double) {
        dlHistory[writeIndex] = dlMbps
        ulHistory[writeIndex] = ulMbps
        writeIndex = (writeIndex + 1) % capacity
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRoundRect(0f, 0f, w, h, 24f, 24f, bgPaint)

        val padLeft = 105f
        val padRight = 24f
        val padTop = 58f
        val padBottom = 22f
        val plotW = max(1f, w - padLeft - padRight)
        val plotH = max(1f, h - padTop - padBottom)

        var maxVal = 10.0
        for (i in 0 until capacity) {
            if (dlHistory[i] > maxVal) maxVal = dlHistory[i]
            if (ulHistory[i] > maxVal) maxVal = ulHistory[i]
        }
        val scaleMax = ceil(maxVal / 10.0) * 10.0

        for (i in 0..3) {
            val y = padTop + (plotH * i / 3f)
            canvas.drawLine(padLeft, y, w - padRight, y, gridPaint)
            val labelVal = scaleMax * (3 - i) / 3.0
            canvas.drawText("${labelVal.toInt()}M", 18f, y + 9f, textPaint)
        }

        // Legend
        dotPaint.color = Color.parseColor("#10B981")
        canvas.drawCircle(padLeft + 8f, 30f, 9f, dotPaint)
        canvas.drawText("Download", padLeft + 26f, 39f, textPaint)

        dotPaint.color = Color.parseColor("#38BDF8")
        canvas.drawCircle(padLeft + 185f, 30f, 9f, dotPaint)
        canvas.drawText("Upload", padLeft + 203f, 39f, textPaint)

        canvas.drawText("30s Window", w - 180f, 39f, textPaint)

        dlFillPaint.shader = LinearGradient(
            0f, padTop, 0f, padTop + plotH,
            Color.argb(65, 16, 185, 129),
            Color.argb(0, 16, 185, 129),
            Shader.TileMode.CLAMP
        )
        ulFillPaint.shader = LinearGradient(
            0f, padTop, 0f, padTop + plotH,
            Color.argb(55, 56, 189, 248),
            Color.argb(0, 56, 189, 248),
            Shader.TileMode.CLAMP
        )

        drawSeries(canvas, dlHistory, dlLinePaint, dlFillPaint, scaleMax, padLeft, padTop, plotW, plotH)
        drawSeries(canvas, ulHistory, ulLinePaint, ulFillPaint, scaleMax, padLeft, padTop, plotW, plotH)
    }

    private fun drawSeries(
        canvas: Canvas,
        data: DoubleArray,
        linePaint: Paint,
        fillPaint: Paint,
        scaleMax: Double,
        padLeft: Float,
        padTop: Float,
        plotW: Float,
        plotH: Float
    ) {
        path.reset()
        val stepX = plotW / (capacity - 1).toFloat()
        val baseY = padTop + plotH

        for (i in 0 until capacity) {
            val idx = (writeIndex + i) % capacity
            val ratio = (data[idx] / scaleMax).coerceIn(0.0, 1.0).toFloat()
            val x = padLeft + i * stepX
            val y = baseY - (ratio * plotH)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }

        canvas.drawPath(path, linePaint)

        path.lineTo(padLeft + plotW, baseY)
        path.lineTo(padLeft, baseY)
        path.close()
        canvas.drawPath(path, fillPaint)
    }
}
