package com.pocketflip.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * Rolling in-memory market-cap history for the selected coin.
 *
 * PathStore keeps the durable copy on disk (flushed every 15s), which is far too slow for a
 * live chart. This object keeps the last hour of quotes in RAM and is written on every
 * accepted quote, so the panel can draw a line that actually moves with the market.
 */
object LivePath {
    private const val MAX_POINTS = 4000
    private const val KEEP_MS = 60 * 60_000L

    private val points = ConcurrentHashMap<String, ArrayList<PathPoint>>()
    private val lastT = ConcurrentHashMap<String, Long>()
    private val lastMc = ConcurrentHashMap<String, Double>()

    /** Called on every accepted quote. Cheap: at most one sample per 900ms per coin. */
    fun record(ca: String, mc: Double) {
        if (ca.isBlank() || mc <= 0.0 || !mc.isFinite()) return
        val now = System.currentTimeMillis()
        val prevT = lastT[ca] ?: 0L
        val prevMc = lastMc[ca]
        val gap = now - prevT
        if (gap < 900L) return
        // Flat price: keep the line honest but do not spam samples.
        if (prevMc != null && prevMc == mc && gap < 5_000L) return
        lastT[ca] = now
        lastMc[ca] = mc
        val list = points.getOrPut(ca) { ArrayList() }
        synchronized(list) {
            list.add(PathPoint(now, mc))
            val cutoff = now - KEEP_MS
            while (list.size > 2 && list.first().t < cutoff) list.removeAt(0)
            if (list.size > MAX_POINTS) list.subList(0, list.size - MAX_POINTS).clear()
        }
    }

    /** Snapshot copy, safe to draw on the UI thread. */
    fun snapshot(ca: String): List<PathPoint> {
        val list = points[ca] ?: return emptyList()
        return synchronized(list) { ArrayList(list) }
    }

    /** Merges a disk history (PathStore) under the live samples. Called off the main thread. */
    fun seed(ca: String, history: List<PathPoint>) {
        if (ca.isBlank() || history.isEmpty()) return
        val list = points.getOrPut(ca) { ArrayList() }
        synchronized(list) {
            val merged = ArrayList<PathPoint>(history.size + list.size)
            merged.addAll(history)
            merged.addAll(list)
            merged.sortBy { it.t }
            // drop duplicates that came from both sources
            val out = ArrayList<PathPoint>(merged.size)
            var prevT = 0L
            for (p in merged) {
                if (p.mc <= 0.0 || !p.mc.isFinite()) continue
                if (p.t == prevT && out.isNotEmpty()) {
                    out[out.size - 1] = p
                    continue
                }
                out.add(p)
                prevT = p.t
            }
            val cutoff = System.currentTimeMillis() - KEEP_MS
            while (out.size > 2 && out.first().t < cutoff) out.removeAt(0)
            if (out.size > MAX_POINTS) out.subList(0, out.size - MAX_POINTS).clear()
            list.clear()
            list.addAll(out)
        }
        val last = list.lastOrNull()
        if (last != null) {
            lastT[ca] = last.t
            lastMc[ca] = last.mc
        }
    }

    fun clear(ca: String) {
        points.remove(ca)
        lastT.remove(ca)
        lastMc.remove(ca)
    }
}

/**
 * Live market-cap chart for the floating panel.
 *
 * Draws the rolling market cap, the entry line and a persistent vertical/horizontal guide for
 * every BUY and SELL fill of the current coin. Tap the chart to change the time window.
 */
class LiveChartView(context: Context) : View(context) {

    private val d = resources.displayMetrics.density

    private var ca: String = ""
    private var entryMc: Double = 0.0
    private var fills: List<Fill> = emptyList()
    private var liveMc: Double = 0.0
    private var windowMs: Long = 5 * 60_000L

    private val windows = longArrayOf(60_000L, 5 * 60_000L, 15 * 60_000L, 60 * 60_000L)
    private val windowLabels = arrayOf("1m", "5m", "15m", "60m")
    private var windowIdx = 1

    private val card = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
    }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val areaP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
        pathEffect = DashPathEffect(floatArrayOf(4f * d, 4f * d), 0f)
    }
    private val fillGuide = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
        pathEffect = DashPathEffect(floatArrayOf(3f * d, 4f * d), 0f)
    }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
        strokeCap = Paint.Cap.ROUND
    }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = 9.5f * d
    }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = 9f * d
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val box = RectF()
    private val path = Path()
    private val area = Path()

    fun setData(ca: String, entry: Double, newFills: List<Fill>, mc: Double) {
        this.ca = ca
        this.entryMc = entry
        this.fills = newFills
        this.liveMc = mc
        invalidate()
    }

    fun clearData() {
        ca = ""
        entryMc = 0.0
        fills = emptyList()
        liveMc = 0.0
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        box.set(0f, 0f, w, h)
        card.color = Theme.alpha(Theme.bg, 0xD0)
        c.drawRoundRect(box, 14f * d, 14f * d, card)
        edge.color = Theme.alpha(Theme.text, 0x22)
        c.drawRoundRect(box, 14f * d, 14f * d, edge)

        val pts = if (ca.isBlank()) emptyList() else LivePath.snapshot(ca)
        if (pts.size < 2) {
            txt.color = Theme.muted
            txt.textAlign = Paint.Align.CENTER
            c.drawText("Waiting for live market data…", w / 2f, h / 2f, txt)
            txt.textAlign = Paint.Align.LEFT
            return
        }

        val now = System.currentTimeMillis()
        val from = now - windowMs
        // Keep only the visible window; the newest point is always included so the head
        // sits on the right edge and the line scrolls.
        val vis = ArrayList<PathPoint>(pts.size)
        var prev: PathPoint? = null
        for (p in pts) {
            if (p.t < from) { prev = p; continue }
            if (vis.isEmpty() && prev != null) vis.add(prev)
            vis.add(p)
        }
        if (vis.size < 2) {
            txt.color = Theme.muted
            txt.textAlign = Paint.Align.CENTER
            c.drawText("Collecting market cap…", w / 2f, h / 2f, txt)
            txt.textAlign = Paint.Align.LEFT
            return
        }
        vis.add(PathPoint(now, if (liveMc > 0.0) liveMc else vis.last().mc))

        val padL = 8f * d
        val padR = 50f * d
        val padT = 20f * d
        val padB = 8f * d
        val cw = w - padL - padR
        val ch = h - padT - padB
        if (cw <= 1f || ch <= 1f) return

        var lo = vis.minOf { it.mc }
        var hi = vis.maxOf { it.mc }
        if (hi <= 0.0) { hi = 1.0; lo = 0.0 }
        if (entryMc > 0.0 && entryMc >= lo / 6.0 && entryMc <= hi * 6.0) {
            lo = min(lo, entryMc)
            hi = max(hi, entryMc)
        }
        if (hi - lo < 1e-9) { hi = lo * 1.05 + 1.0; lo = max(0.0, lo * 0.95 - 1.0) }
        val vr = (hi - lo).coerceAtLeast(1e-9)

        fun xOf(t: Long): Float =
            padL + (((t - from).toDouble() / windowMs.toDouble()).coerceIn(0.0, 1.0).toFloat()) * cw
        fun yOf(mc: Double): Float =
            padT + (1f - ((mc - lo) / vr).toFloat()) * ch

        // faint horizontal grid
        grid.color = Theme.alpha(Theme.text, 0x10)
        for (i in 0..2) {
            val y = padT + ch * i / 2f
            c.drawLine(padL, y, padL + cw, y, grid)
        }

        // the market-cap line + soft area
        path.reset()
        path.moveTo(xOf(vis[0].t), yOf(vis[0].mc))
        for (i in 1 until vis.size) path.lineTo(xOf(vis[i].t), yOf(vis[i].mc))

        val head = vis.last()
        val pc = if (entryMc > 0.0) Theme.pnlColor(head.mc - entryMc) else Theme.text
        area.reset()
        area.addPath(path)
        area.lineTo(padL + cw, padT + ch)
        area.lineTo(padL, padT + ch)
        area.close()
        areaP.shader = LinearGradient(
            0f, padT, 0f, padT + ch,
            Theme.alpha(pc, 0x3C), Theme.alpha(pc, 0),
            Shader.TileMode.CLAMP
        )
        c.drawPath(area, areaP)
        areaP.shader = null

        line.color = pc
        c.drawPath(path, line)

        // entry line
        if (entryMc > 0.0 && entryMc in lo..hi) {
            val y = yOf(entryMc)
            dash.color = Theme.alpha(Theme.muted, 0xB0)
            c.drawLine(padL, y, padL + cw, y, dash)
            txt.color = Theme.muted
            txt.textAlign = Paint.Align.LEFT
            c.drawText("IN", padL + cw + 4f * d, y + 3f * d, txt)
        }

        // BUY / SELL lines of this coin
        txt.textAlign = Paint.Align.CENTER
        for (f in fills) {
            if (f.timeMs < from || f.timeMs > now) continue
            if (f.mc <= 0.0 || !f.mc.isFinite()) continue
            val x = xOf(f.timeMs)
            val y = yOf(f.mc.coerceIn(lo, hi))
            val isBuy = f.side == "BUY"
            val col = if (isBuy) Theme.buy else Theme.sell

            fillGuide.color = Theme.alpha(col, 0x8A)
            c.drawLine(x, padT, x, padT + ch, fillGuide)
            tick.color = col
            c.drawLine(x - 9f * d, y, x + 9f * d, y, tick)

            marker.color = col
            val r = 7f * d
            val cy = if (isBuy) (y + r + 1f) else (y - r - 1f)
            c.drawCircle(x, cy, r, marker)
            badge.color = Theme.onColor(col)
            c.drawText(if (isBuy) "B" else "S", x, cy + 3.2f * d, badge)

            txt.color = Theme.alpha(Theme.text, 0xD0)
            val labelY = if (isBuy) (cy + r + 9f * d) else (cy - r - 4f * d)
            val label = Formatters.compactUsd(f.mc)
            c.drawText(label, x.coerceIn(padL + 20f * d, padL + cw - 20f * d), labelY, txt)
        }

        // live head dot
        marker.color = pc
        c.drawCircle(xOf(now), yOf(head.mc), 3.4f * d, marker)

        // axis + header labels
        txt.textAlign = Paint.Align.LEFT
        txt.color = Theme.muted
        c.drawText(Formatters.compactUsd(hi), padL + cw + 4f * d, padT + 6f * d, txt)
        c.drawText(Formatters.compactUsd(lo), padL + cw + 4f * d, padT + ch, txt)
        c.drawText(windowLabels[windowIdx], padL + 2f * d, 12f * d, txt)
        txt.color = Theme.text
        c.drawText("MC " + Formatters.compactUsd(head.mc), padL + 26f * d, 12f * d, txt)
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP) {
            windowIdx = (windowIdx + 1) % windows.size
            windowMs = windows[windowIdx]
            performClick()
            invalidate()
            return true
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
