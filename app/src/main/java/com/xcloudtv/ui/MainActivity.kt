package com.xcloudtv.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xcloudtv.api.CloudTitle
import com.xcloudtv.api.XCloudApiClient
import com.xcloudtv.audio.AudioRoute
import com.xcloudtv.audio.AudioRouteController
import com.xcloudtv.auth.AuthRepository
import com.xcloudtv.auth.XCloudSessionAuth
import com.xcloudtv.webrtc.DirectSurfaceH264Decoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

enum class StreamQualityPreset(
    val id: String,
    val label: String,
    val width: Int,
    val height: Int,
    val bitrateKbps: Int,
    val preferHighProfile: Boolean,
) {
    P1080_FAST("1080p_fast", "1080p Fast • 12M", 1920, 1080, 12000, preferHighProfile = false),
    P1080_CRISP("1080p_crisp", "1080p Crisp • 15M", 1920, 1080, 15000, preferHighProfile = true),
    P1080_HQ("1080p_hq", "1080p HQ • 20M", 1920, 1080, 20000, preferHighProfile = true),
    P1440_MAX("1440p_max", "1440p Max • 25M", 2560, 1440, 25000, preferHighProfile = true),
    P720_FAST("720p_fast", "720p Ultra • 8M", 1280, 720, 8000, preferHighProfile = false);

    fun next(): StreamQualityPreset {
        val all = values()
        return all[(ordinal + 1) % all.size]
    }

    companion object {
        fun fromId(raw: String?): StreamQualityPreset =
            values().firstOrNull { it.id == raw } ?: P1080_FAST
    }
}

/**
 * Ultra-lightweight native Android TV launcher & Device Code login UI (zero WebView).
 * Includes instant search, persistent Favorites (toggle with Y button or long-press),
 * resolution/bitrate toggle, and region selector.
 */
class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var authRepo: AuthRepository
    private lateinit var favoritesStore: FavoritesStore
    private lateinit var audioRouteController: AudioRouteController
    private val api = XCloudApiClient()

    private var sessionAuth: XCloudSessionAuth? = null
    private var allTitles: List<CloudTitle> = emptyList()
    private var favoriteIds: Set<String> = emptySet()
    private var filterMode: LibraryFilterMode = LibraryFilterMode.ALL
    private var searchQuery: String = ""
    private var qualityPreset: StreamQualityPreset = StreamQualityPreset.P1080_FAST
    private var localCoopEnabled: Boolean = false
    private var audioRoute: AudioRoute = AudioRoute.PROJECTOR
    private var relayBadge: String = ""
    private var authJob: Job? = null

    private lateinit var rootLayout: LinearLayout
    private lateinit var headerStatus: TextView
    private lateinit var coopToggleBtn: Button
    private lateinit var audioToggleBtn: Button
    private lateinit var resToggleBtn: Button
    private lateinit var regionToggleBtn: Button
    private lateinit var signOutBtn: Button
    private lateinit var searchBarRow: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var clearSearchBtn: Button
    private lateinit var filterModeBtn: Button
    private lateinit var authPanel: LinearLayout
    private lateinit var authCodeText: TextView
    private lateinit var authHintText: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var footerHint: TextView

    private val titleAdapter = TitleAdapter(
        onSelect = { title -> launchGame(title) },
        onToggleFavorite = { title -> toggleFavorite(title) },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        authRepo = AuthRepository(this)
        favoritesStore = FavoritesStore(this)
        audioRouteController = AudioRouteController(this)
        favoriteIds = favoritesStore.getAll()
        audioRoute = audioRouteController.getSavedRoute()
        val prefs = getSharedPreferences("xcloud_tv_prefs", MODE_PRIVATE)
        qualityPreset = StreamQualityPreset.fromId(prefs.getString("quality_preset", null))
        localCoopEnabled = prefs.getBoolean("local_coop", false)
        buildUi()
        scope.launch(Dispatchers.IO) {
            // Pre-warm MediaCodecList off the Main UI thread so clicking a game never ANRs
            DirectSurfaceH264Decoder.findHardwareAvcDecoderName()
        }
        scope.launch {
            audioRouteController.syncSavedRoute()
            refreshRelayBadge()
        }
        startAuthFlow()
    }

    override fun onResume() {
        super.onResume()
        val saved = audioRouteController.getSavedRoute()
        if (saved != audioRoute) {
            audioRoute = saved
            updateAudioButtonLabel()
        }
        val savedCoop = getSharedPreferences("xcloud_tv_prefs", MODE_PRIVATE).getBoolean("local_coop", false)
        if (savedCoop != localCoopEnabled) {
            localCoopEnabled = savedCoop
            if (::coopToggleBtn.isInitialized) {
                coopToggleBtn.text = if (localCoopEnabled) "Co-op 2P" else "1P"
            }
        }
        scope.launch { refreshRelayBadge() }
    }

    private suspend fun refreshRelayBadge() {
        val status = audioRouteController.queryRelayStatus()
        relayBadge = if (status.reachable) " • ${status.shortBadge()}" else ""
        if (allTitles.isNotEmpty()) {
            val regionTag = sessionAuth?.host?.substringBefore('.').orEmpty()
            val shown = titleAdapter.itemCount
            headerStatus.text = "  •  $shown/${allTitles.size} titles • ♥ ${favoriteIds.size} ($regionTag)$relayBadge"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun buildUi() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F1117"))
            setPadding(dp(36), dp(20), dp(36), dp(16))
        }

        // Top dark-glass header bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#141923"))
                setStroke(dp(1), Color.parseColor("#1F2937"))
            }
            setPadding(dp(18), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }

        val appTitle = TextView(this).apply {
            text = "●  xCloud Native"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#10B981"))
        }
        topBar.addView(appTitle)

        headerStatus = TextView(this).apply {
            text = "   Initializing..."
            textSize = 13.5f
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(headerStatus)

        coopToggleBtn = makeTopButton(if (localCoopEnabled) "Co-op 2P" else "1P") {
            localCoopEnabled = !localCoopEnabled
            coopToggleBtn.text = if (localCoopEnabled) "Co-op 2P" else "1P"
            getSharedPreferences("xcloud_tv_prefs", MODE_PRIVATE)
                .edit()
                .putBoolean("local_coop", localCoopEnabled)
                .apply()
            headerStatus.text = if (localCoopEnabled) {
                "  •  Local Co-op 2P enabled (Xbox = P1, 2nd pad/Ekipad = P2)"
            } else {
                "  •  Single-player 1P mode (all controllers map to P1)"
            }
        }
        topBar.addView(coopToggleBtn)

        audioToggleBtn = makeTopButton(audioButtonLabel(audioRoute)) {
            toggleAudioRoute()
        }
        topBar.addView(audioToggleBtn)

        resToggleBtn = makeTopButton(qualityPreset.label) {
            qualityPreset = qualityPreset.next()
            resToggleBtn.text = qualityPreset.label
            getSharedPreferences("xcloud_tv_prefs", MODE_PRIVATE)
                .edit()
                .putString("quality_preset", qualityPreset.id)
                .apply()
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

        // Search + Filter row
        searchBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
            visibility = View.GONE
        }

        searchInput = EditText(this).apply {
            hint = "Search playable games..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 14f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = makeCardBg(focused = false, accent = "#141923")
            setPadding(dp(16), dp(9), dp(16), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnFocusChangeListener { v, hasFocus ->
                v.background = makeCardBg(focused = hasFocus, accent = "#141923")
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString().orEmpty()
                    clearSearchBtn.visibility = if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                    applyLibraryFilter(keepFocus = false)
                }
            })
        }
        searchBarRow.addView(searchInput)

        clearSearchBtn = makeTopButton("Clear") {
            searchInput.setText("")
            searchInput.requestFocus()
        }.apply {
            visibility = View.GONE
        }
        searchBarRow.addView(clearSearchBtn)

        filterModeBtn = makeTopButton(filterMode.label) {
            filterMode = filterMode.next()
            filterModeBtn.text = filterMode.label
            applyLibraryFilter(keepFocus = false)
        }
        searchBarRow.addView(filterModeBtn)

        rootLayout.addView(searchBarRow)

        // Device Code Auth Panel (polished centered card)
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
        val authCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#141923"))
                setStroke(dp(1), Color.parseColor("#10B981"))
            }
            setPadding(dp(44), dp(30), dp(44), dp(30))
        }
        authHintText = TextView(this).apply {
            text = "1. Open microsoft.com/devicelogin on your phone or Mac\n2. Enter this code:"
            textSize = 18f
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
        }
        authCodeText = TextView(this).apply {
            text = "--------"
            textSize = 52f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
            setPadding(0, dp(18), 0, dp(8))
            gravity = Gravity.CENTER
        }
        authCard.addView(authHintText)
        authCard.addView(authCodeText)
        authPanel.addView(authCard)
        rootLayout.addView(authPanel)

        // Game Grid
        recyclerView = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 4)
            adapter = titleAdapter
            itemAnimator = null // Avoid focus jumps & extra frames on 32-bit ARM
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            visibility = View.GONE
        }
        rootLayout.addView(recyclerView)

        footerHint = TextView(this).apply {
            text = "A: Play   •   Y / Menu: Toggle Favorite ♥   •   In-game View+Menu: Overlay & Stats HUD"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        rootLayout.addView(footerHint)

        setContentView(rootLayout)
    }

    private fun startAuthFlow() {
        authJob?.cancel()
        authJob = scope.launch {
            recyclerView.visibility = View.GONE
            searchBarRow.visibility = View.GONE
            footerHint.visibility = View.GONE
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
                    allTitles = partial
                    searchBarRow.visibility = View.VISIBLE
                    recyclerView.visibility = View.VISIBLE
                    footerHint.visibility = View.VISIBLE
                    applyLibraryFilter(keepFocus = true)
                    headerStatus.text = "  •  ${partial.size} recent titles (loading full catalog...)"
                }
            }
            allTitles = titles
            searchBarRow.visibility = View.VISIBLE
            recyclerView.visibility = View.VISIBLE
            footerHint.visibility = View.VISIBLE
            applyLibraryFilter(keepFocus = false)
        } catch (e: Exception) {
            headerStatus.text = "  •  Failed loading titles: ${e.message}"
        }
    }

    private fun applyLibraryFilter(keepFocus: Boolean) {
        val filtered = TitleLibraryFilter.filterAndSort(
            titles = allTitles,
            favoriteProductIds = favoriteIds,
            mode = filterMode,
            query = searchQuery,
        )
        titleAdapter.submit(filtered, favoriteIds)
        val regionTag = sessionAuth?.host?.substringBefore('.').orEmpty()
        headerStatus.text = "  •  ${filtered.size}/${allTitles.size} titles • ♥ ${favoriteIds.size} ($regionTag)$relayBadge"
        if (keepFocus || (recyclerView.focusedChild == null && !searchInput.hasFocus())) {
            recyclerView.post {
                recyclerView.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }
        }
    }

    private fun toggleFavorite(title: CloudTitle) {
        favoriteIds = favoritesStore.toggle(title.productId)
        applyLibraryFilter(keepFocus = false)
    }

    private fun audioButtonLabel(route: AudioRoute): String =
        if (route == AudioRoute.MAC) "Audio: Mac" else "Audio: Projector"

    private fun updateAudioButtonLabel() {
        if (::audioToggleBtn.isInitialized) {
            audioToggleBtn.text = audioButtonLabel(audioRoute)
        }
    }

    private fun toggleAudioRoute() {
        val target = audioRoute.toggled()
        audioRoute = target
        updateAudioButtonLabel()
        scope.launch {
            val result = audioRouteController.setAndApplyRoute(target)
            headerStatus.text = "  •  ${result.detail}"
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
            putExtra(StreamActivity.EXTRA_WIDTH, qualityPreset.width)
            putExtra(StreamActivity.EXTRA_HEIGHT, qualityPreset.height)
            putExtra(StreamActivity.EXTRA_BITRATE_KBPS, qualityPreset.bitrateKbps)
            putExtra(StreamActivity.EXTRA_PREFER_HIGH_PROFILE, qualityPreset.preferHighProfile)
            putExtra(StreamActivity.EXTRA_LOCAL_COOP, localCoopEnabled)
        }
        startActivity(intent)
    }

    private fun makeTopButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.parseColor("#F1F5F9"))
            background = makeCardBg(focused = false, accent = "#1E293B")
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(8) }
            setOnFocusChangeListener { v, hasFocus ->
                v.background = makeCardBg(focused = hasFocus, accent = "#1E293B")
                v.scaleX = if (hasFocus) 1.04f else 1.0f
                v.scaleY = if (hasFocus) 1.04f else 1.0f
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
        private val onToggleFavorite: (CloudTitle) -> Unit,
    ) : RecyclerView.Adapter<TitleAdapter.VH>() {

        private var items: List<CloudTitle> = emptyList()
        private var favs: Set<String> = emptySet()

        fun submit(list: List<CloudTitle>, favorites: Set<String>) {
            items = list
            favs = favorites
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
                    dp(144),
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
            val isFav = item.productId in favs
            val prefix = when {
                isFav -> "♥ "
                item.isRecent -> "★ "
                else -> ""
            }
            holder.label.text = "$prefix${item.name}"
            CoverImageLoader.load(scope, holder.image, item.imageUrl)
            holder.card.setOnFocusChangeListener { v, hasFocus ->
                v.background = makeCardBg(focused = hasFocus)
                v.scaleX = if (hasFocus) 1.05f else 1.0f
                v.scaleY = if (hasFocus) 1.05f else 1.0f
                v.elevation = if (hasFocus) dp(8).toFloat() else 0f
            }
            holder.card.setOnClickListener { onSelect(item) }
            holder.card.setOnLongClickListener {
                onToggleFavorite(item)
                true
            }
            holder.card.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_BUTTON_Y || keyCode == KeyEvent.KEYCODE_MENU)
                ) {
                    onToggleFavorite(item)
                    true
                } else {
                    false
                }
            }
        }

        override fun getItemCount(): Int = items.size

        inner class VH(
            val card: FrameLayout,
            val image: ImageView,
            val label: TextView,
        ) : RecyclerView.ViewHolder(card)
    }
}
