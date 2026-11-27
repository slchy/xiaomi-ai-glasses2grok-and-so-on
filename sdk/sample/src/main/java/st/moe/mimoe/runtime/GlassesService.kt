package st.moe.mimoe.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import st.moe.mimoe.ui.PetMainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service (type connectedDevice) that keeps the process, and so the [GlassesController]
 * session, alive in the background. Runs while [GlassesController.keepConnected] is set.
 */
class GlassesService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val controller by lazy { GlassesController.get(this) }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val device = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        val legacy = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                        legacy
                    }
                    if (device?.address.equals(controller.ui.value.address, ignoreCase = true)) {
                        controller.reconnectNow("glasses ACL connected")
                    }
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) {
                        controller.reconnectNow("Bluetooth on")
                    }
                }
            }
        }
    }

    private var collecting = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "AI Glasses Companion", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            controller.disconnect()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!controller.keepConnected) {
            stopSelf()
            return START_NOT_STICKY
        }
        val started = runCatching {
            ServiceCompat.startForeground(
                this,
                ID,
                notification(controller.ui.value.connectionState),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            )
        }
        if (started.isFailure) {
            controller.log("Foreground service not started: ${started.exceptionOrNull()?.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!collecting) {
            collecting = true
            scope.launch {
                controller.ui.map {
                    val bat = it.batteryPercent?.let { b -> " · $b%" } ?: ""
                    val phase = if (it.petPhase.name != "STANDBY") " · ${it.petPhase}" else ""
                    "${it.connectionState}$bat$phase"
                }.distinctUntilChanged().collect { text ->
                    getSystemService(NotificationManager::class.java).notify(ID, notification(text))
                }
            }
        }
        controller.reconnectNow(intent?.getStringExtra(EXTRA_REASON) ?: "service started")
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(receiver) }
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, PetMainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, GlassesService::class.java).setAction(ACTION_DISCONNECT), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("米馍 · 小米 AI 眼镜")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "断开连接", stop)
            .build()
    }

    companion object {
        private const val CHANNEL = "glasses_companion_channel"
        private const val ID = 1001
        private const val ACTION_DISCONNECT = "st.moe.mimoe.DISCONNECT"
        private const val EXTRA_REASON = "reason"

        fun start(context: Context, reason: String = "app") {
            val intent = Intent(context, GlassesService::class.java).putExtra(EXTRA_REASON, reason)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { GlassesController.get(context).log("Cannot start service ($reason): ${it.message}") }
        }

        fun stop(context: Context) = context.stopService(Intent(context, GlassesService::class.java))
    }
}
