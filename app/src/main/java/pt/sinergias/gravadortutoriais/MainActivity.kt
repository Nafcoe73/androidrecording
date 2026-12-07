package pt.sinergias.gravadortutoriais

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

@Suppress("UseSwitchCompatOrMaterialCode")
class MainActivity : Activity() {

    companion object {
        private const val REQ_PERMISSIONS = 100
        private const val REQ_CAPTURE = 101

        private const val KEY_QUALITY = "quality"
        private const val KEY_MIC = "mic"
        private const val KEY_COUNTDOWN = "countdown"
        private const val KEY_LAST_VIDEO = "last_video"
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var statusText: TextView
    private lateinit var qualitySpinner: Spinner
    private lateinit var micSwitch: Switch
    private lateinit var countdownSwitch: Switch
    private lateinit var recordButton: Button
    private lateinit var pauseButton: Button
    private lateinit var openLastButton: Button

    /** Depois de o serviço arrancar, a app sai do ecrã para não aparecer no tutorial. */
    private var moveToBackWhenStarted = false

    private val stateListener: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("definicoes", MODE_PRIVATE)

        statusText = findViewById(R.id.status)
        qualitySpinner = findViewById(R.id.quality)
        micSwitch = findViewById(R.id.mic)
        countdownSwitch = findViewById(R.id.countdown)
        recordButton = findViewById(R.id.btn_record)
        pauseButton = findViewById(R.id.btn_pause)
        openLastButton = findViewById(R.id.btn_open_last)

        qualitySpinner.adapter = ArrayAdapter.createFromResource(
            this, R.array.quality_options, android.R.layout.simple_spinner_dropdown_item,
        )
        qualitySpinner.setSelection(prefs.getInt(KEY_QUALITY, 1))
        micSwitch.isChecked = prefs.getBoolean(KEY_MIC, true)
        countdownSwitch.isChecked = prefs.getBoolean(KEY_COUNTDOWN, true)

        recordButton.setOnClickListener {
            if (RecorderState.status == RecStatus.IDLE) startFlow()
            else sendToService(RecorderService.ACTION_STOP)
        }
        pauseButton.setOnClickListener {
            sendToService(
                if (RecorderState.status == RecStatus.PAUSED) RecorderService.ACTION_RESUME
                else RecorderService.ACTION_PAUSE,
            )
        }
        openLastButton.setOnClickListener { openLastVideo() }
        findViewById<Button>(R.id.btn_show_touches).setOnClickListener { openShowTouchesSettings() }
    }

    override fun onStart() {
        super.onStart()
        RecorderState.addListener(stateListener)
        render()
    }

    override fun onStop() {
        RecorderState.removeListener(stateListener)
        saveSettings()
        super.onStop()
    }

    // ---------------------------------------------------------------- fluxo de gravação

    private fun startFlow() {
        saveSettings()
        val needed = mutableListOf<String>()
        if (micSwitch.isChecked && !granted(Manifest.permission.RECORD_AUDIO)) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !granted(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            !granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ) {
            needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }

        if (needed.isEmpty()) askScreenCapture()
        else requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            !granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ) {
            toast(R.string.err_storage_permission)
            return
        }
        if (micSwitch.isChecked && !granted(Manifest.permission.RECORD_AUDIO)) {
            micSwitch.isChecked = false
            toast(R.string.warn_no_mic)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !granted(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            toast(R.string.warn_no_notifications)
        }
        askScreenCapture()
    }

    private fun askScreenCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            toast(R.string.capture_cancelled)
            return
        }

        val (width, height) = screenSize()
        val intent = Intent(this, RecorderService::class.java).apply {
            action = RecorderService.ACTION_START
            putExtra(RecorderService.EXTRA_RESULT_CODE, resultCode)
            putExtra(RecorderService.EXTRA_DATA, data)
            putExtra(RecorderService.EXTRA_WIDTH, width)
            putExtra(RecorderService.EXTRA_HEIGHT, height)
            putExtra(RecorderService.EXTRA_DPI, resources.displayMetrics.densityDpi)
            putExtra(RecorderService.EXTRA_QUALITY, qualitySpinner.selectedItemPosition)
            putExtra(RecorderService.EXTRA_MIC, micSwitch.isChecked)
            putExtra(RecorderService.EXTRA_COUNTDOWN, countdownSwitch.isChecked)
        }
        moveToBackWhenStarted = true
        startForegroundService(intent)
    }

    private fun sendToService(action: String) {
        startService(Intent(this, RecorderService::class.java).setAction(action))
    }

    // ---------------------------------------------------------------- interface

    private fun render() {
        val status = RecorderState.status
        val base = when (status) {
            RecStatus.IDLE -> getString(R.string.status_idle)
            RecStatus.COUNTDOWN -> getString(R.string.status_countdown)
            RecStatus.RECORDING -> getString(R.string.status_recording)
            RecStatus.PAUSED -> getString(R.string.status_paused)
        }
        val error = RecorderState.lastError
        statusText.text = if (status == RecStatus.IDLE && error != null) "$base\n⚠ $error" else base

        val idle = status == RecStatus.IDLE
        recordButton.setText(if (idle) R.string.btn_start else R.string.btn_stop)
        pauseButton.visibility =
            if (status == RecStatus.RECORDING || status == RecStatus.PAUSED) View.VISIBLE else View.GONE
        pauseButton.setText(if (status == RecStatus.PAUSED) R.string.action_resume else R.string.action_pause)
        qualitySpinner.isEnabled = idle
        micSwitch.isEnabled = idle
        countdownSwitch.isEnabled = idle

        RecorderState.lastVideo?.let { prefs.edit().putString(KEY_LAST_VIDEO, it.toString()).apply() }
        openLastButton.isEnabled = lastVideoUri() != null

        if (moveToBackWhenStarted && !idle) {
            moveToBackWhenStarted = false
            moveTaskToBack(true)
        } else if (moveToBackWhenStarted && idle && error != null) {
            moveToBackWhenStarted = false
        }
    }

    private fun lastVideoUri(): Uri? =
        RecorderState.lastVideo ?: prefs.getString(KEY_LAST_VIDEO, null)?.let(Uri::parse)

    private fun openLastVideo() {
        val uri = lastVideoUri() ?: return
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast(R.string.err_no_player)
        } catch (e: SecurityException) {
            toast(R.string.err_video_gone)
        }
    }

    /** «Mostrar toques» só se ativa à mão, nas Opções de programador. */
    private fun openShowTouchesSettings() {
        val devEnabled = Settings.Global.getInt(
            contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0,
        ) == 1
        if (!devEnabled) {
            AlertDialog.Builder(this)
                .setTitle(R.string.dev_title)
                .setMessage(R.string.dev_enable_first)
                .setPositiveButton(R.string.open_about_phone) { _, _ ->
                    safeStart(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dev_title)
            .setMessage(R.string.dev_show_touches)
            .setPositiveButton(R.string.open_dev_options) { _, _ ->
                safeStart(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- utilitários

    private fun screenSize(): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }

    private fun saveSettings() {
        prefs.edit()
            .putInt(KEY_QUALITY, qualitySpinner.selectedItemPosition)
            .putBoolean(KEY_MIC, micSwitch.isChecked)
            .putBoolean(KEY_COUNTDOWN, countdownSwitch.isChecked)
            .apply()
    }

    private fun granted(permission: String) =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun safeStart(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun toast(resId: Int) = Toast.makeText(this, resId, Toast.LENGTH_LONG).show()
}
