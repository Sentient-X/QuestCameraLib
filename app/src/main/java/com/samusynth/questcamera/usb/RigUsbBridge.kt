package com.samusynth.questcamera.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.hardware.usb.UsbConstants
import com.samusynth.questcamera.helper.CameraPermissionRequestActivity

/**
 * Opens the rig's USB devices — the UVC wrist cameras and the ESP32-C6 gripper encoders —
 * and holds their [UsbDeviceConnection]s, so Unity can hand each file descriptor to
 * `sx_rig_attach_usb` (libsx_rig.so). Android does not let an app open `/dev/bus/usb`
 * itself; the fd must come from [UsbManager.openDevice].
 *
 * Unity polls [refresh] and diffs the returned snapshot against what it has attached:
 *  - a new entry is attached to the rig;
 *  - an entry that vanished is detached from the rig, and only then [release]d here.
 * A connection's fd therefore stays open until the native side has let go of it (the ABI
 * leaves fd ownership with Kotlin until `sx_rig_detach_usb`).
 *
 * Permission: the manifest's `USB_DEVICE_ATTACHED` filter with `@xml/device_filter` makes
 * the app the device's default handler once "always open" is chosen, after which plugging a
 * device grants permission with no prompt. A plugged device is the system's to grant or to
 * prompt for; the bridge asks ([UsbManager.requestPermission]) only once that has not happened,
 * and at most once per attachment ([PermissionAsk]).
 *
 * Every broadcast only triggers a re-enumeration from [UsbManager]; intent extras are never
 * trusted, so a spoofed broadcast cannot attach or drop a device.
 *
 * The bus is witnessed ([BusWitness]): each rig device's departure and return is timed and
 * logged (`adb logcat -s RigUsbBridge`: `left the bus` / `back on the bus after N ms`) and the
 * last events ride in the snapshot's `bus` record, so a take that died `device disconnected`
 * (OQC #44, Pod 12's 22 of 23) can be laid beside the bus: a departure during the take is the
 * cable, hub port or camera; none behind the words would be the software's.
 */
class RigUsbBridge(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val lock = Any()

    private class Held(val device: UsbDevice, val connection: UsbDeviceConnection, val serial: String?)

    /** Open connections of devices still attached, by attachment key. */
    private val open = HashMap<String, Held>()
    /** Open connections whose device is gone, awaiting [release] after the native detach. */
    private val gone = HashMap<String, Held>()
    /** When to ask for an unpermitted attachment ourselves; seeded with what is on the bus now. */
    private val permissionAsk = PermissionAsk(
        usbManager.deviceList.values.filter { isRigDevice(it.vendorId, it.productId) }.map(::keyOf).toSet()
    )
    private val witness = BusWitness()
    private var lastError: String? = null
    private var closed = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            runCatching { refresh() }.onFailure { Log.e(TAG, "USB refresh after ${intent?.action} failed", it) }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        // Not ContextCompat.registerReceiver: it needs androidx.core 1.9, and the Unity app
        // resolves an older core (appcompat 1.5.1), where the call is a NoSuchMethodError that
        // left the bridge unconstructed on the 3S. The platform overload with flags exists from
        // API 26; RECEIVER_EXPORTED is required from API 33 for a receiver that also hears
        // system broadcasts.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(receiver, filter)
        }
    }

    /**
     * Re-enumerates, opens every permitted rig device not yet open, asks permission once for
     * the rest, moves connections of unplugged devices to the pending-release set, and
     * returns the snapshot JSON (see [snapshotJson]).
     */
    fun refresh(): String = synchronized(lock) {
        if (closed) return@synchronized snapshotJsonLocked(emptyList())
        val present = usbManager.deviceList.values.filter { isRigDevice(it.vendorId, it.productId) }
        val presentKeys = present.map(::keyOf).toSet()

        for (key in open.keys.toList()) {
            if (key !in presentKeys) gone[key] = open.remove(key)!!
        }
        permissionAsk.retain(presentKeys)
        witnessLocked(present)

        for (device in present) {
            val key = keyOf(device)
            if (key in open) continue
            if (!usbManager.hasPermission(device)) {
                // Horizon OS silently denies a video-class device's permission without CAMERA +
                // USB_CAMERA; asking before they are granted would spend the one request.
                val blocked = isVideoDevice(device) &&
                    !CameraPermissionRequestActivity.hasUsbCameraPermissions(appContext)
                if (!blocked && permissionAsk.shouldAsk(key, SystemClock.elapsedRealtime())) {
                    requestPermission(device)
                }
                continue
            }
            val connection = usbManager.openDevice(device)
            if (connection == null) {
                lastError = "openDevice returned null for ${device.deviceName}"
                Log.e(TAG, lastError!!)
                continue
            }
            // Read once at open: getSerial() is a descriptor read on the bus.
            open[key] = Held(device, connection, runCatching { connection.serial }.getOrNull())
            Log.i(TAG, "Opened ${describe(device)} fd=${connection.fileDescriptor}")
        }
        snapshotJsonLocked(present)
    }

    /**
     * The current snapshot without re-enumerating:
     * `{"devices":[{"key","deviceName","vendorId","productId","fd","serial"}],
     *   "present":N, "awaitingPermission":[deviceName...], "pendingRelease":[key...], "error":...,
     *   "bus":{"detachments":N, "missing":[key...], "events":[{"kind","key","deviceName","vendorId",
     *   "productId","serial","atElapsedMs","atEpochMs","afterMs"}]}}`.
     * `present` counts rig devices on the bus, permitted or not; `bus` is the [BusWitness] record
     * (unknown to Unity's `JsonUtility` reader until it asks for it, and harmless to it).
     */
    fun snapshotJson(): String = synchronized(lock) {
        snapshotJsonLocked(usbManager.deviceList.values.filter { isRigDevice(it.vendorId, it.productId) })
    }

    /** Closes the connection behind [key] once the rig has detached it. Idempotent. */
    fun release(key: String) = synchronized(lock) {
        val held = gone.remove(key) ?: open.remove(key) ?: return@synchronized
        runCatching { held.connection.close() }
        Log.i(TAG, "Released ${describe(held.device)}")
    }

    override fun close() = synchronized(lock) {
        if (closed) return@synchronized
        closed = true
        runCatching { appContext.unregisterReceiver(receiver) }
        (open.values + gone.values).forEach { runCatching { it.connection.close() } }
        open.clear()
        gone.clear()
    }

    /** Time every departure and return against the bus; the serial is the open connection's, read once. */
    private fun witnessLocked(present: List<UsbDevice>) {
        val now = present.associate { device ->
            keyOf(device) to BusWitness.Identity(
                device.vendorId, device.productId, device.deviceName, open[keyOf(device)]?.serial
            )
        }
        for (event in witness.observe(now, SystemClock.elapsedRealtime(), System.currentTimeMillis())) {
            val device = event.device
            val what = "%04x:%04x at %s serial=%s".format(device.vendorId, device.productId, device.deviceName, device.serial)
            when (event.kind) {
                BusWitness.Kind.DETACHED -> Log.w(TAG, "left the bus: $what (departure ${witness.detachments()} since launch)")
                BusWitness.Kind.ATTACHED -> Log.i(
                    TAG,
                    event.afterMs?.let { "back on the bus after $it ms: $what" } ?: "on the bus: $what"
                )
            }
        }
    }

    private fun busJsonLocked(): String {
        val events = witness.events().joinToString(",", "[", "]") { event ->
            "{\"kind\":${quote(event.kind.name.lowercase())},\"key\":${quote(event.key)}," +
                "\"deviceName\":${quote(event.device.deviceName)}," +
                "\"vendorId\":${event.device.vendorId},\"productId\":${event.device.productId}," +
                "\"serial\":${event.device.serial?.let(::quote) ?: "null"}," +
                "\"atElapsedMs\":${event.atElapsedMs},\"atEpochMs\":${event.atEpochMs}," +
                "\"afterMs\":${event.afterMs ?: "null"}}"
        }
        return "{\"detachments\":${witness.detachments()}," +
            "\"missing\":${witness.missing().joinToString(",", "[", "]") { quote(it.key) }}," +
            "\"events\":$events}"
    }

    private fun requestPermission(device: UsbDevice) {
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
        // The system fills the device and grant extras in, so the PendingIntent is mutable.
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pending = PendingIntent.getBroadcast(appContext, 0, intent, flags)
        usbManager.requestPermission(device, pending)
        Log.i(TAG, "Requested permission for ${describe(device)}")
    }

    private fun snapshotJsonLocked(present: List<UsbDevice>): String {
        val awaiting = present.filter { keyOf(it) !in open }.map { it.deviceName }
        val devices = open.entries.joinToString(",", "[", "]") { (key, held) ->
            "{\"key\":${quote(key)},\"deviceName\":${quote(held.device.deviceName)}," +
                "\"vendorId\":${held.device.vendorId},\"productId\":${held.device.productId}," +
                "\"fd\":${held.connection.fileDescriptor}," +
                "\"serial\":${held.serial?.let(::quote) ?: "null"}}"
        }
        return "{\"devices\":$devices,\"present\":${present.size}," +
            "\"usbCameraPermission\":${CameraPermissionRequestActivity.hasUsbCameraPermissions(appContext)}," +
            "\"awaitingPermission\":${awaiting.joinToString(",", "[", "]") { quote(it) }}," +
            "\"pendingRelease\":${gone.keys.joinToString(",", "[", "]") { quote(it) }}," +
            "\"error\":${lastError?.let(::quote) ?: "null"}," +
            "\"bus\":${busJsonLocked()}}"
    }

    companion object {
        private const val TAG = "RigUsbBridge"
        const val ACTION_USB_PERMISSION = "com.samusynth.questcamera.usb.USB_PERMISSION"

        /** UVC wrist camera. */
        const val WRIST_CAMERA_VENDOR_ID = 0x32E4
        /** The Sonix wrist camera. */
        const val WRIST_CAMERA_PRODUCT_ID = 0x9230
        /** The SunplusIT global-shutter wrist camera (sx `sx_yubi::model::MODELS`, sx#7289). */
        const val WRIST_CAMERA_GS_PRODUCT_ID = 0x0234
        /** Espressif (ESP32-C6 gripper encoders, any product id). */
        const val ESPRESSIF_VENDOR_ID = 0x303A

        @JvmStatic
        fun isRigDevice(vendorId: Int, productId: Int): Boolean =
            (vendorId == WRIST_CAMERA_VENDOR_ID &&
                (productId == WRIST_CAMERA_PRODUCT_ID || productId == WRIST_CAMERA_GS_PRODUCT_ID)) ||
                vendorId == ESPRESSIF_VENDOR_ID

        /** A device with a video-class interface (a UVC camera). */
        private fun isVideoDevice(device: UsbDevice): Boolean =
            device.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
                (0 until device.interfaceCount).any {
                    device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO
                }

        /**
         * One attachment: the bus path plus Android's per-attachment device id, so a device
         * replugged at the same path is a new attachment, never the old one reopened.
         */
        private fun keyOf(device: UsbDevice): String = "${device.deviceName}#${device.deviceId}"

        private fun describe(device: UsbDevice): String =
            "%04x:%04x at %s".format(device.vendorId, device.productId, device.deviceName)

        private fun quote(value: String): String =
            "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }
}
