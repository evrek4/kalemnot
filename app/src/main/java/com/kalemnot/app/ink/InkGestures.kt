@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.kalemnot.app.ink

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withTimeoutOrNull
import com.kalemnot.app.data.ToolType

/**
 * Parmak / kalem ayrımı:
 *  - Kalem (veya kalemin silgi ucu) ve fare her zaman çizer.
 *  - Parmak, "parmakla çiz" açıksa çizer; kapalıysa kaydırır ve yakınlaştırır (avuç içi reddi).
 *  - İki parmak her zaman kaydırma / yakınlaştırma yapar.
 */
suspend fun PointerInputScope.inkGestures(s: EditorState, onSnipDone: () -> Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        s.stopFling()
        val type = down.type
        val isPen = type == PointerType.Stylus || type == PointerType.Eraser
        if (isPen) s.onStylusDetected()
        val tool = if (type == PointerType.Eraser) ToolType.ERASER else s.tool
        // Sesli not ve alan seçme araçları seçiliyken parmak da bu araçları kullanır.
        val special = tool == ToolType.VOICE || tool == ToolType.SNIP
        val wantsDraw = isPen || type == PointerType.Mouse || (type == PointerType.Touch && (s.fingerDraws || special))
        // Parmakla çizerken çizgi parmağın biraz yukarısında çıkar; böylece çizilen yer parmağın altında kalmaz.
        val dist = when (s.offsetDist) {
            0 -> 28.dp.toPx()
            1 -> 44.dp.toPx()
            else -> 64.dp.toPx()
        }
        val off: Offset = if (type != PointerType.Touch) Offset.Zero else when (s.offsetDir) {
            1 -> Offset(0f, -dist)
            2 -> Offset(-dist * 0.7f, -dist * 0.7f)
            3 -> Offset(dist * 0.7f, -dist * 0.7f)
            else -> Offset.Zero
        }

        if (type == PointerType.Touch) {
            when (touchPrelude(s, down)) {
                1 -> {
                    handleTouchTap(s, down, wantsDraw, tool, off)
                    return@awaitEachGesture
                }
                2 -> return@awaitEachGesture
                3 -> if (!wantsDraw) {
                    // Parmak kaydırma modunda ve hareketsiz: uzun basma olabilir.
                    if (longPressWait(s, down)) return@awaitEachGesture
                }
            }
        }

        if (!wantsDraw) {
            transformLoop(s, down)
            return@awaitEachGesture
        }
        when (tool) {
            ToolType.PEN, ToolType.HIGHLIGHTER -> drawLoop(s, down, isPen, off)
            ToolType.ERASER -> eraseLoop(s, down, isPen, off)
            ToolType.TEXT -> textLoop(s, down, isPen)
            ToolType.VOICE -> voiceLoop(s, down)
            ToolType.SNIP -> snipLoop(s, down, isPen, onSnipDone)
        }
    }
}

/**
 * Parmak hareketsiz duruyorsa uzun basmayı bekler. Uzun basılırsa noktadaki menüyü açar ve true döner.
 * Parmak kayarsa kaydırmaya geçer (true), kalkarsa hiçbir şey yapmaz (true). İkinci parmak gelirse false.
 */
private suspend fun AwaitPointerEventScope.longPressWait(s: EditorState, down: PointerInputChange): Boolean {
    val slop = viewConfiguration.touchSlop
    // touchPrelude zaten ~220 ms bekledi; toplamda ~520 ms basılı kalırsa uzun basma sayılır.
    // 0 zaman doldu, 1 kalktı, 2 kaydı, 3 çoklu parmak
    val result: Int = withTimeoutOrNull(300L) {
        var out = 1
        while (true) {
            val event = awaitPointerEvent()
            if (event.changes.count { it.pressed } > 1) { out = 3; break }
            val ch = event.changes.firstOrNull { it.id == down.id }
            if (ch == null || !ch.pressed) { out = 1; break }
            if ((ch.position - down.position).getDistance() > slop) { out = 2; break }
        }
        out
    } ?: 0
    when (result) {
        0 -> {
            val pt = s.pointAt(down.position)
            if (pt != null) s.pointMenu = pt
            // parmak kalkana kadar olayları yut
            while (true) {
                val event = awaitPointerEvent()
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            return true
        }
        1 -> return true
        2 -> {
            transformLoop(s, down)
            return true
        }
        else -> return false
    }
}

/** Sesli not aracı: dokunulan noktada "sesli not ekle" menüsünü açar; sürüklenirse sayfayı kaydırır. */
private suspend fun AwaitPointerEventScope.voiceLoop(s: EditorState, down: PointerInputChange) {
    var moved = false
    down.consume()
    while (true) {
        val event = awaitPointerEvent()
        val ch = event.changes.firstOrNull { it.id == down.id } ?: return
        if (!ch.pressed) {
            ch.consume()
            if (!moved) s.pointAt(down.position)?.let { s.pointMenu = it }
            return
        }
        if (!moved && (ch.position - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
        if (moved) s.panBy(ch.positionChange())
        ch.consume()
    }
}

/** Alan seçme: parmak/kalemle almak istenen yerin etrafı çizilir; bırakınca görüntü alınır. */
private suspend fun AwaitPointerEventScope.snipLoop(
    s: EditorState,
    down: PointerInputChange,
    isPen: Boolean,
    onDone: () -> Unit,
) {
    s.lassoStart(down.position)
    down.consume()
    while (true) {
        val event = awaitPointerEvent()
        if (!isPen && event.changes.count { it.pressed } > 1) {
            s.lassoCancel()
            transformLoop(s, event.changes.first { it.pressed })
            return
        }
        val ch = event.changes.firstOrNull { it.id == down.id } ?: break
        event.changes.forEach { if (it.id != down.id) it.consume() }
        if (ch.pressed) {
            for (h in ch.historical) s.lassoAdd(h.position)
            s.lassoAdd(ch.position)
            ch.consume()
        } else {
            ch.consume()
            break
        }
    }
    onDone()
}

/**
 * Parmak değdikten sonra kısa süre bekler: 1 = kısa dokunuş (bırakıldı), 2 = parmak kayboldu,
 * 0 = hareket etti / ikinci parmak (normal işleme geç), 3 = hâlâ hareketsiz basılı (uzun basma olabilir).
 */
private suspend fun AwaitPointerEventScope.touchPrelude(s: EditorState, down: PointerInputChange): Int {
    val slop = viewConfiguration.touchSlop
    val r: Int? = withTimeoutOrNull(220L) {
        var out = 0
        while (true) {
            val event = awaitPointerEvent()
            if (event.changes.count { it.pressed } > 1) {
                out = 0
                break
            }
            val ch = event.changes.firstOrNull { it.id == down.id }
            if (ch == null) {
                out = 2
                break
            }
            if (!ch.pressed) {
                ch.consume()
                out = 1
                break
            }
            if ((ch.position - down.position).getDistance() > slop) {
                out = 0
                break
            }
        }
        out
    }
    return r ?: 3
}

/** Kısa parmak dokunuşu: çift dokunuş kalem modunu açar/kapatır; tek dokunuş araca göre nokta/silme/metin yapar. */
private fun handleTouchTap(s: EditorState, down: PointerInputChange, wantsDraw: Boolean, tool: ToolType, off: Offset) {
    val now = down.uptimeMillis
    if (tool != ToolType.TEXT && tool != ToolType.VOICE && tool != ToolType.SNIP) {
        if (s.lastTapUp > 0L && now - s.lastTapUp < 350L && (down.position - s.lastTapPos).getDistance() < 120f) {
            s.lastTapUp = 0L
            s.dropTapDot()
            s.toggleFingerByTap()
            return
        }
        s.lastTapUp = now
        s.lastTapPos = down.position
    } else {
        s.lastTapUp = 0L
    }
    if (!wantsDraw) return
    val pos = down.position + off
    when (tool) {
        ToolType.PEN, ToolType.HIGHLIGHTER -> {
            if (s.beginStroke(pos, 0.6f)) s.endStroke()
        }
        ToolType.ERASER -> {
            s.eraseAt(pos)
            s.endErase()
        }
        ToolType.TEXT -> {
            val hit = s.hitText(down.position)
            if (hit != null) s.requestEditText(hit) else s.requestNewText(down.position)
        }
        ToolType.VOICE -> s.pointAt(down.position)?.let { s.pointMenu = it }
        ToolType.SNIP -> Unit
    }
}

private fun pressureOf(c: PointerInputChange, isPen: Boolean): Float =
    if (isPen) c.pressure.coerceIn(0.05f, 1f) else 0.6f

private suspend fun AwaitPointerEventScope.transformLoop(s: EditorState, first: PointerInputChange) {
    val tracker = VelocityTracker()
    var multi = false
    tracker.addPosition(first.uptimeMillis, first.position)
    while (true) {
        val event = awaitPointerEvent()
        val pressedCount = event.changes.count { it.pressed }
        if (pressedCount == 0) break
        if (pressedCount > 1) multi = true
        val zoom = event.calculateZoom()
        val pan = event.calculatePan()
        val centroid = event.calculateCentroid()
        if (centroid != Offset.Unspecified) {
            tracker.addPosition(event.changes[0].uptimeMillis, centroid)
            if (zoom != 1f || pan != Offset.Zero) {
                s.transformBy(centroid, pan, zoom)
                event.changes.forEach { if (it.positionChanged()) it.consume() }
            }
        }
    }
    if (!multi) {
        val v = tracker.calculateVelocity()
        if (kotlin.math.abs(v.x) > 200f || kotlin.math.abs(v.y) > 200f) s.fling(v.x, v.y)
    }
}

private fun PointerInputChange.positionChanged(): Boolean = positionChange() != Offset.Zero

private suspend fun AwaitPointerEventScope.drawLoop(s: EditorState, down: PointerInputChange, isPen: Boolean, off: Offset) {
    fun fp(p: Offset) = p + off
    var lastP = pressureOf(down, isPen)
    if (!s.beginStroke(fp(down.position), lastP)) return
    down.consume()
    try {
        if (off != Offset.Zero) s.penCursor = fp(down.position)
        while (true) {
            val event = awaitPointerEvent()
            if (!isPen && event.changes.count { it.pressed } > 1) {
                // İkinci parmak: çizimi iptal et, kaydırma / yakınlaştırmaya geç.
                s.cancelStroke()
                s.penCursor = null
                transformLoop(s, event.changes.first { it.pressed })
                return
            }
            val ch = event.changes.firstOrNull { it.id == down.id } ?: break
            // Avuç içi: kalem çizerken diğer dokunuşları yut.
            event.changes.forEach { if (it.id != down.id) it.consume() }
            if (ch.pressed) {
                for (h in ch.historical) s.addPoint(fp(h.position), lastP)
                lastP = lastP * 0.6f + pressureOf(ch, isPen) * 0.4f
                s.addPoint(fp(ch.position), lastP)
                if (off != Offset.Zero) s.penCursor = fp(ch.position)
                ch.consume()
            } else {
                ch.consume()
                break
            }
        }
        s.endStroke()
    } finally {
        s.penCursor = null
    }
}

private suspend fun AwaitPointerEventScope.eraseLoop(s: EditorState, down: PointerInputChange, isPen: Boolean, off: Offset) {
    fun fp(p: Offset) = p + off
    s.eraseAt(fp(down.position))
    down.consume()
    try {
        if (off != Offset.Zero) s.penCursor = fp(down.position)
        while (true) {
            val event = awaitPointerEvent()
            if (!isPen && event.changes.count { it.pressed } > 1) {
                s.endErase()
                s.penCursor = null
                transformLoop(s, event.changes.first { it.pressed })
                return
            }
            val ch = event.changes.firstOrNull { it.id == down.id } ?: break
            event.changes.forEach { if (it.id != down.id) it.consume() }
            if (ch.pressed) {
                for (h in ch.historical) s.eraseAt(fp(h.position))
                s.eraseAt(fp(ch.position))
                if (off != Offset.Zero) s.penCursor = fp(ch.position)
                ch.consume()
            } else {
                ch.consume()
                break
            }
        }
        s.endErase()
    } finally {
        s.penCursor = null
    }
}

private suspend fun AwaitPointerEventScope.textLoop(s: EditorState, down: PointerInputChange, isPen: Boolean) {
    val hit = s.hitText(down.position)
    if (hit != null) s.beginTextDrag(hit)
    var moved = false
    down.consume()
    while (true) {
        val event = awaitPointerEvent()
        val ch = event.changes.firstOrNull { it.id == down.id } ?: break
        event.changes.forEach { if (it.id != down.id) it.consume() }
        if (!ch.pressed) {
            ch.consume()
            if (!moved) {
                if (hit != null) {
                    s.endTextDragCancel()
                    s.requestEditText(hit)
                } else {
                    s.requestNewText(down.position)
                }
            } else if (hit != null) {
                s.endTextDrag()
            }
            return
        }
        val dist = (ch.position - down.position).getDistance()
        if (!moved && dist > viewConfiguration.touchSlop) moved = true
        if (moved) {
            val d = ch.positionChange()
            if (hit != null) s.dragText(d) else s.panBy(d)
        }
        ch.consume()
    }
    if (hit != null) {
        if (moved) s.endTextDrag() else s.endTextDragCancel()
    }
}
