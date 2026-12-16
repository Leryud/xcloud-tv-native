package com.xcloudtv.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xcloudtv.api.CloudTitle
import com.xcloudtv.api.XCloudApiClient
import com.xcloudtv.auth.AuthRepository
import com.xcloudtv.auth.XCloudSessionAuth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Ultra-lightweight native Android TV launcher & Device Code login UI (zero WebView).
 * Programmatically built Android Views keep startup under 200ms and RAM ~25MB on 32-bit ARM.
 */
class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var authRepo: AuthRepository
    private val api = XCloudApiClient()

    private var sessionAuth: XCloudSessionAuth? = null
    private var use1080p: Boolean = true // Default 1080p60 @ 12 Mbps; toggleable to 720p60 @ 8 Mbps
    private var authJob: Job? = null

    private lateinit var rootLayout: LinearLayout
    private lateinit var headerStatus: TextView
    private lateinit var resToggleBtn: Button
    private lateinit var regionToggleBtn: Button
    private lateinit var signOutBtn: Button
    private lateinit var authPanel: LinearLayout
    private lateinit var authCodeText: TextView
    private lateinit var authHintText: TextView
    private lateinit var recyclerView: RecyclerView

    private val titleAdapter = TitleAdapter { title -> launchGame(title) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        authRepo = AuthRepository(this)
        buildUi()
        startAuthFlow()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun buildUi() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F1117"))
            setPadding(dp(36), dp(24), dp(36), dp(24))
        }

        // Top control bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }

        val appTitle = TextView(this).apply {
            text = "xCloud Native TV"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#10B981"))
        }
        topBar.addView(appTitle)

        headerStatus = TextView(this).apply {
            text = "  •  Initializing..."
            textSize = 15f
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(headerStatus)

        resToggleBtn = makeTopButton("1080p • 12M") {
            use1080p = !use1080p
            resToggleBtn.text = if (use1080p) "1080p • 12M" else "720p • 8M"
        }
        topBar.addView(resToggleBtn)

        regionToggleBtn = makeTopButton("Region: Auto") {
            cycleRegion()
        }
        topBar.addView(regionToggleBtn)

        signOutBtn = makeTopButton("Sign Out") {
            authRepo.clearAuth()
            sessionAuth = null
            startAuthFlow()
        }
        topBar.addView(signOutBtn)

        rootLayout.addView(topBar)

        // Device Code Auth Panel
        authPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            visibility = View.GONE
        }
        authHintText = TextView(this).apply {
            text = "Open microsoft.com/devicelogin on your Mac or phone and enter:"
            textSize = 19f
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
        }
        authCodeText = TextView(this).apply {
            text = "--------"
            textSize = 52f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
            setPadding(0, dp(20), 0, dp(20))
            gravity = Gravity.CENTER
        }
        authPanel.addView(authHintText)
        authPanel.addView(authCodeText)
        rootLayout.addView(authPanel)

        // Game Grid
        recyclerView = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 4)
            adapter = titleAdapter
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            visibility = View.GONE
        }
        rootLayout.addView(recyclerView)

        setContentView(rootLayout)
    }

    private fun startAuthFlow() {
        authJob?.cancel()
        authJob = scope.launch {
            recyclerView.visibility = View.GONE
            authPanel.visibility = View.GONE

            if (authRepo.hasSavedRefreshToken()) {
                headerStatus.text = "  •  Signing in silently..."
                try {
                    val auth = authRepo.refreshAndLogin()
                    onAuthenticated(auth)
                    return@launch
                } catch (e: Exception) {
                    headerStatus.text = "  •  Session expired (${e.message}), requesting new code..."
                }
            }

            try {
                headerStatus.text = "  •  Requesting Microsoft Device Code..."
                val dc = authRepo.startDeviceCodeAuth()
                authPanel.visibility = View.VISIBLE
                authHintText.text = "Open ${dc.verificationUri} on your Mac or phone and enter:"
                authCodeText.text = dc.userCode
                headerStatus.text = "  •  Waiting for browser approval..."

                val auth = authRepo.pollDeviceCodeAndLogin(dc)
                onAuthenticated(auth)
            } catch (e: Exception) {
                headerStatus.text = "  •  Auth error: ${e.message}"
                authPanel.visibility = View.VISIBLE
                authCodeText.text = "ERROR"
                authHintText.text = "${e.message}\nPress Sign Out / Retry to request a new code."
            }
        }
    }

    private suspend fun onAuthenticated(auth: XCloudSessionAuth) {
        sessionAuth = auth
        authPanel.visibility = View.GONE
        updateRegionLabel()
        headerStatus.text = "  •  Loading Cloud Gaming library..."

        try {
            val titles = api.fetchTitles(auth.host, auth.gsToken) { partial ->
                runOnUiThread {
                    titleAdapter.submit(partial)
                    recyclerView.visibility = View.VISIBLE
                    headerStatus.text = "  •  ${partial.size} recent titles (loading full catalog...)"
                    recyclerView.post {
                        recyclerView.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    }
                }
            }
            titleAdapter.submit(titles)
            recyclerView.visibility = View.VISIBLE
            headerStatus.text = "  •  ${titles.size} titles ready (${auth.host.substringBefore('.')})"
            if (recyclerView.focusedChild == null) {
                recyclerView.post {
                    recyclerView.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                }
            }
        } catch (e: Exception) {
            headerStatus.text = "  •  Failed loading titles: ${e.message}"
        }
    }

    private fun cycleRegion() {
        val auth = sessionAuth ?: return
        if (auth.regions.isEmpty()) return
        val curIdx = auth.regions.indexOfFirst { it.baseUri == auth.host }
        val next = auth.regions[(curIdx + 1) % auth.regions.size]
        authRepo.setPreferredRegionHost(next.baseUri)
        sessionAuth = auth.copy(host = next.baseUri)
        updateRegionLabel()
    }

    private fun updateRegionLabel() {
        val auth = sessionAuth ?: return
        val name = auth.regions.firstOrNull { it.baseUri == auth.host }?.name ?: auth.host.substringBefore('.')
        regionToggleBtn.text = "Region: $name"
    }

    private fun launchGame(title: CloudTitle) {
        val auth = sessionAuth ?: return
        val intent = Intent(this, StreamActivity::class.java).apply {
            putExtra(StreamActivity.EXTRA_HOST, auth.host)
            putExtra(StreamActivity.EXTRA_GS_TOKEN, auth.gsToken)
            putExtra(StreamActivity.EXTRA_TITLE_ID, title.titleId)
            putExtra(StreamActivity.EXTRA_TITLE_NAME, title.name)
            putExtra(StreamActivity.EXTRA_WIDTH, if (use1080p) 1920 else 1280)
            putExtra(StreamActivity.EXTRA_HEIGHT, if (use1080p) 1080 else 720)
            putExtra(StreamActivity.EXTRA_BITRATE_KBPS, if (use1080p) 12000 else 8000)
        }
        startActivity(intent)
    }

    private fun makeTopButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = makeCardBg(focused = false, accent = "#1E293B")
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(10) }
            setOnFocusChangeListener { v, hasFocus ->
                v.background = makeCardBg(focused = hasFocus, accent = "#1E293B")
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeCardBg(focused: Boolean, accent: String = "#181C26"): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor(if (focused) "#14532D" else accent))
            setStroke(dp(if (focused) 3 else 1), Color.parseColor(if (focused) "#34D399" else "#334155"))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private inner class TitleAdapter(
        private val onSelect: (CloudTitle) -> Unit,
    ) : RecyclerView.Adapter<TitleAdapter.VH>() {

        private var items: List<CloudTitle> = emptyList()

        fun submit(list: List<CloudTitle>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = FrameLayout(parent.context).apply {
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                clipToOutline = true
                background = makeCardBg(focused = false)
                setPadding(dp(3), dp(3), dp(3), dp(3))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(148),
                ).apply {
                    setMargins(dp(7), dp(7), dp(7), dp(7))
                }
            }

            val img = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#181C26"))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
            card.addView(img)

            val label = TextView(parent.context).apply {
                textSize = 13f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F8FAFC"))
                setBackgroundColor(Color.parseColor("#BB0B0F19"))
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM,
                )
            }
            card.addView(label)

            return VH(card, img, label)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.label.text = if (item.isRecent) "★ ${item.name}" else item.name
            CoverImageLoader.load(scope, holder.image, item.imageUrl)
            holder.card.setOnFocusChangeListener { v, hasFocus ->
                v.background = makeCardBg(focused = hasFocus)
                v.scaleX = if (hasFocus) 1.05f else 1.0f
                v.scaleY = if (hasFocus) 1.05f else 1.0f
                v.elevation = if (hasFocus) dp(8).toFloat() else 0f
            }
            holder.card.setOnClickListener { onSelect(item) }
        }

        override fun getItemCount(): Int = items.size

        inner class VH(
            val card: FrameLayout,
            val image: ImageView,
            val label: TextView,
        ) : RecyclerView.ViewHolder(card)
    }
}
