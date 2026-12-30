package com.phonekey.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.phonekey.app.databinding.ActivityMainBinding
import com.phonekey.app.input.LiveEditOp
import com.phonekey.app.input.LiveTypingDiffEngine
import com.phonekey.app.input.ModifierAction
import com.phonekey.app.input.ModifierKey
import com.phonekey.app.input.ModifierStateMachine
import com.phonekey.app.input.ModifierVisualState
import com.phonekey.app.net.ConnectionProblem
import com.phonekey.app.net.PairingFailure
import com.phonekey.app.net.PairingManager
import com.phonekey.app.net.PairingState
import com.phonekey.app.prefs.AppMode
import com.phonekey.app.prefs.AppPrefs
import com.phonekey.app.prefs.ChatSubMode
import com.phonekey.app.prefs.HapticStrength
import com.phonekey.app.prefs.KeyHeightOption
import com.phonekey.app.protocol.Protocol
import com.phonekey.app.service.PhoneKeyService
import com.phonekey.app.service.ServiceConnectionStatus
import com.phonekey.app.service.ServiceUiState
import com.phonekey.app.ui.HapticHelper
import com.phonekey.app.ui.HoldRepeatHelper
import com.phonekey.app.ui.KeyCapKind
import com.phonekey.app.ui.SettingsBottomSheet
import com.phonekey.app.ui.ThemePalette
import com.phonekey.app.ui.ThemePalettes
import com.phonekey.app.ui.WindowsKeyboardView
import com.phonekey.app.update.UpdateChecker
import kotlinx.coroutines.launch

data class FunctionStripKey(
    val label: String,
    val canonicalKey: String? = null,
    val macroId: String? = null,
    val physicalHold: Boolean = false,
    val kind: KeyCapKind = KeyCapKind.SPECIAL
)

class MainActivity : AppCompatActivity(), SettingsBottomSheet.Host {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private var currentPalette: ThemePalette = ThemePalettes.AURORA

    private var currentMode: AppMode = AppMode.CHAT
    private var currentChatSubMode: ChatSubMode = ChatSubMode.COMPOSE
    private var sendWithEnter: Boolean = false
    private var fnLayerActive: Boolean = false
    private var hardwareHoldMode: Boolean = false
    private var userDisconnectedThisSession: Boolean = false
    private var lastServiceState: ServiceUiState = ServiceUiState()

    private val liveDiffEngine = LiveTypingDiffEngine()
    private var suppressLiveWatcher = false

    private val modifierStateMachine = ModifierStateMachine()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val screenAwakeCheck = Runnable { updateScreenAwake() }
    private var screenKeptAwake = false
    private var lastUserInputMs = 0L
    private var pairingDialog: AlertDialog? = null
    private val modifierHoldRunnables = HashMap<ModifierKey, Runnable>()

    // Dynamic button views for instant theme refreshes
    private val punctChips = mutableListOf<Pair<TextView, KeyCapKind>>()
    private val editDeckButtons = mutableListOf<Pair<TextView, KeyCapKind>>()
    private val cursorDeckButtons = mutableListOf<Pair<TextView, KeyCapKind>>()
    private val fnStripButtons = mutableListOf<Pair<TextView, KeyCapKind>>()
    private val modifierButtons = LinkedHashMap<ModifierKey, TextView>()
    private var btnFnToggle: TextView? = null
    private var btnHoldToggle: TextView? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Service runs smoothly regardless of notification permission. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        currentPalette = ThemePalettes.byId(prefs.themeId)
        currentMode = prefs.defaultStartupMode
        sendWithEnter = prefs.defaultSendWithEnter
        hardwareHoldMode = prefs.hardwareHoldMode

        applySystemBarAndImeInsets()
        setupTopBar()
        setupChatMode()
        setupCompanionDeck()
        setupKeyboardMode()
        applyThemePalette(currentPalette)
        applyMode(currentMode, animateIme = false)
        applyChatSubMode(currentChatSubMode, focusLive = false)
        refreshRecentHistoryChips()
        observeServiceState()
        observePairing()
        requestNotificationPermissionIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        PhoneKeyService.notifyAppForegrounded()
        noteUserInput()
        // Without a paired PC there is nothing to connect to, so do not even start the service.
        if (prefs.autoConnect && !userDisconnectedThisSession &&
            !PhoneKeyService.uiState.value.isActive && prefs.pairedPcs.isNotEmpty()
        ) {
            PhoneKeyService.sendAction(this, PhoneKeyService.ACTION_CONNECT)
        }
    }

    override fun onPause() {
        super.onPause()
        releaseAllKeysLocallyAndRemotely(showToast = false)
    }

    override fun onStop() {
        super.onStop()
        releaseAllKeysLocallyAndRemotely(showToast = false)
        if (!isChangingConfigurations) {
            PhoneKeyService.notifyAppBackgrounded()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(screenAwakeCheck)
        pairingDialog?.dismiss()
        pairingDialog = null
        super.onDestroy()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        noteUserInput()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun applySystemBarAndImeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.contentInsetsHost) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottom = maxOf(bars.bottom, ime.bottom)
            view.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = bottom
            )
            insets
        }
    }

    /** Also called for on-screen keyboard input, which does not count as touching the app. */
    private fun noteUserInput() {
        lastUserInputMs = SystemClock.elapsedRealtime()
        if (!screenKeptAwake) updateScreenAwake()
    }

    /** Keeps the screen on only while connected and only for a while after the last input. */
    private fun updateScreenAwake() {
        mainHandler.removeCallbacks(screenAwakeCheck)
        val remaining = lastUserInputMs + SCREEN_AWAKE_AFTER_INPUT_MS - SystemClock.elapsedRealtime()
        val keepAwake = prefs.keepScreenAwake && lastServiceState.isConnected && remaining > 0L
        if (keepAwake != screenKeptAwake) {
            screenKeptAwake = keepAwake
            if (keepAwake) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        if (keepAwake) mainHandler.postDelayed(screenAwakeCheck, remaining)
    }

    // =========================================================================
    // TOP BAR
    // =========================================================================

    private fun setupTopBar() {
        binding.cardStatusPill.setOnClickListener {
            HapticHelper.performKeyTap(it, prefs.hapticStrength)
            when {
                needsPairing(lastServiceState) -> PairingManager.start(this)
                lastServiceState.isConnected -> openSettingsSheet()
                else -> {
                    userDisconnectedThisSession = false
                    PhoneKeyService.sendAction(this, PhoneKeyService.ACTION_RECONNECT)
                    val snack = Snackbar.make(binding.root, R.string.status_searching, Snackbar.LENGTH_SHORT)
                    if (com.phonekey.app.usb.UsbSetupHelper.evaluateBannerState(this, false) != com.phonekey.app.usb.UsbSetupBannerState.ALL_READY) {
                        snack.setAction(R.string.usb_banner_btn_enable_usb) { openSettingsSheet() }
                    }
                    snack.show()
                }
            }
        }

        binding.btnModeChat.setOnClickListener {
            if (currentMode != AppMode.CHAT) {
                HapticHelper.performKeyTap(it, prefs.hapticStrength)
                applyMode(AppMode.CHAT, animateIme = false)
            }
        }
        binding.btnModeKeyboard.setOnClickListener {
            if (currentMode != AppMode.KEYBOARD) {
                HapticHelper.performKeyTap(it, prefs.hapticStrength)
                applyMode(AppMode.KEYBOARD, animateIme = true)
            }
        }

        binding.btnSettings.setOnClickListener {
            HapticHelper.performKeyTap(it, prefs.hapticStrength)
            openSettingsSheet()
        }
    }

    private fun openSettingsSheet() {
        if (supportFragmentManager.findFragmentByTag(SettingsBottomSheet.TAG) == null) {
            SettingsBottomSheet().show(supportFragmentManager, SettingsBottomSheet.TAG)
        }
    }

    private fun applyMode(mode: AppMode, animateIme: Boolean) {
        currentMode = mode
        if (mode == AppMode.KEYBOARD) {
            hideSoftKeyboard()
            binding.etComposeInput.clearFocus()
            binding.etLiveInput.clearFocus()
            binding.layoutChatMode.visibility = View.GONE
            binding.layoutKeyboardMode.visibility = View.VISIBLE
        } else {
            binding.windowsKeyboardView.cancelAllActiveTouches()
            if (modifierStateMachine.hasAnyWireHeldKey()) {
                releaseAllKeysLocallyAndRemotely(showToast = false)
            }
            binding.layoutKeyboardMode.visibility = View.GONE
            binding.layoutChatMode.visibility = View.VISIBLE
            if (animateIme && currentChatSubMode == ChatSubMode.LIVE) {
                focusAndShowIme(binding.etLiveInput)
            }
        }
        binding.studioBackdrop.setLiveActive(
            currentMode == AppMode.CHAT && currentChatSubMode == ChatSubMode.LIVE
        )
        styleModeSwitcher()
    }

    // =========================================================================
    // MODE 1: CHAT & TEXT-EDITING MODE (Compose + Live + Companion Deck)
    // =========================================================================

    private fun setupChatMode() {
        binding.btnSubCompose.setOnClickListener {
            if (currentChatSubMode != ChatSubMode.COMPOSE) {
                HapticHelper.performKeyTap(it, prefs.hapticStrength)
                applyChatSubMode(ChatSubMode.COMPOSE, focusLive = false)
            }
        }
        binding.btnSubLive.setOnClickListener {
            if (currentChatSubMode != ChatSubMode.LIVE) {
                HapticHelper.performKeyTap(it, prefs.hapticStrength)
                applyChatSubMode(ChatSubMode.LIVE, focusLive = true)
            }
        }

        binding.btnClearHistory.setOnClickListener {
            HapticHelper.performKeyTap(it, prefs.hapticStrength)
            prefs.clearRecentMessages()
            refreshRecentHistoryChips()
        }

        binding.btnClearLiveBuffer.setOnClickListener {
            HapticHelper.performKeyTap(it, prefs.hapticStrength)
            resetLiveInputBuffer()
        }

        binding.cardEnterToggle.setOnClickListener {
            HapticHelper.performKeyTap(it, prefs.hapticStrength)
            sendWithEnter = !sendWithEnter
            styleEnterToggle()
        }

        binding.cardSendButton.setOnClickListener {
            HapticHelper.performKeyTap(it, prefs.hapticStrength)
            sendComposeMessage()
        }

        binding.etComposeInput.doAfterTextChanged { noteUserInput() }

        // Live streaming watcher using LiveTypingDiffEngine + sentinel character
        resetLiveInputBuffer()
        binding.etLiveInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                noteUserInput()
                if (suppressLiveWatcher || currentMode != AppMode.CHAT || currentChatSubMode != ChatSubMode.LIVE) {
                    return
                }
                val raw = s?.toString().orEmpty()
                val diff = liveDiffEngine.onTextChanged(raw)
                for (op in diff.ops) {
                    when (op) {
                        is LiveEditOp.Backspace -> {
                            repeat(op.count) {
                                PhoneKeyService.sendKeyEvent(Protocol.ACTION_TAP, Protocol.Keys.BACKSPACE)
                            }
                        }
                        is LiveEditOp.InsertText -> {
                            PhoneKeyService.sendTextInput(op.text, enter = false, shiftEnter = false)
                        }
                    }
                }
                if (diff.needsBufferRewrite) {
                    suppressLiveWatcher = true
                    binding.etLiveInput.setText(diff.normalizedText)
                    binding.etLiveInput.setSelection(diff.normalizedText.length)
                    suppressLiveWatcher = false
                }
            }
        })
    }

    private fun applyChatSubMode(subMode: ChatSubMode, focusLive: Boolean) {
        currentChatSubMode = subMode
        if (subMode == ChatSubMode.COMPOSE) {
            binding.layoutLiveArea.visibility = View.GONE
            binding.layoutLiveHeaderActions.visibility = View.GONE
            binding.layoutComposeArea.visibility = View.VISIBLE
            binding.btnClearHistory.visibility = if (prefs.getRecentMessages().isNotEmpty()) View.VISIBLE else View.GONE
        } else {
            binding.layoutComposeArea.visibility = View.GONE
            binding.btnClearHistory.visibility = View.GONE
            binding.layoutLiveArea.visibility = View.VISIBLE
            binding.layoutLiveHeaderActions.visibility = View.VISIBLE
            resetLiveInputBuffer()
            if (focusLive) {
                focusAndShowIme(binding.etLiveInput)
            }
        }
        binding.studioBackdrop.setLiveActive(
            currentMode == AppMode.CHAT && currentChatSubMode == ChatSubMode.LIVE
        )
        styleChatSubModeSwitcher()
    }

    private fun resetLiveInputBuffer() {
        suppressLiveWatcher = true
        val sentinel = liveDiffEngine.resetBuffer()
        binding.etLiveInput.setText(sentinel)
        binding.etLiveInput.setSelection(sentinel.length)
        suppressLiveWatcher = false
    }

    private fun sendComposeMessage() {
        if (!lastServiceState.isConnected) {
            Toast.makeText(this, R.string.toast_not_connected, Toast.LENGTH_SHORT).show()
            return
        }
        val text = binding.etComposeInput.text?.toString().orEmpty()
        if (text.isEmpty()) {
            if (sendWithEnter) {
                PhoneKeyService.sendKeyEvent(Protocol.ACTION_TAP, Protocol.Keys.ENTER)
            }
            return
        }
        PhoneKeyService.sendTextInput(text = text, enter = sendWithEnter, shiftEnter = false)
        prefs.addRecentMessage(text)
        binding.etComposeInput.setText("")
        refreshRecentHistoryChips()
    }

    private fun refreshRecentHistoryChips() {
        val items = prefs.getRecentMessages()
        binding.chipGroupHistory.removeAllViews()
        binding.tvHistoryEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        binding.btnClearHistory.visibility =
            if (items.isNotEmpty() && currentChatSubMode == ChatSubMode.COMPOSE) View.VISIBLE else View.GONE

        val dp = resources.displayMetrics.density
        for (msg in items) {
            val preview = msg.replace('\n', ' ').let { if (it.length > 42) it.take(40) + "…" else it }
            val chip = Chip(this).apply {
                text = preview
                isCheckable = false
                isClickable = true
                textSize = 12.5f
                shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                    .setAllCornerSizes(14f * dp)
                    .build()
                chipStrokeWidth = 1f * dp
                chipBackgroundColor = ColorStateList.valueOf(currentPalette.glassSurface)
                chipStrokeColor = ColorStateList.valueOf(currentPalette.glassBorder)
                setTextColor(currentPalette.textPrimary)
                setEnsureMinTouchTargetSize(false)
                setOnClickListener {
                    HapticHelper.performKeyTap(it, prefs.hapticStrength)
                    if (!lastServiceState.isConnected) {
                        Toast.makeText(this@MainActivity, R.string.toast_not_connected, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    PhoneKeyService.sendTextInput(text = msg, enter = sendWithEnter, shiftEnter = false)
                }
                setOnLongClickListener {
                    HapticHelper.performLongPress(it, prefs.hapticStrength)
                    binding.etComposeInput.setText(msg)
                    binding.etComposeInput.setSelection(msg.length)
                    focusAndShowIme(binding.etComposeInput)
                    true
                }
            }
            binding.chipGroupHistory.addView(chip)
        }
    }

    private fun setupCompanionDeck() {
        val dp = resources.displayMetrics.density

        // 1. Punctuation & Neovim Quick Row
        binding.containerPunctRow.removeAllViews()
        punctChips.clear()
        val punctItems = listOf(
            "." to { PhoneKeyService.sendTextInput(".") },
            "," to { PhoneKeyService.sendTextInput(",") },
            "?" to { PhoneKeyService.sendTextInput("?") },
            "!" to { PhoneKeyService.sendTextInput("!") },
            ":" to { PhoneKeyService.sendTextInput(":") },
            ";" to { PhoneKeyService.sendTextInput(";") },
            "\"" to { PhoneKeyService.sendTextInput("\"") },
            "'" to { PhoneKeyService.sendTextInput("'") },
            "(" to { PhoneKeyService.sendTextInput("(") },
            ")" to { PhoneKeyService.sendTextInput(")") },
            "-" to { PhoneKeyService.sendTextInput("-") },
            "_" to { PhoneKeyService.sendTextInput("_") },
            "/" to { PhoneKeyService.sendTextInput("/") },
            "Enter" to { PhoneKeyService.sendKeyEvent(Protocol.ACTION_TAP, Protocol.Keys.ENTER) },
            "Shift+↵" to {
                PhoneKeyService.sendKeyEvent(
                    Protocol.ACTION_TAP,
                    Protocol.Keys.ENTER,
                    listOf(Protocol.Keys.SHIFT)
                )
            },
            ":w" to { PhoneKeyService.sendMacro(Protocol.Macros.NEOVIM_SAVE) }
        )

        punctItems.forEachIndexed { idx, (label, action) ->
            val kind = when (label) {
                ":w" -> KeyCapKind.NEOVIM
                "Enter", "Shift+↵" -> KeyCapKind.ACCENT
                else -> KeyCapKind.NORMAL
            }
            val tv = TextView(this).apply {
                text = label
                textSize = if (label.length == 1) 14.5f else 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                minWidth = (if (label.length == 1) 36 else 52).let { (it * dp).toInt() }
                setPadding((10 * dp).toInt(), 0, (10 * dp).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                ).apply {
                    if (idx > 0) marginStart = (4 * dp).toInt()
                }
                setOnClickListener {
                    HapticHelper.performKeyTap(it, prefs.hapticStrength)
                    action()
                }
            }
            punctChips.add(tv to kind)
            binding.containerPunctRow.addView(tv)
        }

        // 2. Word-Editing Row: Esc, Undo, Del Word, ⌫ Word, ⌫
        binding.rowWordEditing.removeAllViews()
        editDeckButtons.clear()

        fun addEditBtn(label: String, weight: Float, kind: KeyCapKind, index: Int): TextView {
            val tv = TextView(this).apply {
                text = label
                textSize = if (label.length <= 2) 14f else 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                    if (index > 0) marginStart = (4 * dp).toInt()
                }
            }
            editDeckButtons.add(tv to kind)
            binding.rowWordEditing.addView(tv)
            return tv
        }

        addEditBtn("Esc", 0.85f, KeyCapKind.SPECIAL, 0).setOnClickListener {
            HapticHelper.performKeyTap(it, prefs.hapticStrength)
            PhoneKeyService.sendKeyEvent(Protocol.ACTION_TAP, Protocol.Keys.ESCAPE)
        }
        addEditBtn("Undo", 0.95f, KeyCapKind.SPECIAL, 1).setOnClickListener {
            HapticHelper.performKeyTap(it, prefs.hapticStrength)
            PhoneKeyService.sendMacro(Protocol.Macros.UNDO)
        }
        val btnDelWord = addEditBtn("Del Word", 1.15f, KeyCapKind.SPECIAL, 2)
        HoldRepeatHelper.attachMacroHoldRepeat(btnDelWord, { prefs.hapticStrength }) {
            PhoneKeyService.sendMacro(Protocol.Macros.WORD_DELETE)
        }
        val btnWordBs = addEditBtn("⌫ Word", 1.25f, KeyCapKind.ACCENT, 3)
        HoldRepeatHelper.attachMacroHoldRepeat(btnWordBs, { prefs.hapticStrength }) {
            PhoneKeyService.sendMacro(Protocol.Macros.WORD_BACKSPACE)
        }
        val btnBs = addEditBtn("⌫", 1.0f, KeyCapKind.SPECIAL, 4)
        HoldRepeatHelper.attachPhysicalHold(
            view = btnBs,
            hapticProvider = { prefs.hapticStrength },
            onDown = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_DOWN, Protocol.Keys.BACKSPACE) },
            onRepeatDown = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_DOWN, Protocol.Keys.BACKSPACE) },
            onUp = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_UP, Protocol.Keys.BACKSPACE) }
        )

        // 3. Precision Cursor Strip: ◀ Word, ◀, ▼, ▲, ▶, Word ▶
        binding.rowCursorStrip.removeAllViews()
        cursorDeckButtons.clear()

        fun addCursorBtn(label: String, weight: Float, index: Int): TextView {
            val tv = TextView(this).apply {
                text = label
                textSize = if (label.length == 1) 14f else 11.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                    if (index > 0) marginStart = (4 * dp).toInt()
                }
            }
            cursorDeckButtons.add(tv to KeyCapKind.NORMAL)
            binding.rowCursorStrip.addView(tv)
            return tv
        }

        HoldRepeatHelper.attachMacroHoldRepeat(addCursorBtn("◀ Word", 1.25f, 0), { prefs.hapticStrength }) {
            PhoneKeyService.sendMacro(Protocol.Macros.WORD_LEFT)
        }
        HoldRepeatHelper.attachPhysicalHold(
            view = addCursorBtn("◀", 1.0f, 1),
            hapticProvider = { prefs.hapticStrength },
            onDown = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_DOWN, Protocol.Keys.LEFT) },
            onRepeatDown = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_DOWN, Protocol.Keys.LEFT) },
            onUp = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_UP, Protocol.Keys.LEFT) }
        )
        HoldRepeatHelper.attachPhysicalHold(
            view = addCursorBtn("▼", 1.0f, 2),
            hapticProvider = { prefs.hapticStrength },
            onDown = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_DOWN, Protocol.Keys.DOWN) },
            onRepeatDown = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_DOWN, Protocol.Keys.DOWN) },
            onUp = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_UP, Protocol.Keys.DOWN) }
        )
        HoldRepeatHelper.attachPhysicalHold(
            view = addCursorBtn("▲", 1.0f, 3),
            hapticProvider = { prefs.hapticStrength },
            onDown = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_DOWN, Protocol.Keys.UP) },
            onRepeatDown = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_DOWN, Protocol.Keys.UP) },
            onUp = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_UP, Protocol.Keys.UP) }
        )
        HoldRepeatHelper.attachPhysicalHold(
            view = addCursorBtn("▶", 1.0f, 4),
            hapticProvider = { prefs.hapticStrength },
            onDown = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_DOWN, Protocol.Keys.RIGHT) },
            onRepeatDown = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_DOWN, Protocol.Keys.RIGHT) },
            onUp = { PhoneKeyService.sendKeyEvent(Protocol.ACTION_UP, Protocol.Keys.RIGHT) }
        )
        HoldRepeatHelper.attachMacroHoldRepeat(addCursorBtn("Word ▶", 1.25f, 5), { prefs.hapticStrength }) {
            PhoneKeyService.sendMacro(Protocol.Macros.WORD_RIGHT)
        }

        // 4. Thumb Cursor Scrubber
        binding.cursorScrubber.hapticStrength = prefs.hapticStrength
        binding.cursorScrubber.onCursorStep = { dir ->
            val key = if (dir < 0) Protocol.Keys.LEFT else Protocol.Keys.RIGHT
            PhoneKeyService.sendKeyEvent(Protocol.ACTION_TAP, key)
        }
    }

    // =========================================================================
    // MODE 2: FULL PORTRAIT WINDOWS KEYBOARD
    // =========================================================================

    private fun setupKeyboardMode() {
        binding.btnReleaseAll.setOnClickListener {
            HapticHelper.performKeyTap(it, prefs.hapticStrength)
            releaseAllKeysLocallyAndRemotely(showToast = true)
        }

        buildModifierRow()
        rebuildFunctionStrip()

        binding.windowsKeyboardView.apply {
            setKeyHeightOption(prefs.keyHeight)
            setHardwareHoldMode(hardwareHoldMode)
            hapticStrength = prefs.hapticStrength
            longPressDelayMs = prefs.longPressDelayMs.toLong()
            listener = object : WindowsKeyboardView.Listener {
                override fun onKeyTap(canonicalKey: String, extraModifiers: List<String>, displayLabel: String) {
                    val activeLabels = currentActiveModifierDisplayPrefix(extraModifiers)
                    val actions = modifierStateMachine.onNonModifierKeyTap(canonicalKey, extraModifiers)
                    dispatchModifierActions(actions)
                    updateTelemetryLastAction(formatActionLabel(activeLabels, displayLabel))
                    refreshModifierVisuals()
                }

                override fun onKeyDown(canonicalKey: String, displayLabel: String) {
                    val activeLabels = currentActiveModifierDisplayPrefix(emptyList())
                    val actions = modifierStateMachine.onNonModifierKeyDown(canonicalKey)
                    dispatchModifierActions(actions)
                    updateTelemetryLastAction(formatActionLabel(activeLabels, displayLabel))
                    refreshModifierVisuals()
                }

                override fun onKeyRepeatDown(canonicalKey: String) {
                    val actions = modifierStateMachine.onNonModifierKeyDown(canonicalKey)
                    dispatchModifierActions(actions)
                }

                override fun onKeyUp(canonicalKey: String) {
                    val actions = modifierStateMachine.onNonModifierKeyUp(canonicalKey)
                    dispatchModifierActions(actions)
                    refreshModifierVisuals()
                }

                override fun onMacroTap(macroId: String, displayLabel: String) {
                    PhoneKeyService.sendMacro(macroId)
                    updateTelemetryLastAction(displayLabel)
                }

                override fun onModifierPress(mod: ModifierKey, nowMs: Long) {
                    val actions = modifierStateMachine.onModifierPress(mod, nowMs)
                    dispatchModifierActions(actions)
                    refreshModifierVisuals()
                }

                override fun onModifierHoldThreshold(mod: ModifierKey) {
                    val actions = modifierStateMachine.onModifierHoldThreshold(mod)
                    dispatchModifierActions(actions)
                    refreshModifierVisuals()
                }

                override fun onModifierRelease(mod: ModifierKey, nowMs: Long) {
                    val actions = modifierStateMachine.onModifierRelease(mod, nowMs)
                    dispatchModifierActions(actions)
                    refreshModifierVisuals()
                }
            }
        }
        refreshModifierVisuals()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildModifierRow() {
        val dp = resources.displayMetrics.density
        binding.rowModifiers.removeAllViews()
        modifierButtons.clear()

        val mods = listOf(
            ModifierKey.CTRL to getString(R.string.mod_ctrl),
            ModifierKey.SHIFT to getString(R.string.mod_shift),
            ModifierKey.ALT to getString(R.string.mod_alt),
            ModifierKey.WIN to getString(R.string.mod_win)
        )

        mods.forEachIndexed { idx, (mod, label) ->
            val tv = TextView(this).apply {
                text = label
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx > 0) marginStart = (3 * dp).toInt()
                }
            }

            tv.setOnTouchListener { v, event ->
                val now = SystemClock.uptimeMillis()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        HapticHelper.performKeyTap(v, prefs.hapticStrength)
                        val actions = modifierStateMachine.onModifierPress(mod, now)
                        dispatchModifierActions(actions)
                        modifierHoldRunnables.remove(mod)?.let { mainHandler.removeCallbacks(it) }
                        val holdTask = Runnable {
                            val holdActions = modifierStateMachine.onModifierHoldThreshold(mod)
                            dispatchModifierActions(holdActions)
                            refreshModifierVisuals()
                        }
                        modifierHoldRunnables[mod] = holdTask
                        mainHandler.postDelayed(holdTask, MODIFIER_HOLD_THRESHOLD_MS)
                        refreshModifierVisuals()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        modifierHoldRunnables.remove(mod)?.let { mainHandler.removeCallbacks(it) }
                        val actions = modifierStateMachine.onModifierRelease(mod, now)
                        dispatchModifierActions(actions)
                        refreshModifierVisuals()
                        true
                    }
                    else -> false
                }
            }

            modifierButtons[mod] = tv
            binding.rowModifiers.addView(tv)
        }

        // Fn Layer Toggle
        val fnBtn = TextView(this).apply {
            text = getString(R.string.mod_fn)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.9f).apply {
                marginStart = (3 * dp).toInt()
            }
            setOnClickListener {
                HapticHelper.performKeyTap(it, prefs.hapticStrength)
                fnLayerActive = !fnLayerActive
                rebuildFunctionStrip()
                refreshModifierVisuals()
            }
        }
        btnFnToggle = fnBtn
        binding.rowModifiers.addView(fnBtn)

        // Smart Long-Press <-> Hardware Hold Toggle
        val holdBtn = TextView(this).apply {
            text = if (hardwareHoldMode) getString(R.string.mod_hold_raw) else getString(R.string.mod_hold_smart)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.05f).apply {
                marginStart = (3 * dp).toInt()
            }
            setOnClickListener {
                HapticHelper.performKeyTap(it, prefs.hapticStrength)
                hardwareHoldMode = !hardwareHoldMode
                prefs.hardwareHoldMode = hardwareHoldMode
                binding.windowsKeyboardView.setHardwareHoldMode(hardwareHoldMode)
                refreshModifierVisuals()
            }
        }
        btnHoldToggle = holdBtn
        binding.rowModifiers.addView(holdBtn)
    }

    private fun rebuildFunctionStrip() {
        binding.rowFnStripTop.removeAllViews()
        binding.rowFnStripBottom.removeAllViews()
        fnStripButtons.clear()

        val topSpecs = if (fnLayerActive) FN_TOP_SPECS else NAV_VIM_TOP_SPECS
        val botSpecs = if (fnLayerActive) FN_BOTTOM_SPECS else NAV_VIM_BOTTOM_SPECS

        populateFunctionRow(binding.rowFnStripTop, topSpecs)
        populateFunctionRow(binding.rowFnStripBottom, botSpecs)
        styleKeyButtonCollection(fnStripButtons)
    }

    private fun populateFunctionRow(container: LinearLayout, specs: List<FunctionStripKey>) {
        val dp = resources.displayMetrics.density
        specs.forEachIndexed { idx, spec ->
            val tv = TextView(this).apply {
                text = spec.label
                textSize = if (specs.size >= 8) 11f else 11.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx > 0) marginStart = (3 * dp).toInt()
                }
            }

            when {
                spec.macroId != null -> {
                    tv.setOnClickListener {
                        HapticHelper.performKeyTap(it, prefs.hapticStrength)
                        PhoneKeyService.sendMacro(spec.macroId)
                        updateTelemetryLastAction(if (spec.label.startsWith(":")) "${spec.label} ↵" else spec.label)
                    }
                }
                spec.canonicalKey != null && spec.physicalHold -> {
                    HoldRepeatHelper.attachPhysicalHold(
                        view = tv,
                        hapticProvider = { prefs.hapticStrength },
                        onDown = {
                            val activeLabels = currentActiveModifierDisplayPrefix(emptyList())
                            val actions = modifierStateMachine.onNonModifierKeyDown(spec.canonicalKey)
                            dispatchModifierActions(actions)
                            updateTelemetryLastAction(formatActionLabel(activeLabels, spec.label))
                            refreshModifierVisuals()
                        },
                        onRepeatDown = {
                            val actions = modifierStateMachine.onNonModifierKeyDown(spec.canonicalKey)
                            dispatchModifierActions(actions)
                        },
                        onUp = {
                            val actions = modifierStateMachine.onNonModifierKeyUp(spec.canonicalKey)
                            dispatchModifierActions(actions)
                            refreshModifierVisuals()
                        }
                    )
                }
                spec.canonicalKey != null -> {
                    tv.setOnClickListener {
                        HapticHelper.performKeyTap(it, prefs.hapticStrength)
                        val activeLabels = currentActiveModifierDisplayPrefix(emptyList())
                        val actions = modifierStateMachine.onNonModifierKeyTap(spec.canonicalKey)
                        dispatchModifierActions(actions)
                        updateTelemetryLastAction(formatActionLabel(activeLabels, spec.label))
                        refreshModifierVisuals()
                    }
                }
            }

            fnStripButtons.add(tv to spec.kind)
            container.addView(tv)
        }
    }

    private fun dispatchModifierActions(actions: List<ModifierAction>) {
        for (action in actions) {
            when (action) {
                is ModifierAction.SendKeyDown -> {
                    PhoneKeyService.sendKeyEvent(Protocol.ACTION_DOWN, action.key)
                }
                is ModifierAction.SendKeyUp -> {
                    PhoneKeyService.sendKeyEvent(Protocol.ACTION_UP, action.key)
                }
                is ModifierAction.SendKeyTap -> {
                    PhoneKeyService.sendKeyEvent(Protocol.ACTION_TAP, action.key, action.modifiers)
                }
                ModifierAction.SendReleaseAll -> {
                    PhoneKeyService.sendReleaseAll()
                }
            }
        }
    }

    private fun releaseAllKeysLocallyAndRemotely(showToast: Boolean) {
        modifierHoldRunnables.values.forEach { mainHandler.removeCallbacks(it) }
        modifierHoldRunnables.clear()
        binding.windowsKeyboardView.cancelAllActiveTouches()
        val actions = modifierStateMachine.releaseAll()
        dispatchModifierActions(actions)
        refreshModifierVisuals()
        if (showToast) {
            updateTelemetryLastAction("Released")
            Toast.makeText(this, R.string.toast_released_all, Toast.LENGTH_SHORT).show()
        }
    }

    private fun currentActiveModifierDisplayPrefix(extraModifiers: List<String>): List<String> {
        val result = LinkedHashSet<String>()
        for ((mod, _) in modifierStateMachine.activeModifiers()) {
            result.add(mod.shortLabel)
        }
        for (extra in extraModifiers) {
            when (extra) {
                Protocol.Keys.CTRL, Protocol.Keys.LCTRL -> result.add("CTRL")
                Protocol.Keys.SHIFT, Protocol.Keys.LSHIFT -> result.add("SHIFT")
                Protocol.Keys.ALT, Protocol.Keys.LALT -> result.add("ALT")
                Protocol.Keys.WIN, Protocol.Keys.LWIN -> result.add("WIN")
            }
        }
        return result.toList()
    }

    private fun formatActionLabel(mods: List<String>, keyLabel: String): String {
        return if (mods.isEmpty()) keyLabel else "${mods.joinToString("+")}+$keyLabel"
    }

    private fun updateTelemetryLastAction(label: String) {
        binding.tvTelemetryLastAction.text = label
    }

    private fun refreshModifierVisuals() {
        val dp = resources.displayMetrics.density
        val palette = currentPalette

        for ((mod, btn) in modifierButtons) {
            val state = modifierStateMachine.visualState(mod)
            val baseLabel = when (mod) {
                ModifierKey.CTRL -> getString(R.string.mod_ctrl)
                ModifierKey.SHIFT -> getString(R.string.mod_shift)
                ModifierKey.ALT -> getString(R.string.mod_alt)
                ModifierKey.WIN -> getString(R.string.mod_win)
            }
            btn.text = if (state == ModifierVisualState.LOCKED) "$baseLabel •" else baseLabel

            val fill: Int
            val stroke: Int
            val strokeW: Float
            val textColor: Int
            when (state) {
                ModifierVisualState.LOCKED -> {
                    fill = palette.accentPrimary
                    stroke = palette.accentPrimary
                    strokeW = 1.5f
                    textColor = palette.accentOnColor
                }
                ModifierVisualState.HELD -> {
                    fill = palette.keyCapPressedBg
                    stroke = palette.accentPrimary
                    strokeW = 1.6f
                    textColor = palette.textPrimary
                }
                ModifierVisualState.ARMED -> {
                    fill = ColorUtils.setAlphaComponent(palette.accentPrimary, 40)
                    stroke = palette.accentPrimary
                    strokeW = 1.8f
                    textColor = palette.accentPrimary
                }
                ModifierVisualState.IDLE -> {
                    fill = palette.keyCapSpecialBg
                    stroke = palette.keyCapBorder
                    strokeW = 1f
                    textColor = palette.textPrimary
                }
            }
            btn.background = roundedPillDrawable(fill, stroke, 8f * dp, strokeW * dp)
            btn.setTextColor(textColor)
        }

        // Fn toggle visual
        btnFnToggle?.let { btn ->
            val fill = if (fnLayerActive) palette.accentSecondary else palette.keyCapSpecialBg
            val stroke = if (fnLayerActive) palette.accentSecondary else palette.keyCapBorder
            btn.background = roundedPillDrawable(fill, stroke, 8f * dp, 1.2f * dp)
            btn.setTextColor(if (fnLayerActive) 0xFFFFFFFF.toInt() else palette.textPrimary)
        }

        // Hold mode toggle visual
        btnHoldToggle?.let { btn ->
            btn.text = if (hardwareHoldMode) getString(R.string.mod_hold_raw) else getString(R.string.mod_hold_smart)
            val fill = if (hardwareHoldMode) palette.neovimBg else palette.keyCapSpecialBg
            val stroke = if (hardwareHoldMode) palette.neovimAccent else palette.keyCapBorder
            btn.background = roundedPillDrawable(fill, stroke, 8f * dp, (if (hardwareHoldMode) 1.5f else 1f) * dp)
            btn.setTextColor(if (hardwareHoldMode) palette.neovimAccent else palette.textSecondary)
        }

        // Telemetry bar active modifiers readout
        val activeMods = modifierStateMachine.activeModifiers()
        if (activeMods.isEmpty()) {
            binding.tvTelemetryMods.text = getString(R.string.telemetry_ready)
            binding.tvTelemetryMods.setTextColor(palette.textSecondary)
        } else {
            val summary = activeMods.joinToString(" + ") { (mod, st) ->
                if (st == ModifierVisualState.LOCKED) "${mod.shortLabel}🔒" else mod.shortLabel
            }
            binding.tvTelemetryMods.text = summary
            binding.tvTelemetryMods.setTextColor(palette.accentPrimary)
        }

        // Sync keyboard canvas visuals (Shift + Caps Lock)
        binding.windowsKeyboardView.updateModifierAndLockVisuals(
            shiftVisual = modifierStateMachine.visualState(ModifierKey.SHIFT),
            capsLock = lastServiceState.lockState.capsLock
        )
    }

    // =========================================================================
    // SERVICE STATE & CONNECTION STATUS PILL
    // =========================================================================

    private fun observeServiceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PhoneKeyService.uiState.collect { state ->
                    val wasConnected = lastServiceState.isConnected
                    lastServiceState = state
                    if (wasConnected && !state.isConnected) {
                        // Connection dropped: reset local armed/locked modifier state cleanly.
                        modifierStateMachine.releaseAll()
                        refreshModifierVisuals()
                    }
                    renderConnectionAndLockState(state)
                    updateScreenAwake()
                }
            }
        }
    }

    private fun needsPairing(state: ServiceUiState): Boolean =
        !state.isConnected &&
            (state.problem == ConnectionProblem.NOT_PAIRED || prefs.pairedPcs.isEmpty())

    // =========================================================================
    // PAIRING
    // =========================================================================

    private fun observePairing() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PairingManager.state.collect(::renderPairing)
            }
        }
    }

    private fun renderPairing(state: PairingState) {
        pairingDialog?.dismiss()
        pairingDialog = null
        val dialog = MaterialAlertDialogBuilder(this).setCancelable(false)
        when (state) {
            PairingState.Idle -> return
            PairingState.Searching -> dialog
                .setTitle(R.string.pairing_title)
                .setMessage(R.string.pairing_searching)
                .setNegativeButton(R.string.action_cancel) { _, _ -> PairingManager.reset() }
            is PairingState.Compare -> {
                val code = "${state.code.take(3)} ${state.code.drop(3)}"
                dialog
                    .setTitle(code)
                    .setNegativeButton(R.string.action_cancel) { _, _ -> PairingManager.reset() }
                if (state.confirmedHere) {
                    dialog.setMessage(getString(R.string.pairing_waiting_for_pc, state.hostName))
                } else {
                    dialog
                        .setMessage(getString(R.string.pairing_compare, state.hostName))
                        .setPositiveButton(R.string.pairing_codes_match) { _, _ -> PairingManager.confirm() }
                }
            }
            is PairingState.Success -> {
                PairingManager.reset()
                renderConnectionAndLockState(lastServiceState)
                Snackbar.make(
                    binding.root,
                    getString(R.string.pairing_success, state.hostName),
                    Snackbar.LENGTH_LONG
                ).show()
                onReconnectRequested()
                return
            }
            is PairingState.Failed -> dialog
                .setTitle(R.string.pairing_failed_title)
                .setMessage(
                    when (state.reason) {
                        PairingFailure.NO_PC_FOUND -> R.string.pairing_error_not_found
                        PairingFailure.PC_NOT_ANSWERING -> R.string.pairing_error_not_answering
                        PairingFailure.VERSION_MISMATCH -> R.string.pairing_error_version
                        PairingFailure.WINDOW_CLOSED -> R.string.pairing_error_window_closed
                        PairingFailure.DECLINED_ON_PC -> R.string.pairing_error_declined
                        PairingFailure.FAILED -> R.string.pairing_error_failed
                    }
                )
                .setPositiveButton(R.string.action_try_again) { _, _ -> PairingManager.start(this) }
                .setNegativeButton(R.string.action_close) { _, _ -> PairingManager.reset() }
        }
        pairingDialog = dialog.show()
    }

    private fun renderConnectionAndLockState(state: ServiceUiState) {
        val statusIconRes: Int
        val statusBgColor: Int
        val statusFgColor: Int
        val statusText: String

        when {
            needsPairing(state) -> {
                statusIconRes = R.drawable.ic_warning
                statusBgColor = ContextCompat.getColor(this, R.color.status_error_bg)
                statusFgColor = ContextCompat.getColor(this, R.color.status_error_fg)
                statusText = getString(R.string.status_pair_action)
            }
            state.status == ServiceConnectionStatus.CONNECTED_USB -> {
                statusIconRes = R.drawable.ic_usb
                statusBgColor = ContextCompat.getColor(this, R.color.status_usb_bg)
                statusFgColor = ContextCompat.getColor(this, R.color.status_usb_fg)
                statusText = if (state.hostName.isNotBlank()) "USB · ${state.hostName}" else "USB"
            }
            state.status == ServiceConnectionStatus.CONNECTED_WIFI -> {
                statusIconRes = R.drawable.ic_wifi
                statusBgColor = ContextCompat.getColor(this, R.color.status_wifi_bg)
                statusFgColor = ContextCompat.getColor(this, R.color.status_wifi_fg)
                statusText = if (state.hostName.isNotBlank()) "Wi-Fi · ${state.hostName}" else "Wi-Fi"
            }
            state.status == ServiceConnectionStatus.SEARCHING -> {
                statusIconRes = R.drawable.ic_wifi
                statusBgColor = ContextCompat.getColor(this, R.color.status_searching_bg)
                statusFgColor = ContextCompat.getColor(this, R.color.status_searching_fg)
                statusText = state.errorMessage ?: getString(R.string.status_searching)
            }
            else -> {
                statusIconRes = R.drawable.ic_keyboard
                statusBgColor = ContextCompat.getColor(this, R.color.status_idle_bg)
                statusFgColor = ContextCompat.getColor(this, R.color.status_idle_fg)
                statusText = getString(R.string.status_disconnected)
            }
        }

        binding.cardStatusPill.setCardBackgroundColor(statusBgColor)
        binding.cardStatusPill.strokeColor = ColorUtils.setAlphaComponent(statusFgColor, 68)
        binding.ivStatusIcon.setImageResource(statusIconRes)
        binding.ivStatusIcon.imageTintList = ColorStateList.valueOf(statusFgColor)
        binding.tvStatusText.text = statusText
        binding.tvStatusText.setTextColor(statusFgColor)

        val capsOn = state.isConnected && state.lockState.capsLock
        binding.tvTopCapsBadge.visibility = if (capsOn) View.VISIBLE else View.GONE
        binding.tvTelemetryCaps.visibility = if (capsOn) View.VISIBLE else View.GONE

        binding.windowsKeyboardView.updateModifierAndLockVisuals(
            shiftVisual = modifierStateMachine.visualState(ModifierKey.SHIFT),
            capsLock = state.lockState.capsLock
        )
    }

    // =========================================================================
    // THEME PALETTE STYLING
    // =========================================================================

    private fun applyThemePalette(palette: ThemePalette) {
        currentPalette = palette
        val dp = resources.displayMetrics.density

        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = palette.isLight
            isAppearanceLightNavigationBars = palette.isLight
        }

        binding.studioBackdrop.setThemePalette(palette)
        binding.cursorScrubber.setThemePalette(palette)
        binding.windowsKeyboardView.setThemePalette(palette)

        // Top bar chrome
        binding.cardModeSwitcher.setCardBackgroundColor(palette.glassSurface)
        binding.cardModeSwitcher.strokeColor = palette.glassBorder
        binding.btnSettings.setCardBackgroundColor(palette.glassSurface)
        binding.btnSettings.strokeColor = palette.glassBorder
        binding.ivSettingsIcon.imageTintList = ColorStateList.valueOf(palette.textPrimary)

        val capsBg = roundedPillDrawable(palette.accentPrimary, palette.accentPrimary, 6f * dp, 0f)
        binding.tvTopCapsBadge.background = capsBg
        binding.tvTopCapsBadge.setTextColor(palette.accentOnColor)
        binding.tvTelemetryCaps.background = roundedPillDrawable(palette.accentPrimary, palette.accentPrimary, 6f * dp, 0f)
        binding.tvTelemetryCaps.setTextColor(palette.accentOnColor)

        styleModeSwitcher()
        styleChatSubModeSwitcher()
        styleEnterToggle()

        // Chat Mode surfaces
        binding.cardChatSubMode.setCardBackgroundColor(palette.glassSurface)
        binding.cardChatSubMode.strokeColor = palette.glassBorder
        binding.tvHistoryEmpty.setTextColor(palette.textSecondary)
        binding.btnClearHistory.setTextColor(palette.textSecondary)
        binding.btnClearHistory.background = roundedPillDrawable(palette.glassSurface, palette.glassBorder, 12f * dp, 1f * dp)

        binding.tvLiveBadge.setTextColor(palette.neovimAccent)
        binding.viewLiveDot.backgroundTintList = ColorStateList.valueOf(palette.neovimAccent)
        binding.btnClearLiveBuffer.setTextColor(palette.textPrimary)
        binding.btnClearLiveBuffer.background = roundedPillDrawable(palette.glassSurface, palette.glassBorder, 10f * dp, 1f * dp)

        binding.cardComposeBox.setCardBackgroundColor(palette.glassSurface)
        binding.cardComposeBox.strokeColor = palette.glassBorder
        binding.etComposeInput.setTextColor(palette.textPrimary)
        binding.etComposeInput.setHintTextColor(palette.textHint)

        binding.cardSendButton.setCardBackgroundColor(palette.accentPrimary)
        binding.ivSendIcon.imageTintList = ColorStateList.valueOf(palette.accentOnColor)

        binding.cardLiveBox.setCardBackgroundColor(palette.glassSurface)
        binding.cardLiveBox.strokeColor = ColorUtils.setAlphaComponent(palette.neovimAccent, 140)
        binding.tvLiveCaption.setTextColor(palette.textSecondary)
        binding.etLiveInput.setTextColor(palette.textPrimary)
        binding.etLiveInput.setHintTextColor(palette.textHint)

        // Keyboard Telemetry Bar
        binding.cardTelemetryBar.setCardBackgroundColor(palette.glassSurface)
        binding.cardTelemetryBar.strokeColor = palette.glassBorder
        binding.tvTelemetryLastAction.setTextColor(palette.textPrimary)
        binding.btnReleaseAll.setTextColor(palette.textSecondary)
        binding.btnReleaseAll.background = roundedPillDrawable(palette.keyCapSpecialBg, palette.keyCapBorder, 8f * dp, 1f * dp)

        // Style all dynamic key rows
        styleKeyButtonCollection(punctChips)
        styleKeyButtonCollection(editDeckButtons)
        styleKeyButtonCollection(cursorDeckButtons)
        styleKeyButtonCollection(fnStripButtons)
        refreshModifierVisuals()
        refreshRecentHistoryChips()
    }

    private fun styleModeSwitcher() {
        val dp = resources.displayMetrics.density
        val palette = currentPalette
        val activeBg = roundedPillDrawable(palette.accentPrimary, palette.accentPrimary, 15f * dp, 0f)
        if (currentMode == AppMode.CHAT) {
            binding.btnModeChat.background = activeBg
            binding.btnModeChat.setTextColor(palette.accentOnColor)
            binding.btnModeKeyboard.background = null
            binding.btnModeKeyboard.setTextColor(palette.textSecondary)
        } else {
            binding.btnModeKeyboard.background = activeBg
            binding.btnModeKeyboard.setTextColor(palette.accentOnColor)
            binding.btnModeChat.background = null
            binding.btnModeChat.setTextColor(palette.textSecondary)
        }
    }

    private fun styleChatSubModeSwitcher() {
        val dp = resources.displayMetrics.density
        val palette = currentPalette
        val activeBg = roundedPillDrawable(
            ColorUtils.setAlphaComponent(palette.accentPrimary, if (palette.isLight) 48 else 64),
            palette.accentPrimary,
            13f * dp,
            1f * dp
        )
        if (currentChatSubMode == ChatSubMode.COMPOSE) {
            binding.btnSubCompose.background = activeBg
            binding.btnSubCompose.setTextColor(palette.textPrimary)
            binding.btnSubLive.background = null
            binding.btnSubLive.setTextColor(palette.textSecondary)
        } else {
            binding.btnSubLive.background = roundedPillDrawable(palette.neovimBg, palette.neovimAccent, 13f * dp, 1f * dp)
            binding.btnSubLive.setTextColor(palette.neovimAccent)
            binding.btnSubCompose.background = null
            binding.btnSubCompose.setTextColor(palette.textSecondary)
        }
    }

    private fun styleEnterToggle() {
        val palette = currentPalette
        if (sendWithEnter) {
            binding.cardEnterToggle.setCardBackgroundColor(
                ColorUtils.setAlphaComponent(palette.accentPrimary, if (palette.isLight) 42 else 60)
            )
            binding.cardEnterToggle.strokeColor = palette.accentPrimary
            binding.tvEnterToggle.text = getString(R.string.enter_toggle_on)
            binding.tvEnterToggle.setTextColor(if (palette.isLight) palette.accentPrimary else palette.textPrimary)
        } else {
            binding.cardEnterToggle.setCardBackgroundColor(palette.glassSurface)
            binding.cardEnterToggle.strokeColor = palette.glassBorder
            binding.tvEnterToggle.text = getString(R.string.enter_toggle_off)
            binding.tvEnterToggle.setTextColor(palette.textSecondary)
        }
    }

    private fun styleKeyButtonCollection(buttons: List<Pair<TextView, KeyCapKind>>) {
        val dp = resources.displayMetrics.density
        val palette = currentPalette
        for ((tv, kind) in buttons) {
            val fill: Int
            val stroke: Int
            val fg: Int
            when (kind) {
                KeyCapKind.NEOVIM -> {
                    fill = palette.neovimBg
                    stroke = ColorUtils.setAlphaComponent(palette.neovimAccent, 135)
                    fg = palette.neovimAccent
                }
                KeyCapKind.ACCENT -> {
                    fill = ColorUtils.setAlphaComponent(palette.accentPrimary, if (palette.isLight) 42 else 58)
                    stroke = ColorUtils.setAlphaComponent(palette.accentPrimary, 145)
                    fg = if (palette.isLight) palette.accentPrimary else palette.textPrimary
                }
                KeyCapKind.SPECIAL -> {
                    fill = palette.keyCapSpecialBg
                    stroke = palette.keyCapBorder
                    fg = palette.textPrimary
                }
                KeyCapKind.NORMAL -> {
                    fill = palette.keyCapBg
                    stroke = palette.keyCapBorder
                    fg = palette.textPrimary
                }
            }
            tv.background = roundedPillDrawable(fill, stroke, 8f * dp, 1f * dp)
            tv.setTextColor(fg)
        }
    }

    private fun roundedPillDrawable(fillColor: Int, strokeColor: Int, radiusPx: Float, strokePx: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokePx > 0f) {
                setStroke(strokePx.toInt().coerceAtLeast(1), strokeColor)
            }
        }
    }

    private fun hideSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val token = currentFocus?.windowToken ?: binding.root.windowToken
        imm.hideSoftInputFromWindow(token, 0)
    }

    private fun focusAndShowIme(view: View) {
        view.requestFocus()
        view.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    // =========================================================================
    // SettingsBottomSheet.Host CALLBACKS
    // =========================================================================

    override fun onThemePaletteChanged(palette: ThemePalette) {
        applyThemePalette(palette)
    }

    override fun onKeyHeightChanged(option: KeyHeightOption) {
        binding.windowsKeyboardView.setKeyHeightOption(option)
    }

    override fun onHapticStrengthChanged(strength: HapticStrength) {
        binding.cursorScrubber.hapticStrength = strength
        binding.windowsKeyboardView.hapticStrength = strength
    }

    override fun onLongPressDelayChanged(delayMs: Int) {
        binding.windowsKeyboardView.longPressDelayMs = delayMs.toLong()
    }

    override fun onDefaultSendWithEnterChanged(enabled: Boolean) {
        sendWithEnter = enabled
        styleEnterToggle()
    }

    override fun onKeepScreenAwakeChanged(enabled: Boolean) {
        updateScreenAwake()
    }

    override fun onPairRequested() {
        PairingManager.start(this)
    }

    override fun onForgetPcsRequested() {
        prefs.forgetPairedPcs()
        if (PhoneKeyService.uiState.value.isActive) {
            PhoneKeyService.sendAction(this, PhoneKeyService.ACTION_DISCONNECT)
        } else {
            renderConnectionAndLockState(lastServiceState)
        }
    }

    override fun onConnectToggleRequested() {
        if (PhoneKeyService.uiState.value.isActive) {
            userDisconnectedThisSession = true
            releaseAllKeysLocallyAndRemotely(showToast = false)
            PhoneKeyService.sendAction(this, PhoneKeyService.ACTION_DISCONNECT)
        } else {
            userDisconnectedThisSession = false
            PhoneKeyService.sendAction(this, PhoneKeyService.ACTION_CONNECT)
        }
    }

    override fun onReconnectRequested() {
        userDisconnectedThisSession = false
        PhoneKeyService.sendAction(this, PhoneKeyService.ACTION_RECONNECT)
    }

    override fun onCheckUpdatesRequested() {
        Toast.makeText(this, R.string.update_checking, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = UpdateChecker.checkForUpdates()
            result.onSuccess { info ->
                if (info.isUpdateAvailable) {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(getString(R.string.update_available_title, info.latestVersion))
                        .setMessage(info.releaseNotes.ifBlank { "A newer Phone Key release is ready to install." })
                        .setPositiveButton(R.string.action_download) { _, _ ->
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
                            } catch (_: Exception) {
                            }
                        }
                        .setNegativeButton(R.string.action_close, null)
                        .show()
                } else {
                    Snackbar.make(
                        binding.root,
                        getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME),
                        Snackbar.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                Snackbar.make(
                    binding.root,
                    getString(R.string.update_check_failed, err.message ?: "network error"),
                    Snackbar.LENGTH_LONG
                ).show()
            }
        }
    }

    companion object {
        private const val MODIFIER_HOLD_THRESHOLD_MS = 180L
        private const val SCREEN_AWAKE_AFTER_INPUT_MS = 5 * 60_000L

        val NAV_VIM_TOP_SPECS: List<FunctionStripKey> = listOf(
            FunctionStripKey("Esc", canonicalKey = Protocol.Keys.ESCAPE),
            FunctionStripKey("Tab", canonicalKey = Protocol.Keys.TAB, physicalHold = true),
            FunctionStripKey("Home", canonicalKey = Protocol.Keys.HOME, physicalHold = true),
            FunctionStripKey("End", canonicalKey = Protocol.Keys.END, physicalHold = true),
            FunctionStripKey("PgUp", canonicalKey = Protocol.Keys.PAGE_UP, physicalHold = true),
            FunctionStripKey("PgDn", canonicalKey = Protocol.Keys.PAGE_DOWN, physicalHold = true)
        )

        val NAV_VIM_BOTTOM_SPECS: List<FunctionStripKey> = listOf(
            FunctionStripKey("Del", canonicalKey = Protocol.Keys.DELETE, physicalHold = true),
            FunctionStripKey(":w", macroId = Protocol.Macros.NEOVIM_SAVE, kind = KeyCapKind.NEOVIM),
            FunctionStripKey(":wq", macroId = Protocol.Macros.NEOVIM_SAVE_QUIT, kind = KeyCapKind.NEOVIM),
            FunctionStripKey("/", canonicalKey = Protocol.Keys.SLASH),
            FunctionStripKey("Undo", macroId = Protocol.Macros.UNDO),
            FunctionStripKey("Paste", macroId = Protocol.Macros.PASTE)
        )

        val FN_TOP_SPECS: List<FunctionStripKey> = listOf(
            FunctionStripKey("F1", canonicalKey = Protocol.Keys.F1),
            FunctionStripKey("F2", canonicalKey = Protocol.Keys.F2),
            FunctionStripKey("F3", canonicalKey = Protocol.Keys.F3),
            FunctionStripKey("F4", canonicalKey = Protocol.Keys.F4),
            FunctionStripKey("F5", canonicalKey = Protocol.Keys.F5),
            FunctionStripKey("F6", canonicalKey = Protocol.Keys.F6),
            FunctionStripKey("F7", canonicalKey = Protocol.Keys.F7),
            FunctionStripKey("F8", canonicalKey = Protocol.Keys.F8)
        )

        val FN_BOTTOM_SPECS: List<FunctionStripKey> = listOf(
            FunctionStripKey("F9", canonicalKey = Protocol.Keys.F9),
            FunctionStripKey("F10", canonicalKey = Protocol.Keys.F10),
            FunctionStripKey("F11", canonicalKey = Protocol.Keys.F11),
            FunctionStripKey("F12", canonicalKey = Protocol.Keys.F12),
            FunctionStripKey("Caps", canonicalKey = Protocol.Keys.CAPS_LOCK),
            FunctionStripKey("PrtSc", canonicalKey = Protocol.Keys.PRINT_SCREEN),
            FunctionStripKey("Ins", canonicalKey = Protocol.Keys.INSERT),
            FunctionStripKey("Menu", canonicalKey = Protocol.Keys.MENU)
        )

        fun allFunctionStripSpecs(): List<FunctionStripKey> =
            NAV_VIM_TOP_SPECS + NAV_VIM_BOTTOM_SPECS + FN_TOP_SPECS + FN_BOTTOM_SPECS
    }
}
