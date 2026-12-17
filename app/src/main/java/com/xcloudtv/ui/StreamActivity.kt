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
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.xcloudtv.api.XCloudApiClient
import com.xcloudtv.auth.AuthRepository
import com.xcloudtv.input.GamepadInputHandler
import com.xcloudtv.webrtc.StreamStats
import com.xcloudtv.webrtc.XCloudWebRtcClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.webrtc.SurfaceViewRenderer
import java.util.Locale

/**
 * Full-screen zero-WebView native xCloud stream activity.
 * Renders directly onto a hardware SurfaceViewRenderer with a live minimal DT/FPS/PING HUD.
 * Hold View + Menu (Select + Start) or press TV remote Back to toggle the overlay menu.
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
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val api = XCloudApiClient()

    private lateinit var surfaceView: SurfaceViewRenderer
    private lateinit var hudView: TextView
    private lateinit var statusView: TextView
    private lateinit var menuOverlay: LinearLayout
    private lateinit var inputHandler: GamepadInputHandler

    private var webrtcClient: XCloudWebRtcClient? = null
    private var host = ""
    private var gsToken = ""
    private var sessionPath: String? = null
    private var hudVisible = true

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

        inputHandler = GamepadInputHandler(stickDeadzone = 0.06f) {
            runOnUiThread { toggleMenuOverlay() }
        }

        buildUi(titleName)

        val client = XCloudWebRtcClient(
            context = this,
            api = api,
            scope = scope,
            renderer = surfaceView,
            inputHandler = inputHandler,
            width = width,
            height = height,
            maxBitrateKbps = bitrateKbps,
            isHudEnabled = { hudVisible },
            onStatus = { msg -> runOnUiThread { updateStatus(msg) } },
            onStats = { stats -> runOnUiThread { renderHud(stats) } },
            onDisconnected = { reason ->
                runOnUiThread {
                    updateStatus(reason)
                    menuOverlay.visibility = View.VISIBLE
                }
            },
        )
        client.initRenderer()
        webrtcClient = client

        val authRepo = AuthRepository(this)
        scope.launch {
            try {
                updateStatus("Launching $titleName (${width}x${height} @ ${bitrateKbps / 1000}M)...")
                val session = api.startCloudSession(host, gsToken, titleId, width, height)
                sessionPath = session.sessionPath
                api.waitForProvisioned(
                    host = host,
                    gsToken = gsToken,
                    sessionPath = session.sessionPath,
                    fetchMsalTransferToken = { authRepo.getMsalTransferToken() },
                ) { s ->
                    runOnUiThread { updateStatus(s) }
                }
                client.connect(host, gsToken, session.sessionPath)
            } catch (e: Exception) {
                Log.e(TAG, "Stream startup failed", e)
                updateStatus("Failed: ${e.message}")
                menuOverlay.visibility = View.VISIBLE
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (menuOverlay.visibility == View.VISIBLE) {
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
                toggleMenuOverlay()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // Let physical gamepad keys go straight to xCloud (including B button, which Android maps to BACK if unhandled)
        if (inputHandler.isGamepadSource(event.source) && inputHandler.onKeyEvent(event)) {
            return true
        }
        // TV remote Back opens our native menu overlay
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
            toggleMenuOverlay()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (menuOverlay.visibility != View.VISIBLE && inputHandler.onGenericMotionEvent(event)) {
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        val path = sessionPath
        webrtcClient?.close()
        if (path != null) {
            CoroutineScope(Dispatchers.IO).launch {
                api.stopSession(host, gsToken, path)
            }
        }
        scope.cancel()
    }

    private fun buildUi(titleName: String) {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        surfaceView = SurfaceViewRenderer(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
            holder.addCallback(object : SurfaceHolder.Callback {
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
            })
        }
        root.addView(surfaceView)

        // Minimal top-right telemetry HUD
        hudView = TextView(this).apply {
            text = "NATIVE • Connecting..."
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E2E8F0"))
            setBackgroundColor(Color.parseColor("#99000000"))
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

        // Center connection status banner
        statusView = TextView(this).apply {
            text = "Starting $titleName..."
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#CC0F172A"))
            setPadding(dp(24), dp(14), dp(24), dp(14))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        root.addView(statusView)

        // Overlay menu (View + Menu chord or TV Back)
        menuOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#DD0F172A"))
            setPadding(dp(28), dp(22), dp(28), dp(22))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                dp(360),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }

        val menuTitle = TextView(this).apply {
            text = "$titleName\n(View + Menu to toggle)"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#34D399"))
            setPadding(0, 0, 0, dp(14))
        }
        menuOverlay.addView(menuTitle)

        menuOverlay.addView(makeMenuButton("Resume") { toggleMenuOverlay() })
        menuOverlay.addView(makeMenuButton("Toggle Stats HUD") {
            hudVisible = !hudVisible
            hudView.visibility = if (hudVisible) View.VISIBLE else View.GONE
            toggleMenuOverlay()
        })
        menuOverlay.addView(makeMenuButton("Request Keyframe") {
            webrtcClient?.requestKeyframe()
            toggleMenuOverlay()
        })
        menuOverlay.addView(makeMenuButton("Exit Stream") { finish() })

        root.addView(menuOverlay)
        setContentView(root)
    }

    private fun toggleMenuOverlay() {
        val show = menuOverlay.visibility != View.VISIBLE
        menuOverlay.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            menuOverlay.getChildAt(1)?.requestFocus()
        }
    }

    private fun updateStatus(msg: String) {
        if (msg.isBlank()) {
            statusView.visibility = View.GONE
        } else {
            statusView.text = msg
            statusView.visibility = View.VISIBLE
        }
    }

    private fun renderHud(s: StreamStats) {
        if (!hudVisible) return
        val total = s.framesDecoded + s.framesDropped
        val dropPct = if (total > 0) (s.framesDropped * 100.0 / total) else 0.0
        val llTag = if (s.lowLatencyActive) "LL:ON" else "LL:OFF"
        val decShort = s.decoderName.ifBlank { "hw" }.take(22)
        hudView.text = String.format(
            Locale.US,
            "%s (%s) | %dx%d | DT %.1fms | JB %.1fms | FPS %.0f | PING %.0fms | %.1fM | FL %.1f%%",
            decShort,
            llTag,
            s.width,
            s.height,
            s.decodeTimeMs,
            s.jitterBufMs,
            s.fps,
            s.pingMs,
            s.bitrateMbps,
            dropPct,
        )
    }

    private fun makeMenuButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#1E293B"))
                setStroke(dp(1), Color.parseColor("#475569"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
            setOnFocusChangeListener { v, hasFocus ->
                v.background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor(if (hasFocus) "#14532D" else "#1E293B"))
                    setStroke(dp(if (hasFocus) 3 else 1), Color.parseColor(if (hasFocus) "#34D399" else "#475569"))
                }
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
