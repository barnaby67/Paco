package com.paco.kindleremote

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_READ
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID

/**
 * Makes the phone look like Amazon's official "Kindle Remote" page turner
 * (BLE HID over GATT, VID 0x0171 / PID 0x0443). Stock Kindle firmware only
 * accepts HID input from devices that present this identity.
 *
 * Protocol details come from the kindle-curie project
 * (github.com/tsuuraifluens/kindle-curie), whose ESP32 build of the same
 * identity was verified on a Paperwhite 12th gen, firmware 5.20.1.
 */
@SuppressLint("MissingPermission")
class KindleRemote(
    private val context: Context,
    private val onStatus: (String) -> Unit,
    private val log: (String) -> Unit,
) {

    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter = manager.adapter
    private val main = Handler(Looper.getMainLooper())

    private var server: BluetoothGattServer? = null
    private lateinit var inputReport: BluetoothGattCharacteristic
    private val pendingServices = ArrayDeque<BluetoothGattService>()
    private var servicesReady = false
    private var kindle: BluetoothDevice? = null
    private val prefs = context.getSharedPreferences("kindle", Context.MODE_PRIVATE)
    private var lastPress = 0L

    // Logs pairing progress so a stuck pairing is visible in the event log.
    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
            log("pairing ${device.name ?: device.address}: ${bondName(state)}")
        }
    }

    private fun bondName(state: Int) = when (state) {
        BluetoothDevice.BOND_BONDED -> "paired"
        BluetoothDevice.BOND_BONDING -> "pairing…"
        BluetoothDevice.BOND_NONE -> "not paired"
        else -> "unknown"
    }

    fun start() {
        if (adapter == null || !adapter.isEnabled) {
            onStatus("Bluetooth is off")
            return
        }
        context.registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        server = manager.openGattServer(context, callback)
        pendingServices.addAll(listOf(hidService(), deviceInfoService(), batteryService()))
        server!!.addService(pendingServices.removeFirst())
    }

    fun stop() {
        runCatching { context.unregisterReceiver(bondReceiver) }
        adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
        server?.close()
        server = null
        kindle = null
    }

    val isConnected get() = kindle != null

    // Other Bluetooth devices (watch, earbuds) also connect to the phone's GATT server.
    // A device counts as the Kindle once it uses our remote's services; its address is
    // remembered so it's recognised straight away when it reconnects.
    private fun markKindle(device: BluetoothDevice) {
        if (kindle == device) return
        kindle = device
        prefs.edit().putString("address", device.address).apply()
        onStatus("Connected to Kindle")
        log("Kindle is ${bondName(device.bondState)}")
        // Keep the link up while the app runs.
        server?.connect(device, false)
    }

    private fun result(code: Int) = if (code == 0) "ok" else "error $code"

    private fun name(c: BluetoothGattCharacteristic): String {
        val short = c.uuid.toString().substring(4, 8).uppercase()
        val ref = c.getDescriptor(uuid16(0x2908))?.value
        return if (ref != null) "$short(id ${ref[0]},type ${ref[1]})" else short
    }

    private fun isOurs(c: BluetoothGattCharacteristic) =
        c.service.uuid == HID_SERVICE || c.service.uuid == DIS_SERVICE

    fun nextPage() = press(KEY_PAGE_DOWN)
    fun previousPage() = press(KEY_PAGE_UP)

    private fun press(key: Byte) {
        val device = kindle
        val s = server
        if (device == null || s == null) {
            onStatus("Not connected to Kindle")
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastPress < 80) return
        lastPress = now

        // 8-byte keyboard report: modifiers, reserved, key1..key6
        // [modifiers][reserved][key1..key6][consumer lo][consumer hi]
        val down = ByteArray(REPORT_SIZE).also { it[2] = key }
        val r = s.notifyCharacteristicChanged(device, inputReport, false, down)
        log("send ${if (key == KEY_PAGE_DOWN) "PageDown" else "PageUp"} -> ${result(r)}")
        main.postDelayed({
            val r2 = server?.notifyCharacteristicChanged(device, inputReport, false, ByteArray(REPORT_SIZE))
            if (r2 != 0) log("release -> ${result(r2 ?: -1)}")
        }, 40)
    }

    private fun startAdvertising() {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // The Kindle's scan filter matches company 0x0171 followed by PID 0x0443 big-endian.
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(HID_SERVICE))
            .addManufacturerData(VENDOR_ID, byteArrayOf(0x04, 0x43))
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()
        adapter.bluetoothLeAdvertiser.startAdvertising(settings, data, scanResponse, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            onStatus("Waiting for Kindle. On the Kindle: Settings → Bluetooth → Pair new device")
        }

        override fun onStartFailure(errorCode: Int) {
            onStatus("Advertising failed (error $errorCode)")
        }
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onStatus("Android refused to add service ${service.uuid} (status $status)")
                return
            }
            val next = pendingServices.removeFirstOrNull()
            if (next != null) server?.addService(next) else {
                servicesReady = true
                startAdvertising()
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) log("notification failed, status $status")
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            log("${if (newState == BluetoothProfile.STATE_CONNECTED) "connect" else "disconnect"} ${device.name ?: device.address}")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (!servicesReady && device.address == prefs.getString("address", null)) {
                    // A Kindle that connected before our services existed keeps its old setup and ignores
                    // our reports. Drop the link so it reconnects and sets up again.
                    log("dropping old link to ${device.name ?: device.address}")
                    server?.connect(device, false)
                    server?.cancelConnection(device)
                    return
                }
                if (device.address == prefs.getString("address", null)) markKindle(device)
            } else if (device == kindle) {
                kindle = null
                onStatus("Kindle disconnected. Waiting for it to reconnect…")
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic
        ) {
            if (isOurs(characteristic)) markKindle(device)
            if (offset == 0) log("read ${name(characteristic)}")
            val value = characteristic.value ?: ByteArray(0)
            val chunk = if (offset < value.size) value.copyOfRange(offset, value.size) else ByteArray(0)
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, chunk)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            characteristic.value = value
            log("write ${name(characteristic)} = ${value.joinToString(" ") { "%02X".format(it) }}")
            if (isOurs(characteristic)) markKindle(device)
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor
        ) {
            if (offset == 0) log("read ${descriptor.uuid.toString().substring(4, 8).uppercase()} of ${name(descriptor.characteristic)}")
            val value = descriptor.value ?: ByteArray(0)
            val chunk = if (offset < value.size) value.copyOfRange(offset, value.size) else ByteArray(0)
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, chunk)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            descriptor.value = value
            log("subscribe ${name(descriptor.characteristic)} = ${value.joinToString(" ") { "%02X".format(it) }}")
            if (isOurs(descriptor.characteristic)) markKindle(device)
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }
    }

    // GATT layout copied from Open-Kindle-Click-Android (github.com/zuyan9/Open-Kindle-Click-Android),
    // an Android remote verified on a Paperwhite 12th gen and Scribe on firmware 5.20.1.
    private fun deviceInfoService() = BluetoothGattService(DIS_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        addCharacteristic(encryptedRead(uuid16(0x2A29), "Amazon".toByteArray()))          // Manufacturer
        addCharacteristic(encryptedRead(uuid16(0x2A24), "Kindle Remote".toByteArray()))   // Model number
        addCharacteristic(encryptedRead(uuid16(0x2A25), "KR000001".toByteArray()))        // Serial number
        // PnP ID: source Bluetooth SIG, VID 0x0171 (Amazon), PID 0x0443 (Kindle Click), version 0x0100
        addCharacteristic(readOnly(uuid16(0x2A50), byteArrayOf(0x01, 0x71, 0x01, 0x43, 0x04, 0x00, 0x01)))
        addCharacteristic(readOnly(uuid16(0x2A26), Build.MODEL.take(20).toByteArray()))  // Shown as firmware version
    }

    private fun batteryService() = BluetoothGattService(BATTERY_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        addCharacteristic(BluetoothGattCharacteristic(uuid16(0x2A19), PROPERTY_READ or PROPERTY_NOTIFY, PERMISSION_READ_ENCRYPTED).apply {
            value = byteArrayOf(100)
            addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE)
                .apply { value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE })
        })
    }

    private fun hidService() = BluetoothGattService(HID_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        // HID Information: bcdHID 1.11, country 0, flags = remote wake + normally connectable
        addCharacteristic(encryptedRead(uuid16(0x2A4A), byteArrayOf(0x11, 0x01, 0x00, 0x03)))
        addCharacteristic(encryptedRead(uuid16(0x2A4B), REPORT_MAP))
        addCharacteristic(BluetoothGattCharacteristic(
            uuid16(0x2A4E), PROPERTY_READ or PROPERTY_WRITE_NO_RESPONSE, PERMISSION_READ_ENCRYPTED or PERMISSION_WRITE_ENCRYPTED
        ).apply { value = byteArrayOf(1) }) // Report protocol mode
        addCharacteristic(BluetoothGattCharacteristic(uuid16(0x2A4C), PROPERTY_WRITE_NO_RESPONSE, PERMISSION_WRITE_ENCRYPTED))

        inputReport = BluetoothGattCharacteristic(
            uuid16(0x2A4D), PROPERTY_NOTIFY or PROPERTY_READ or PROPERTY_WRITE, PERMISSION_READ_ENCRYPTED or PERMISSION_WRITE_ENCRYPTED
        ).apply {
            value = ByteArray(REPORT_SIZE)
            addDescriptor(BluetoothGattDescriptor(CCCD, ENCRYPTED_DESCRIPTOR)
                .apply { value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE })
            // Report Reference: report ID 1, input
            addDescriptor(BluetoothGattDescriptor(uuid16(0x2908), ENCRYPTED_DESCRIPTOR).apply { value = byteArrayOf(1, 1) })
        }
        addCharacteristic(inputReport)
    }

    private fun readOnly(uuid: UUID, v: ByteArray) =
        BluetoothGattCharacteristic(uuid, PROPERTY_READ, PERMISSION_READ).apply { value = v }

    private fun encryptedRead(uuid: UUID, v: ByteArray) =
        BluetoothGattCharacteristic(uuid, PROPERTY_READ, PERMISSION_READ_ENCRYPTED).apply { value = v }

    companion object {
        private const val VENDOR_ID = 0x0171
        private const val KEY_PAGE_UP: Byte = 0x4B
        private const val KEY_PAGE_DOWN: Byte = 0x4E

        private fun uuid16(short: Int): UUID =
            UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", short))

        private val HID_SERVICE = uuid16(0x1812)
        private val DIS_SERVICE = uuid16(0x180A)
        private val BATTERY_SERVICE = uuid16(0x180F)
        private val CCCD = uuid16(0x2902)

        private const val REPORT_SIZE = 10
        private val ENCRYPTED_DESCRIPTOR =
            BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED

        // One application collection with report ID 1: keyboard (modifiers, reserved, 6 keys) then a 16-bit
        // consumer usage. The Kindle needs keyboard and consumer usages in the same collection.
        private val REPORT_MAP = intArrayOf(
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x01,
            0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
            0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
            0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
            0x05, 0x0C, 0x95, 0x01, 0x75, 0x10, 0x15, 0x00, 0x26, 0xFF, 0x03, 0x19, 0x00, 0x2A, 0xFF, 0x03, 0x81, 0x00,
            0xC0
        ).map { it.toByte() }.toByteArray()
    }
}
