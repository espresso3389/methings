package jp.espresso3389.methings.device

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BleController(private val context: Context) {

    private class GattSession(
        val address: String,
        @Volatile var gatt: BluetoothGatt? = null,
        @Volatile var connectDeferred: CompletableDeferred<Boolean>? = null,
        @Volatile var servicesDeferred: CompletableDeferred<Boolean>? = null,
        @Volatile var readDeferred: CompletableDeferred<ByteArray>? = null,
        @Volatile var writeDeferred: CompletableDeferred<Int>? = null,
    )

    private val sessions = ConcurrentHashMap<String, GattSession>()

    fun hasPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun getAdapter() =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    @SuppressLint("MissingPermission")
    suspend fun scan(durationSec: Int = 5, nameFilter: String = ""): JSONObject {
        if (!hasPermissions()) {
            return JSONObject().put("ok", false).put("error", "Bluetooth permissions not granted. Call request_user_action(target=\"bluetooth\") first.")
        }
        val adapter = getAdapter()
            ?: return JSONObject().put("ok", false).put("error", "Bluetooth adapter unavailable")
        if (!adapter.isEnabled) {
            return JSONObject().put("ok", false).put("error", "Bluetooth is turned OFF")
        }
        val scanner = adapter.bluetoothLeScanner
            ?: return JSONObject().put("ok", false).put("error", "BLE scanner unavailable")

        val clamped = durationSec.coerceIn(1, 15)
        val filterNorm = nameFilter.trim().lowercase()
        val found = ConcurrentHashMap<String, JSONObject>()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val addr = dev.address ?: return
                val name = runCatching { dev.name }.getOrNull()
                    ?: result.scanRecord?.deviceName
                    ?: ""
                if (filterNorm.isNotEmpty() && !name.lowercase().contains(filterNorm) && !addr.lowercase().contains(filterNorm)) {
                    return
                }
                val uuids = JSONArray()
                result.scanRecord?.serviceUuids?.forEach { uuids.put(it.uuid.toString()) }
                val mfgObj = JSONObject()
                val mfg = result.scanRecord?.manufacturerSpecificData
                if (mfg != null) {
                    for (i in 0 until mfg.size()) {
                        val id = mfg.keyAt(i)
                        val bytes = mfg.valueAt(i) ?: continue
                        mfgObj.put("0x${id.toString(16).padStart(4, '0')}", bytesToHex(bytes))
                    }
                }
                found[addr] = JSONObject()
                    .put("address", addr)
                    .put("name", name)
                    .put("rssi", result.rssi)
                    .put("service_uuids", uuids)
                    .put("manufacturer_data", mfgObj)
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, cb)
        try {
            delay(clamped * 1000L)
        } finally {
            runCatching { scanner.stopScan(cb) }
        }

        val sorted = found.values.sortedByDescending { it.optInt("rssi", -120) }
        val arr = JSONArray()
        sorted.forEach { arr.put(it) }
        return JSONObject()
            .put("ok", true)
            .put("duration_sec", clamped)
            .put("count", arr.length())
            .put("devices", arr)
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(address: String): JSONObject {
        if (!hasPermissions()) {
            return JSONObject().put("ok", false).put("error", "Bluetooth permissions not granted. Call request_user_action(target=\"bluetooth\") first.")
        }
        val adapter = getAdapter()
            ?: return JSONObject().put("ok", false).put("error", "Bluetooth adapter unavailable")
        if (!adapter.isEnabled) {
            return JSONObject().put("ok", false).put("error", "Bluetooth is turned OFF")
        }
        val normAddr = address.trim().uppercase()
        disconnect(normAddr)

        val device = try {
            adapter.getRemoteDevice(normAddr)
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", "Invalid BLE address: $normAddr")
        }

        val session = GattSession(normAddr)
        val connDef = CompletableDeferred<Boolean>()
        val svcDef = CompletableDeferred<Boolean>()
        session.connectDeferred = connDef
        session.servicesDeferred = svcDef
        sessions[normAddr] = session

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    session.connectDeferred?.complete(true)
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    session.connectDeferred?.complete(false)
                    session.servicesDeferred?.complete(false)
                    session.readDeferred?.completeExceptionally(IllegalStateException("BLE disconnected (status=$status)"))
                    session.writeDeferred?.completeExceptionally(IllegalStateException("BLE disconnected (status=$status)"))
                    sessions.remove(normAddr)
                    runCatching { gatt.close() }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                session.servicesDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    session.readDeferred?.complete(characteristic.value ?: ByteArray(0))
                } else {
                    session.readDeferred?.completeExceptionally(IllegalStateException("GATT read failed (status=$status)"))
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    session.readDeferred?.complete(value)
                } else {
                    session.readDeferred?.completeExceptionally(IllegalStateException("GATT read failed (status=$status)"))
                }
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                session.writeDeferred?.complete(status)
            }
        }

        session.gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        val connected = runCatching { withTimeout(12_000L) { connDef.await() } }.getOrDefault(false)
        if (!connected) {
            disconnect(normAddr)
            return JSONObject().put("ok", false).put("error", "Failed to connect to BLE device $normAddr")
        }
        val discovered = runCatching { withTimeout(8_000L) { svcDef.await() } }.getOrDefault(false)
        return JSONObject()
            .put("ok", true)
            .put("address", normAddr)
            .put("services_discovered", discovered)
            .put("services_count", session.gatt?.services?.size ?: 0)
    }

    @SuppressLint("MissingPermission")
    fun getServices(address: String): JSONObject {
        val normAddr = address.trim().uppercase()
        val gatt = sessions[normAddr]?.gatt
            ?: return JSONObject().put("ok", false).put("error", "Not connected to $normAddr")
        val servicesArr = JSONArray()
        for (svc in gatt.services.orEmpty()) {
            val charsArr = JSONArray()
            for (ch in svc.characteristics.orEmpty()) {
                val p = ch.properties
                val props = JSONArray().apply {
                    if ((p and BluetoothGattCharacteristic.PROPERTY_READ) != 0) put("READ")
                    if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) put("WRITE")
                    if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) put("WRITE_NO_RESPONSE")
                    if ((p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) put("NOTIFY")
                    if ((p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) put("INDICATE")
                }
                charsArr.put(
                    JSONObject()
                        .put("uuid", ch.uuid.toString())
                        .put("properties", props)
                )
            }
            servicesArr.put(
                JSONObject()
                    .put("uuid", svc.uuid.toString())
                    .put("characteristics", charsArr)
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("address", normAddr)
            .put("services", servicesArr)
    }

    @SuppressLint("MissingPermission")
    suspend fun readCharacteristic(address: String, serviceUuid: String, charUuid: String): JSONObject {
        val normAddr = address.trim().uppercase()
        val session = sessions[normAddr]
            ?: return JSONObject().put("ok", false).put("error", "Not connected to $normAddr")
        val gatt = session.gatt
            ?: return JSONObject().put("ok", false).put("error", "GATT closed for $normAddr")
        val svc = gatt.getService(UUID.fromString(serviceUuid.trim()))
            ?: return JSONObject().put("ok", false).put("error", "Service not found: $serviceUuid")
        val ch = svc.getCharacteristic(UUID.fromString(charUuid.trim()))
            ?: return JSONObject().put("ok", false).put("error", "Characteristic not found: $charUuid")

        val def = CompletableDeferred<ByteArray>()
        session.readDeferred = def
        if (!gatt.readCharacteristic(ch)) {
            session.readDeferred = null
            return JSONObject().put("ok", false).put("error", "readCharacteristic() returned false")
        }
        return try {
            val bytes = withTimeout(8_000L) { def.await() }
            JSONObject()
                .put("ok", true)
                .put("address", normAddr)
                .put("service_uuid", serviceUuid)
                .put("characteristic_uuid", charUuid)
                .put("bytes_len", bytes.size)
                .put("hex", bytesToHex(bytes))
                .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                .put("utf8", String(bytes, StandardCharsets.UTF_8))
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            session.readDeferred = null
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun writeCharacteristic(
        address: String,
        serviceUuid: String,
        charUuid: String,
        hexData: String? = null,
        utf8Data: String? = null,
        withResponse: Boolean = true,
    ): JSONObject {
        val normAddr = address.trim().uppercase()
        val session = sessions[normAddr]
            ?: return JSONObject().put("ok", false).put("error", "Not connected to $normAddr")
        val gatt = session.gatt
            ?: return JSONObject().put("ok", false).put("error", "GATT closed for $normAddr")
        val svc = gatt.getService(UUID.fromString(serviceUuid.trim()))
            ?: return JSONObject().put("ok", false).put("error", "Service not found: $serviceUuid")
        val ch = svc.getCharacteristic(UUID.fromString(charUuid.trim()))
            ?: return JSONObject().put("ok", false).put("error", "Characteristic not found: $charUuid")

        val bytes = when {
            !hexData.isNullOrBlank() -> hexToBytes(hexData)
            utf8Data != null -> utf8Data.toByteArray(StandardCharsets.UTF_8)
            else -> return JSONObject().put("ok", false).put("error", "Provide either hex or utf8 data")
        }
        val writeType = if (withResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        val def = CompletableDeferred<Int>()
        session.writeDeferred = def

        val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(ch, bytes, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = writeType
            @Suppress("DEPRECATION")
            ch.value = bytes
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(ch)
        }
        if (!initiated) {
            session.writeDeferred = null
            return JSONObject().put("ok", false).put("error", "writeCharacteristic() failed to initiate")
        }
        return try {
            val status = withTimeout(8_000L) { def.await() }
            JSONObject()
                .put("ok", status == BluetoothGatt.GATT_SUCCESS)
                .put("status", status)
                .put("bytes_written", bytes.size)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            session.writeDeferred = null
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect(address: String): JSONObject {
        val normAddr = address.trim().uppercase()
        val s = sessions.remove(normAddr)
        if (s != null) {
            runCatching { s.gatt?.disconnect() }
            runCatching { s.gatt?.close() }
        }
        return JSONObject().put("ok", true).put("address", normAddr).put("disconnected", s != null)
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(Regex("[^0-9a-fA-F]"), "")
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}
