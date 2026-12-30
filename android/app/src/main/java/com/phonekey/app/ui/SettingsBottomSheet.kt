package com.phonekey.app.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.phonekey.app.BuildConfig
import com.phonekey.app.R
import com.phonekey.app.databinding.BottomSheetSettingsBinding
import com.phonekey.app.net.ConnectionProblem
import com.phonekey.app.net.TransportManager
import com.phonekey.app.prefs.AppMode
import com.phonekey.app.prefs.AppPrefs
import com.phonekey.app.prefs.HapticStrength
import com.phonekey.app.prefs.KeyHeightOption
import com.phonekey.app.service.PhoneKeyService
import com.phonekey.app.service.ServiceConnectionStatus
import com.phonekey.app.usb.UsbSetupBannerState
import com.phonekey.app.usb.UsbSetupHelper
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class SettingsBottomSheet : BottomSheetDialogFragment() {

    interface Host {
        fun onThemePaletteChanged(palette: ThemePalette)
        fun onKeyHeightChanged(option: KeyHeightOption)
        fun onHapticStrengthChanged(strength: HapticStrength)
        fun onLongPressDelayChanged(delayMs: Int)
        fun onDefaultSendWithEnterChanged(enabled: Boolean)
        fun onKeepScreenAwakeChanged(enabled: Boolean)
        fun onConnectToggleRequested()
        fun onReconnectRequested()
        fun onPairRequested()
        fun onForgetPcsRequested()
        fun onCheckUpdatesRequested()
    }

    private var _binding: BottomSheetSettingsBinding? = null
    private val binding get() = _binding!!
    private lateinit var prefs: AppPrefs
    private var currentUsbState: UsbSetupBannerState = UsbSetupBannerState.ALL_READY
    private val themeTileViews = mutableListOf<Pair<ThemePalette, ThemeTileHolder>>()

    private data class ThemeTileHolder(
        val card: MaterialCardView,
        val checkIcon: ImageView
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = AppPrefs(requireContext())
        val host = activity as? Host

        // 1. Studio Theme Swatches
        buildThemeSwatchGrid(host)

        // 2. Connection Controls
        binding.btnSheetConnectToggle.setOnClickListener {
            host?.onConnectToggleRequested()
        }
        binding.btnSheetReconnect.setOnClickListener {
            host?.onReconnectRequested()
        }

        binding.switchSheetAutoConnect.isChecked = prefs.autoConnect
        binding.switchSheetAutoConnect.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoConnect = isChecked
        }

        binding.switchSheetKeepAwake.isChecked = prefs.keepScreenAwake
        binding.switchSheetKeepAwake.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepScreenAwake = isChecked
            host?.onKeepScreenAwakeChanged(isChecked)
        }

        binding.etSheetManualIp.setText(prefs.manualHostIp)
        binding.etSheetManualIp.addTextChangedListener(simpleWatcher { prefs.manualHostIp = it })

        renderPairedPcs()
        binding.btnSheetPair.setOnClickListener {
            dismiss()
            host?.onPairRequested()
        }
        binding.btnSheetForget.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.forget_title)
                .setMessage(R.string.forget_message)
                .setPositiveButton(R.string.action_forget) { _, _ ->
                    host?.onForgetPcsRequested()
                    if (_binding != null) renderPairedPcs()
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }

        // USB Setup Helper shortcut
        binding.btnSheetUsbAction.setOnClickListener {
            val ctx = requireContext()
            when (currentUsbState) {
                UsbSetupBannerState.NEED_DEV_OPTIONS -> {
                    Toast.makeText(ctx, R.string.usb_banner_dev_options_toast, Toast.LENGTH_LONG).show()
                    UsbSetupHelper.openAboutPhone(ctx)
                }
                UsbSetupBannerState.NEED_USB_DEBUGGING, UsbSetupBannerState.ALL_READY -> {
                    UsbSetupHelper.openDeveloperSettingHighlighted(ctx, UsbSetupHelper.PREF_KEY_ENABLE_ADB)
                }
                UsbSetupBannerState.TIP_ADB_TIMEOUT -> {
                    UsbSetupHelper.openDeveloperSettingHighlighted(ctx, UsbSetupHelper.PREF_KEY_ADB_AUTH_TIMEOUT)
                }
            }
        }

        // 3. Keyboard & Chat Ergonomics
        val initialHeightBtn = when (prefs.keyHeight) {
            KeyHeightOption.COMPACT -> R.id.btnSheetHeightCompact
            KeyHeightOption.BALANCED -> R.id.btnSheetHeightBalanced
            KeyHeightOption.TALL -> R.id.btnSheetHeightTall
        }
        binding.toggleSheetKeyHeight.check(initialHeightBtn)
        binding.toggleSheetKeyHeight.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val opt = when (checkedId) {
                R.id.btnSheetHeightCompact -> KeyHeightOption.COMPACT
                R.id.btnSheetHeightTall -> KeyHeightOption.TALL
                else -> KeyHeightOption.BALANCED
            }
            prefs.keyHeight = opt
            host?.onKeyHeightChanged(opt)
        }

        val initialHapticBtn = when (prefs.hapticStrength) {
            HapticStrength.OFF -> R.id.btnSheetHapticOff
            HapticStrength.SUBTLE -> R.id.btnSheetHapticSubtle
            HapticStrength.CRISP -> R.id.btnSheetHapticCrisp
        }
        binding.toggleSheetHaptics.check(initialHapticBtn)
        binding.toggleSheetHaptics.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val strength = when (checkedId) {
                R.id.btnSheetHapticOff -> HapticStrength.OFF
                R.id.btnSheetHapticSubtle -> HapticStrength.SUBTLE
                else -> HapticStrength.CRISP
            }
            prefs.hapticStrength = strength
            host?.onHapticStrengthChanged(strength)
        }

        val initialDelay = ((prefs.longPressDelayMs / 20f).roundToInt() * 20f).coerceIn(200f, 500f)
        binding.sliderSheetLongPress.value = initialDelay
        binding.tvSheetLongPressVal.text = "${initialDelay.toInt()} ms"
        binding.sliderSheetLongPress.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val ms = value.roundToInt().coerceIn(AppPrefs.MIN_LONG_PRESS_MS, AppPrefs.MAX_LONG_PRESS_MS)
            prefs.longPressDelayMs = ms
            binding.tvSheetLongPressVal.text = "$ms ms"
            host?.onLongPressDelayChanged(ms)
        }

        binding.switchSheetDefaultEnter.isChecked = prefs.defaultSendWithEnter
        binding.switchSheetDefaultEnter.setOnCheckedChangeListener { _, isChecked ->
            prefs.defaultSendWithEnter = isChecked
            host?.onDefaultSendWithEnterChanged(isChecked)
        }

        binding.switchSheetSaveRecent.isChecked = prefs.saveRecentMessages
        binding.switchSheetSaveRecent.setOnCheckedChangeListener { _, isChecked ->
            prefs.saveRecentMessages = isChecked
        }

        val initialStartupBtn = when (prefs.defaultStartupMode) {
            AppMode.CHAT -> R.id.btnSheetStartupChat
            AppMode.KEYBOARD -> R.id.btnSheetStartupKeyboard
        }
        binding.toggleSheetStartupMode.check(initialStartupBtn)
        binding.toggleSheetStartupMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.defaultStartupMode = if (checkedId == R.id.btnSheetStartupKeyboard) {
                AppMode.KEYBOARD
            } else {
                AppMode.CHAT
            }
        }

        // 4. Updates & Version Footer
        binding.tvSheetVersion.text = getString(R.string.version_footer, BuildConfig.VERSION_NAME)
        binding.btnSheetCheckUpdates.setOnClickListener {
            dismiss()
            host?.onCheckUpdatesRequested()
        }

        val fallbackPhoneName = TransportManager.resolveFriendlyDeviceName(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                PhoneKeyService.uiState.collect { state ->
                    val statusText = when {
                        state.problem == ConnectionProblem.NOT_PAIRED -> getString(R.string.status_not_paired)
                        state.status == ServiceConnectionStatus.CONNECTED_USB -> getString(R.string.status_connected_usb_full)
                        state.status == ServiceConnectionStatus.CONNECTED_WIFI -> getString(R.string.status_connected_wifi_full)
                        state.status == ServiceConnectionStatus.SEARCHING -> getString(R.string.status_searching)
                        else -> getString(R.string.status_disconnected)
                    }
                    binding.tvSheetConnStatus.text = statusText
                    binding.tvSheetConnSub.text = when {
                        state.errorMessage != null -> state.errorMessage
                        state.hostName.isNotBlank() -> getString(R.string.connected_pc_label, state.hostName)
                        else -> getString(R.string.device_label, state.deviceName.ifBlank { fallbackPhoneName })
                    }
                    binding.btnSheetConnectToggle.text = if (state.isActive) {
                        getString(R.string.action_disconnect)
                    } else {
                        getString(R.string.action_connect)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUsbCard()
    }

    private fun renderPairedPcs() {
        val pcs = prefs.pairedPcs
        binding.tvSheetPairedPcs.text = if (pcs.isEmpty()) {
            getString(R.string.paired_none)
        } else {
            getString(R.string.paired_with, pcs.joinToString { it.hostName })
        }
        binding.btnSheetForget.isEnabled = pcs.isNotEmpty()
    }

    private fun refreshUsbCard() {
        val ctx = context ?: return
        currentUsbState = UsbSetupHelper.evaluateBannerState(ctx, timeoutTipDismissed = false)
        when (currentUsbState) {
            UsbSetupBannerState.NEED_DEV_OPTIONS -> {
                binding.ivSheetUsbIcon.setImageResource(R.drawable.ic_usb)
                binding.tvSheetUsbStatus.setText(R.string.usb_banner_need_dev_options)
                binding.btnSheetUsbAction.setText(R.string.usb_banner_btn_about_phone)
            }
            UsbSetupBannerState.NEED_USB_DEBUGGING -> {
                binding.ivSheetUsbIcon.setImageResource(R.drawable.ic_usb)
                binding.tvSheetUsbStatus.setText(R.string.usb_banner_need_usb_debug)
                binding.btnSheetUsbAction.setText(R.string.usb_banner_btn_enable_usb)
            }
            UsbSetupBannerState.TIP_ADB_TIMEOUT -> {
                binding.ivSheetUsbIcon.setImageResource(R.drawable.ic_usb)
                binding.tvSheetUsbStatus.setText(R.string.usb_banner_adb_timeout_tip)
                binding.btnSheetUsbAction.setText(R.string.usb_banner_btn_open_setting)
            }
            UsbSetupBannerState.ALL_READY -> {
                binding.ivSheetUsbIcon.setImageResource(R.drawable.ic_check_circle)
                binding.tvSheetUsbStatus.setText(R.string.usb_ready_summary)
                binding.btnSheetUsbAction.setText(R.string.settings_usb_debug_shortcut)
            }
        }
    }

    private fun buildThemeSwatchGrid(host: Host?) {
        val ctx = requireContext()
        val dp = resources.displayMetrics.density
        binding.containerThemeRows.removeAllViews()
        themeTileViews.clear()

        val selectedId = prefs.themeId
        ThemePalettes.all.chunked(3).forEachIndexed { rowIndex, rowPalettes ->
            val rowLayout = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowIndex > 0) topMargin = (10 * dp).toInt()
                }
            }

            rowPalettes.forEachIndexed { colIndex, palette ->
                val card = MaterialCardView(ctx).apply {
                    radius = 16f * dp
                    cardElevation = 0f
                    isClickable = true
                    isFocusable = true
                    setCardBackgroundColor(palette.bgMid)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (colIndex > 0) marginStart = (8 * dp).toInt()
                    }
                }

                val content = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding((8 * dp).toInt(), (11 * dp).toInt(), (8 * dp).toInt(), (9 * dp).toInt())
                }

                val swatchSize = (36 * dp).toInt()
                val swatchFrame = FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(swatchSize, swatchSize)
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(palette.swatchStart, palette.swatchEnd)
                    ).apply {
                        shape = GradientDrawable.OVAL
                        setStroke((1.5f * dp).toInt(), Color.parseColor("#55FFFFFF"))
                    }
                }

                val checkIcon = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check_circle)
                    setColorFilter(Color.WHITE)
                    val iconSize = (19 * dp).toInt()
                    layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                    visibility = if (palette.id == selectedId) View.VISIBLE else View.GONE
                }
                swatchFrame.addView(checkIcon)

                val label = TextView(ctx).apply {
                    text = palette.displayName
                    textSize = 11.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(palette.textPrimary)
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = (6 * dp).toInt()
                    }
                }

                content.addView(swatchFrame)
                content.addView(label)
                card.addView(content)

                themeTileViews.add(palette to ThemeTileHolder(card, checkIcon))
                card.setOnClickListener {
                    prefs.themeId = palette.id
                    refreshThemeTileSelection(palette.id)
                    host?.onThemePaletteChanged(palette)
                }

                rowLayout.addView(card)
            }
            binding.containerThemeRows.addView(rowLayout)
        }
        refreshThemeTileSelection(selectedId)
    }

    private fun refreshThemeTileSelection(selectedId: String) {
        val dp = resources.displayMetrics.density
        val outlineColor = MaterialColors.getColor(
            binding.root,
            com.google.android.material.R.attr.colorOutlineVariant,
            Color.GRAY
        )
        for ((palette, holder) in themeTileViews) {
            val selected = palette.id == selectedId
            holder.checkIcon.visibility = if (selected) View.VISIBLE else View.GONE
            holder.card.strokeWidth = if (selected) (2.5f * dp).toInt() else (1f * dp).toInt()
            holder.card.strokeColor = if (selected) palette.swatchStart else outlineColor
        }
    }

    private fun simpleWatcher(onChanged: (String) -> Unit): TextWatcher {
        return object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                onChanged(s?.toString().orEmpty())
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "SettingsBottomSheet"
    }
}
