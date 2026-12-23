package com.aniliberty.tracker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Interactive Christmas neon garland bar: tap a lit bulb to pop it with sparks,
 * tap a popped bulb to replace it. A tiny repair mascot walks along the wire
 * after a short delay to fix popped bulbs one by one.
 */
class GarlandView(context: Context) : View(context) {
    private val colors = intArrayOf(
        Color.parseColor("#22D3EE"),
        Color.parseColor("#EC4899"),
        Color.parseColor("#FACC15"),
        Color.parseColor("#4ADE80"),
        Color.parseColor("#A855F7")
    )

    private val repairSparkColors = intArrayOf(
        Color.rgb(253, 224, 71),
        Color.rgb(251, 191, 36),
        Color.rgb(255, 250, 225)
    )

    private class Bulb(val color: Int, val phase: Float, var popped: Boolean = false)
    private class Spark(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        val color: Int,
        var life: Float,
        val maxLife: Float
    )

    private val bulbs = ArrayList<Bulb>()
    private val sparks = ArrayList<Spark>()
    private val rng = Random()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hatPath = Path()
    private var lastNs = System.nanoTime()
    private var allPoppedTriggered = false

    // Repair mascot state machine (primitive fields to avoid per-frame allocations)
    private var mascotPhase = PHASE_IDLE
    private var mascotX = 0f
    private var mascotTargetIdx = 0
    private var mascotFacingRight = true
    private var mascotExitRight = true
    private var mascotWalkPhase = 0f
    private var mascotWaitSec = 0f
    private var mascotRepairSec = 0f
    private var mascotSparkAcc = 0f

    var onAllBulbsPopped: (() -> Unit)? = null

    companion object {
        private const val PHASE_IDLE = 0
        private const val PHASE_WALKING = 1
        private const val PHASE_REPAIRING = 2
        private const val PHASE_LEAVING = 3
    }

    private fun dp(v: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics
    )

    private fun bulbSag(i: Int): Float = abs(sin(i * 0.85f)) * dp(4f) + dp(1.5f)

    private fun bulbX(w: Float, count: Int, i: Int): Float = (i + 0.5f) * (w / count)

    private fun wireYAt(w: Float, count: Int, wireBase: Float, x: Float): Float {
        if (count <= 0) return wireBase
        val step = w / count
        if (x <= 0f) return wireBase
        val firstX = 0.5f * step
        val firstY = wireBase + bulbSag(0)
        if (x <= firstX) {
            val t = (x / firstX.coerceAtLeast(0.001f)).coerceIn(0f, 1f)
            return wireBase + (firstY - wireBase) * t
        }
        for (i in 0 until count - 1) {
            val x0 = (i + 0.5f) * step
            val x1 = (i + 1.5f) * step
            if (x <= x1) {
                val y0 = wireBase + bulbSag(i)
                val y1 = wireBase + bulbSag(i + 1)
                val t = ((x - x0) / (x1 - x0).coerceAtLeast(0.001f)).coerceIn(0f, 1f)
                return y0 + (y1 - y0) * t
            }
        }
        val lastX = (count - 0.5f) * step
        val lastY = wireBase + bulbSag(count - 1)
        if (x >= w) return wireBase
        val t = ((x - lastX) / (w - lastX).coerceAtLeast(0.001f)).coerceIn(0f, 1f)
        return lastY + (wireBase - lastY) * t
    }

    private fun nearestPoppedTo(w: Float, x: Float): Int {
        val count = bulbs.size
        var bestIdx = -1
        var bestDist = Float.MAX_VALUE
        for (i in 0 until count) {
            if (bulbs[i].popped) {
                val d = abs(bulbX(w, count, i) - x)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
        }
        return bestIdx
    }

    private fun hasPoppedBulb(): Boolean {
        for (i in bulbs.indices) {
            if (bulbs[i].popped) return true
        }
        return false
    }

    private fun ensureBulbs(w: Int) {
        val target = ((w / dp(36f)).toInt()).coerceIn(8, 16)
        while (bulbs.size < target) {
            val i = bulbs.size
            bulbs.add(Bulb(colors[i % colors.size], i * 0.9f))
        }
        while (bulbs.size > target) {
            bulbs.removeAt(bulbs.size - 1)
        }
    }

    private fun spawnSparks(cx: Float, cy: Float, color: Int) {
        repeat(14) {
            val ang = rng.nextFloat() * (2f * PI.toFloat())
            val spd = dp(38f + rng.nextFloat() * 88f)
            val life = 0.35f + rng.nextFloat() * 0.25f
            sparks.add(
                Spark(
                    x = cx,
                    y = cy,
                    vx = cos(ang) * spd,
                    vy = sin(ang) * spd - dp(18f),
                    color = color,
                    life = life,
                    maxLife = life
                )
            )
        }
    }

    private fun spawnRepairSparks(cx: Float, cy: Float, count: Int, overrideColor: Int?) {
        for (i in 0 until count) {
            val ang = -(PI.toFloat()) * (0.15f + rng.nextFloat() * 0.70f)
            val spd = dp(
                if (overrideColor != null) 32f + rng.nextFloat() * 68f
                else 22f + rng.nextFloat() * 48f
            )
            val life =
                if (overrideColor != null) 0.30f + rng.nextFloat() * 0.20f
                else 0.20f + rng.nextFloat() * 0.16f
            val col = if (overrideColor != null) {
                if (i % 3 != 0) overrideColor else Color.rgb(255, 252, 230)
            } else {
                repairSparkColors[rng.nextInt(repairSparkColors.size)]
            }
            sparks.add(
                Spark(
                    x = cx,
                    y = cy,
                    vx = cos(ang) * spd,
                    vy = sin(ang) * spd - dp(8f),
                    color = col,
                    life = life,
                    maxLife = life
                )
            )
        }
    }

    private fun drawMascot(canvas: Canvas, w: Float, count: Int, wireBase: Float) {
        val wireY = wireYAt(w, count, wireBase, mascotX)
        val repairing = mascotPhase == PHASE_REPAIRING
        val bounce = if (repairing) -dp(1.2f) else abs(sin(mascotWalkPhase)) * dp(1.6f)
        val baseY = (wireY + dp(1.5f) - bounce).coerceAtLeast(dp(17.5f))
        val dir = if (mascotFacingRight) 1f else -1f

        paint.style = Paint.Style.FILL

        // Boots
        val swing = if (repairing) 0f else sin(mascotWalkPhase) * dp(1.8f)
        paint.color = Color.rgb(30, 27, 42)
        canvas.drawCircle(mascotX - dp(1.6f) + swing, baseY, dp(1.35f), paint)
        canvas.drawCircle(mascotX + dp(1.6f) - swing, baseY, dp(1.35f), paint)

        // Festive red coat body
        paint.color = Color.rgb(225, 29, 72)
        canvas.drawCircle(mascotX, baseY - dp(3.3f), dp(3.2f), paint)
        // Tiny white belly trim
        paint.color = Color.rgb(248, 250, 252)
        canvas.drawCircle(mascotX + dir * dp(0.7f), baseY - dp(2.6f), dp(0.95f), paint)

        // Head
        paint.color = Color.rgb(253, 230, 208)
        canvas.drawCircle(mascotX, baseY - dp(7.3f), dp(2.7f), paint)
        // Eye
        paint.color = Color.rgb(24, 24, 32)
        canvas.drawCircle(mascotX + dir * dp(1.05f), baseY - dp(7.5f), dp(0.6f), paint)
        // Rosy cheek
        paint.color = Color.argb(165, 244, 114, 182)
        canvas.drawCircle(mascotX + dir * dp(1.6f), baseY - dp(6.7f), dp(0.55f), paint)

        // Santa hat (leaning slightly backward)
        val tipX = mascotX - dir * dp(2.8f)
        val tipY = baseY - dp(12.2f)
        val brimL = mascotX - dp(2.8f)
        val brimR = mascotX + dp(2.8f)
        val brimY = baseY - dp(9.3f)
        hatPath.reset()
        hatPath.moveTo(brimL, brimY)
        hatPath.lineTo(brimR, brimY)
        hatPath.lineTo(tipX, tipY)
        hatPath.close()
        paint.color = Color.rgb(220, 38, 38)
        canvas.drawPath(hatPath, paint)

        // Fluffy white brim
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.8f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = Color.rgb(248, 250, 252)
        canvas.drawLine(brimL, brimY, brimR, brimY, paint)

        // White pom-pom
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawCircle(tipX, tipY, dp(1.25f), paint)

        // Swinging tiny metallic wrench / hammer while repairing
        if (repairing) {
            val handX = mascotX + dir * dp(3.0f)
            val handY = baseY - dp(3.8f)
            val angle = sin(mascotRepairSec * 19f) * 0.65f
            val baseDir = if (mascotFacingRight) 0.75f + angle else PI.toFloat() - 0.75f - angle
            val handleLen = dp(5.4f)
            val tx = handX + cos(baseDir) * handleLen
            val ty = handY + sin(baseDir) * handleLen

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.3f)
            paint.color = Color.rgb(217, 160, 102)
            canvas.drawLine(handX, handY, tx, ty, paint)

            val px = -sin(baseDir) * dp(2.1f)
            val py = cos(baseDir) * dp(2.1f)
            paint.strokeWidth = dp(2.0f)
            paint.color = Color.rgb(226, 232, 240)
            canvas.drawLine(tx - px, ty - py, tx + px, ty + py, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN && bulbs.isNotEmpty() && width > 0) {
            val step = width.toFloat() / bulbs.size
            val wireBase = dp(16.5f)
            val hitR = dp(22f)
            var bestIdx = -1
            var bestDist = Float.MAX_VALUE
            for (i in bulbs.indices) {
                val bx = (i + 0.5f) * step
                val sag = bulbSag(i)
                val by = wireBase + sag + dp(8.5f)
                val d = hypot(event.x - bx, event.y - by)
                if (d < bestDist && d <= hitR) {
                    bestDist = d
                    bestIdx = i
                }
            }
            if (bestIdx >= 0) {
                val b = bulbs[bestIdx]
                val bx = (bestIdx + 0.5f) * step
                val sag = bulbSag(bestIdx)
                val by = wireBase + sag + dp(8.5f)
                if (!b.popped) {
                    b.popped = true
                    spawnSparks(bx, by, b.color)
                    if (mascotPhase == PHASE_IDLE) {
                        mascotWaitSec = 0f
                    }
                } else {
                    b.popped = false
                }
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                postInvalidateOnAnimation()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        if (w <= 0) return
        ensureBulbs(w)

        val wf = w.toFloat()
        val count = bulbs.size
        val nowNs = System.nanoTime()
        val dt = ((nowNs - lastNs) / 1_000_000_000f).coerceIn(0f, 0.1f)
        lastNs = nowNs
        val tSec = nowNs / 1_000_000_000f

        // Edge-trigger callback when all bulbs are popped
        if (bulbs.isNotEmpty() && bulbs.all { it.popped }) {
            if (!allPoppedTriggered) {
                allPoppedTriggered = true
                onAllBulbsPopped?.invoke()
            }
        } else {
            allPoppedTriggered = false
        }

        val step = wf / count
        val wireBase = dp(16.5f)

        // Wire
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.5f)
        paint.color = Color.rgb(42, 54, 82)
        var px = 0f
        var py = wireBase
        for (i in bulbs.indices) {
            val bx = (i + 0.5f) * step
            val sag = bulbSag(i)
            val by = wireBase + sag
            canvas.drawLine(px, py, bx, by, paint)
            px = bx
            py = by
        }
        canvas.drawLine(px, py, wf, wireBase, paint)

        // Bulbs
        for (i in bulbs.indices) {
            val b = bulbs[i]
            val bx = (i + 0.5f) * step
            val sag = bulbSag(i)
            val capY = wireBase + sag
            val cy = capY + dp(8.5f)

            // Cap
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(72, 86, 114)
            canvas.drawRect(bx - dp(3f), capY - dp(0.5f), bx + dp(3f), capY + dp(3.5f), paint)

            if (b.popped) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(1f)
                paint.color = Color.argb(130, 90, 104, 132)
                canvas.drawCircle(bx, cy, dp(3.8f), paint)
            } else {
                val pulse = 0.78f + 0.22f * sin(tSec * 2.6f + b.phase)
                val r = Color.red(b.color)
                val g = Color.green(b.color)
                val bl = Color.blue(b.color)
                paint.style = Paint.Style.FILL
                paint.color = Color.argb((28 * pulse).toInt(), r, g, bl)
                canvas.drawCircle(bx, cy, dp(12f), paint)
                paint.color = Color.argb((58 * pulse).toInt(), r, g, bl)
                canvas.drawCircle(bx, cy, dp(8f), paint)
                paint.color = b.color
                canvas.drawCircle(bx, cy, dp(5.2f), paint)
                paint.color = Color.argb(190, 255, 255, 255)
                canvas.drawCircle(bx - dp(1.6f), cy - dp(1.6f), dp(1.5f), paint)
            }
        }

        // Update repair mascot state machine
        when (mascotPhase) {
            PHASE_IDLE -> {
                if (hasPoppedBulb()) {
                    mascotWaitSec += dt
                    if (mascotWaitSec >= 2.4f) {
                        val li = nearestPoppedTo(wf, 0f)
                        val ri = nearestPoppedTo(wf, wf)
                        val spawnLeft = if (li >= 0 && ri >= 0) {
                            abs(bulbX(wf, count, li)) <= abs(wf - bulbX(wf, count, ri))
                        } else {
                            li >= 0
                        }
                        val target = if (spawnLeft) li else ri
                        if (target >= 0) {
                            mascotX = if (spawnLeft) -dp(14f) else wf + dp(14f)
                            mascotFacingRight = spawnLeft
                            mascotTargetIdx = target
                            mascotWalkPhase = 0f
                            mascotWaitSec = 0f
                            mascotPhase = PHASE_WALKING
                        }
                    }
                } else {
                    mascotWaitSec = 0f
                }
            }
            PHASE_WALKING -> {
                val nextIdx = nearestPoppedTo(wf, mascotX)
                if (nextIdx < 0) {
                    mascotExitRight = mascotX >= wf * 0.5f
                    mascotPhase = PHASE_LEAVING
                } else {
                    mascotTargetIdx = nextIdx
                    val targetX = bulbX(wf, count, nextIdx)
                    val diff = targetX - mascotX
                    mascotFacingRight = diff >= 0f
                    mascotWalkPhase += dt * 12f
                    val stepX = dp(118f) * dt
                    if (abs(diff) <= dp(2f) || abs(diff) <= stepX) {
                        mascotX = targetX
                        mascotRepairSec = 0f
                        mascotSparkAcc = 0f
                        mascotPhase = PHASE_REPAIRING
                    } else {
                        mascotX += if (diff >= 0f) stepX else -stepX
                    }
                }
            }
            PHASE_REPAIRING -> {
                if (mascotTargetIdx !in bulbs.indices || !bulbs[mascotTargetIdx].popped) {
                    val nextIdx = nearestPoppedTo(wf, mascotX)
                    if (nextIdx >= 0) {
                        mascotTargetIdx = nextIdx
                        mascotPhase = PHASE_WALKING
                    } else {
                        mascotExitRight = mascotX >= wf * 0.5f
                        mascotPhase = PHASE_LEAVING
                    }
                } else {
                    val bx = bulbX(wf, count, mascotTargetIdx)
                    val capY = wireBase + bulbSag(mascotTargetIdx)
                    mascotX = bx
                    mascotRepairSec += dt
                    mascotSparkAcc += dt
                    if (mascotSparkAcc >= 0.16f) {
                        mascotSparkAcc -= 0.16f
                        spawnRepairSparks(bx, capY + dp(4f), 3, null)
                    }
                    if (mascotRepairSec >= 0.90f) {
                        val b = bulbs[mascotTargetIdx]
                        b.popped = false
                        spawnRepairSparks(bx, capY + dp(8.5f), 6, b.color)
                        val nextIdx = nearestPoppedTo(wf, mascotX)
                        if (nextIdx >= 0) {
                            mascotTargetIdx = nextIdx
                            mascotPhase = PHASE_WALKING
                        } else {
                            mascotExitRight = mascotX >= wf * 0.5f
                            mascotPhase = PHASE_LEAVING
                        }
                    }
                }
            }
            PHASE_LEAVING -> {
                val nextIdx = nearestPoppedTo(wf, mascotX)
                if (nextIdx >= 0) {
                    mascotTargetIdx = nextIdx
                    mascotPhase = PHASE_WALKING
                } else {
                    val exitX = if (mascotExitRight) wf + dp(16f) else -dp(16f)
                    mascotFacingRight = mascotExitRight
                    mascotWalkPhase += dt * 13f
                    val stepX = dp(128f) * dt
                    mascotX += if (mascotExitRight) stepX else -stepX
                    if ((mascotExitRight && mascotX >= exitX) || (!mascotExitRight && mascotX <= exitX)) {
                        mascotPhase = PHASE_IDLE
                        mascotWaitSec = 0f
                    }
                }
            }
        }

        if (mascotPhase != PHASE_IDLE) {
            drawMascot(canvas, wf, count, wireBase)
        }

        // Update & draw sparks
        val grav = dp(180f)
        val it = sparks.iterator()
        while (it.hasNext()) {
            val sp = it.next()
            sp.life -= dt
            if (sp.life <= 0f) {
                it.remove()
                continue
            }
            sp.x += sp.vx * dt
            sp.y += sp.vy * dt
            sp.vy += grav * dt
            val frac = (sp.life / sp.maxLife).coerceIn(0f, 1f)
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(
                (frac * 255).toInt(),
                Color.red(sp.color),
                Color.green(sp.color),
                Color.blue(sp.color)
            )
            canvas.drawCircle(sp.x, sp.y, dp(1.4f + frac * 1.8f), paint)
        }

        if (visibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }
}

/**
 * Full-screen falling snow overlay (plus hidden easter egg overlay) that NEVER intercepts or blocks touch events.
 */
class SnowOverlayView(context: Context) : View(context) {
    private class Flake(
        var x: Float,
        var y: Float,
        val radius: Float,
        val speed: Float,
        val phase: Float,
        val amp: Float,
        val alpha: Int
    )

    private val flakes = ArrayList<Flake>()
    private val rng = Random()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val eggTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
        textSkewX = -0.22f
        textAlign = Paint.Align.CENTER
    }
    private val snowTapTimes = ArrayDeque<Long>()
    private var easterEggStartMs = 0L
    private var lastNs = System.nanoTime()
    private var attached = false

    var snowEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            updateVisibility()
            if (value) {
                lastNs = System.nanoTime()
                postInvalidateOnAnimation()
            }
        }

    init {
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        eggTextPaint.textSize = dp(18.5f)
    }

    private fun updateVisibility() {
        visibility = if (snowEnabled || easterEggStartMs != 0L) VISIBLE else GONE
    }

    fun isEasterEggActive(): Boolean = easterEggStartMs != 0L

    fun triggerEasterEgg() {
        easterEggStartMs = System.currentTimeMillis()
        updateVisibility()
        lastNs = System.nanoTime()
        postInvalidateOnAnimation()
    }

    fun registerSnowToggleTap() {
        val now = System.currentTimeMillis()
        snowTapTimes.addLast(now)
        while (snowTapTimes.isNotEmpty() && now - snowTapTimes.first() > 2500L) {
            snowTapTimes.removeFirst()
        }
        if (snowTapTimes.size >= 5) {
            snowTapTimes.clear()
            triggerEasterEgg()
        }
    }

    private fun smoothstep(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    private fun computeEasterEggAlpha(): Float {
        val started = easterEggStartMs
        if (started == 0L) return 0f
        val elapsedSec = (System.currentTimeMillis() - started) / 1000f
        val fadeIn = 0.55f
        val hold = 3.5f
        val fadeOut = 0.85f
        val total = fadeIn + hold + fadeOut
        if (elapsedSec >= total) {
            easterEggStartMs = 0L
            updateVisibility()
            return 0f
        }
        return when {
            elapsedSec < fadeIn -> smoothstep(elapsedSec / fadeIn)
            elapsedSec < fadeIn + hold -> 1f
            else -> 1f - smoothstep((elapsedSec - fadeIn - hold) / fadeOut)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false
    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        if ((snowEnabled || easterEggStartMs != 0L) && visibility == VISIBLE) {
            lastNs = System.nanoTime()
            postInvalidateOnAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        attached = false
        super.onDetachedFromWindow()
    }

    private fun dp(v: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics
    )

    private fun initFlakes(w: Int, h: Int) {
        flakes.clear()
        repeat(55) {
            flakes.add(
                Flake(
                    x = rng.nextFloat() * w,
                    y = rng.nextFloat() * h,
                    radius = dp(1.2f + rng.nextFloat() * 2.2f),
                    speed = dp(24f + rng.nextFloat() * 44f),
                    phase = rng.nextFloat() * (2f * PI.toFloat()),
                    amp = dp(8f + rng.nextFloat() * 20f),
                    alpha = 75 + rng.nextInt(135)
                )
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        val eggAlpha = computeEasterEggAlpha()
        if (!snowEnabled && eggAlpha <= 0f) return
        if (visibility != VISIBLE) return
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val wf = w.toFloat()
        val hf = h.toFloat()

        if (snowEnabled) {
            if (flakes.isEmpty()) initFlakes(w, h)
            val nowNs = System.nanoTime()
            val dt = ((nowNs - lastNs) / 1_000_000_000f).coerceIn(0f, 0.1f)
            lastNs = nowNs
            val tSec = nowNs / 1_000_000_000f

            paint.style = Paint.Style.FILL
            for (f in flakes) {
                f.y += f.speed * dt
                if (f.y > hf + dp(6f)) {
                    f.y = -dp(6f)
                    f.x = rng.nextFloat() * wf
                }
                var dx = (f.x + sin(tSec * 0.9f + f.phase) * f.amp) % wf
                if (dx < 0f) dx += wf
                paint.color = Color.argb(f.alpha, 232, 244, 255)
                canvas.drawCircle(dx, f.y, f.radius, paint)
            }
        } else {
            lastNs = System.nanoTime()
        }

        if (eggAlpha > 0f) {
            val msg = I18n.tr("Пользуйся с удовольствием :)", "Enjoy! :)")
            val textW = eggTextPaint.measureText(msg)
            val textX = wf * 0.5f
            val textY = hf - dp(16f)
            val pillHalfW = textW * 0.5f + dp(14f)
            val pillTop = textY - dp(16f)
            val pillBottom = hf - dp(4f)
            paint.style = Paint.Style.FILL
            paint.color = Color.argb((210f * eggAlpha).toInt(), 11, 14, 23)
            canvas.drawRoundRect(
                textX - pillHalfW, pillTop, textX + pillHalfW, pillBottom,
                dp(999f), dp(999f), paint
            )

            canvas.save()
            eggTextPaint.color = Color.argb((36f * eggAlpha).toInt(), 248, 232, 120)
            val glowOff = dp(1f)
            canvas.drawText(msg, textX - glowOff, textY, eggTextPaint)
            canvas.drawText(msg, textX + glowOff, textY, eggTextPaint)
            canvas.drawText(msg, textX, textY - glowOff, eggTextPaint)
            canvas.drawText(msg, textX, textY + glowOff, eggTextPaint)

            eggTextPaint.color = Color.argb((150f * eggAlpha).toInt(), 90, 70, 14)
            canvas.drawText(msg, textX + dp(1f), textY + dp(1.5f), eggTextPaint)
            eggTextPaint.color = Color.argb((240f * eggAlpha).toInt(), 248, 230, 110)
            canvas.drawText(msg, textX, textY, eggTextPaint)
            canvas.restore()
        }

        if (attached && (snowEnabled || eggAlpha > 0f) && visibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }
}
