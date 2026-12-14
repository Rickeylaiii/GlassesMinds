@file:Suppress("DEPRECATION")
package com.glassesminds.app

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.UUID

data class NearbyGlasses(val address: String, val name: String, val rssi: Int)
data class BleState(
    val status: String = "尚未连接", val scanning: Boolean = false,
    val devices: List<NearbyGlasses> = emptyList(), val ready: Boolean = false,
    val busy: Boolean = false, val mtu: Int = 23, val codec: Int = 1,
    val supportsVideo: Boolean = false,
    val supportsWake: Boolean = false, val wakeEnabled: Boolean = false,
    val photoBytes: Int = 0, val audioEnabled: Boolean = false,
)

/** All GATT operations and callbacks are serialized on the main looper. */
@SuppressLint("MissingPermission")
class BleClient(private val context: Context) {
    private val mutable = MutableStateFlow(BleState())
    val state = mutable.asStateFlow()
    var onVideo: (ByteArray) -> Unit = {}
    private val videoAssembler = PhotoAssembler(128 * 1024)
    private var acceptingVideo = false
    var onPhoto: (ByteArray) -> Unit = {}
    var onAudio: (ByteArray) -> Unit = {}
    var onWake: () -> Unit = {}
    private var wakeRequested = false
    var onError: (String) -> Unit = {}
    var onDisconnected: () -> Unit = {}
    private val handler = Handler(Looper.getMainLooper())
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var gatt: BluetoothGatt? = null
    private val found = mutableMapOf<String, BluetoothDevice>()
    private val assembler = PhotoAssembler()
    private data class Operation(val name: String, val start: (BluetoothGatt) -> Boolean, val done: () -> Unit = {})
    private val operations = ArrayDeque<Operation>()
    private var active: Operation? = null
    private var initializing = false
    private val operationTimeout = Runnable { fail("蓝牙操作超时，请重新连接") }
    private val connectTimeout = Runnable { fail("连接超时，请确认眼镜已开机且未连接其他手机") }
    private val scanTimeout = Runnable { stopScan() }
    private val photoTimeout = Runnable {
        assembler.reset(); mutable.value = mutable.value.copy(photoBytes = 0)
        onError("照片接收超时，请重新拍照")
    }

    fun scan() {
        try {
            disconnect()
            if (adapter?.isEnabled != true) { onError("请先开启手机蓝牙"); return }
            found.clear()
            mutable.value = BleState(status = "正在寻找 OpenGlass…", scanning = true)
            val filters = listOf(
                ScanFilter.Builder().setServiceUuid(ParcelUuid(GlassesProtocol.service)).build(),
                ScanFilter.Builder().setDeviceName("OpenGlass").build(),
            )
            adapter?.bluetoothLeScanner?.startScan(filters,
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanner)
            handler.postDelayed(scanTimeout, 12000)
        } catch (_: SecurityException) { fail("缺少蓝牙权限，请在系统设置中允许附近设备权限") }
    }
    fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        try { adapter?.bluetoothLeScanner?.stopScan(scanner) } catch (_: SecurityException) { }
        mutable.value = mutable.value.copy(scanning = false,
            status = if (mutable.value.scanning) "选择眼镜进行连接" else mutable.value.status)
    }
    private val scanner = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) { handler.post {
            if (!mutable.value.scanning) return@post
            val device = result.device
            found[device.address] = device
            val item = NearbyGlasses(device.address, result.scanRecord?.deviceName ?: "OpenGlass", result.rssi)
            mutable.value = mutable.value.copy(devices = (mutable.value.devices.filterNot { it.address == item.address } + item)
                .sortedByDescending { it.rssi })
        } }
        override fun onScanFailed(code: Int) { handler.post { stopScan(); onError("蓝牙扫描失败：$code") } }
    }
    fun connect(address: String) {
        val device = found[address] ?: return
        disconnect()
        mutable.value = mutable.value.copy(status = "正在连接…", busy = true)
        try {
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            handler.postDelayed(connectTimeout, 20000)
        } catch (_: SecurityException) { fail("缺少蓝牙连接权限") }
    }
    fun disconnect() {
        stopScan()
        handler.removeCallbacks(operationTimeout); handler.removeCallbacks(connectTimeout)
        handler.removeCallbacks(photoTimeout)
        val old = gatt; gatt = null
        try { old?.disconnect(); old?.close() } catch (_: SecurityException) { }
        acceptingVideo = false
        wakeRequested = false
        videoAssembler.reset()
        operations.clear(); active = null; initializing = false; assembler.reset()
        mutable.value = mutable.value.copy(ready = false, supportsVideo = false, supportsWake = false,
            wakeEnabled = false, busy = false, status = "尚未连接", photoBytes = 0, audioEnabled = false)
        onDisconnected()
    }
    private fun fail(message: String) { disconnect(); mutable.value = mutable.value.copy(status = message); onError(message) }
    private fun enqueue(op: Operation) { operations.add(op); pump() }
    private fun pump() {
        if (active != null) return
        val current = gatt ?: return
        val next = operations.poll()
        if (next == null) {
            if (initializing) { initializing = false; mutable.value = mutable.value.copy(ready = true, status = "OpenGlass 已连接") }
            mutable.value = mutable.value.copy(busy = false)
            return
        }
        active = next
        mutable.value = mutable.value.copy(busy = true)
        try {
            if (!next.start(current)) { fail("${next.name}无法启动，请重连"); return }
            handler.postDelayed(operationTimeout, 10000)
        } catch (_: SecurityException) { fail("蓝牙权限已被撤销") }
    }
    private fun complete(name: String, status: Int) {
        if (active?.name != name) return
        handler.removeCallbacks(operationTimeout)
        if (status != BluetoothGatt.GATT_SUCCESS && name != "MTU") { fail("$name 失败：$status"); return }
        val done = active?.done
        active = null
        done?.invoke()
        pump()
    }
    private fun characteristic(id: UUID) = gatt?.getService(GlassesProtocol.service)?.getCharacteristic(id)
    private fun notification(id: UUID, enabled: Boolean, done: () -> Unit = {}): Operation =
        Operation("通知:$id", { current ->
            val chr = characteristic(id)
            val descriptor = chr?.getDescriptor(GlassesProtocol.cccd)
            if (chr == null || descriptor == null || !current.setCharacteristicNotification(chr, enabled)) false
            else {
                val value = if (enabled) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                if (Build.VERSION.SDK_INT >= 33) current.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
                else { descriptor.value = value; current.writeDescriptor(descriptor) }
            }
        }, done)
    fun capture() {
        if (!mutable.value.ready || mutable.value.busy) return
        assembler.reset(); handler.removeCallbacks(photoTimeout)
        enqueue(Operation("拍照", { current ->
            val chr = characteristic(GlassesProtocol.control) ?: return@Operation false
            if (Build.VERSION.SDK_INT >= 33) current.writeCharacteristic(chr, byteArrayOf(1), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            else { chr.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; chr.value = byteArrayOf(1); current.writeCharacteristic(chr) }
        }, { handler.postDelayed(photoTimeout, 15000) }))
    }
    fun setVideo(enabled: Boolean) {
        acceptingVideo = enabled
        videoAssembler.reset()
        if (mutable.value.ready && mutable.value.supportsVideo) enqueue(notification(GlassesProtocol.video, enabled))
    }

    fun setWake(enabled: Boolean) {
        if (!mutable.value.ready || !mutable.value.supportsWake || enabled == wakeRequested) return
        wakeRequested = enabled
        enqueue(notification(GlassesProtocol.wake, enabled) {
            mutable.value = mutable.value.copy(wakeEnabled = enabled)
        })
    }

    fun setAudio(enabled: Boolean) {
        if (!mutable.value.ready) return
        enqueue(notification(GlassesProtocol.audio, enabled) {
            mutable.value = mutable.value.copy(audioEnabled = enabled)
        })
    }
    private fun changed(id: UUID, value: ByteArray) {
        when (id) {
            GlassesProtocol.wake -> if (wakeRequested && mutable.value.wakeEnabled &&
                value.size == 1 && value[0] == 1.toByte()) onWake()
            GlassesProtocol.video -> if (acceptingVideo) {
                try { videoAssembler.accept(value)?.let(onVideo) }
                catch (_: IllegalArgumentException) { videoAssembler.reset() } // Next frame starts at index zero.
            }
            GlassesProtocol.photo -> {
                handler.removeCallbacks(photoTimeout)
                try {
                    val photo = assembler.accept(value)
                    mutable.value = mutable.value.copy(photoBytes = assembler.size)
                    if (photo != null) onPhoto(photo)
                    else handler.postDelayed(photoTimeout, 5000)
                } catch (e: IllegalArgumentException) { onError(e.message ?: "照片接收失败") }
            }
            GlassesProtocol.audio -> if (mutable.value.audioEnabled) onAudio(value)
        }
    }
    private val callback = object : BluetoothGattCallback() {
        private fun dispatch(current: BluetoothGatt, action: () -> Unit) { handler.post { if (gatt === current) action() } }
        override fun onConnectionStateChange(current: BluetoothGatt, status: Int, newState: Int) = dispatch(current) {
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                fail("连接已断开（$status），请重新连接")
            } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                mutable.value = mutable.value.copy(status = "正在准备相机与音频…")
                if (!current.discoverServices()) fail("无法发现蓝牙服务")
            }
        }
        override fun onServicesDiscovered(current: BluetoothGatt, status: Int) = dispatch(current) {
            handler.removeCallbacks(connectTimeout)
            if (status != 0 || listOf(GlassesProtocol.photo, GlassesProtocol.control, GlassesProtocol.codec, GlassesProtocol.audio)
                    .any { characteristic(it) == null }) { fail("设备缺少 OpenGlass 服务，请检查固件"); return@dispatch }
            current.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            mutable.value = mutable.value.copy(supportsVideo = characteristic(GlassesProtocol.video) != null,
                supportsWake = characteristic(GlassesProtocol.wake) != null)
            initializing = true
            operations.add(Operation("MTU", { it.requestMtu(247) }))
            operations.add(Operation("编码", { it.readCharacteristic(characteristic(GlassesProtocol.codec)) }))
            operations.add(notification(GlassesProtocol.photo, true))
            pump()
        }
        override fun onMtuChanged(current: BluetoothGatt, mtu: Int, status: Int) = dispatch(current) {
            if (status == 0) mutable.value = mutable.value.copy(mtu = mtu)
            complete("MTU", status)
        }
        private fun read(current: BluetoothGatt, chr: BluetoothGattCharacteristic, value: ByteArray, status: Int) = dispatch(current) {
            if (chr.uuid == GlassesProtocol.codec) {
                if (status == 0 && value.isNotEmpty()) mutable.value = mutable.value.copy(codec = value[0].toInt() and 255)
                complete("编码", if (value.size == 1) status else BluetoothGatt.GATT_FAILURE)
            }
        }
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < 33) read(g, c, c.value?.clone() ?: byteArrayOf(), status)
        }
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) = read(g, c, value, status)
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = dispatch(g) {
            complete("通知:${d.characteristic.uuid}", status)
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = dispatch(g) { complete("拍照", status) }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) { val value = c.value?.clone() ?: byteArrayOf(); dispatch(g) { changed(c.uuid, value) } }
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) = dispatch(g) { changed(c.uuid, value) }
    }
}
