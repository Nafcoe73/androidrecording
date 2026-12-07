package pt.sinergias.gravadortutoriais

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Serviço em primeiro plano que grava o ecrã (MediaProjection) com MediaRecorder:
 * vídeo H.264 + narração AAC pelo microfone, guardado em Filmes/Tutoriais.
 */
class RecorderService : Service() {

    companion object {
        private const val TAG = "GravadorTutoriais"

        const val ACTION_START = "pt.sinergias.gravadortutoriais.START"
        const val ACTION_PAUSE = "pt.sinergias.gravadortutoriais.PAUSE"
        const val ACTION_RESUME = "pt.sinergias.gravadortutoriais.RESUME"
        const val ACTION_STOP = "pt.sinergias.gravadortutoriais.STOP"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_DPI = "dpi"
        const val EXTRA_QUALITY = "quality"      // 0 = 720p, 1 = 1080p, 2 = nativa
        const val EXTRA_MIC = "mic"
        const val EXTRA_COUNTDOWN = "countdown"

        private const val CHANNEL_RECORDING = "gravacao"
        private const val CHANNEL_DONE = "concluidas"
        private const val NOTIF_ID = 1
        private const val NOTIF_DONE_ID = 2

        private const val FPS = 30
        private const val OUTPUT_FOLDER = "Tutoriais"
    }

    private data class Params(
        val width: Int,
        val height: Int,
        val dpi: Int,
        val quality: Int,
        val mic: Boolean,
    )

    private val handler = Handler(Looper.getMainLooper())
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }

    private var projection: MediaProjection? = null
    private var recorder: MediaRecorder? = null
    private var virtualDisplay: VirtualDisplay? = null

    private var outputUri: Uri? = null              // Android 10+
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputFile: File? = null            // Android 8–9

    private var stopping = false
    private var pendingError: String? = null
    private var accumulatedMs = 0L
    private var segmentStart = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        // O sistema (ou o utilizador, pelo chip de gravação) terminou a partilha do ecrã.
        override fun onStop() {
            handler.post { stopRecording() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            ACTION_PAUSE -> pause()
            ACTION_RESUME -> resume()
            ACTION_STOP -> stopRecording()
            else -> if (projection == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (!stopping && (projection != null || recorder != null)) stopRecording()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- início

    private fun start(intent: Intent) {
        if (projection != null || recorder != null) return
        stopping = false
        pendingError = null
        createChannels()

        val micAllowed = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val params = Params(
            width = intent.getIntExtra(EXTRA_WIDTH, 1080),
            height = intent.getIntExtra(EXTRA_HEIGHT, 1920),
            dpi = intent.getIntExtra(EXTRA_DPI, 320),
            quality = intent.getIntExtra(EXTRA_QUALITY, 1),
            mic = intent.getBooleanExtra(EXTRA_MIC, true) && micAllowed,
        )
        val countdown = intent.getBooleanExtra(EXTRA_COUNTDOWN, true)

        // 1) Passar a primeiro plano ANTES de pedir a MediaProjection (obrigatório no Android 14+).
        try {
            val notification = buildNotification(getString(R.string.notif_preparing))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (params.mic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(NOTIF_ID, notification, type)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground falhou", e)
            fail(getString(R.string.err_foreground))
            return
        }

        // 2) Obter a MediaProjection com o consentimento que o utilizador acabou de dar.
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = if (data != null) {
            try {
                mpm.getMediaProjection(resultCode, data)
            } catch (e: Exception) {
                Log.e(TAG, "getMediaProjection falhou", e)
                null
            }
        } else null

        if (proj == null) {
            fail(getString(R.string.err_projection))
            return
        }
        // Android 14+: o callback tem de ser registado antes de criar o VirtualDisplay.
        proj.registerCallback(projectionCallback, handler)
        projection = proj

        RecorderState.update(RecStatus.COUNTDOWN)

        // 3) Contagem decrescente (dá tempo para a app sair do ecrã).
        if (countdown) {
            for (i in 3 downTo 1) {
                handler.postDelayed({
                    updateNotification(getString(R.string.notif_countdown, i))
                }, (3 - i) * 1000L)
            }
            handler.postDelayed({ beginRecording(params) }, 3000L)
        } else {
            handler.postDelayed({ beginRecording(params) }, 600L)
        }
    }

    private fun beginRecording(p: Params) {
        val proj = projection ?: return
        if (stopping) return

        val (w, h) = chooseVideoSize(p.width, p.height, p.quality)
        val bitrate = chooseBitrate(w, h)
        Log.i(TAG, "A gravar ${w}x$h @ ${FPS}fps, ${bitrate / 1000} kbps, mic=${p.mic}")

        try {
            openOutput()

            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder = r

            if (p.mic) r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)

            val pfd = outputPfd
            if (pfd != null) r.setOutputFile(pfd.fileDescriptor)
            else r.setOutputFile(outputFile!!.absolutePath)

            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(w, h)
            r.setVideoFrameRate(FPS)
            r.setVideoEncodingBitRate(bitrate)
            if (p.mic) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioSamplingRate(44_100)
                r.setAudioEncodingBitRate(128_000)
                r.setAudioChannels(1)
            }
            r.setOnErrorListener { _, what, extra ->
                Log.e(TAG, "MediaRecorder erro what=$what extra=$extra")
                handler.post { fail(getString(R.string.err_recorder)) }
            }
            r.prepare()

            virtualDisplay = proj.createVirtualDisplay(
                "GravadorTutoriais",
                w, h, p.dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                r.surface,
                null,
                handler,
            )
            r.start()
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao iniciar a gravação", e)
            fail(getString(R.string.err_start, e.message ?: e.javaClass.simpleName))
            return
        }

        accumulatedMs = 0L
        segmentStart = SystemClock.elapsedRealtime()
        RecorderState.update(RecStatus.RECORDING)
        updateNotification(getString(R.string.notif_recording))
        vibrate()
    }

    // ---------------------------------------------------------------- pausa

    private fun pause() {
        val r = recorder ?: return
        if (RecorderState.status != RecStatus.RECORDING) return
        try {
            r.pause()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "pause falhou", e)
            return
        }
        accumulatedMs += SystemClock.elapsedRealtime() - segmentStart
        RecorderState.update(RecStatus.PAUSED)
        updateNotification(getString(R.string.notif_paused))
    }

    private fun resume() {
        val r = recorder ?: return
        if (RecorderState.status != RecStatus.PAUSED) return
        try {
            r.resume()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "resume falhou", e)
            return
        }
        segmentStart = SystemClock.elapsedRealtime()
        RecorderState.update(RecStatus.RECORDING)
        updateNotification(getString(R.string.notif_recording))
    }

    private fun elapsedMs(): Long =
        accumulatedMs + if (RecorderState.status == RecStatus.RECORDING) {
            SystemClock.elapsedRealtime() - segmentStart
        } else 0L

    // ---------------------------------------------------------------- paragem

    private fun fail(message: String) {
        pendingError = message
        stopRecording()
    }

    private fun stopRecording() {
        if (stopping) return
        stopping = true
        handler.removeCallbacksAndMessages(null)

        var ok = false
        recorder?.let { r ->
            try {
                r.stop()
                ok = true
            } catch (e: RuntimeException) {
                // Acontece se parares antes de haver imagens gravadas.
                Log.w(TAG, "stop sem dados válidos", e)
            }
            try { r.reset() } catch (ignored: Exception) {}
            r.release()
        }
        recorder = null

        virtualDisplay?.release()
        virtualDisplay = null

        projection?.let {
            it.unregisterCallback(projectionCallback)
            it.stop()
        }
        projection = null

        val error = pendingError
        finalizeOutput(ok, error)

        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------------------------------------------------------------- ficheiro

    private fun openOutput() {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "Tutorial_$stamp.mp4"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$OUTPUT_FOLDER")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = contentResolver.insert(collection, values)
                ?: throw IOException("Não foi possível criar o ficheiro de vídeo")
            outputUri = uri
            outputPfd = contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("Não foi possível abrir o ficheiro de vídeo")
        } else {
            @Suppress("DEPRECATION")
            val movies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            val dir = File(movies, OUTPUT_FOLDER)
            if (!dir.exists() && !dir.mkdirs()) throw IOException("Não foi possível criar $dir")
            outputFile = File(dir, name)
        }
    }

    private fun finalizeOutput(ok: Boolean, error: String?) {
        try { outputPfd?.close() } catch (ignored: IOException) {}
        outputPfd = null

        val uri = outputUri
        val file = outputFile
        outputUri = null
        outputFile = null

        val appContext = applicationContext
        val mainHandler = Handler(Looper.getMainLooper())

        when {
            uri != null && ok -> {
                val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(uri, values, null, null)
                onSaved(appContext, uri)
            }
            uri != null -> {
                contentResolver.delete(uri, null, null)
                onFinished(appContext, error ?: getString(R.string.err_empty))
            }
            file != null && ok && file.length() > 0 -> {
                MediaScannerConnection.scanFile(
                    appContext, arrayOf(file.absolutePath), arrayOf("video/mp4"),
                ) { _, scannedUri ->
                    mainHandler.post {
                        if (scannedUri != null) onSaved(appContext, scannedUri)
                        else onFinished(appContext, null)
                    }
                }
            }
            file != null -> {
                file.delete()
                onFinished(appContext, error ?: getString(R.string.err_empty))
            }
            else -> onFinished(appContext, error) // parou durante a contagem ou falhou antes de gravar
        }
    }

    private fun onSaved(context: Context, uri: Uri) {
        RecorderState.update(RecStatus.IDLE, lastVideo = uri)
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(
            context, 10, view,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(context, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setContentTitle(context.getString(R.string.notif_saved_title))
            .setContentText(context.getString(R.string.notif_saved_text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIF_DONE_ID, n)
    }

    private fun onFinished(context: Context, error: String?) {
        RecorderState.update(RecStatus.IDLE, error = error)
        if (error != null) Toast.makeText(context, error, Toast.LENGTH_LONG).show()
    }

    // ---------------------------------------------------------------- vídeo

    /** Primeiro codificador H.264 do aparelho (é o que o MediaRecorder usa por omissão). */
    private fun avcCapabilities(): MediaCodecInfo.VideoCapabilities? =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .asSequence()
            .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals("video/avc", true) } }
            .mapNotNull { runCatching { it.getCapabilitiesForType("video/avc").videoCapabilities }.getOrNull() }
            .firstOrNull()

    /**
     * Calcula a resolução do vídeo mantendo a proporção do ecrã e garantindo
     * que o codificador do telemóvel a suporta (muitos não aceitam a resolução nativa).
     */
    private fun chooseVideoSize(screenW: Int, screenH: Int, quality: Int): Pair<Int, Int> {
        val shortSide = min(screenW, screenH).coerceAtLeast(1)
        val target = when (quality) {
            0 -> 720
            1 -> 1080
            else -> shortSide
        }
        var scale = min(1.0, target.toDouble() / shortSide)
        val caps = avcCapabilities()
        val alignW = max(2, caps?.widthAlignment ?: 2)
        val alignH = max(2, caps?.heightAlignment ?: 2)

        fun align(v: Double, a: Int) = max(a, (v.toInt() / a) * a)

        repeat(40) {
            val w = align(screenW * scale, alignW)
            val h = align(screenH * scale, alignH)
            if (caps == null || caps.isSizeSupported(w, h)) return w to h
            scale *= 0.9
        }
        return align(screenW * scale, alignW) to align(screenH * scale, alignH)
    }

    private fun chooseBitrate(w: Int, h: Int): Int {
        // ~0,1 bit por pixel: texto nítido sem ficheiros enormes.
        var bitrate = (w.toLong() * h * FPS / 10).toInt().coerceIn(2_000_000, 16_000_000)
        avcCapabilities()?.bitrateRange?.let { bitrate = bitrate.coerceIn(it.lower, it.upper) }
        return bitrate
    }

    // ---------------------------------------------------------------- notificações

    private fun createChannels() {
        val recording = NotificationChannel(
            CHANNEL_RECORDING, getString(R.string.channel_recording), NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        val done = NotificationChannel(
            CHANNEL_DONE, getString(R.string.channel_done), NotificationManager.IMPORTANCE_DEFAULT,
        )
        notificationManager.createNotificationChannel(recording)
        notificationManager.createNotificationChannel(done)
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this, requestCode,
            Intent(this, RecorderService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun action(icon: Int, title: Int, action: String, requestCode: Int) =
        Notification.Action.Builder(
            Icon.createWithResource(this, icon), getString(title), servicePendingIntent(action, requestCode),
        ).build()

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val status = RecorderState.status
        val b = Notification.Builder(this, CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)

        if (status == RecStatus.RECORDING) {
            b.setUsesChronometer(true)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis() - elapsedMs())
        } else {
            b.setShowWhen(false)
        }

        when (status) {
            RecStatus.RECORDING -> b.addAction(action(R.drawable.ic_pause, R.string.action_pause, ACTION_PAUSE, 1))
            RecStatus.PAUSED -> b.addAction(action(R.drawable.ic_play, R.string.action_resume, ACTION_RESUME, 2))
            else -> Unit
        }
        b.addAction(action(R.drawable.ic_stop, R.string.action_stop, ACTION_STOP, 3))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return b.build()
    }

    private fun updateNotification(text: String) {
        notificationManager.notify(NOTIF_ID, buildNotification(text))
    }

    private fun vibrate() {
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                getSystemService(Vibrator::class.java)
            }
            vibrator?.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (ignored: Exception) {
        }
    }
}
