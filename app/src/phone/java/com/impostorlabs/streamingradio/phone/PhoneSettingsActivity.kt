package com.impostorlabs.streamingradio.phone

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.data.AppearanceTheme
import com.impostorlabs.streamingradio.data.StreamBufferTier
import com.impostorlabs.streamingradio.data.AppPreferences

/** Focused English settings for the phone app. */
@androidx.annotation.OptIn(UnstableApi::class)
class PhoneSettingsActivity : AppCompatActivity() {
    private lateinit var prefs: AppPreferences
    private var tipJarGateway: TipJarGateway? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = PhoneUi.CANVAS
        prefs = AppPreferences(this)

        val root = PhoneUi.column(this).apply {
            setBackgroundColor(PhoneUi.CANVAS)
        }
        val content = PhoneUi.column(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(16))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            addView(content, PhoneUi.centeredContentParams(this@PhoneSettingsActivity))
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        buildContent(content)
        root.addView(
            PhoneCastUi.settingsRow(this),
            LinearLayout.LayoutParams(-1, -2).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        )
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

    private var settingsContent: LinearLayout? = null
    private var artworkSummaryView: TextView? = null
    private var themeSummaryView: TextView? = null
    private var themeSwatchView: View? = null
    private var bufferSummaryView: TextView? = null
    private var playlistsSummaryView: TextView? = null
    private var doneButton: Button? = null
    private var mostListenedSwitch: Switch? = null

    override fun onResume() {
        super.onResume()
        refreshPreferenceSummaries()
    }

    private fun refreshPreferenceSummaries() {
        artworkSummaryView?.text = if (prefs.onlineArtworkEnabled) "On" else "Local only"
        val currentTheme = AppearanceTheme.current(this)
        themeSummaryView?.text = currentTheme.name
        themeSwatchView?.background = PhoneUi.shape(this, currentTheme.accent, 999)
        val tier = StreamBufferTier.TIERS[prefs.bufferTierIndex.coerceIn(StreamBufferTier.TIERS.indices)]
        bufferSummaryView?.text = tier.title
        val count = com.impostorlabs.streamingradio.data.StationCatalog.get(this).playlists().size
        playlistsSummaryView?.text = if (count == 0) {
            getString(R.string.phone_settings_playlists_empty)
        } else {
            resources.getQuantityString(R.plurals.phone_settings_playlists_count, count, count)
        }
        doneButton?.let { btn ->
            btn.setTextColor(currentTheme.onAccent)
            btn.background = PhoneUi.rippleSurface(this, currentTheme.accent, radius = 12, darkRipple = true)
        }
        mostListenedSwitch?.let { sw ->
            sw.thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(currentTheme.accent, PhoneUi.MUTED)
            )
            sw.trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf((currentTheme.accent and 0x00ffffff) or 0x66000000, PhoneUi.CONTROL)
            )
        }
    }

    private fun buildContent(content: LinearLayout) {
        settingsContent = content
        val header = PhoneUi.row(this)
        val title = PhoneUi.heading(this, getString(R.string.phone_settings_title))
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        val done = PhoneUi.button(this, getString(R.string.phone_settings_done), primary = true) {
            finish()
        }.apply {
            minWidth = dp(72)
            minimumWidth = dp(72)
            minHeight = dp(48)
            minimumHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(-2, -2)
            textSize = 16f
            setTextColor(AppearanceTheme.current(this@PhoneSettingsActivity).onAccent)
            setTypeface(typeface, Typeface.BOLD)
        }
        doneButton = done
        header.addView(done)
        content.addView(header)

        content.addView(PhoneUi.gap(this, 16))
        artworkSummaryView = addPreferenceRowWithValue(content, R.string.phone_settings_artwork) {
            showArtworkChoices()
        }
        content.addView(PhoneUi.divider(this))
        addThemeRow(content)
        content.addView(PhoneUi.divider(this))
        addMostListenedToggleRow(content)
        content.addView(PhoneUi.divider(this))
        bufferSummaryView = addPreferenceRowWithValue(content, R.string.phone_settings_buffer) {
            showBufferChoices()
        }
        content.addView(PhoneUi.divider(this))
        playlistsSummaryView = addPreferenceRowWithValue(content, R.string.phone_settings_playlists) {
            startActivity(android.content.Intent(this, PhonePlaylistCatalogActivity::class.java))
        }
        content.addView(PhoneUi.divider(this))
        addPreferenceRowWithSummary(
            parent = content,
            label = R.string.phone_settings_quick_guide,
            summary = R.string.phone_settings_quick_guide_summary,
            rowTag = "phone_settings_quick_guide_row"
        ) {
            PhoneHelpWalkthrough.requestReplay(this)
            startActivity(
                android.content.Intent(this, PhoneLibraryActivity::class.java).apply {
                    addFlags(
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                }
            )
            finish()
        }
        content.addView(PhoneUi.divider(this))
        addPreferenceRow(content, R.string.privacy_policy) {
            showPrivacyPolicy()
        }
        content.addView(PhoneUi.divider(this))
        addPreferenceRow(content, R.string.phone_settings_licenses) {
            showOpenSourceLicenses()
        }
        content.addView(PhoneUi.divider(this))
        addPreferenceRow(content, R.string.phone_settings_share_logs) {
            shareDiagnosticLogs()
        }
        content.addView(PhoneUi.divider(this))
        addPreferenceRowWithSummary(
            parent = content,
            label = R.string.phone_settings_tip_jar,
            summary = R.string.phone_settings_tip_jar_summary,
            rowTag = "phone_settings_tip_jar_row"
        ) {
            showTipJarDialog()
        }
        content.addView(PhoneUi.divider(this))
        refreshPreferenceSummaries()
    }

    override fun onDestroy() {
        tipJarGateway?.close()
        tipJarGateway = null
        super.onDestroy()
    }

    private fun shareDiagnosticLogs() {
        if (!PhoneDiagnosticLog.tryBeginExport()) return
        lifecycleScope.launch {
            val snapshot = PhoneDiagnosticLog.captureCastSummary(this@PhoneSettingsActivity)
            val report = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                PhoneDiagnosticLog.buildReport(applicationContext, snapshot)
            }
            val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_SUBJECT, "Streaming Radio diagnostic logs")
                putExtra(android.content.Intent.EXTRA_TEXT, report)
            }
            runCatching {
                startActivity(android.content.Intent.createChooser(share, getString(R.string.phone_settings_share_logs)))
            }
        }.invokeOnCompletion { PhoneDiagnosticLog.finishExport() }
    }

    private fun createChevron(): android.widget.ImageView = android.widget.ImageView(this).apply {
        setImageResource(R.drawable.phone_ic_chevron_right)
        imageTintList = ColorStateList.valueOf(PhoneUi.MUTED)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
            marginStart = dp(8)
        }
    }

    private fun addPreferenceRow(parent: LinearLayout, label: Int, action: () -> Unit) {
        val row = PhoneUi.row(this).apply {
            minimumHeight = dp(52)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = PhoneUi.rippleSurface(this@PhoneSettingsActivity, PhoneUi.CANVAS, 8)
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
            ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            })
        }
        row.addView(PhoneUi.text(this, getString(label), 16f), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(createChevron())
        parent.addView(row)
    }

    private fun addPreferenceRowWithValue(
        parent: LinearLayout,
        label: Int,
        action: () -> Unit
    ): TextView {
        val row = PhoneUi.row(this).apply {
            minimumHeight = dp(56)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = PhoneUi.rippleSurface(this@PhoneSettingsActivity, PhoneUi.CANVAS, 8)
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
            ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            })
        }
        val summaryView = PhoneUi.text(this, "", 13f, muted = true)
        val labels = PhoneUi.column(this).apply {
            isClickable = true
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { row.performClick() }
            addView(PhoneUi.text(this@PhoneSettingsActivity, getString(label), 16f))
            addView(summaryView)
        }
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(createChevron())
        parent.addView(row)
        return summaryView
    }

    private fun addThemeRow(parent: LinearLayout) {
        val row = PhoneUi.row(this).apply {
            tag = "phone_settings_theme_row"
            minimumHeight = dp(56)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = PhoneUi.rippleSurface(this@PhoneSettingsActivity, PhoneUi.CANVAS, 8)
            isClickable = true
            isFocusable = true
            setOnClickListener { showThemeChoices() }
            ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            })
        }
        val summaryView = PhoneUi.text(this, "", 13f, muted = true)
        themeSummaryView = summaryView
        val labels = PhoneUi.column(this).apply {
            isClickable = true
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { row.performClick() }
            addView(PhoneUi.text(this@PhoneSettingsActivity, getString(R.string.phone_settings_theme), 16f))
            addView(summaryView)
        }
        val swatch = View(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                marginStart = dp(8)
            }
        }
        themeSwatchView = swatch
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(swatch)
        row.addView(createChevron())
        parent.addView(row)
    }

    private fun showThemeChoices() {
        val presets = AppearanceTheme.presets
        val current = AppearanceTheme.current(this)
        val container = PhoneUi.column(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
            .setTitle(R.string.phone_settings_theme_title)
            .setView(ScrollView(this).apply { addView(container) })
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        presets.forEach { preset ->
            val selected = preset.id == current.id
            val choiceRow = PhoneUi.row(this).apply {
                tag = "phone_theme_choice_${preset.id}"
                minimumHeight = dp(52)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                isClickable = true
                isFocusable = true
                isSelected = selected
                background = PhoneUi.rippleSurface(
                    this@PhoneSettingsActivity,
                    if (selected) PhoneUi.CONTROL else PhoneUi.SURFACE,
                    radius = 12,
                    strokeColor = if (selected) preset.accent else null,
                    strokeWidthDp = 2
                )
                setOnClickListener {
                    AppearanceTheme.select(this@PhoneSettingsActivity, preset.id)
                    refreshPreferenceSummaries()
                    dialog.dismiss()
                }
            }
            val dot = View(this).apply {
                background = PhoneUi.shape(this@PhoneSettingsActivity, preset.accent, 999)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                    marginEnd = dp(14)
                }
            }
            choiceRow.addView(dot)
            choiceRow.addView(
                PhoneUi.text(this, preset.name, 16f).apply {
                    if (selected) setTypeface(typeface, Typeface.BOLD)
                },
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            if (selected) {
                choiceRow.addView(android.widget.ImageView(this).apply {
                    setImageResource(R.drawable.ic_check)
                    imageTintList = ColorStateList.valueOf(preset.accent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                })
            }
            container.addView(
                choiceRow,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
            )
        }
        dialog.show()
    }

    private fun addPreferenceRowWithSummary(
        parent: LinearLayout,
        label: Int,
        summary: Int,
        rowTag: String? = null,
        action: () -> Unit
    ) {
        val row = PhoneUi.row(this).apply {
            tag = rowTag
            minimumHeight = dp(56)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = PhoneUi.rippleSurface(this@PhoneSettingsActivity, PhoneUi.CANVAS, 8)
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
            ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            })
        }
        val labels = PhoneUi.column(this).apply {
            isClickable = true
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { row.performClick() }
            addView(PhoneUi.text(this@PhoneSettingsActivity, getString(label), 16f))
            addView(PhoneUi.text(this@PhoneSettingsActivity, getString(summary), 13f, muted = true))
        }
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(createChevron())
        parent.addView(row)
    }

    private fun showArtworkChoices() {
        val choices = arrayOf(
            getString(R.string.phone_settings_artwork_online),
            getString(R.string.phone_settings_artwork_local)
        )
        val selected = if (prefs.onlineArtworkEnabled) 0 else 1
        val builder = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
        val indicatorTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(AppearanceTheme.current(this).accent, PhoneUi.MUTED)
        )
        val adapter = object : ArrayAdapter<String>(
            builder.context,
            com.google.android.material.R.layout.mtrl_alert_select_dialog_singlechoice,
            choices
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(PhoneUi.TEXT)
                    TextViewCompat.setCompoundDrawableTintList(this, indicatorTint)
                }
        }
        builder
            .setTitle(R.string.phone_settings_artwork)
            .setSingleChoiceItems(adapter, selected) { dialog, which ->
                prefs.onlineArtworkEnabled = which == 0
                refreshPreferenceSummaries()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun addMostListenedToggleRow(parent: LinearLayout) {
        val row = PhoneUi.row(this).apply {
            minimumHeight = dp(56)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = PhoneUi.rippleSurface(this@PhoneSettingsActivity, PhoneUi.CANVAS, 8)
            isClickable = true
            isFocusable = true
        }
        val labels = PhoneUi.column(this).apply {
            addView(PhoneUi.text(this@PhoneSettingsActivity, getString(R.string.phone_settings_enable_most_listened), 16f))
            addView(PhoneUi.text(this@PhoneSettingsActivity, getString(R.string.phone_settings_enable_most_listened_summary), 13f, muted = true))
        }
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        val accent = AppearanceTheme.current(this).accent
        val toggle = Switch(this).apply {
            minHeight = dp(48)
            minimumHeight = dp(48)
            contentDescription = getString(R.string.phone_settings_enable_most_listened)
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(accent, PhoneUi.MUTED)
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf((accent and 0x00ffffff) or 0x66000000, PhoneUi.CONTROL)
            )
            isChecked = prefs.mostListenedModeEnabled
            jumpDrawablesToCurrentState()
            setOnCheckedChangeListener { _, enabled ->
                prefs.mostListenedModeEnabled = enabled
            }
        }
        mostListenedSwitch = toggle
        row.setOnClickListener { toggle.toggle() }
        row.addView(toggle)
        parent.addView(row)
    }

    private fun showBufferChoices() {
        val choices = StreamBufferTier.TIERS.map { tier ->
            SpannableString(tier.title.replace(" (", "\n(")).apply {
                val titleEnd = indexOf('\n')
                if (titleEnd < 0) return@apply
                val descriptionStart = titleEnd + 1
                setSpan(StyleSpan(Typeface.BOLD), 0, titleEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(0.875f), descriptionStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(PhoneUi.MUTED), descriptionStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        val selected = prefs.bufferTierIndex.coerceIn(StreamBufferTier.TIERS.indices)
        val builder = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
        val indicatorTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(AppearanceTheme.current(this).accent, PhoneUi.MUTED)
        )
        val adapter = object : ArrayAdapter<CharSequence>(
            builder.context,
            com.google.android.material.R.layout.mtrl_alert_select_dialog_singlechoice,
            choices
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    minimumHeight = dp(64)
                    setPaddingRelative(paddingStart, dp(8), paddingEnd, dp(8))
                    setTextColor(PhoneUi.TEXT)
                    TextViewCompat.setCompoundDrawableTintList(this, indicatorTint)
                }
        }
        builder
            .setTitle(R.string.phone_settings_buffer)
            .setSingleChoiceItems(adapter, selected) { dialog, which ->
                prefs.bufferTierIndex = which
                refreshPreferenceSummaries()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showPrivacyPolicy() {
        val policy = assets.open("legal/privacy-policy.txt")
            .bufferedReader().use { it.readText() }
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
            .setTitle(R.string.privacy_policy)
            .setMessage(policy)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showOpenSourceLicenses() {
        val documents = listOf(
            "legal/open-source-notices.txt",
            "legal/dependency-notices.txt",
            "legal/runtime-dependency-notices.txt",
            "legal/apache-2.0.txt",
            "legal/lucide-isc.txt",
            "legal/openai-loading-indicator-MIT.txt"
        ).joinToString("\n\n") { path ->
            assets.open(path).bufferedReader().use { it.readText() }
        }
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
            .setTitle(R.string.phone_settings_licenses)
            .setMessage(documents)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showTipJarDialog() {
        val gateway = tipJarGateway ?: PhoneTipJarFactory.create(this).also { tipJarGateway = it }
        val container = PhoneUi.column(this).apply {
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        container.addView(
            PhoneUi.text(this, getString(R.string.phone_tip_jar_body), 14f, muted = true)
        )
        container.addView(PhoneUi.gap(this, 16))

        val priceViews = mutableMapOf<TipJarTier, TextView>()
        val rowViews = mutableMapOf<TipJarTier, View>()

        fun addTierRow(tier: TipJarTier, labelRes: Int, summaryRes: Int? = null) {
            val row = PhoneUi.row(this).apply {
                tag = "tip_jar_tier_${tier.productId}"
                minimumHeight = dp(52)
                background = PhoneUi.rippleSurface(this@PhoneSettingsActivity, PhoneUi.CONTROL, radius = 12)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                isClickable = true
                isFocusable = true
                isEnabled = false
                alpha = 0.55f
                ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: AccessibilityNodeInfoCompat
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = Button::class.java.name
                    }
                })
            }
            val labels = PhoneUi.column(this).apply {
                addView(PhoneUi.text(this@PhoneSettingsActivity, getString(labelRes), 15f).apply {
                    setTypeface(typeface, Typeface.BOLD)
                })
                if (summaryRes != null) {
                    addView(PhoneUi.text(this@PhoneSettingsActivity, getString(summaryRes), 12f, muted = true))
                }
            }
            val price = PhoneUi.text(this, "…", 15f).apply {
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(12)
                }
            }
            row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(price)
            container.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(10)
                }
            )
            priceViews[tier] = price
            rowViews[tier] = row
        }

        addTierRow(TipJarTier.SMALL, R.string.phone_tip_jar_small)
        addTierRow(TipJarTier.MEDIUM, R.string.phone_tip_jar_medium)
        addTierRow(TipJarTier.LARGE, R.string.phone_tip_jar_large)
        addTierRow(TipJarTier.CUSTOM, R.string.phone_tip_jar_custom, R.string.phone_tip_jar_custom_summary)

        val status = PhoneUi.text(this, getString(R.string.phone_tip_jar_loading), 12f, muted = true).apply {
            tag = "tip_jar_status"
            ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
        }
        container.addView(PhoneUi.gap(this, 4))
        container.addView(status)

        val dialogScroll = ScrollView(this).apply { addView(container) }
        val dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_StreamingRadioPhone_BufferDialog)
            .setTitle(R.string.phone_settings_tip_jar)
            .setView(dialogScroll)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        for ((tier, row) in rowViews) {
            row.setOnClickListener {
                if (!row.isEnabled) return@setOnClickListener
                gateway.launchTip(this, tier) { outcome ->
                    if (isFinishing || isDestroyed) return@launchTip
                    status.text = when (outcome) {
                        TipJarPurchaseOutcome.THANKS -> getString(R.string.phone_tip_jar_thanks)
                        TipJarPurchaseOutcome.PENDING -> getString(R.string.phone_tip_jar_pending)
                        TipJarPurchaseOutcome.CANCELLED -> getString(R.string.phone_tip_jar_footer)
                        TipJarPurchaseOutcome.ERROR -> getString(R.string.phone_tip_jar_error)
                    }
                }
            }
        }

        dialog.show()

        gateway.loadCatalog { state ->
            if (isFinishing || isDestroyed || !dialog.isShowing) return@loadCatalog
            when (state) {
                TipJarState.Loading -> {
                    status.text = getString(R.string.phone_tip_jar_loading)
                }
                is TipJarState.Ready -> {
                    status.text = getString(R.string.phone_tip_jar_footer)
                    for (tier in TipJarTier.entries) {
                        val rawPrice = state.formattedPrices[tier]
                        val row = rowViews[tier] ?: continue
                        val priceView = priceViews[tier] ?: continue
                        if (rawPrice != null) {
                            priceView.text = if (tier.isMultiQuantity) {
                                getString(R.string.phone_tip_jar_custom_price_format, rawPrice)
                            } else {
                                rawPrice
                            }
                            row.isEnabled = true
                            row.alpha = 1f
                        } else {
                            priceView.text = "—"
                            row.isEnabled = false
                            row.alpha = 0.45f
                        }
                    }
                }
                TipJarState.Unavailable -> {
                    status.text = getString(R.string.phone_tip_jar_unavailable)
                    for (tier in TipJarTier.entries) {
                        priceViews[tier]?.text = "—"
                        rowViews[tier]?.apply {
                            isEnabled = false
                            alpha = 0.45f
                        }
                    }
                }
            }
        }
    }

    private fun dp(value: Int) = PhoneUi.dp(this, value)
}
