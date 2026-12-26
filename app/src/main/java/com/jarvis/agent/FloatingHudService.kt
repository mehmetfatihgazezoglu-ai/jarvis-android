package com.jarvis.agent

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

class FloatingHudService : Service() {

    enum class HudState {
        IDLE,
        LISTENING,
        ANALYZING,
        ACTING
    }

    companion object {
        private const val CHANNEL_ID = "jarvis_floating_hud"
        private const val NOTIFICATION_ID = 1002

        @Volatile
        var instance: FloatingHudService? = null
            private set

        fun isRunning(): Boolean = instance != null

        fun updateState(state: HudState, statusText: String) {
            instance?.applyHudState(state, statusText)
        }

        fun showTapFeedback(x: Float, y: Float) {
            instance?.triggerTapRipple(x, y)
        }

        suspend fun setOverlayTemporarilyHidden(hidden: Boolean) {
            val service = instance ?: return
            withContext(Dispatchers.Main.immediate) {
                val visibility = if (hidden) View.INVISIBLE else View.VISIBLE
                service.hudContainer?.visibility = visibility
                service.tapOverlayView?.visibility = visibility
                service.confirmContainer?.visibility = if (hidden) View.INVISIBLE else service.confirmVisibilityBeforeHide
            }
        }

        suspend fun requestUserConfirmation(message: String): Boolean {
            val service = instance ?: return false
            return service.showConfirmationDialog(message)
        }

        fun dismissConfirmationIfShowing() {
            instance?.dismissConfirmation(approved = false)
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var voiceManager: VoiceManager
    private lateinit var agentClient: GeminiAgentClient

    private val mainHandler = Handler(Looper.getMainLooper())

    private var hudContainer: LinearLayout? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var coreView: JarvisCoreView? = null
    private var statusTextView: TextView? = null

    private var tapOverlayView: TapFeedbackOverlayView? = null
    private var confirmContainer: LinearLayout? = null
    private var confirmVisibilityBeforeHide: Int = View.GONE
    private var pendingConfirmation: CompletableDeferred<Boolean>? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        createNotificationChannel()
        startHudForeground()

        voiceManager = VoiceManager(
            context = this,
            onCommandRecognized = { command ->
                applyHudState(HudState.ANALYZING, "\"$command\"")
                agentClient.startGoal(command)
            },
            onListeningChanged = { listening ->
                if (listening) {
                    applyHudState(HudState.LISTENING, "Sizi dinliyorum Efendim...")
                } else if (!agentClient.isTaskRunning()) {
                    applyHudState(HudState.IDLE, "Hazır")
                }
            },
            onErrorMessage = { error ->
                applyHudState(HudState.IDLE, error)
            }
        )

        agentClient = GeminiAgentClient(this, voiceManager)

        attachTapFeedbackLayer()
        attachFloatingHud()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        dismissConfirmation(approved = false)
        agentClient.shutdown()
        voiceManager.release()
        removeViewsSafely()
        instance = null
        super.onDestroy()
    }

    private fun startHudForeground() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("J.A.R.V.I.S. HUD")
            .setContentText("Yüzen kontrol çekirdeği aktif.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setSilent(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun attachTapFeedbackLayer() {
        val overlay = TapFeedbackOverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        tapOverlayView = overlay
        windowManager.addView(overlay, params)
    }

    private fun attachFloatingHud() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E609090B"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#3F3F46"))
            }
        }

        val core = JarvisCoreView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            contentDescription = "J.A.R.V.I.S. Sesli Komut Başlat"
        }

        val statusText = TextView(this).apply {
            text = "Hazır"
            setTextColor(Color.parseColor("#FAFAFA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
            }
            maxWidth = dp(165)
        }

        val stopButton = Button(this).apply {
            text = "DURDUR"
            isAllCaps = true
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DC2626"))
                cornerRadius = dp(6).toFloat()
            }
            setOnClickListener {
                voiceManager.stopListening()
                agentClient.emergencyStop(silent = false)
            }
        }

        root.addView(core)
        root.addView(statusText)
        root.addView(stopButton)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(120)
        }

        setupDragAndTapTouchListener(core, params, root)

        hudContainer = root
        hudParams = params
        coreView = core
        statusTextView = statusText

        windowManager.addView(root, params)
    }

    private fun setupDragAndTapTouchListener(
        dragHandle: View,
        params: WindowManager.LayoutParams,
        container: View
    ) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        dragHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        moved = true
                    }
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager.updateViewLayout(container, params)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        if (agentClient.isTaskRunning()) {
                            agentClient.emergencyStop(silent = false)
                        } else {
                            voiceManager.startListening()
                        }
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun applyHudState(state: HudState, statusText: String) {
        mainHandler.post {
            coreView?.setState(state)
            statusTextView?.text = statusText
        }
    }

    private fun triggerTapRipple(x: Float, y: Float) {
        mainHandler.post {
            tapOverlayView?.triggerRipple(x, y)
        }
    }

    private suspend fun showConfirmationDialog(message: String): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingConfirmation = deferred

        withContext(Dispatchers.Main.immediate) {
            removeConfirmView()

            val dialogCard = LinearLayout(this@FloatingHudService).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(20), dp(20), dp(20))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#09090B"))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.WHITE)
                }
            }

            val titleView = TextView(this@FloatingHudService).apply {
                text = "Kritik İşlem Onayı"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }

            val bodyView = TextView(this@FloatingHudService).apply {
                text = message
                setTextColor(Color.parseColor("#D4D4D8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, dp(10), 0, dp(18))
            }

            val buttonRow = LinearLayout(this@FloatingHudService).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }

            val cancelBtn = Button(this@FloatingHudService).apply {
                text = "İptal"
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#18181B"))
                    cornerRadius = dp(6).toFloat()
                    setStroke(dp(1), Color.parseColor("#52525B"))
                }
                setPadding(dp(18), dp(10), dp(18), dp(10))
                setOnClickListener { dismissConfirmation(approved = false) }
            }

            val approveBtn = Button(this@FloatingHudService).apply {
                text = "Onayla"
                isAllCaps = false
                setTextColor(Color.BLACK)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(6).toFloat()
                }
                setPadding(dp(20), dp(10), dp(20), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(10) }
                setOnClickListener { dismissConfirmation(approved = true) }
            }

            buttonRow.addView(cancelBtn)
            buttonRow.addView(approveBtn)

            dialogCard.addView(titleView)
            dialogCard.addView(bodyView)
            dialogCard.addView(buttonRow)

            val params = WindowManager.LayoutParams(
                dp(310),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_DIM_BEHIND,
                PixelFormat.TRANSLUCENT
            ).apply {
                dimAmount = 0.65f
                gravity = Gravity.CENTER
            }

            confirmContainer = dialogCard
            confirmVisibilityBeforeHide = View.VISIBLE
            windowManager.addView(dialogCard, params)
        }

        return deferred.await()
    }

    private fun dismissConfirmation(approved: Boolean) {
        mainHandler.post {
            removeConfirmView()
            pendingConfirmation?.complete(approved)
            pendingConfirmation = null
        }
    }

    private fun removeConfirmView() {
        confirmContainer?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        confirmContainer = null
        confirmVisibilityBeforeHide = View.GONE
    }

    private fun removeViewsSafely() {
        removeConfirmView()
        hudContainer?.let { runCatching { windowManager.removeView(it) } }
        tapOverlayView?.let { runCatching { windowManager.removeView(it) } }
        hudContainer = null
        tapOverlayView = null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "J.A.R.V.I.S. Yüzen HUD",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    /**
     * Dönen fütüristik J.A.R.V.I.S. Çekirdeği:
     * IDLE: sakin mavi | LISTENING: parlak turkuaz | ANALYZING: mor | ACTING: yanıp sönen camgöbeği
     */
    private class JarvisCoreView(context: Context) : View(context) {
        private var currentState: HudState = HudState.IDLE
        private var sweepAngleOffset = 0f
        private var pulseAlpha = 255

        private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            strokeCap = Paint.Cap.ROUND
        }

        private val innerCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.parseColor("#27272A")
        }

        private val arcBounds = RectF()

        private val rotationAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 2800L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                sweepAngleOffset = it.animatedValue as Float
                pulseAlpha = if (currentState == HudState.ACTING) {
                    val wave = kotlin.math.sin(Math.toRadians(sweepAngleOffset.toDouble() * 4))
                    (145 + (110 * wave)).toInt().coerceIn(70, 255)
                } else {
                    255
                }
                invalidate()
            }
            start()
        }

        fun setState(state: HudState) {
            currentState = state
            rotationAnimator.duration = when (state) {
                HudState.IDLE -> 3200L
                HudState.LISTENING -> 1400L
                HudState.ANALYZING -> 1100L
                HudState.ACTING -> 900L
            }
            invalidate()
        }

        override fun onDetachedFromWindow() {
            rotationAnimator.cancel()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val radius = (minOf(width, height) / 2f) - 6f

            val activeColor = when (currentState) {
                HudState.IDLE -> Color.parseColor("#38BDF8")       // Sakin mavi
                HudState.LISTENING -> Color.parseColor("#2DD4BF")  // Parlak turkuaz
                HudState.ANALYZING -> Color.parseColor("#A855F7")  // Mor
                HudState.ACTING -> Color.parseColor("#22D3EE")     // Yanıp sönen camgöbeği
            }

            canvas.drawCircle(cx, cy, radius, framePaint)

            outerRingPaint.color = activeColor
            outerRingPaint.alpha = pulseAlpha
            arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
            canvas.drawArc(arcBounds, sweepAngleOffset, 110f, false, outerRingPaint)
            canvas.drawArc(arcBounds, sweepAngleOffset + 180f, 110f, false, outerRingPaint)

            innerCorePaint.color = activeColor
            innerCorePaint.alpha = (pulseAlpha * 0.85f).toInt()
            canvas.drawCircle(cx, cy, radius * 0.34f, innerCorePaint)
        }
    }

    /**
     * 0.5 saniyelik neon mavi dokunma halkası görsel geri bildirim katmanı.
     */
    private class TapFeedbackOverlayView(context: Context) : View(context) {
        private var tapX = -1f
        private var tapY = -1f
        private var progress = 1f
        private var animator: ValueAnimator? = null

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 8f
            color = Color.parseColor("#38BDF8")
        }

        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#38BDF8")
        }

        fun triggerRipple(x: Float, y: Float) {
            tapX = x
            tapY = y
            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 500L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (tapX < 0f || tapY < 0f || progress >= 1f) return

            val alpha = ((1f - progress) * 255).toInt().coerceIn(0, 255)
            val radius = 18f + (progress * 74f)

            ringPaint.alpha = alpha
            dotPaint.alpha = (alpha * 0.45f).toInt()

            canvas.drawCircle(tapX, tapY, radius, ringPaint)
            canvas.drawCircle(tapX, tapY, 12f * (1f - progress * 0.5f), dotPaint)
        }
    }
}
