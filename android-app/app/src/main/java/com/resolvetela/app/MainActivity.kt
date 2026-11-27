package com.resolvetela.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton

class MainActivity : AppCompatActivity() {

    private lateinit var etServerUrl: EditText
    private lateinit var btnSaveUrl: MaterialButton
    private lateinit var btnAuthServer: MaterialButton
    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnOverlayPerm: MaterialButton
    private lateinit var btnStartOverlay: MaterialButton
    private lateinit var btnStopOverlay: MaterialButton
    private lateinit var tvServiceStatus: TextView

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            updatePermissionStatus()
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            launchScreenCapturePrompt()
        }

    private val screenCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val url = saveNormalizedUrl()
                val serviceIntent = Intent(this, OverlayService::class.java).apply {
                    putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(OverlayService.EXTRA_RESULT_DATA, result.data)
                    putExtra(OverlayService.EXTRA_SERVER_URL, url)
                }
                ContextCompat.startForegroundService(this, serviceIntent)
                tvServiceStatus.text = "Botão flutuante ativo. Você já pode abrir outro app!"
                moveTaskToBack(true)
            } else {
                tvServiceStatus.text = "Permissão de captura de tela cancelada."
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etServerUrl = findViewById(R.id.etServerUrl)
        btnSaveUrl = findViewById(R.id.btnSaveUrl)
        btnAuthServer = findViewById(R.id.btnAuthServer)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        btnOverlayPerm = findViewById(R.id.btnOverlayPerm)
        btnStartOverlay = findViewById(R.id.btnStartOverlay)
        btnStopOverlay = findViewById(R.id.btnStopOverlay)
        tvServiceStatus = findViewById(R.id.tvServiceStatus)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawSavedUrl = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
        val savedUrl = if (rawSavedUrl.contains("ais-dev-rc5sf7455kgxjicusmxscu")) {
            prefs.edit().putString(KEY_SERVER_URL, DEFAULT_SERVER_URL).apply()
            DEFAULT_SERVER_URL
        } else {
            rawSavedUrl
        }
        etServerUrl.setText(savedUrl)

        btnSaveUrl.setOnClickListener {
            val saved = saveNormalizedUrl()
            Toast.makeText(this, "URL salva: $saved", Toast.LENGTH_SHORT).show()
        }

        btnAuthServer.setOnClickListener {
            val url = saveNormalizedUrl()
            val intent = Intent(this, AuthWebViewActivity::class.java).apply {
                putExtra(AuthWebViewActivity.EXTRA_SERVER_URL, url)
            }
            startActivity(intent)
        }

        btnOverlayPerm.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                overlayPermissionLauncher.launch(intent)
            } else {
                Toast.makeText(this, R.string.overlay_granted, Toast.LENGTH_SHORT).show()
            }
        }

        btnStartOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(
                    this,
                    "Primeiro conceda a permissão de sobreposição.",
                    Toast.LENGTH_SHORT
                ).show()
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                overlayPermissionLauncher.launch(intent)
                return@setOnClickListener
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                launchScreenCapturePrompt()
            }
        }

        btnStopOverlay.setOnClickListener {
            stopService(Intent(this, OverlayService::class.java))
            tvServiceStatus.text = "Botão flutuante encerrado."
        }

        updatePermissionStatus()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatus()
    }

    private fun updatePermissionStatus() {
        if (Settings.canDrawOverlays(this)) {
            tvOverlayStatus.setText(R.string.overlay_granted)
            tvOverlayStatus.setTextColor(0xFF10B981.toInt())
        } else {
            tvOverlayStatus.setText(R.string.overlay_missing)
            tvOverlayStatus.setTextColor(0xFFF59E0B.toInt())
        }
    }

    private fun saveNormalizedUrl(): String {
        var raw = etServerUrl.text.toString().trim().trimEnd('/')
        if (raw.isEmpty()) {
            raw = DEFAULT_SERVER_URL
        } else if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
            raw = "https://$raw"
        }

        val parsed = Uri.parse(raw)
        val scheme = parsed.scheme ?: "https"
        val authority = parsed.authority
        val normalized = if (!authority.isNullOrBlank()) {
            "$scheme://$authority"
        } else {
            raw
        }

        if (authority?.contains("aistudio.google.com", ignoreCase = true) == true) {
            Toast.makeText(
                this,
                "Use a URL do app (.run.app), não a URL do editor aistudio.google.com.",
                Toast.LENGTH_LONG
            ).show()
        }

        etServerUrl.setText(normalized)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVER_URL, normalized)
            .apply()
        return normalized
    }

    private fun launchScreenCapturePrompt() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
    }

    companion object {
        const val PREFS_NAME = "resolvetela_prefs"
        const val KEY_SERVER_URL = "server_url"
        const val DEFAULT_SERVER_URL =
            "https://ais-pre-rc5sf7455kgxjicusmxscu-633213728944.us-east1.run.app"
    }
}
