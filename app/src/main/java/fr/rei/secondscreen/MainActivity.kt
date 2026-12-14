package fr.rei.secondscreen

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * Affiche en plein ecran le flux d'une cle de capture HDMI (UVC) : le telephone devient un ecran du Mac.
 * Lecture UVC directe via l'API USB d'Android (endpoint bulk, MJPEG), sans pilote natif.
 */
class MainActivity : Activity() {

    private lateinit var surface: SurfaceView
    private lateinit var hint: View
    private lateinit var usb: UsbManager
    @Volatile private var running = false
    private var worker: Thread? = null
    private val prefs by lazy { getSharedPreferences("reglages", MODE_PRIVATE) }
    @Volatile private var sizes: List<String> = emptyList() // tailles MJPEG annoncees par la cle branchee
    private lateinit var panel: LinearLayout
    private val paint = android.graphics.Paint().apply { color = 0xFFE6E8EC.toInt(); textSize = 32f; isAntiAlias = true }
    private var fpsCount = 0
    private var fpsShown = 0
    private var fpsStart = 0L

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == UsbManager.ACTION_USB_DEVICE_DETACHED) stop()
            start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(UsbManager::class.java)
        // CAMERA : exigee par Android pour un peripherique video USB ; RECORD_AUDIO : pour lire le son de la cle
        val missing = arrayOf(android.Manifest.permission.CAMERA, android.Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 0)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        surface = SurfaceView(this)
        hint = buildHint()
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            val p = dp(20); setPadding(p, dp(16), p, dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xF216181D.toInt()); cornerRadius = dp(16).toFloat()
                setStroke(1, 0x1AE6E8EC)
            }
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(surface, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(hint, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
            addView(panel, FrameLayout.LayoutParams(dp(320), WRAP, Gravity.CENTER))
            setOnClickListener {
                if (panel.visibility == View.VISIBLE) panel.visibility = View.GONE else showPanel()
            }
        })
        window.insetsController?.hide(WindowInsets.Type.systemBars())
    }

    override fun onResume() {
        super.onResume()
        registerReceiver(usbReceiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_PERMISSION)
        }, RECEIVER_NOT_EXPORTED)
        start()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) = start()

    override fun onPause() {
        unregisterReceiver(usbReceiver)
        stop()
        super.onPause()
    }

    private fun start() {
        if (running) return
        val device = usb.deviceList.values.firstOrNull { d -> d.interfaces().any { it.interfaceClass == UsbConstants.USB_CLASS_VIDEO } }
        hint.visibility = if (device == null) View.VISIBLE else View.GONE
        if (device == null) return
        if (!usb.hasPermission(device)) {
            // Lance par le branchement (USB_DEVICE_ATTACHED), Android accorde deja l'acces ; sinon on le demande
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERMISSION).setPackage(packageName), PendingIntent.FLAG_MUTABLE)
            usb.requestPermission(device, pi)
            return
        }
        running = true
        worker = thread(name = "uvc") {
            try { stream(device) } catch (e: Exception) { Log.e(TAG, "flux interrompu", e) }
            running = false
        }
        startAudio()
    }

    private fun stop() {
        running = false
        worker?.join(1500)
        worker = null
        stopAudio()
    }

    // --- Son : l'audio de la cle est une entree "USB Device In" d'Android, rejouee sur la sortie par defaut ---
    @Volatile private var audioOn = false
    private var audioWorker: Thread? = null

    private fun startAudio() {
        if (audioOn || prefs.getString(K_SOUND, SOUND_PHONE) != SOUND_PHONE) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val am = getSystemService(android.media.AudioManager::class.java)
        val input = am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE || it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET }
            ?: return Log.w(TAG, "pas d'entree audio USB").let { }
        audioOn = true
        audioWorker = thread(name = "audio") {
            val fmt = android.media.AudioFormat.Builder().setSampleRate(48000)
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(android.media.AudioFormat.CHANNEL_IN_STEREO).build()
            val outFmt = android.media.AudioFormat.Builder().setSampleRate(48000)
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_STEREO).build()
            val size = android.media.AudioRecord.getMinBufferSize(48000, android.media.AudioFormat.CHANNEL_IN_STEREO, android.media.AudioFormat.ENCODING_PCM_16BIT) * 2
            val rec = android.media.AudioRecord.Builder()
                .setAudioSource(android.media.MediaRecorder.AudioSource.UNPROCESSED)
                .setAudioFormat(fmt).setBufferSizeInBytes(size).build()
            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(outFmt).setBufferSizeInBytes(size)
                .setPerformanceMode(android.media.AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build()
            try {
                rec.setPreferredDevice(input)
                rec.startRecording(); track.play()
                val buf = ByteArray(size / 2)
                while (audioOn) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) { track.setVolume(prefs.getInt(K_VOL, 100) / 100f); track.write(buf, 0, n) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "son interrompu", e)
            } finally {
                rec.release(); track.release()
            }
        }
    }

    private fun stopAudio() {
        audioOn = false
        audioWorker?.join(1000)
        audioWorker = null
    }

    private fun stream(device: UsbDevice) {
        val conn = usb.openDevice(device) ?: error("ouverture USB refusee")
        try {
            val vc = device.interfaces().first { it.interfaceClass == UsbConstants.USB_CLASS_VIDEO && it.interfaceSubclass == 1 }
            val vs = device.interfaces().first { it.interfaceClass == UsbConstants.USB_CLASS_VIDEO && it.interfaceSubclass == 2 && it.endpointCount > 0 }
            conn.claimInterface(vc, true)
            conn.claimInterface(vs, true)
            val ep = (0 until vs.endpointCount).map { vs.getEndpoint(it) }
                .first { it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }

            val frames = Uvc.mjpegFrames(conn.rawDescriptors)
            sizes = frames.map { "${it.width}x${it.height}" }.distinct()
            val wanted = prefs.getString(K_RES, "1920x1080")
            val f = frames.firstOrNull { "${it.width}x${it.height}" == wanted } ?: frames.maxBy { it.width * it.height }
            Log.i(TAG, "formats MJPEG: $frames -> $f")

            // Negociation UVC : PROBE (SET puis GET) puis COMMIT avec ce que la cle a accepte
            val probe = ByteArray(26)
            probe[0] = 1 // bmHint : intervalle de trame fixe
            probe[2] = f.formatIndex.toByte()
            probe[3] = f.frameIndex.toByte()
            Uvc.putLe32(probe, 4, f.defaultInterval)
            val vsIndex = vs.id
            check(conn.controlTransfer(0x21, 0x01, 0x0100, vsIndex, probe, probe.size, 1000) >= 0) { "SET_CUR probe" }
            check(conn.controlTransfer(0xA1, 0x81, 0x0100, vsIndex, probe, probe.size, 1000) >= 0) { "GET_CUR probe" }
            check(conn.controlTransfer(0x21, 0x01, 0x0200, vsIndex, probe, probe.size, 1000) >= 0) { "SET_CUR commit" }
            val payload = Uvc.le32(probe, 22).coerceIn(512, 1 shl 20)
            Log.i(TAG, "flux ${f.width}x${f.height}, paquets de $payload octets")

            val buf = ByteArray(payload)
            val frame = java.io.ByteArrayOutputStream(1 shl 20)
            val opts = BitmapFactory.Options().apply { inMutable = true }
            var lastFid = -1
            while (running) {
                val n = conn.bulkTransfer(ep, buf, buf.size, 1000)
                if (n < 2) continue
                val headerLen = buf[0].toInt() and 0xFF
                val info = buf[1].toInt()
                val fid = info and 0x01
                if (fid != lastFid && frame.size() > 0) { draw(frame.toByteArray(), opts); frame.reset() }
                lastFid = fid
                if (headerLen in 2..n) frame.write(buf, headerLen, n - headerLen)
                if (info and 0x02 != 0 && frame.size() > 0) { draw(frame.toByteArray(), opts); frame.reset() } // EOF
            }
        } finally {
            conn.close()
        }
    }

    private fun draw(jpeg: ByteArray, opts: BitmapFactory.Options) {
        val bmp: Bitmap = try {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        } catch (e: IllegalArgumentException) {
            opts.inBitmap = null // taille de trame changee : on ne reutilise plus l'ancien bitmap
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        } ?: return // trame tronquee : on attend la suivante
        opts.inBitmap = bmp
        val holder = surface.holder
        val canvas = holder.lockHardwareCanvas() ?: return
        try {
            canvas.drawColor(Color.BLACK)
            if (prefs.getBoolean(K_FLIP, false)) canvas.rotate(180f, canvas.width / 2f, canvas.height / 2f)
            canvas.drawBitmap(bmp, null, fit(bmp.width, bmp.height, canvas.width, canvas.height, prefs.getBoolean(K_FILL, false)), null)
            if (prefs.getBoolean(K_FPS, false)) {
                val now = System.nanoTime()
                fpsCount++
                if (now - fpsStart >= 1_000_000_000L) { fpsShown = fpsCount; fpsCount = 0; fpsStart = now }
                canvas.drawText("$fpsShown i/s", dp(16).toFloat(), dp(28).toFloat(), paint)
            }
        } finally {
            holder.unlockCanvasAndPost(canvas)
        }
    }

    private fun fit(w: Int, h: Int, cw: Int, ch: Int, fill: Boolean): Rect {
        val s = if (fill) maxOf(cw.toFloat() / w, ch.toFloat() / h) else minOf(cw.toFloat() / w, ch.toFloat() / h)
        val dw = (w * s).toInt(); val dh = (h * s).toInt()
        return Rect((cw - dw) / 2, (ch - dh) / 2, (cw + dw) / 2, (ch + dh) / 2)
    }

    /** Panneau de reglages : chaque ligne passe a la valeur suivante d'un tap, sauvegardee aussitot. */
    private fun showPanel() {
        panel.visibility = View.VISIBLE
        panel.removeAllViews()
        panel.addView(TextView(this).apply {
            text = "Réglages"; textSize = 18f; setTextColor(0xFFE6E8EC.toInt()); setPadding(0, 0, 0, dp(8))
        })
        val res = prefs.getString(K_RES, "1920x1080")!!
        row("Résolution", res.replace("x", " × ")) {
            val list = sizes.ifEmpty { listOf("1920x1080") }
            prefs.edit().putString(K_RES, list[(list.indexOf(res) + 1) % list.size]).apply()
            stop(); start() // la cle doit renegocier le flux
        }
        row("Affichage", if (prefs.getBoolean(K_FILL, false)) "Remplir l'écran" else "Image entière") { toggle(K_FILL) }
        row("Rotation", if (prefs.getBoolean(K_FLIP, false)) "180°" else "0°") { toggle(K_FLIP) }
        row("Images par seconde", if (prefs.getBoolean(K_FPS, false)) "Affichées" else "Masquées") { toggle(K_FPS) }
        val phone = prefs.getString(K_SOUND, SOUND_PHONE) == SOUND_PHONE
        row("Son", if (phone) "Sur le téléphone" else "Sur le Mac") {
            prefs.edit().putString(K_SOUND, if (phone) SOUND_MAC else SOUND_PHONE).apply()
            if (phone) stopAudio() else startAudio()
        }
        if (phone) panel.addView(android.widget.SeekBar(this).apply {
            max = 100
            progress = prefs.getInt(K_VOL, 100)
            contentDescription = "Volume"
            progressTintList = android.content.res.ColorStateList.valueOf(0xFF9EC5E8.toInt())
            thumbTintList = progressTintList
            setPadding(0, dp(12), 0, dp(16))
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: android.widget.SeekBar, v: Int, fromUser: Boolean) { prefs.edit().putInt(K_VOL, v).apply() }
                override fun onStartTrackingTouch(b: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(b: android.widget.SeekBar) {}
            })
        })
    }

    private fun toggle(key: String) = prefs.edit().putBoolean(key, !prefs.getBoolean(key, false)).apply()

    private fun row(label: String, value: String, onTap: () -> Unit) {
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            isClickable = true
            background = getDrawable(android.R.drawable.list_selector_background)
            setOnClickListener { onTap(); showPanel() }
            addView(TextView(context).apply {
                text = label; textSize = 15f; setTextColor(0xFFE6E8EC.toInt())
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(TextView(context).apply {
                text = value; textSize = 15f; setTextColor(0xFF9EC5E8.toInt())
                fontFeatureSettings = "tnum"
            })
        })
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildHint(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(TextView(context).apply {
            text = "Branche la clé de capture HDMI"
            textSize = 20f
            setTextColor(0xFFE6E8EC.toInt())
        })
        addView(TextView(context).apply {
            text = "Sur le Mac : Réglages › Écrans › Étendre"
            textSize = 14f
            setTextColor(0xFF8A909C.toInt())
            setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
        })
    }

    private fun UsbDevice.interfaces(): List<UsbInterface> = (0 until interfaceCount).map { getInterface(it) }

    private companion object {
        const val TAG = "Annex"
        const val K_RES = "resolution"
        const val K_FILL = "remplir"
        const val K_FLIP = "rotation180"
        const val K_FPS = "fps"
        const val K_SOUND = "son"
        const val K_VOL = "volume"
        const val SOUND_PHONE = "telephone"
        const val SOUND_MAC = "mac"
        const val ACTION_PERMISSION = "fr.rei.secondscreen.USB_PERMISSION"
        const val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
        const val WRAP = FrameLayout.LayoutParams.WRAP_CONTENT
    }
}

/** Le strict necessaire d'UVC : lire les tailles MJPEG annoncees dans les descripteurs USB. */
object Uvc {
    data class Frame(val formatIndex: Int, val frameIndex: Int, val width: Int, val height: Int, val defaultInterval: Int)

    fun mjpegFrames(desc: ByteArray): List<Frame> {
        val out = mutableListOf<Frame>()
        var format = -1
        var i = 0
        while (i + 2 < desc.size) {
            val len = desc[i].toInt() and 0xFF
            if (len < 3) break
            if (desc[i + 1].toInt() == 0x24) { // CS_INTERFACE
                when (desc[i + 2].toInt()) {
                    0x06 -> format = desc[i + 3].toInt() and 0xFF // VS_FORMAT_MJPEG
                    0x04, 0x10 -> format = -1 // autres formats (non compresse, frame-based) : ignores
                    0x07 -> if (format > 0 && len >= 26) out += Frame( // VS_FRAME_MJPEG
                        format, desc[i + 3].toInt() and 0xFF, le16(desc, i + 5), le16(desc, i + 7), le32(desc, i + 21))
                }
            }
            i += len
        }
        return out
    }

    fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    fun le32(b: ByteArray, o: Int) = le16(b, o) or (le16(b, o + 2) shl 16)
    fun putLe32(b: ByteArray, o: Int, v: Int) { for (k in 0..3) b[o + k] = (v shr (8 * k)).toByte() }
}
