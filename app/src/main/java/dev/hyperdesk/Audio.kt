package dev.hyperdesk

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.hyperdesk.shell.ShellClient
import org.json.JSONObject
import java.util.Locale

data class AudioOutput(
    val id: Int,
    val type: Int,
    val label: String,
    val kind: String,
    val address: String,
    val active: Boolean,
    val preferred: Boolean,
    val isWebcam: Boolean = false,
    val usbId: String = "",
) {
    val isUsb: Boolean
        get() = type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY
}

/** Media output devices (`STRATEGY_MEDIA`). Switching runs through [ShellClient] (`MODIFY_AUDIO_ROUTING`). */
object Audio {
    val MEDIA_TYPES = setOf(
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_DOCK,
        AudioDeviceInfo.TYPE_AUX_LINE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HDMI_EARC,
        AudioDeviceInfo.TYPE_BLE_BROADCAST,
        AudioDeviceInfo.TYPE_DOCK_ANALOG,
    )

    private const val USB_SUBCLASS_AUDIO_STREAMING = 2
    private val WEBCAM_HINTS = listOf("webcam", "camera", "brio", "c920", "c922", "c930", "streamcam", "kiyo", "facecam", "cam link", "obsbot", "insta360")
    private val GENERIC_USB_NAMES = setOf("usb", "usb audio", "audio", "device", "headset", "speaker", "microphone")

    private val main = Handler(Looper.getMainLooper())

    var outputs by mutableStateOf<List<AudioOutput>>(emptyList())
        private set

    /** True when AudioService currently has any preferred media device (even if currently unplugged). */
    var hasPreferred by mutableStateOf(false)
        private set

    /** False if the connected helper is an older build that does not implement audio routing commands. */
    var helperSupported by mutableStateOf(true)
        private set

    /** Real USB audio-output interfaces seen by UsbManager that Android's AudioManager has not registered. */
    var unregisteredUsb by mutableStateOf<List<String>>(emptyList())
        private set

    val active: AudioOutput?
        get() = outputs.firstOrNull { it.active } ?: outputs.firstOrNull { it.preferred }

    private data class UsbSnapshot(
        val videoIds: Set<String>,
        val videoNames: Set<String>,
        val audioOutIds: Set<String>,
        val audioOutDevices: List<Pair<String, String>>,
    )

    private fun formatUsbId(dev: UsbDevice): String =
        "%04x:%04x".format(Locale.US, dev.vendorId, dev.productId)

    private fun isVideoDevice(dev: UsbDevice): Boolean =
        dev.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
            (0 until dev.interfaceCount).any { dev.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO }

    private fun hasAudioPlayback(dev: UsbDevice): Boolean =
        (0 until dev.interfaceCount).any { i ->
            val intf = dev.getInterface(i)
            intf.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                intf.interfaceSubclass == USB_SUBCLASS_AUDIO_STREAMING &&
                (0 until intf.endpointCount).any { e ->
                    val ep = intf.getEndpoint(e)
                    ep.direction == UsbConstants.USB_DIR_OUT && ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC
                }
        }

    private fun usbDisplayName(dev: UsbDevice): String =
        listOfNotNull(dev.manufacturerName?.trim()?.takeIf { it.isNotEmpty() }, dev.productName?.trim()?.takeIf { it.isNotEmpty() })
            .distinct()
            .joinToString(" ")
            .ifEmpty { "USB audio (${formatUsbId(dev)})" }

    private fun inspectUsb(ctx: Context): UsbSnapshot = try {
        val um = ctx.getSystemService(UsbManager::class.java)
        val devices = um?.deviceList?.values ?: emptyList()
        val videoIds = HashSet<String>()
        val videoNames = HashSet<String>()
        val audioOutIds = HashSet<String>()
        val audioOutDevices = ArrayList<Pair<String, String>>()
        for (dev in devices) {
            val id = formatUsbId(dev)
            if (isVideoDevice(dev)) {
                videoIds.add(id)
                dev.productName?.trim()?.lowercase(Locale.US)?.takeIf { it.length >= 4 }?.let(videoNames::add)
                usbDisplayName(dev).lowercase(Locale.US).takeIf { it.length >= 4 }?.let(videoNames::add)
            } else if (hasAudioPlayback(dev)) {
                audioOutIds.add(id)
                audioOutDevices.add(id to usbDisplayName(dev))
            }
        }
        UsbSnapshot(videoIds, videoNames, audioOutIds, audioOutDevices)
    } catch (_: Exception) {
        UsbSnapshot(emptySet(), emptySet(), emptySet(), emptyList())
    }

    /** Returns a compact fingerprint of attached USB audio/video topology to avoid redundant recovery loops. */
    fun usbTopologyKey(ctx: Context): String {
        val snap = inspectUsb(ctx)
        return (snap.videoIds.sorted() + "|" + snap.audioOutIds.sorted()).joinToString(",")
    }

    private fun findUnregisteredUsb(list: List<AudioOutput>, snap: UsbSnapshot): List<String> {
        if (snap.audioOutDevices.isEmpty()) return emptyList()
        val registeredRealUsb = list.filter { it.isUsb && !it.isWebcam }
        if (registeredRealUsb.isEmpty()) return snap.audioOutDevices.map { it.second }
        val registeredIds = registeredRealUsb.mapNotNull { it.usbId.ifEmpty { null } }.toSet()
        // If helper provided ALSA usbids, report any real USB audio interface missing from AudioManager.
        if (registeredIds.isNotEmpty()) {
            return snap.audioOutDevices.filter { (id, _) -> id !in registeredIds }.map { it.second }
        }
        // Fallback when ALSA usbids aren't available: if fewer real USB outputs are registered than attached,
        // flag attached interfaces whose names don't match any registered output.
        if (registeredRealUsb.size < snap.audioOutDevices.size) {
            val regNames = registeredRealUsb.map { it.label.lowercase(Locale.US) }
            val missing = snap.audioOutDevices.filter { (_, name) ->
                val low = name.lowercase(Locale.US)
                regNames.none { r -> r.contains(low) || low.contains(r) }
            }.map { it.second }
            if (missing.isNotEmpty()) return missing
        }
        return emptyList()
    }

    fun refresh(ctx: Context, onDone: ((List<AudioOutput>) -> Unit)? = null) {
        val app = ctx.applicationContext
        val usbSnap = inspectUsb(app)
        if (ShellClient.connected) {
            ShellClient.request("audio_list") { json ->
                val parsed = json?.let { parse(it, usbSnap) }
                helperSupported = parsed != null || !ShellClient.connected
                val list = parsed?.first ?: localOutputs(app, usbSnap)
                outputs = list
                hasPreferred = parsed?.second ?: false
                unregisteredUsb = findUnregisteredUsb(list, usbSnap)
                onDone?.invoke(list)
            }
        } else {
            val list = localOutputs(app, usbSnap)
            outputs = list
            hasPreferred = false
            unregisteredUsb = findUnregisteredUsb(list, usbSnap)
            onDone?.invoke(list)
        }
    }

    /**
     * Ask the privileged helper to disconnect any conflicting USB webcam audio output and register an
     * evicted USB audio interface from ALSA into Android's AudioService.
     */
    fun recoverUsbAudio(ctx: Context, onDone: ((Boolean) -> Unit)? = null) {
        val app = ctx.applicationContext
        if (!ShellClient.connected) {
            onDone?.invoke(false)
            return
        }
        val snap = inspectUsb(app)
        if (snap.audioOutIds.isEmpty()) {
            onDone?.invoke(false)
            return
        }
        ShellClient.request(
            "audio_recover",
            snap.videoIds.joinToString(","),
            snap.audioOutIds.joinToString(","),
        ) { r ->
            val recovered = r != null && r.startsWith("recovered:")
            main.postDelayed({ refresh(app) { onDone?.invoke(recovered) } }, if (recovered) 280 else 0)
        }
    }

    fun select(ctx: Context, device: AudioOutput, onDone: ((Boolean) -> Unit)? = null) {
        val app = ctx.applicationContext
        ShellClient.request("audio_set", device.id) { r ->
            val ok = r != null
            if (ok) Prefs.audioManaged = true
            main.postDelayed({ refresh(app) { onDone?.invoke(ok) } }, if (ok) 80 else 0)
        }
    }

    fun clear(ctx: Context, onDone: ((Boolean) -> Unit)? = null) {
        val app = ctx.applicationContext
        ShellClient.request("audio_clear") { r ->
            val ok = r != null
            if (ok) Prefs.audioManaged = false
            main.postDelayed({ refresh(app) { onDone?.invoke(ok) } }, if (ok) 80 else 0)
        }
    }

    /** Developer options -> "Disable USB audio routing". When on, Android ignores USB DACs and interfaces. */
    fun usbRoutingDisabled(ctx: Context): Boolean =
        Settings.Secure.getInt(ctx.contentResolver, "usb_audio_automatic_routing_disabled", 0) != 0

    fun enableUsbRouting(ctx: Context, onDone: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        try {
            Settings.Secure.putInt(app.contentResolver, "usb_audio_automatic_routing_disabled", 0)
            refresh(app) { onDone?.invoke() }
            return
        } catch (_: SecurityException) {
        }
        ShellClient.request("sh", "settings put secure usb_audio_automatic_routing_disabled 0") {
            refresh(app) { onDone?.invoke() }
        }
    }

    private fun parse(json: String, usbSnap: UsbSnapshot): Pair<List<AudioOutput>, Boolean>? = try {
        val root = JSONObject(json)
        val arr = root.getJSONArray("devices")
        val raw = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Raw(
                id = o.getInt("id"),
                type = o.getInt("type"),
                name = o.optString("name"),
                address = o.optString("address"),
                usbId = o.optString("usbid").lowercase(Locale.US),
                active = o.optBoolean("active"),
                preferred = o.optBoolean("preferred"),
            )
        }
        format(raw, usbSnap) to root.optBoolean("hasPreferred", raw.any { it.preferred })
    } catch (_: Exception) {
        null
    }

    private fun localOutputs(ctx: Context, usbSnap: UsbSnapshot): List<AudioOutput> {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return emptyList()
        val raw = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in MEDIA_TYPES }
            .distinctBy { d ->
                if (d.address.isNotEmpty()) "${d.type}:a:${d.address}" else "${d.type}:n:${d.productName}"
            }
            .map {
                Raw(
                    id = it.id,
                    type = it.type,
                    name = it.productName?.toString().orEmpty(),
                    address = it.address,
                    usbId = "",
                    active = false,
                    preferred = false,
                )
            }
        return format(raw, usbSnap)
    }

    private data class Raw(
        val id: Int,
        val type: Int,
        val name: String,
        val address: String,
        val usbId: String,
        val active: Boolean,
        val preferred: Boolean,
    ) {
        val isUsb: Boolean
            get() = type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                type == AudioDeviceInfo.TYPE_USB_ACCESSORY
    }

    private fun isWebcamRaw(r: Raw, snap: UsbSnapshot): Boolean {
        if (!r.isUsb) return false
        if (r.usbId.isNotEmpty()) {
            if (r.usbId in snap.videoIds) return true
            if (r.usbId in snap.audioOutIds) return false
        }
        val clean = cleanProductName(r.name).lowercase(Locale.US)
        if (clean.length >= 4 && clean !in GENERIC_USB_NAMES) {
            if (snap.videoNames.any { vn -> vn !in GENERIC_USB_NAMES && (clean.contains(vn) || vn.contains(clean)) }) return true
            // Don't misclassify a known real USB audio interface based on heuristics.
            val matchesRealAudio = snap.audioOutDevices.any { (_, name) ->
                val an = name.lowercase(Locale.US)
                an.length >= 4 && an !in GENERIC_USB_NAMES && (clean.contains(an) || an.contains(clean))
            }
            if (matchesRealAudio) return false
            if (WEBCAM_HINTS.any { clean.contains(it) }) return true
        }
        return false
    }

    private fun format(raw: List<Raw>, snap: UsbSnapshot): List<AudioOutput> {
        val tagged = raw.map { it to isWebcamRaw(it, snap) }
        val sorted = tagged.sortedWith(
            compareBy<Pair<Raw, Boolean>>(
                { orderOf(it.first.type, it.second) },
                { baseLabel(it.first.type, it.first.name).lowercase(Locale.US) },
                { it.first.id },
            ),
        )
        val counts = sorted.groupingBy { baseLabel(it.first.type, it.first.name) }.eachCount()
        val seen = HashMap<String, Int>()
        return sorted.map { (r, webcam) ->
            val base = baseLabel(r.type, r.name)
            val label = if ((counts[base] ?: 0) > 1) {
                val n = (seen[base] ?: 0) + 1
                seen[base] = n
                val card = Regex("card=(\\d+);device=(\\d+)").find(r.address)
                    ?.let { "card ${it.groupValues[1]}:${it.groupValues[2]}" }
                "$base (${card ?: n})"
            } else {
                base
            }
            AudioOutput(
                id = r.id,
                type = r.type,
                label = label,
                kind = if (webcam) "Webcam" else kindOf(r.type),
                address = r.address,
                active = r.active,
                preferred = r.preferred,
                isWebcam = webcam,
                usbId = r.usbId,
            )
        }
    }

    private fun cleanProductName(raw: String): String {
        val trimmed = raw.trim()
            .removePrefix("USB-Audio - ")
            .removePrefix("USB Audio - ")
            .trim()
        if (trimmed.isEmpty() || trimmed.equals(Build.MODEL, ignoreCase = true)) return ""
        return trimmed
    }

    private fun baseLabel(type: Int, rawName: String): String {
        val name = cleanProductName(rawName)
        return when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> name.ifEmpty { "USB audio" }
            AudioDeviceInfo.TYPE_USB_HEADSET -> name.ifEmpty { "USB headset" }
            AudioDeviceInfo.TYPE_HDMI -> name.ifEmpty { "Monitor (HDMI / DP)" }
            AudioDeviceInfo.TYPE_HDMI_ARC -> name.ifEmpty { "HDMI ARC" }
            AudioDeviceInfo.TYPE_HDMI_EARC -> name.ifEmpty { "HDMI eARC" }
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> name.ifEmpty { "Wired headset" }
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> name.ifEmpty { "Wired headphones" }
            AudioDeviceInfo.TYPE_LINE_ANALOG -> name.ifEmpty { "Line out" }
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> name.ifEmpty { "Digital out" }
            AudioDeviceInfo.TYPE_AUX_LINE -> name.ifEmpty { "AUX out" }
            AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_DOCK_ANALOG -> name.ifEmpty { "Dock audio" }
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> name.ifEmpty { "Bluetooth" }
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST ->
                name.ifEmpty { "Bluetooth LE Audio" }
            AudioDeviceInfo.TYPE_HEARING_AID -> name.ifEmpty { "Hearing aid" }
            else -> name.ifEmpty { "Audio output" }
        }
    }

    private fun kindOf(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST -> "Bluetooth"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE -> "Wired"
        AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_DOCK_ANALOG -> "Dock"
        AudioDeviceInfo.TYPE_HEARING_AID -> "Hearing aid"
        else -> "Phone"
    }

    /** Dedicated USB audio interfaces/DACs rank ahead of built-in dock headset jacks; webcams rank last. */
    private fun orderOf(type: Int, isWebcam: Boolean): Int {
        if (isWebcam) return 6
        return when (type) {
            AudioDeviceInfo.TYPE_USB_DEVICE -> 0
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> 1
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE -> 2
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST, AudioDeviceInfo.TYPE_HEARING_AID -> 3
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC,
            AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_DOCK_ANALOG -> 4
            else -> 5
        }
    }
}
