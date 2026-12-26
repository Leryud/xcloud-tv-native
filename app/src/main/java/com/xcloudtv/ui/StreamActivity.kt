package com.xcloudtv.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.xcloudtv.api.XCloudApiClient
import com.xcloudtv.audio.AudioRoute
import com.xcloudtv.audio.AudioRouteController
import com.xcloudtv.auth.AuthRepository
import com.xcloudtv.input.GamepadInputHandler
import com.xcloudtv.telemetry.TelemetryServer
import com.xcloudtv.webrtc.DirectSurfaceH264Decoder
import com.xcloudtv.webrtc.DirectSurfaceProvider
import com.xcloudtv.webrtc.StreamStats
import com.xcloudtv.webrtc.XCloudWebRtcClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.SurfaceViewRenderer
import java.util.Locale

/**
 * Full-screen zero-WebView native xCloud stream activity.
 * Renders directly onto a hardware SurfaceViewRenderer with a toggleable minimal HUD,
 * polished dark-glass overlay menu, and graceful session teardown (both on in-game quit
 * and via View + Menu -> Quit & End Cloud Session).
 */
class StreamActivity : AppCompatActivity() {
    companion object {
        private const val TAG = "XCloudStream"
        const val EXTRA_HOST = "host"
        const val EXTRA_GS_TOKEN = "gs_token"
        const val EXTRA_TITLE_ID = "title_id"
        const val EXTRA_TITLE_NAME = "title_name"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_BITRATE_KBPS = "bitrate_kbps"
        const val EXTRA_PREFER_HIGH_PROFILE = "prefer_high_profile"
        const val EXTRA_LOCAL_COOP = "local_coop"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val api = XCloudApiClient()

    private var surfaceViewRenderer: SurfaceViewRenderer? = null
    private var directSurfaceView: SurfaceView? = null
    private var directSurfaceProvider: DirectSurfaceProvider? = null
    private lateinit var hudView: TextView
    private lateinit var statusCard: LinearLayout
    private lateinit var statusSpinner: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var statusSubtext: TextView
    private lateinit var menuOverlay: LinearLayout
    private lateinit var menuStatsView: TextView
    private lateinit var hudToggleBtn: Button
    private lateinit var audioRouteBtn: Button
    private lateinit var coopToggleBtn: Button
    private lateinit var inputHandler: GamepadInputHandler
    private lateinit var audioRouteController: AudioRouteController

    private var webrtcClient: XCloudWebRtcClient? = null
    private var telemetryServer: TelemetryServer? = null
    private var host = ""
    private var gsToken = ""
    private var sessionPath: String? = null
    private var hudVisible = true
    private var localCoopEnabled = false
    private var audioRoute = AudioRoute.PROJECTOR
    private var exiting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching { window.setSustainedPerformanceMode(true) }

        host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        gsToken = intent.getStringExtra(EXTRA_GS_TOKEN).orEmpty()
        val titleId = intent.getStringExtra(EXTRA_TITLE_ID).orEmpty()
        val titleName = intent.getStringExtra(EXTRA_TITLE_NAME).orEmpty()
        val width = intent.getIntExtra(EXTRA_WIDTH, 1920)
        val height = intent.getIntExtra(EXTRA_HEIGHT, 1080)
        val bitrateKbps = intent.getIntExtra(EXTRA_BITRATE_KBPS, 12000)
        val preferHighProfile = intent.getBooleanExtra(EXTRA_PREFER_HIGH_PROFILE, false)
        localCoopEnabled = intent.getBooleanExtra(EXTRA_LOCAL_COOP, false)

        inputHandler = GamepadInputHandler(
            stickDeadzone = 0.02f,
            localCoopEnabled = localCoopEnabled,
        ) {
            runOnUiThread { if (!exiting) toggleMenuOverlay() }
        }
        audioRouteController = AudioRouteController(this)
        audioRoute = audioRouteController.getSavedRoute()

        buildUi(titleName)
        scope.launch { audioRouteController.syncSavedRoute() }

        val telemetry = TelemetryServer(
            context = this,
            onRequestKeyframe = { webrtcClient?.requestKeyframe() },
            onSetHudVisible = { visible ->
                runOnUiThread {
                    hudVisible = visible
                    hudView.visibility = if (visible) View.VISIBLE else View.GONE
                    hudToggleBtn.text = if (visible) "Hide Stats HUD" else "Show Stats HUD"
                }
            },
            onForceStatsSample = { done -> webrtcClient?.sampleStatsNow(done) },
            onSetAudioRoute = { routeId ->
                val target = AudioRoute.fromId(routeId)
                scope.launch { applyAudioRoute(target, closeMenu = false) }
            },
            getAudioRoute = { audioRoute.id },
        )
        telemetry.start()
        telemetryServer = telemetry

        val client = XCloudWebRtcClient(
            context = this,
            api = api,
            scope = scope,
            renderer = surfaceViewRenderer,
            directSurfaceProvider = directSurfaceProvider,
            inputHandler = inputHandler,
            width = width,
            height = height,
            maxBitrateKbps = bitrateKbps,
            preferHighProfile = preferHighProfile,
            isHudEnabled = { hudVisible || menuOverlay.visibility == View.VISIBLE },
            telemetryServer = telemetry,
            onStatus = { msg -> runOnUiThread { updateStatus(msg) } },
            onStats = { stats -> runOnUiThread { renderHud(stats) } },
            onSessionEnded = { reason, graceful ->
                runOnUiThread {
                    if (exiting) return@runOnUiThread
                    if (graceful) {
                        // In-game quit (or cloud session closed cleanly): smoothly return to library
                        exiting = true
                        menuOverlay.visibility = View.GONE
                        updateStatus(reason, "Returning to library...", showSpinner = true)
                        scope.launch {
                            webrtcClient?.close()
                            delay(850L)
                            finish()
                        }
                    } else {
                        updateStatus(reason, "Press Back or choose Exit below", showSpinner = false)
                        menuOverlay.visibility = View.VISIBLE
                        menuOverlay.getChildAt(2)?.requestFocus()
                    }
                }
            },
        )
        client.initRenderer()
        webrtcClient = client

        val authRepo = AuthRepository(this)
        scope.launch {
            try {
                updateStatus(
                    "Launching $titleName",
                    "${width}x${height} @ ${bitrateKbps / 1000} Mbps  •  Press Back to cancel",
                    showSpinner = true,
                )
                val session = api.startCloudSession(host, gsToken, titleId, width, height)
                sessionPath = session.sessionPath
                api.waitForProvisioned(
                    host = host,
                    gsToken = gsToken,
                    sessionPath = session.sessionPath,
                    fetchMsalTransferToken = { authRepo.getMsalTransferToken() },
                ) { s ->
                    runOnUiThread { updateStatus(s, "Press Back or View+Menu to cancel", showSpinner = true) }
                }
                client.connect(host, gsToken, session.sessionPath)
            } catch (e: Exception) {
                if (exiting) return@launch
                Log.e(TAG, "Stream startup failed", e)
                updateStatus("Failed to start stream", e.message.orEmpty(), showSpinner = false)
                menuOverlay.visibility = View.VISIBLE
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (exiting) return true

        if (menuOverlay.visibility == View.VISIBLE) {
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
                toggleMenuOverlay()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // Physical gamepad keys go straight to xCloud (including B button, which Android maps to BACK if unhandled)
        if (inputHandler.isGamepadSource(event.source) && inputHandler.onKeyEvent(event)) {
            return true
        }
        // TV remote Back opens our native menu overlay (or exits cleanly if still connecting)
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
            toggleMenuOverlay()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (!exiting && menuOverlay.visibility != View.VISIBLE && inputHandler.onGenericMotionEvent(event)) {
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        val path = sessionPath
        sessionPath = null
        telemetryServer?.stop()
        webrtcClient?.close()
        if (path != null) {
            CoroutineScope(Dispatchers.IO).launch {
                api.stopSession(host, gsToken, path)
            }
        }
        scope.cancel()
    }

    private fun quitStreamGracefully() {
        if (exiting) return
        exiting = true
        menuOverlay.visibility = View.GONE
        updateStatus("Ending cloud session...", "Cleaning up stream & freeing cloud blade", showSpinner = true)
        val path = sessionPath
        sessionPath = null
        scope.launch {
            webrtcClient?.close()
            if (path != null) {
                withTimeoutOrNull(1500L) {
                    api.stopSession(host, gsToken, path)
                }
            }
            finish()
        }
    }

    private fun buildUi(titleName: String) {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // Never call MediaCodecList synchronously on the Main UI thread (can block 10s+ under flash I/O -> ANR).
        // MainActivity pre-warms the cache on Dispatchers.IO; if not yet scanned, default to plain SurfaceView.
        val useDirectSurface = if (DirectSurfaceH264Decoder.isHardwareAvcScanned()) {
            DirectSurfaceH264Decoder.getCachedHardwareAvcDecoderName() != null
        } else {
            true
        }
        val frameRateCallback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        holder.surface.setFrameRate(
                            60f,
                            Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                            Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                        )
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        holder.surface.setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                    }
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        }

        if (useDirectSurface) {
            val provider = DirectSurfaceProvider { videoW, videoH ->
                runOnUiThread { fitDirectSurfaceAspectRatio(root, videoW, videoH) }
            }
            directSurfaceProvider = provider
            val sv = SurfaceView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER,
                )
                holder.addCallback(frameRateCallback)
                holder.addCallback(provider)
            }
            directSurfaceView = sv
            root.addView(sv)
            Log.i(TAG, "Using zero-copy DirectSurfaceH264Decoder on plain SurfaceView (no EGL/GPU blit)")
        } else {
            val svr = SurfaceViewRenderer(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER,
                )
                holder.addCallback(frameRateCallback)
            }
            surfaceViewRenderer = svr
            root.addView(svr)
            Log.i(TAG, "Falling back to WebRTC SurfaceViewRenderer (no hardware AVC decoder found)")
        }

        // Minimal rounded top-right telemetry pill
        hudView = TextView(this).apply {
            text = "NATIVE • Connecting..."
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E2E8F0"))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#AA0B0F19"))
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = dp(10)
                rightMargin = dp(12)
            }
        }
        root.addView(hudView)

        // Center dark-glass status / loading card
        statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#E6101624"))
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            setPadding(dp(32), dp(22), dp(32), dp(22))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        statusSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                bottomMargin = dp(12)
            }
        }
        statusText = TextView(this).apply {
            text = "Starting $titleName..."
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
            gravity = Gravity.CENTER
        }
        statusSubtext = TextView(this).apply {
            text = "Press Back or View+Menu to cancel"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        statusCard.addView(statusSpinner)
        statusCard.addView(statusText)
        statusCard.addView(statusSubtext)
        root.addView(statusCard)

        // Polished dark-glass overlay menu (View + Menu chord or TV Back)
        menuOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#EE0F1522"))
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            elevation = dp(14).toFloat()
            setPadding(dp(28), dp(22), dp(28), dp(20))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                dp(400),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }

        val menuTitle = TextView(this).apply {
            text = titleName
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#34D399"))
        }
        menuOverlay.addView(menuTitle)

        menuStatsView = TextView(this).apply {
            text = "View + Menu to toggle overlay"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(16))
        }
        menuOverlay.addView(menuStatsView)

        menuOverlay.addView(makeMenuButton("Resume Game") { toggleMenuOverlay() })
        menuOverlay.addView(makeMenuButton("Open Xbox Guide  (Save / Quit in Game)") {
            toggleMenuOverlay()
            webrtcClient?.sendXboxGuideTap()
        })
        hudToggleBtn = makeMenuButton("Hide Stats HUD") {
            hudVisible = !hudVisible
            hudView.visibility = if (hudVisible) View.VISIBLE else View.GONE
            hudToggleBtn.text = if (hudVisible) "Hide Stats HUD" else "Show Stats HUD"
            toggleMenuOverlay()
        }
        menuOverlay.addView(hudToggleBtn)
        audioRouteBtn = makeMenuButton(audioMenuLabel(audioRoute)) {
            scope.launch { applyAudioRoute(audioRoute.toggled(), closeMenu = false) }
        }
        menuOverlay.addView(audioRouteBtn)
        coopToggleBtn = makeMenuButton(coopMenuLabel(localCoopEnabled)) {
            localCoopEnabled = !localCoopEnabled
            coopToggleBtn.text = coopMenuLabel(localCoopEnabled)
            getSharedPreferences("xcloud_tv_prefs", MODE_PRIVATE)
                .edit()
                .putBoolean("local_coop", localCoopEnabled)
                .apply()
            webrtcClient?.setLocalCoopEnabled(localCoopEnabled)
            menuStatsView.text = if (localCoopEnabled) {
                "Local Co-op 2P ON — press any button on each pad"
            } else {
                "Single-player 1P mode active"
            }
        }
        menuOverlay.addView(coopToggleBtn)
        menuOverlay.addView(makeMenuButton("Reconnect Xbox Controller (~6s)") {
            scope.launch {
                menuStatsView.text = "Signaling Mac relay to recycle Xbox USB..."
                val (ok, msg) = audioRouteController.recycleUsbController()
                menuStatsView.text = msg
                if (ok) {
                    delay(7500L)
                    val st = audioRouteController.queryRelayStatus()
                    menuStatsView.text = if (st.usbHealthy) {
                        "Xbox Controller Ready! Press Back to resume"
                    } else {
                        st.shortBadge()
                    }
                }
            }
        })
        menuOverlay.addView(makeMenuButton("Request Keyframe") {
            webrtcClient?.requestKeyframe()
            toggleMenuOverlay()
        })
        menuOverlay.addView(makeMenuButton("Quit & End Cloud Session", destructive = true) {
            quitStreamGracefully()
        })

        root.addView(menuOverlay)
        setContentView(root)
    }

    private fun coopMenuLabel(enabled: Boolean): String =
        if (enabled) "Local Co-op: 2P ON  (Switch to 1P)" else "Local Co-op: 1P  (Enable 2P)"

    private fun audioMenuLabel(route: AudioRoute): String =
        if (route == AudioRoute.MAC) {
            "Audio: Mac  (Switch to Projector)"
        } else {
            "Audio: Projector  (Switch to Mac)"
        }

    private suspend fun applyAudioRoute(target: AudioRoute, closeMenu: Boolean) {
        audioRoute = target
        audioRouteBtn.text = audioMenuLabel(target)
        val result = audioRouteController.setAndApplyRoute(target)
        menuStatsView.text = result.detail
        if (closeMenu && menuOverlay.visibility == View.VISIBLE) {
            toggleMenuOverlay()
        }
    }

    private fun toggleMenuOverlay() {
        val show = menuOverlay.visibility != View.VISIBLE
        menuOverlay.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            menuOverlay.getChildAt(2)?.requestFocus()
        }
    }

    private fun updateStatus(msg: String, sub: String = "", showSpinner: Boolean = true) {
        if (msg.isBlank()) {
            statusCard.visibility = View.GONE
        } else {
            statusText.text = msg
            statusSubtext.text = sub
            statusSubtext.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE
            statusSpinner.visibility = if (showSpinner) View.VISIBLE else View.GONE
            statusCard.visibility = View.VISIBLE
        }
    }

    private fun fitDirectSurfaceAspectRatio(root: FrameLayout, videoW: Int, videoH: Int) {
        val sv = directSurfaceView ?: return
        val rootW = root.width
        val rootH = root.height
        if (rootW <= 0 || rootH <= 0 || videoW <= 0 || videoH <= 0) return

        val videoAspect = videoW.toFloat() / videoH.toFloat()
        val rootAspect = rootW.toFloat() / rootH.toFloat()
        val (targetW, targetH) = if (kotlin.math.abs(videoAspect - rootAspect) < 0.02f) {
            ViewGroup.LayoutParams.MATCH_PARENT to ViewGroup.LayoutParams.MATCH_PARENT
        } else if (videoAspect > rootAspect) {
            rootW to (rootW / videoAspect).toInt()
        } else {
            (rootH * videoAspect).toInt() to rootH
        }

        val lp = sv.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            sv.layoutParams = lp
        }
    }

    private fun renderHud(s: StreamStats) {
        val modeTag = buildString {
            append(
                when {
                    s.directSurface && s.lowLatencyActive -> "ZC+LL"
                    s.directSurface -> "ZC"
                    s.lowLatencyActive -> "LL:ON"
                    else -> "LL:OFF"
                },
            )
            if (localCoopEnabled) append("•2P")
        }
        val decShort = s.decoderName.ifBlank { "hw" }.take(22)
        val line = String.format(
            Locale.US,
            "%s (%s) | %dx%d | DT %.1fms | JB %.1fms | FPS %.0f | PING %.0fms | %.1fM | FL %.1f%%",
            decShort,
            modeTag,
            s.width,
            s.height,
            s.decodeTimeMs,
            s.jitterBufMs,
            s.fps,
            s.pingMs,
            s.bitrateMbps,
            s.rollingDropPct,
        )
        if (hudVisible) hudView.text = line
        menuStatsView.text = String.format(
            Locale.US,
            "%s • DT %.1fms • PROC %.1fms • %.0f FPS • PING %.0fms",
            modeTag,
            s.decodeTimeMs,
            s.processingDelayMs,
            s.fps,
            s.pingMs,
        )
    }

    private fun makeMenuButton(label: String, destructive: Boolean = false, onClick: () -> Unit): Button {
        val normalBg = if (destructive) "#24161B" else "#1A2233"
        val focusBg = if (destructive) "#7F1D1D" else "#14532D"
        val focusStroke = if (destructive) "#F87171" else "#34D399"
        val normalStroke = if (destructive) "#4C1D24" else "#334155"

        fun bg(focused: Boolean) = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor(if (focused) focusBg else normalBg))
            setStroke(dp(if (focused) 2 else 1), Color.parseColor(if (focused) focusStroke else normalStroke))
        }

        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14.5f
            setTextColor(Color.parseColor(if (destructive) "#FCA5A5" else "#F8FAFC"))
            background = bg(false)
            setPadding(dp(16), dp(11), dp(16), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(9) }
            setOnFocusChangeListener { v, hasFocus ->
                v.background = bg(hasFocus)
                v.scaleX = if (hasFocus) 1.02f else 1.0f
                v.scaleY = if (hasFocus) 1.02f else 1.0f
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
