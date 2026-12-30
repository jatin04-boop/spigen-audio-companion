package dev.spigenaudio.companion.ui

import android.Manifest
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.spigenaudio.companion.R
import dev.spigenaudio.companion.ble.BleLinkState
import dev.spigenaudio.companion.ble.DiscoveredHeadset
import dev.spigenaudio.companion.ble.HeadphoneBleService
import dev.spigenaudio.companion.ble.HeadphoneUiState
import dev.spigenaudio.companion.protocol.AncMode
import dev.spigenaudio.companion.protocol.AncScene
import dev.spigenaudio.companion.protocol.EqPreset
import dev.spigenaudio.companion.protocol.SupportedModels
import dev.spigenaudio.companion.storage.CompanionStore
import dev.spigenaudio.companion.widget.EqWidgetProvider
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class TopTab { STATUS, SOUND, SETTINGS }

class MainActivity : ComponentActivity() {

    private lateinit var store: CompanionStore

    // Adaptive Dark/Light system colors
    private var colBg = 0
    private var colCard = 0
    private var colSurface = 0
    private var colAccent = 0
    private var colAccentSoft = 0
    private var colText = 0
    private var colMuted = 0
    private var colDivider = 0
    private var colGreen = 0
    private var colAmber = 0
    private var colRed = 0

    // Header views
    private lateinit var imgTopHeadset: ImageView
    private lateinit var tabStatusBtn: TextView
    private lateinit var tabSoundBtn: TextView
    private lateinit var tabSettingsBtn: TextView

    // Tab containers
    private lateinit var pageStatus: LinearLayout
    private lateinit var pageSound: LinearLayout
    private lateinit var pageSettings: LinearLayout

    // Status tab views
    private lateinit var imgHeroHeadset: ImageView
    private lateinit var txtStatusBadge: TextView
    private lateinit var txtModelTitle: TextView
    private lateinit var txtFirmware: TextView
    private lateinit var txtBatteryBig: TextView
    private lateinit var txtStatusDetail: TextView
    private lateinit var conflictBanner: TextView
    private lateinit var btnPrimaryConnect: TextView
    private lateinit var btnPickDevice: TextView

    // Sound tab views (matches real app layout with Music/Game pill, square SVG cards, ANC 3 cards + 2-col scenes)
    private lateinit var pillMusicMode: TextView
    private lateinit var pillGameMode: TextView
    private lateinit var eqCardsStrip: LinearLayout
    private lateinit var eqEditorPanel: LinearLayout
    private val eqSeekBars = mutableListOf<SeekBar>()
    private val eqDbLabels = mutableListOf<TextView>()
    private val eqFreqLabels = mutableListOf<TextView>()
    private lateinit var ancMainRow: LinearLayout
    private lateinit var ancScenesGrid: LinearLayout
    private lateinit var ancStrengthRow: LinearLayout

    // Settings tab views & bottom bar
    private lateinit var imgSettingsHero: ImageView
    private lateinit var txtSettingsFw: TextView
    private lateinit var switchAutoReconnect: Switch
    private lateinit var switchGamingSettings: Switch
    private lateinit var rowSleepMode: LinearLayout
    private lateinit var switchSleep: Switch
    private lateinit var logTextView: TextView
    private lateinit var navDeviceIcon: ImageView
    private lateinit var navDeviceLabel: TextView
    private lateinit var navWidgetIcon: ImageView
    private lateinit var navWidgetLabel: TextView

    private var activeTab = TopTab.SOUND
    private var eqEditorExpanded = false
    private var logsExpanded = false
    private var scanDialog: AlertDialog? = null
    private var scanListLayout: LinearLayout? = null
    private var isDraggingSlider = false
    private var lastPresetHash = 0
    private var lastAncHash = 0

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (results.values.all { it }) {
            triggerAutoConnect()
        } else {
            toast("Bluetooth permission needed to connect headset")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = CompanionStore(applicationContext)
        resolveThemeColors()
        buildLayout()
        observeBleState()

        val configWidgetId = intent?.takeIf {
            it.action == AppWidgetManager.ACTION_APPWIDGET_CONFIGURE
        }?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?.takeIf { it != AppWidgetManager.INVALID_APPWIDGET_ID }

        if (configWidgetId != null) {
            setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, configWidgetId))
            showWidgetCustomizeDialog(configuringWidgetId = configWidgetId)
        } else {
            requestNeededPermissionsAndAutoConnect()
        }
    }

    private fun resolveThemeColors() {
        colBg = getColor(R.color.bg_app)
        colCard = getColor(R.color.bg_card)
        colSurface = getColor(R.color.bg_surface)
        colAccent = getColor(R.color.accent)
        colAccentSoft = getColor(R.color.accent_soft)
        colText = getColor(R.color.text_primary)
        colMuted = getColor(R.color.text_muted)
        colDivider = getColor(R.color.divider)
        colGreen = getColor(R.color.green_ok)
        colAmber = getColor(R.color.amber_warn)
        colRed = getColor(R.color.red_err)
    }

    private fun observeBleState() {
        lifecycleScope.launch {
            HeadphoneBleService.stateFlow.collect { state -> renderState(state) }
        }
    }

    private fun buildLayout() {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colBg)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // Top Signature Orange App Bar (Headset circle | Status  Sound  Settings | +)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(colAccent)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }

        val leftCircle = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = circleBg(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setOnClickListener { switchTab(TopTab.STATUS) }
        }
        imgTopHeadset = ImageView(this).apply {
            setImageResource(R.drawable.ic_headset_overear)
            setColorFilter(colAccent)
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
        }
        leftCircle.addView(imgTopHeadset)
        topBar.addView(leftCircle)

        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tabStatusBtn = makeTopTab("Status") { switchTab(TopTab.STATUS) }
        tabSoundBtn = makeTopTab("Sound") { switchTab(TopTab.SOUND) }
        tabSettingsBtn = makeTopTab("Settings") { switchTab(TopTab.SETTINGS) }
        tabsRow.addView(tabStatusBtn)
        tabsRow.addView(tabSoundBtn)
        tabsRow.addView(tabSettingsBtn)
        topBar.addView(tabsRow)

        val addCircle = TextView(this).apply {
            text = "+"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = circleStrokeBg(Color.TRANSPARENT, Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            setOnClickListener { onPickDeviceClicked() }
        }
        topBar.addView(addCircle)
        outer.addView(topBar)

        // Scrollable Body
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val bodyWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }

        pageStatus = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pageSound = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pageSettings = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        buildStatusTab(pageStatus)
        buildSoundTab(pageSound)
        buildSettingsTab(pageSettings)

        bodyWrapper.addView(pageStatus)
        bodyWrapper.addView(pageSound)
        bodyWrapper.addView(pageSettings)
        scroll.addView(bodyWrapper)
        outer.addView(scroll)

        // Sleek 2-tab Bottom Navigation Bar matching real app (Devices | Widget)
        outer.addView(View(this).apply {
            setBackgroundColor(colDivider)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        })
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(colCard)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val navDevCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { switchTab(TopTab.SOUND) }
        }
        navDeviceIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_headset_overear)
            setColorFilter(colAccent)
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        }
        navDeviceLabel = TextView(this).apply {
            text = "Devices"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colAccent)
            setPadding(0, dp(2), 0, 0)
        }
        navDevCol.addView(navDeviceIcon)
        navDevCol.addView(navDeviceLabel)

        val navWidCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showWidgetCustomizeDialog(configuringWidgetId = null) }
        }
        navWidgetIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_widget_grid)
            setColorFilter(colMuted)
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
        }
        navWidgetLabel = TextView(this).apply {
            text = "Widget"
            textSize = 11f
            setTextColor(colMuted)
            setPadding(0, dp(3), 0, 0)
        }
        navWidCol.addView(navWidgetIcon)
        navWidCol.addView(navWidgetLabel)

        bottomBar.addView(navDevCol)
        bottomBar.addView(navWidCol)
        outer.addView(bottomBar)

        setContentView(outer)
        updateTabVisibility()
    }

    private fun buildStatusTab(parent: LinearLayout) {
        // Centered Product Hero Card matching Screenshot 3 (large circular headset halo)
        val heroCard = makeCard().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(22), dp(18), dp(18))
        }

        val heroCircle = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = circleStrokeBg(colCard, colDivider, strokeDp = 2)
            layoutParams = LinearLayout.LayoutParams(dp(156), dp(156))
        }
        imgHeroHeadset = ImageView(this).apply {
            setImageResource(R.drawable.ic_headset_hero_large)
            alpha = 0.45f
            layoutParams = LinearLayout.LayoutParams(dp(106), dp(106))
        }
        heroCircle.addView(imgHeroHeadset)
        heroCard.addView(heroCircle)

        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(4))
        }
        txtStatusBadge = TextView(this).apply {
            text = "● Offline"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colMuted)
        }
        txtBatteryBig = TextView(this).apply {
            text = "--%"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colMuted)
            background = roundBg(colSurface, 99)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) }
        }
        badgeRow.addView(txtStatusBadge)
        badgeRow.addView(txtBatteryBig)
        heroCard.addView(badgeRow)

        txtModelTitle = TextView(this).apply {
            text = "SA-HP P10"
            textSize = 20f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(colText)
        }
        heroCard.addView(txtModelTitle)

        txtFirmware = TextView(this).apply {
            text = "FW —"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(colMuted)
            setPadding(0, dp(2), 0, 0)
        }
        heroCard.addView(txtFirmware)

        txtStatusDetail = TextView(this).apply {
            text = "Auto-detects SA-HP P10, SA-TW S10, P20 & P10"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(colMuted)
            setPadding(0, dp(8), 0, 0)
        }
        heroCard.addView(txtStatusDetail)

        conflictBanner = TextView(this).apply {
            visibility = View.GONE
            textSize = 12f
            setTextColor(colAmber)
            background = roundBg(colAccentSoft, 10, colAmber)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        heroCard.addView(conflictBanner)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) }
        }
        btnPrimaryConnect = makePrimaryButton("Auto-Connect") { onPrimaryConnectClicked() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f)
        }
        btnPickDevice = makeSecondaryButton("Devices") { onPickDeviceClicked() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                marginStart = dp(8)
            }
        }
        btnRow.addView(btnPrimaryConnect)
        btnRow.addView(btnPickDevice)
        heroCard.addView(btnRow)
        parent.addView(heroCard)

        // Prominent Add & Customize 2x4 Widget Card
        val widgetBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(colAccentSoft, 16, colAccent)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        widgetBanner.addView(TextView(this).apply {
            text = "2×4 Home Screen Widget"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colText)
        })
        widgetBanner.addView(TextView(this).apply {
            text = "Pick your favorite ANC modes & EQs (max 4 each) for instant widget switching"
            textSize = 11f
            setTextColor(colMuted)
            setPadding(0, dp(2), 0, dp(10))
        })
        val wBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        wBtnRow.addView(makeSecondaryButton("Customize ANC & EQ") {
            showWidgetCustomizeDialog(configuringWidgetId = null)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f)
        })
        wBtnRow.addView(makePrimaryButton("+ Add Widget") {
            pinHomeWidget()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
        })
        widgetBanner.addView(wBtnRow)
        parent.addView(widgetBanner)
    }

    private fun buildSoundTab(parent: LinearLayout) {
        // Section 1: "Equalizer" + [Music mode | Game mode] pill
        val eqHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(12))
        }
        eqHeaderRow.addView(TextView(this).apply {
            text = "Equalizer"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colText)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        val modePillTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg(colSurface, 99)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        pillMusicMode = TextView(this).apply {
            text = "Music mode"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { serviceAction { it.setGamingMode(false) } }
        }
        pillGameMode = TextView(this).apply {
            text = "Game mode"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { serviceAction { it.setGamingMode(true) } }
        }
        modePillTrack.addView(pillMusicMode)
        modePillTrack.addView(pillGameMode)
        eqHeaderRow.addView(modePillTrack)
        parent.addView(eqHeaderRow)

        // 4-Column Square EQ Cards Grid (matches Screenshot 2!)
        eqCardsStrip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        parent.addView(eqCardsStrip)

        // Collapsible 10-Band Parametric EQ Editor Panel
        eqEditorPanel = makeCard().apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(4)
            }
        }
        buildEqEditor(eqEditorPanel)
        parent.addView(eqEditorPanel)

        // Divider spacing
        parent.addView(TextView(this).apply {
            text = "Noise change mode"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colText)
            setPadding(0, dp(20), 0, dp(12))
        })

        // Top 3 Main ANC Mode Square Cards (Multi-Mode ANC | Transparency | Normal)
        ancMainRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        parent.addView(ancMainRow)

        // 2-Column Grid of ANC Scenes (Adaptive, Noisy, Commuting, Indoor, Anti-wind noise)
        ancScenesGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(14), 0, 0)
        }
        parent.addView(ancScenesGrid)

        // Low / Mid / High Strength Row
        ancStrengthRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        parent.addView(ancStrengthRow)
    }

    private fun buildSettingsTab(parent: LinearLayout) {
        // Centered Product Hero Illustration matching Screenshot 1
        val topArtWrap = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(12))
        }
        imgSettingsHero = ImageView(this).apply {
            setImageResource(R.drawable.ic_headset_hero_large)
            layoutParams = LinearLayout.LayoutParams(dp(118), dp(118))
        }
        topArtWrap.addView(imgSettingsHero)
        parent.addView(topArtWrap)

        val card = makeCard()
        switchGamingSettings = addIconSwitchRow(card, R.drawable.ic_gamepad, "Gaming mode") { checked ->
            serviceAction { it.setGamingMode(checked) }
        }

        rowSleepMode = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        switchSleep = addIconSwitchRow(rowSleepMode, R.drawable.ic_moon_sleep, "Sleeping Mode") { checked ->
            serviceAction { it.setSleepMode(checked) }
        }
        card.addView(rowSleepMode)

        switchAutoReconnect = addIconSwitchRow(card, R.drawable.ic_sync_reconnect, "Auto-Reconnect") { checked ->
            serviceAction { it.setAutoReconnect(checked) }
        }

        val fwRow = addIconActionRow(R.drawable.ic_anc_check, "Firmware version", "—") { }
        txtSettingsFw = fwRow.getChildAt(2) as TextView
        txtSettingsFw.setTextColor(colMuted)
        card.addView(fwRow)

        card.addView(addIconActionRow(R.drawable.ic_widget_grid, "Customize 2×4 Widget", "Pick ANC & EQ ›") {
            showWidgetCustomizeDialog(configuringWidgetId = null)
        })

        card.addView(addIconActionRow(R.drawable.ic_import_arrow, "Import Active EQ", "Read ›") {
            onImportActiveEqClicked()
        })
        parent.addView(card)

        // Diagnostics & Backup Card
        val utilCard = makeCard()
        utilCard.addView(sectionTitle("EQ Backup & Companion Info"))

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val btnExport = makeSecondaryButton("Copy EQ JSON") {
            val json = HeadphoneBleService.instance?.exportBackupJson()
                ?: EqPreset.encodeList(CompanionStore(this@MainActivity).getCustomPresets())
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("EQ Backup", json))
            toast("Custom EQs copied")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnImportJson = makeSecondaryButton("Paste EQ JSON") {
            showImportJsonDialog()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
        }
        row1.addView(btnExport)
        row1.addView(btnImportJson)
        utilCard.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val btnLog = makeSmallOutlineButton("BLE Log") {
            logsExpanded = !logsExpanded
            logTextView.visibility = if (logsExpanded) View.VISIBLE else View.GONE
            if (logsExpanded) {
                logTextView.text = HeadphoneBleService.stateFlow.value.logs.joinToString("\n").ifEmpty { "No logs yet" }
            }
        }
        val btnCopyLog = makeSmallOutlineButton("Copy Log") {
            val txt = HeadphoneBleService.stateFlow.value.logs.joinToString("\n")
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("BLE Log", txt))
            toast("BLE log copied")
        }
        val btnFixes = makeSmallOutlineButton("Fixed Bugs Info") { showFixesInfoDialog() }
        row2.addView(btnLog)
        row2.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        row2.addView(btnCopyLog)
        row2.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        row2.addView(btnFixes)
        utilCard.addView(row2)

        logTextView = TextView(this).apply {
            visibility = View.GONE
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(colMuted)
            background = roundBg(colSurface, 8)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        utilCard.addView(logTextView)
        parent.addView(utilCard)
    }

    private fun buildEqEditor(parent: LinearLayout) {
        parent.addView(sectionTitle("Custom 10-Band EQ"))
        eqSeekBars.clear()
        eqDbLabels.clear()
        eqFreqLabels.clear()

        for (i in 0 until 10) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(2))
            }
            val fLbl = TextView(this).apply {
                text = SupportedModels.SA_HP_P10_LABELS[i]
                textSize = 11f
                setTextColor(colMuted)
                width = dp(42)
            }
            val sb = SeekBar(this).apply {
                max = 32
                progress = 16
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                        eqDbLabels[i].text = formatDb((p - 16) * 0.5)
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) { isDraggingSlider = true }
                    override fun onStopTrackingTouch(s: SeekBar?) {
                        isDraggingSlider = false
                        val gains = eqSeekBars.map { (it.progress - 16) * 0.5 }
                        serviceAction { it.applyCustomGains(gains) }
                    }
                })
            }
            val dLbl = TextView(this).apply {
                text = "0.0"
                textSize = 11f
                setTextColor(colText)
                width = dp(44)
                gravity = Gravity.END
            }
            row.addView(fLbl)
            row.addView(sb)
            row.addView(dLbl)
            parent.addView(row)
            eqFreqLabels.add(fLbl)
            eqSeekBars.add(sb)
            eqDbLabels.add(dLbl)
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val btnFlat = makeSecondaryButton("Flat 0 dB") {
            serviceAction { it.applyCustomGains(List(10) { 0.0 }) }
        }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        val btnSave = makePrimaryButton("Save Preset") {
            showSaveCustomDialog()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply {
                marginStart = dp(8)
            }
        }
        bar.addView(btnFlat)
        bar.addView(btnSave)
        parent.addView(bar)
    }

    private fun renderState(state: HeadphoneUiState) {
        val isReady = state.linkState == BleLinkState.READY
        val (dotText, dotColor) = when (state.linkState) {
            BleLinkState.READY -> "● Connected" to colGreen
            BleLinkState.CONNECTING -> "● Connecting..." to colAmber
            BleLinkState.SCANNING -> "● Auto-detecting..." to colAmber
            BleLinkState.DISCONNECTED -> "● Offline" to colMuted
        }
        val batColor = when {
            !isReady -> colMuted
            (state.effectiveBatteryPercent ?: 100) >= 60 -> colGreen
            (state.effectiveBatteryPercent ?: 50) >= 21 -> colAmber
            else -> colRed
        }

        val headsetRes = if (state.activeSpec.isHeadwear) R.drawable.ic_headset_overear else R.drawable.ic_headset_tws
        val heroArtRes = if (state.activeSpec.isHeadwear) R.drawable.ic_headset_hero_large else R.drawable.ic_headset_tws
        imgTopHeadset.setImageResource(headsetRes)
        imgTopHeadset.setColorFilter(if (isReady) batColor else colAccent)
        imgHeroHeadset.setImageResource(heroArtRes)
        imgHeroHeadset.alpha = if (isReady) 1.0f else 0.45f
        if (!state.activeSpec.isHeadwear) imgHeroHeadset.setColorFilter(batColor) else imgHeroHeadset.clearColorFilter()
        imgSettingsHero.setImageResource(heroArtRes)
        imgSettingsHero.alpha = if (isReady) 1.0f else 0.55f
        if (!state.activeSpec.isHeadwear) imgSettingsHero.setColorFilter(colText) else imgSettingsHero.clearColorFilter()
        txtSettingsFw.text = if (state.firmwareVersion != "—") "V${state.firmwareVersion}" else "—"
        navDeviceIcon.setImageResource(headsetRes)

        txtStatusBadge.text = dotText
        txtStatusBadge.setTextColor(dotColor)
        txtModelTitle.text = state.deviceName.ifBlank { state.activeSpec.title }
        txtFirmware.text = "${state.activeSpec.title}  •  FW ${state.firmwareVersion}"
        txtBatteryBig.text = if (isReady) state.batteryDisplayText else "--%"
        txtBatteryBig.setTextColor(batColor)
        txtStatusDetail.text = state.statusMessage

        if (state.lastConflictHint != null) {
            conflictBanner.text = state.lastConflictHint
            conflictBanner.visibility = View.VISIBLE
        } else {
            conflictBanner.visibility = View.GONE
        }

        btnPrimaryConnect.text = when (state.linkState) {
            BleLinkState.READY -> "Disconnect"
            BleLinkState.SCANNING, BleLinkState.CONNECTING -> "Searching..."
            BleLinkState.DISCONNECTED -> "Auto-Connect"
        }

        // Music mode | Game mode pill
        val gaming = state.gamingMode
        pillMusicMode.background = if (!gaming) roundBg(colAccent, 99) else null
        pillMusicMode.setTextColor(if (!gaming) Color.WHITE else colMuted)
        pillGameMode.background = if (gaming) roundBg(colAccent, 99) else null
        pillGameMode.setTextColor(if (gaming) Color.WHITE else colMuted)

        val pHash = state.allPresets.hashCode() * 31 +
            state.selectedPresetId.hashCode() * 17 +
            (if (state.hasUnsavedHeadsetEq) 1 else 0) +
            (if (eqEditorExpanded) 2 else 0)
        if (pHash != lastPresetHash) {
            lastPresetHash = pHash
            renderEqCardsStrip(state)
        }

        val aHash = state.ancMode.ordinal * 100 +
            state.ancScene.ordinal * 10 +
            state.ancLevel +
            state.activeSpec.vendorId
        if (aHash != lastAncHash) {
            lastAncHash = aHash
            renderNoiseControlSection(state)
        }

        if (!isDraggingSlider) {
            val labels = state.activeSpec.eqFreqLabels
            for (i in 0 until 10) {
                eqFreqLabels[i].text = labels.getOrElse(i) { "${i + 1}" }
                val g = state.customGains.getOrElse(i) { 0.0 }.coerceIn(-8.0, 8.0)
                eqSeekBars[i].progress = ((g / 0.5).roundToInt() + 16).coerceIn(0, 32)
                eqDbLabels[i].text = formatDb(g)
            }
        }

        if (switchAutoReconnect.isChecked != state.autoReconnect) switchAutoReconnect.isChecked = state.autoReconnect
        if (switchGamingSettings.isChecked != state.gamingMode) switchGamingSettings.isChecked = state.gamingMode
        rowSleepMode.visibility = if (state.activeSpec.supportsSleepMode) View.VISIBLE else View.GONE
        if (switchSleep.isChecked != state.sleepMode) switchSleep.isChecked = state.sleepMode

        if (logsExpanded) {
            logTextView.text = state.logs.joinToString("\n").ifEmpty { "No logs yet" }
        }

        if (scanDialog?.isShowing == true) {
            populateScanList(state.discovered, state.linkState == BleLinkState.SCANNING)
        }
    }

    private fun renderEqCardsStrip(state: HeadphoneUiState) {
        eqCardsStrip.removeAllViews()

        val tiles = mutableListOf<LinearLayout>()
        state.allPresets.forEach { preset ->
            val selected = preset.id == state.selectedPresetId
            tiles.add(
                makeSoundSquareTile(
                    iconRes = iconForPreset(preset),
                    label = if (preset.isBuiltIn) preset.name else "${preset.name} ›",
                    selected = selected,
                    onClick = {
                        if (selected && eqEditorExpanded) {
                            eqEditorExpanded = false
                            eqEditorPanel.visibility = View.GONE
                        } else {
                            serviceAction { it.applyPreset(preset) }
                        }
                    },
                    onLongClick = if (!preset.isBuiltIn) {
                        { showCustomPresetOptions(preset) }
                    } else null,
                ),
            )
        }

        tiles.add(
            makeSoundSquareTile(
                iconRes = R.drawable.ic_import_arrow,
                label = if (state.hasUnsavedHeadsetEq) "Save New!" else "Import",
                selected = state.hasUnsavedHeadsetEq,
                onClick = { onImportActiveEqClicked() },
            ),
        )

        tiles.add(
            makeSoundSquareTile(
                iconRes = R.drawable.ic_eq_custom,
                label = if (eqEditorExpanded) "Hide Tune" else "Customization",
                selected = eqEditorExpanded || state.selectedPresetId == "custom_live",
                onClick = {
                    eqEditorExpanded = !eqEditorExpanded
                    eqEditorPanel.visibility = if (eqEditorExpanded) View.VISIBLE else View.GONE
                    renderEqCardsStrip(HeadphoneBleService.stateFlow.value)
                },
            ),
        )

        // Lay out as clean 4-column grid matching Screenshot 2
        var i = 0
        while (i < tiles.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(12))
            }
            for (col in 0 until 4) {
                val tile = tiles.getOrNull(i + col)
                if (tile != null) {
                    tile.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (col > 0) marginStart = dp(10)
                    }
                    row.addView(tile)
                } else {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                            if (col > 0) marginStart = dp(10)
                        }
                    })
                }
            }
            eqCardsStrip.addView(row)
            i += 4
        }
    }

    private fun renderNoiseControlSection(state: HeadphoneUiState) {
        ancMainRow.removeAllViews()

        val mainDefs = listOf(
            Triple(AncMode.ANC, if (state.activeSpec.supportsMultiModeAncScenes) "Multi-Mode ANC" else "ANC", R.drawable.ic_anc_bars),
            Triple(AncMode.TRANSPARENCY, "Transparency", R.drawable.ic_anc_transp),
            Triple(AncMode.NORMAL, "Normal", R.drawable.ic_anc_check),
        )

        mainDefs.forEachIndexed { idx, (mode, label, iconRes) ->
            val selected = state.ancMode == mode
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(10)
                }
                setOnClickListener { serviceAction { it.setAncMode(mode) } }
            }
            val box = LinearLayout(this).apply {
                gravity = Gravity.CENTER
                background = roundBg(
                    if (selected) colAccent else colCard,
                    14,
                    if (selected) colAccent else colDivider,
                    strokeDp = 1,
                )
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72))
            }
            box.addView(ImageView(this).apply {
                setImageResource(iconRes)
                setColorFilter(if (selected) Color.parseColor("#111827") else colText)
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
            })
            tile.addView(box)
            tile.addView(TextView(this).apply {
                text = label
                textSize = 11f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(colText)
                setPadding(0, dp(6), 0, 0)
            })
            ancMainRow.addView(tile)
        }

        // 2-Column Sub-Modes Grid (like official app: Adaptive, Noisy, Commuting, Indoor, Anti-wind noise)
        val scenes = state.activeSpec.supportedAncScenes
        val showScenes = state.ancMode == AncMode.ANC && state.activeSpec.supportsMultiModeAncScenes && scenes.isNotEmpty()
        ancScenesGrid.visibility = if (showScenes) View.VISIBLE else View.GONE

        if (!showScenes) {
            ancStrengthRow.visibility = View.GONE
            return
        }

        ancScenesGrid.removeAllViews()
        var i = 0
        while (i < scenes.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(8))
            }
            for (col in 0 until 2) {
                val sc = scenes.getOrNull(i + col)
                if (sc != null) {
                    val selected = state.ancScene == sc
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        background = roundBg(
                            if (selected) colAccentSoft else colSurface,
                            12,
                            if (selected) colAccent else colDivider,
                        )
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (col > 0) marginStart = dp(8)
                        }
                        setOnClickListener {
                            val lvl = if (sc.hasStrengthLevels) state.ancLevel else 0
                            serviceAction { it.setAncMode(AncMode.ANC, sc, lvl) }
                        }
                    }
                    val titleRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    titleRow.addView(ImageView(this).apply {
                        setImageResource(sceneIcon(sc))
                        setColorFilter(if (selected) colAccent else colMuted)
                        layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(5) }
                    })
                    titleRow.addView(TextView(this).apply {
                        text = sceneTitle(sc)
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(if (selected) colAccent else colText)
                    })
                    card.addView(titleRow)
                    card.addView(TextView(this).apply {
                        text = sceneSubtitle(sc)
                        textSize = 11f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(colMuted)
                        setPadding(0, dp(2), 0, 0)
                    })
                    row.addView(card)
                } else {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                            if (col > 0) marginStart = dp(8)
                        }
                    })
                }
            }
            ancScenesGrid.addView(row)
            i += 2
        }

        // Low / Mid / High strength row
        val showStrength = state.ancScene.hasStrengthLevels
        ancStrengthRow.visibility = if (showStrength) View.VISIBLE else View.GONE
        if (showStrength) {
            ancStrengthRow.removeAllViews()
            listOf("Low" to 0, "Mid" to 1, "High" to 2).forEachIndexed { idx, (lbl, lvl) ->
                val selected = state.ancLevel == lvl
                val chip = TextView(this).apply {
                    text = lbl
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setTextColor(if (selected) Color.WHITE else colText)
                    background = roundBg(if (selected) colAccent else colSurface, 10)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(6)
                    }
                    setOnClickListener { serviceAction { it.setAncMode(AncMode.ANC, state.ancScene, lvl) } }
                }
                ancStrengthRow.addView(chip)
            }
        }
    }

    private fun makeSoundSquareTile(
        iconRes: Int,
        label: String,
        selected: Boolean,
        onClick: () -> Unit,
        onLongClick: (() -> Unit)? = null,
    ): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setOnClickListener { onClick() }
            if (onLongClick != null) {
                setOnLongClickListener {
                    onLongClick()
                    true
                }
            }
        }
        val box = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = roundBg(
                if (selected) colAccent else colCard,
                14,
                if (selected) colAccent else colDivider,
                strokeDp = 1,
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(68))
        }
        box.addView(ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(if (selected) Color.parseColor("#111827") else colText)
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        })
        wrap.addView(box)
        wrap.addView(TextView(this).apply {
            text = label
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(colText)
            setPadding(0, dp(6), 0, 0)
        })
        return wrap
    }

    private fun switchTab(tab: TopTab) {
        activeTab = tab
        updateTabVisibility()
    }

    private fun updateTabVisibility() {
        pageStatus.visibility = if (activeTab == TopTab.STATUS) View.VISIBLE else View.GONE
        pageSound.visibility = if (activeTab == TopTab.SOUND) View.VISIBLE else View.GONE
        pageSettings.visibility = if (activeTab == TopTab.SETTINGS) View.VISIBLE else View.GONE

        styleTabBtn(tabStatusBtn, activeTab == TopTab.STATUS)
        styleTabBtn(tabSoundBtn, activeTab == TopTab.SOUND)
        styleTabBtn(tabSettingsBtn, activeTab == TopTab.SETTINGS)
    }

    private fun styleTabBtn(btn: TextView, selected: Boolean) {
        btn.setTextColor(if (selected) Color.parseColor("#111827") else Color.WHITE)
        btn.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun makeTopTab(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener { onClick() }
    }

    private fun onPrimaryConnectClicked() {
        val state = HeadphoneBleService.stateFlow.value
        if (state.linkState == BleLinkState.READY) {
            HeadphoneBleService.sendCommandIntent(this, Intent(HeadphoneBleService.ACTION_DISCONNECT))
            return
        }
        if (!hasBlePermissions()) {
            requestNeededPermissionsAndAutoConnect()
            return
        }
        triggerAutoConnect()
    }

    private fun onPickDeviceClicked() {
        if (!hasBlePermissions()) {
            requestNeededPermissionsAndAutoConnect()
            return
        }
        HeadphoneBleService.sendCommandIntent(
            this,
            Intent(HeadphoneBleService.ACTION_SCAN).apply { putExtra(HeadphoneBleService.EXTRA_AUTO_CONNECT, false) },
        )
        showScanDialog()
    }

    private fun triggerAutoConnect() {
        if (!hasBlePermissions()) return
        HeadphoneBleService.sendCommandIntent(this, Intent(HeadphoneBleService.ACTION_AUTO_CONNECT))
    }

    private fun onImportActiveEqClicked() {
        val svc = HeadphoneBleService.instance
        if (svc == null || HeadphoneBleService.stateFlow.value.linkState != BleLinkState.READY) {
            toast("Connect headphones first to import active EQ")
            return
        }
        lifecycleScope.launch {
            val res = svc.importActiveEqFromHeadset()
            if (res == null) {
                toast("Could not read active EQ from headset")
            } else if (!res.isBuiltIn && res.name.startsWith("My EQ")) {
                showRenameImportedDialog(res)
            } else {
                toast("Active headset EQ matches '${res.name}'")
            }
        }
    }

    private fun showScanDialog() {
        scanDialog?.dismiss()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(10))
            setBackgroundColor(colCard)
        }
        container.addView(TextView(this).apply {
            text = "Only official Spigen Audio models (SA-HP P10, SA-TW S10, SA-TW P20, SA-TW P10) are supported."
            textSize = 12f
            setTextColor(colMuted)
            setPadding(0, 0, 0, dp(10))
        })
        val listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scanListLayout = listLayout
        container.addView(listLayout)

        val state = HeadphoneBleService.stateFlow.value
        populateScanList(state.discovered, state.linkState == BleLinkState.SCANNING)

        scanDialog = AlertDialog.Builder(this)
            .setTitle("Spigen Audio Devices")
            .setView(container)
            .setPositiveButton("Rescan") { _, _ ->
                HeadphoneBleService.sendCommandIntent(
                    this,
                    Intent(HeadphoneBleService.ACTION_SCAN).apply { putExtra(HeadphoneBleService.EXTRA_AUTO_CONNECT, false) },
                )
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun populateScanList(list: List<DiscoveredHeadset>, scanning: Boolean) {
        val parent = scanListLayout ?: return
        parent.removeAllViews()
        if (list.isEmpty()) {
            parent.addView(TextView(this).apply {
                text = if (scanning) "Searching Spigen BLE & paired devices..." else "No Spigen device found.\nTurn headphones ON and tap Rescan."
                textSize = 13f
                setTextColor(colMuted)
                setPadding(0, dp(10), 0, dp(10))
            })
            return
        }
        for (dev in list) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundBg(colSurface, 10)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) }
                setOnClickListener {
                    scanDialog?.dismiss()
                    HeadphoneBleService.sendCommandIntent(
                        this@MainActivity,
                        Intent(HeadphoneBleService.ACTION_START_CONNECT).apply {
                            putExtra(HeadphoneBleService.EXTRA_ADDRESS, dev.address)
                            putExtra(HeadphoneBleService.EXTRA_NAME, dev.name)
                            putExtra(HeadphoneBleService.EXTRA_VENDOR_ID, dev.spec.vendorId)
                        },
                    )
                }
            }
            val bat = dev.batteryHint?.let { " • Bat $it%" } ?: ""
            item.addView(TextView(this).apply {
                text = "${dev.name} (${dev.spec.title})"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(colText)
            })
            item.addView(TextView(this).apply {
                text = "${dev.source}$bat • ${dev.address}"
                textSize = 11f
                setTextColor(colMuted)
            })
            parent.addView(item)
        }
    }

    private fun showSaveCustomDialog() {
        val input = EditText(this).apply {
            hint = "Preset name (e.g. Vocal Boost)"
            setTextColor(colText)
            setHintTextColor(colMuted)
        }
        AlertDialog.Builder(this)
            .setTitle("Save Custom EQ")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    HeadphoneBleService.instance?.saveCustomPreset(name)
                    toast("Saved '$name'")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRenameImportedDialog(preset: EqPreset) {
        val input = EditText(this).apply {
            setText(preset.name)
            setTextColor(colText)
        }
        AlertDialog.Builder(this)
            .setTitle("Imported Active Headset EQ")
            .setMessage("Saved from headphones! Name it for your app & widget:")
            .setView(input)
            .setPositiveButton("Save Name") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) HeadphoneBleService.instance?.renameCustomPreset(preset.id, n)
            }
            .setNegativeButton("Keep '${preset.name}'", null)
            .show()
    }

    private fun showCustomPresetOptions(preset: EqPreset) {
        AlertDialog.Builder(this)
            .setTitle(preset.name)
            .setItems(arrayOf("Rename", "Delete")) { _, which ->
                if (which == 0) {
                    val input = EditText(this).apply {
                        setText(preset.name)
                        setTextColor(colText)
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Rename EQ")
                        .setView(input)
                        .setPositiveButton("Save") { _, _ ->
                            HeadphoneBleService.instance?.renameCustomPreset(preset.id, input.text.toString())
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    HeadphoneBleService.instance?.deleteCustomPreset(preset.id)
                    toast("Deleted '${preset.name}'")
                }
            }
            .show()
    }

    private fun showImportJsonDialog() {
        val input = EditText(this).apply {
            hint = "Paste JSON backup here"
            setTextColor(colText)
            setHintTextColor(colMuted)
            minLines = 3
        }
        AlertDialog.Builder(this)
            .setTitle("Restore EQ Backup")
            .setView(input)
            .setPositiveButton("Import") { _, _ ->
                val count = HeadphoneBleService.instance?.importBackupJson(input.text.toString()) ?: 0
                toast("Imported $count preset(s)")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFixesInfoDialog() {
        val msg = """
            AudioCompanion is an unofficial open-source companion for Spigen Audio headsets (SA-HP P10, SA-TW S10, SA-TW P20, SA-TW P10).
            
            Official App Bugs Fixed:
            1. Serialized BLE GATT queue (prevents race drops).
            2. Clean GATT teardown + auto-reconnect (fixes permanent disconnect trap).
            3. Hardware-first EQ & ANC read (CMD 32/34 / 000B — never goes blank).
            4. Aesthetic 2×4 Dark/Light Widget with dynamic battery SVG, ANC scenes, EQs, Gaming Mode & Direct Import.
            
            Keep the official Spigen Audio app closed while using this companion.
        """.trimIndent()
        AlertDialog.Builder(this)
            .setTitle("About & Bug Fixes")
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showWidgetCustomizeDialog(configuringWidgetId: Int?) {
        val spec = HeadphoneBleService.stateFlow.value.activeSpec
        val ancOptions = EqWidgetProvider.allAncOptionsForSpec(spec)
        val eqOptions = store.getAllEqPresets(spec)

        val chosenAnc = store.getWidgetAncKeys(spec).toMutableList()
        val chosenEq = store.getWidgetEqIds(spec).toMutableList()

        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(10))
            setBackgroundColor(colCard)
        }
        scroll.addView(body)

        val ancHeader = TextView(this).apply {
            text = "ANC Modes for Widget (${chosenAnc.size}/${CompanionStore.MAX_WIDGET_SLOTS})"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colAccent)
            setPadding(0, 0, 0, dp(4))
        }
        body.addView(ancHeader)

        ancOptions.forEach { opt ->
            val cb = CheckBox(this).apply {
                text = opt.label
                setTextColor(colText)
                isChecked = opt.key in chosenAnc
                setOnClickListener {
                    if (isChecked) {
                        if (chosenAnc.size >= CompanionStore.MAX_WIDGET_SLOTS) {
                            isChecked = false
                            toast("Max ${CompanionStore.MAX_WIDGET_SLOTS} ANC modes fit cleanly on widget")
                        } else if (opt.key !in chosenAnc) {
                            chosenAnc.add(opt.key)
                        }
                    } else {
                        chosenAnc.remove(opt.key)
                    }
                    ancHeader.text = "ANC Modes for Widget (${chosenAnc.size}/${CompanionStore.MAX_WIDGET_SLOTS})"
                }
            }
            body.addView(cb)
        }

        val eqHeader = TextView(this).apply {
            text = "EQs for Widget (${chosenEq.size}/${CompanionStore.MAX_WIDGET_SLOTS})"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colAccent)
            setPadding(0, dp(12), 0, dp(4))
        }
        body.addView(eqHeader)

        eqOptions.forEach { preset ->
            val cb = CheckBox(this).apply {
                text = if (preset.isBuiltIn) preset.name else "★ ${preset.name}"
                setTextColor(colText)
                isChecked = preset.id in chosenEq
                setOnClickListener {
                    if (isChecked) {
                        if (chosenEq.size >= CompanionStore.MAX_WIDGET_SLOTS) {
                            isChecked = false
                            toast("Max ${CompanionStore.MAX_WIDGET_SLOTS} EQs fit cleanly on widget")
                        } else if (preset.id !in chosenEq) {
                            chosenEq.add(preset.id)
                        }
                    } else {
                        chosenEq.remove(preset.id)
                    }
                    eqHeader.text = "EQs for Widget (${chosenEq.size}/${CompanionStore.MAX_WIDGET_SLOTS})"
                }
            }
            body.addView(cb)
        }

        AlertDialog.Builder(this)
            .setTitle("Customize 2×4 Widget")
            .setView(scroll)
            .setPositiveButton("Save to Widget") { _, _ ->
                val finalAnc = if (chosenAnc.isEmpty()) listOf(ancOptions.first().key) else chosenAnc
                val finalEq = if (chosenEq.isEmpty()) listOf(eqOptions.first().id) else chosenEq
                store.saveWidgetAncKeys(finalAnc)
                store.saveWidgetEqIds(finalEq)
                EqWidgetProvider.notifyWidgetDataChanged(this)
                toast("Widget updated!")
                if (configuringWidgetId != null) {
                    setResult(
                        RESULT_OK,
                        Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, configuringWidgetId),
                    )
                    finish()
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                if (configuringWidgetId != null) finish()
            }
            .setOnCancelListener {
                if (configuringWidgetId != null) finish()
            }
            .show()
    }

    private fun pinHomeWidget() {
        val mgr = getSystemService(AppWidgetManager::class.java)
        val provider = ComponentName(this, EqWidgetProvider::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && mgr != null && mgr.isRequestPinAppWidgetSupported) {
            mgr.requestPinAppWidget(provider, null, null)
        } else {
            toast("Long-press Home Screen -> Widgets -> Spigen EQ & ANC")
        }
    }

    private fun serviceAction(block: (HeadphoneBleService) -> Unit) {
        val svc = HeadphoneBleService.instance
        if (svc == null) {
            toast("Connect headset first")
            return
        }
        block(svc)
    }

    private fun hasBlePermissions(): Boolean {
        val scanOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
        val connOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else true
        return scanOk && connOk
    }

    private fun requestNeededPermissionsAndAutoConnect() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else if (HeadphoneBleService.stateFlow.value.linkState == BleLinkState.DISCONNECTED) {
            triggerAutoConnect()
        }
    }

    private fun iconForPreset(preset: EqPreset): Int = when (preset.id) {
        "preset_default" -> R.drawable.ic_eq_play
        "preset_pop" -> R.drawable.ic_eq_pop
        "preset_bass" -> R.drawable.ic_eq_bass
        "preset_rock" -> R.drawable.ic_eq_rock
        "preset_soft" -> R.drawable.ic_eq_soft
        "preset_classic" -> R.drawable.ic_eq_classic
        else -> R.drawable.ic_anc_bars
    }

    private fun sceneIcon(sc: AncScene): Int = when (sc) {
        AncScene.ADAPTIVE -> R.drawable.ic_anc_shield
        AncScene.NOISY -> R.drawable.ic_anc_noisy
        AncScene.COMMUTING -> R.drawable.ic_anc_commute
        AncScene.INDOOR -> R.drawable.ic_anc_indoor
        AncScene.ANTI_WIND -> R.drawable.ic_anc_wind
    }

    private fun sceneTitle(sc: AncScene): String = when (sc) {
        AncScene.ADAPTIVE -> "Adaptive"
        AncScene.NOISY -> "Noisy"
        AncScene.COMMUTING -> "Commuting"
        AncScene.INDOOR -> "Indoor"
        AncScene.ANTI_WIND -> "Anti-wind noise"
    }

    private fun sceneSubtitle(sc: AncScene): String = when (sc) {
        AncScene.ADAPTIVE -> "Self-adaption"
        AncScene.NOISY -> "Very noisy environment"
        AncScene.COMMUTING -> "Noisy environment"
        AncScene.INDOOR -> "Quiet environment"
        AncScene.ANTI_WIND -> "Anti-wind noise"
    }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundBg(colCard, 16, colDivider)
        setPadding(dp(15), dp(15), dp(15), dp(15))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
    }

    private fun sectionTitle(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        setTypeface(null, Typeface.BOLD)
        setTextColor(colText)
    }

    private fun makePrimaryButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = roundBg(colAccent, 12)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setOnClickListener { onClick() }
    }

    private fun makeSecondaryButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(colText)
        background = roundBg(colSurface, 12)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        setOnClickListener { onClick() }
    }

    private fun makeSmallOutlineButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 11f
        setTypeface(null, Typeface.BOLD)
        setTextColor(colText)
        background = roundBg(colSurface, 10, colDivider)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { onClick() }
    }

    private fun addIconSwitchRow(
        parent: LinearLayout,
        iconRes: Int,
        title: String,
        onChange: (Boolean) -> Unit,
    ): Switch {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        row.addView(ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(colAccent)
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) }
        })
        row.addView(TextView(this).apply {
            text = title
            textSize = 13f
            setTextColor(colText)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val sw = Switch(this).apply { setOnClickListener { onChange(isChecked) } }
        row.addView(sw)
        parent.addView(row)
        return sw
    }

    private fun addIconActionRow(
        iconRes: Int,
        title: String,
        trailingText: String,
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = roundBg(colSurface, 10)
        setPadding(dp(12), dp(11), dp(12), dp(11))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8) }
        setOnClickListener { onClick() }

        addView(ImageView(this@MainActivity).apply {
            setImageResource(iconRes)
            setColorFilter(colAccent)
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
        })
        addView(TextView(this@MainActivity).apply {
            text = title
            textSize = 13f
            setTextColor(colText)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        addView(TextView(this@MainActivity).apply {
            text = trailingText
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colAccent)
        })
    }

    private fun circleBg(fill: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
    }

    private fun circleStrokeBg(fill: Int, stroke: Int, strokeDp: Int = 1): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        setStroke(dp(strokeDp), stroke)
    }

    private fun roundBg(fill: Int, radiusDp: Int, stroke: Int? = null, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != null) setStroke(dp(strokeDp), stroke)
        }

    private fun formatDb(v: Double): String =
        if (v > 0) "+${"%.1f".format(v)}" else "%.1f".format(v)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
