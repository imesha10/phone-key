package com.phonekey.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.phonekey.app.MainActivity
import com.phonekey.app.PhoneKeyApp
import com.phonekey.app.R
import com.phonekey.app.net.ConnectionProblem
import com.phonekey.app.net.ConnectionSnapshot
import com.phonekey.app.net.ConnectionTransport
import com.phonekey.app.net.TransportManager
import com.phonekey.app.prefs.AppPrefs
import com.phonekey.app.protocol.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ServiceConnectionStatus {
    DISCONNECTED,
    SEARCHING,
    CONNECTED_USB,
    CONNECTED_WIFI
}

data class ServiceUiState(
    val status: ServiceConnectionStatus = ServiceConnectionStatus.DISCONNECTED,
    val hostName: String = "",
    val deviceName: String = "",
    val lockState: Protocol.LockState = Protocol.LockState(),
    val problem: ConnectionProblem? = null,
    val errorMessage: String? = null
) {
    val isActive: Boolean
        get() = status != ServiceConnectionStatus.DISCONNECTED

    val isConnected: Boolean
        get() = status == ServiceConnectionStatus.CONNECTED_USB || status == ServiceConnectionStatus.CONNECTED_WIFI
}

/**
 * Lightweight Foreground Service keeping the encrypted PC session alive
 * with a clean low-priority notification and guaranteed `release_all` cleanup.
 */
class PhoneKeyService : Service() {

    private lateinit var prefs: AppPrefs
    private lateinit var transportManager: TransportManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var backgroundStopRunnable: Runnable? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var usbReceiverRegistered = false

    @Volatile
    private var isRunning = false

    @Volatile
    private var inputActive = false

    private val usbAttachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_POWER_CONNECTED || action == ACTION_USB_STATE) {
                val usbConnected = if (action == ACTION_USB_STATE) {
                    intent.getBooleanExtra("connected", false)
                } else {
                    true
                }
                if (usbConnected && isRunning) {
                    Log.d(TAG, "USB attach detected; probing USB reverse tunnel")
                    transportManager.switchToUsb()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        prefs = AppPrefs(this)
        val deviceName = TransportManager.resolveFriendlyDeviceName(this)
        _uiState.update { it.copy(deviceName = deviceName) }

        transportManager = TransportManager(
            context = this,
            prefs = prefs,
            onLockStateChanged = { lockState ->
                _uiState.update { it.copy(lockState = lockState) }
            },
            onStateChanged = { snapshot -> handleConnectionSnapshot(snapshot) },
            onInputActiveChanged = { active ->
                inputActive = active
                syncWifiLock()
            }
        )

        registerUsbReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isRunning || intent?.action == ACTION_CONNECT) {
            if (!startForegroundCompliant(buildNotification(_uiState.value))) {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopConnectionAndSelf()
                return START_NOT_STICKY
            }
            ACTION_RECONNECT -> {
                if (isRunning) {
                    _uiState.update {
                        it.copy(
                            status = ServiceConnectionStatus.SEARCHING,
                            problem = null,
                            errorMessage = null
                        )
                    }
                    updateNotification()
                    transportManager.reconnectNow()
                } else {
                    startConnection()
                }
            }
            ACTION_RELEASE_ALL -> {
                if (isRunning) {
                    transportManager.sendReleaseAll()
                }
            }
            ACTION_CONNECT, null -> {
                startConnection()
            }
        }

        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "Task removed; sending release_all and shutting down PhoneKeyService")
        stopConnectionAndSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        unregisterUsbReceiver()
        if (isRunning) {
            isRunning = false
            transportManager.stop()
        }
        releaseWifiLock()
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompliant(notification: Notification): Boolean {
        return try {
            val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Unable to enter foreground safely: ${e.message}")
            false
        }
    }

    private fun startConnection() {
        if (isRunning) {
            updateNotification()
            return
        }
        isRunning = true
        inputActive = false
        cancelBackgroundStop()
        _uiState.update {
            it.copy(
                status = ServiceConnectionStatus.SEARCHING,
                hostName = "",
                problem = null,
                errorMessage = null
            )
        }
        syncWifiLock()
        updateNotification()
        transportManager.start()
    }

    private fun stopConnectionAndSelf() {
        isRunning = false
        cancelBackgroundStop()
        transportManager.stop()
        releaseWifiLock()
        _uiState.update {
            it.copy(
                status = ServiceConnectionStatus.DISCONNECTED,
                hostName = "",
                lockState = Protocol.LockState(),
                problem = null,
                errorMessage = null
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun handleConnectionSnapshot(snapshot: ConnectionSnapshot) {
        if (!isRunning) return
        val nextStatus = when {
            snapshot.connected && snapshot.transport == ConnectionTransport.USB ->
                ServiceConnectionStatus.CONNECTED_USB
            snapshot.connected && snapshot.transport == ConnectionTransport.WIFI ->
                ServiceConnectionStatus.CONNECTED_WIFI
            else -> ServiceConnectionStatus.SEARCHING
        }

        if (!snapshot.connected) inputActive = false
        _uiState.update {
            it.copy(
                status = nextStatus,
                hostName = snapshot.hostName,
                lockState = if (snapshot.connected) it.lockState else Protocol.LockState(),
                problem = snapshot.problem,
                errorMessage = when (snapshot.problem) {
                    ConnectionProblem.NOT_PAIRED -> getString(R.string.error_not_paired)
                    ConnectionProblem.UPDATE_REQUIRED -> getString(R.string.error_update_required)
                    null -> null
                }
            )
        }
        syncWifiLock()
        updateNotification()
    }

    private fun onAppForegrounded() {
        mainHandler.post {
            cancelBackgroundStop()
            // The user is back, so do not make them wait for the rest of a long search pause.
            if (isRunning) transportManager.searchNow()
        }
    }

    private fun onAppBackgrounded() {
        if (!isRunning) return
        // Immediately release any held keys on the PC the instant the app leaves the foreground.
        transportManager.sendReleaseAll()
        mainHandler.post {
            if (!isRunning) return@post
            cancelBackgroundStop()
            val task = Runnable {
                backgroundStopRunnable = null
                if (isRunning) {
                    Log.i(TAG, "Background grace elapsed; stopping PhoneKeyService to save battery")
                    stopConnectionAndSelf()
                }
            }
            backgroundStopRunnable = task
            mainHandler.postDelayed(task, BACKGROUND_GRACE_MS)
        }
    }

    private fun cancelBackgroundStop() {
        backgroundStopRunnable?.let { mainHandler.removeCallbacks(it) }
        backgroundStopRunnable = null
    }

    private fun buildNotification(state: ServiceUiState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PhoneKeyService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = when {
            state.problem != null -> getString(R.string.app_name)
            state.status == ServiceConnectionStatus.CONNECTED_USB -> getString(R.string.notif_connected_usb)
            state.status == ServiceConnectionStatus.CONNECTED_WIFI -> getString(R.string.notif_connected_wifi)
            state.status == ServiceConnectionStatus.SEARCHING -> getString(R.string.notif_searching)
            else -> getString(R.string.app_name)
        }
        val subtitle = when {
            state.errorMessage != null -> state.errorMessage
            state.hostName.isNotBlank() -> state.hostName
            else -> getString(R.string.notif_subtitle_waiting)
        }

        return NotificationCompat.Builder(this, PhoneKeyApp.CHANNEL_ID_CONNECTION)
            .setSmallIcon(R.drawable.ic_keyboard)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openAppIntent)
            .addAction(R.drawable.ic_close, getString(R.string.action_disconnect), disconnectIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(_uiState.value))
    }

    /**
     * Low-latency Wi-Fi stops the radio from sleeping, so it is only held while the user is
     * actually typing over Wi-Fi, never while searching or idle. Called from several threads.
     */
    @Synchronized
    private fun syncWifiLock() {
        val needLock = isRunning && inputActive &&
            _uiState.value.status == ServiceConnectionStatus.CONNECTED_WIFI
        if (needLock) {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "phonekey:wifi")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                try {
                    wifiLock?.acquire()
                } catch (_: Exception) {
                }
            }
        } else {
            releaseWifiLock()
        }
    }

    @Synchronized
    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun registerUsbReceiver() {
        if (usbReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(ACTION_USB_STATE)
        }
        ContextCompat.registerReceiver(this, usbAttachReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        usbReceiverRegistered = true
    }

    private fun unregisterUsbReceiver() {
        if (!usbReceiverRegistered) return
        try {
            unregisterReceiver(usbAttachReceiver)
        } catch (_: Exception) {
        }
        usbReceiverRegistered = false
    }

    companion object {
        private const val TAG = "PhoneKeyService"
        private const val NOTIFICATION_ID = 55133
        private const val BACKGROUND_GRACE_MS = 30_000L
        private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

        const val ACTION_CONNECT = "com.phonekey.app.action.CONNECT"
        const val ACTION_DISCONNECT = "com.phonekey.app.action.DISCONNECT"
        const val ACTION_RECONNECT = "com.phonekey.app.action.RECONNECT"
        const val ACTION_RELEASE_ALL = "com.phonekey.app.action.RELEASE_ALL"

        private val _uiState = MutableStateFlow(ServiceUiState())
        val uiState: StateFlow<ServiceUiState> = _uiState.asStateFlow()

        @Volatile
        private var activeInstance: PhoneKeyService? = null

        fun sendAction(context: Context, action: String) {
            val intent = Intent(context, PhoneKeyService::class.java).setAction(action)
            try {
                if (action == ACTION_CONNECT || action == ACTION_RECONNECT) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to dispatch service action $action: ${e.message}")
            }
        }

        fun notifyAppForegrounded() {
            activeInstance?.onAppForegrounded()
        }

        fun notifyAppBackgrounded() {
            activeInstance?.onAppBackgrounded()
        }

        fun sendKeyEvent(action: String, key: String, modifiers: List<String> = emptyList()) {
            activeInstance?.transportManager?.sendKeyEvent(action, key, modifiers)
        }

        fun sendTextInput(text: String, enter: Boolean = false, shiftEnter: Boolean = false) {
            activeInstance?.transportManager?.sendTextInput(text, enter, shiftEnter)
        }

        fun sendMacro(id: String) {
            activeInstance?.transportManager?.sendMacro(id)
        }

        fun sendReleaseAll() {
            activeInstance?.transportManager?.sendReleaseAll()
        }
    }
}
