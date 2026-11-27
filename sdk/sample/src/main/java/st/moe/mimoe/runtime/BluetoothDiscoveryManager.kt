package st.moe.mimoe.runtime

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import st.moe.mimoe.ui.state.BluetoothDeviceEntry

/**
 * 蓝牙设备发现与已配对设备管理器。
 * 处理已配对设备快速枚举及经典/低功耗蓝牙广播发现。
 */
class BluetoothDiscoveryManager(
    private val context: Context,
    private val onDeviceFound: (BluetoothDeviceEntry) -> Unit,
    private val onScanStateChanged: (Boolean) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    @Suppress("DEPRECATION")
                    val device = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).takeIf { it != Short.MIN_VALUE }
                    if (device != null) {
                        val broadcastName = intent.getStringExtra(BluetoothDevice.EXTRA_NAME)
                        val name = broadcastName?.takeIf { it.isNotBlank() } ?: safeDeviceName(device)
                        val address = device.address.orEmpty()
                        val isBonded = try { device.bondState == BluetoothDevice.BOND_BONDED } catch (_: SecurityException) { false }
                        if (address.isNotEmpty()) {
                            onDeviceFound(
                                BluetoothDeviceEntry(
                                    name = name,
                                    address = address,
                                    isBonded = isBonded,
                                    rssi = rssi
                                )
                            )
                        }
                    }
                }
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> {
                    onScanStateChanged(true)
                    onLog("蓝牙扫描已开始")
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    onScanStateChanged(false)
                    onLog("蓝牙扫描已结束")
                }
            }
        }
    }

    private var isReceiverRegistered = false

    init {
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            true
        }.getOrDefault(false)
        isReceiverRegistered = registered
    }

    /**
     * 读取系统中已配对的蓝牙设备列表。
     */
    @SuppressLint("MissingPermission")
    fun getBondedDevices(): List<BluetoothDeviceEntry> {
        val adp = adapter ?: return emptyList()
        return try {
            adp.bondedDevices.orEmpty().map { dev ->
                BluetoothDeviceEntry(
                    name = safeDeviceName(dev),
                    address = dev.address,
                    isBonded = true
                )
            }.sortedBy { it.name }
        } catch (e: SecurityException) {
            onLog("读取已配对设备异常: ${e.message}")
            emptyList()
        }
    }

    /**
     * 开始扫描附近的蓝牙设备。
     */
    @SuppressLint("MissingPermission")
    fun startDiscovery(): Boolean {
        val adp = adapter ?: run {
            onLog("无法扫描：蓝牙适配器不可用")
            return false
        }
        if (!adp.isEnabled) {
            onLog("无法扫描：蓝牙未开启")
            return false
        }
        return try {
            if (adp.isDiscovering) {
                adp.cancelDiscovery()
            }
            adp.startDiscovery()
        } catch (e: SecurityException) {
            onLog("启动蓝牙扫描失败: ${e.message}")
            false
        }
    }

    /**
     * 停止扫描。
     */
    @SuppressLint("MissingPermission")
    fun stopDiscovery() {
        val adp = adapter ?: return
        try {
            if (adp.isDiscovering) {
                adp.cancelDiscovery()
            }
        } catch (_: SecurityException) {
        }
    }

    private fun safeDeviceName(dev: BluetoothDevice): String =
        try { dev.name?.ifEmpty { dev.address } ?: dev.address } catch (_: SecurityException) { dev.address ?: "未知设备" }

    fun release() {
        stopDiscovery()
        if (isReceiverRegistered) {
            runCatching { context.unregisterReceiver(receiver) }
            isReceiverRegistered = false
        }
    }
}
