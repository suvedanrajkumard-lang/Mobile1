package com.suvtech.tkdhost

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintManager
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File

class HostActivity : AppCompatActivity() {

    private lateinit var topBar: LinearLayout
    private lateinit var tvHostIp: TextView
    private lateinit var btnTabControl: Button
    private lateinit var btnTabTv: Button
    private lateinit var btnTabRef: Button
    private lateinit var btnCopyIp: Button
    private lateinit var webView: WebView

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeTab = "control"
    private var printWebView: WebView? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback
        filePathCallback = null
        if (cb == null) return@registerForActivityResult
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val uris = mutableListOf<Uri>()
            val clip = data?.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { uris.add(it) }
                }
            } else {
                data?.data?.let { uris.add(it) }
            }
            cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        } else {
            cb.onReceiveValue(null)
        }
    }

    private val statusTicker = object : Runnable {
        override fun run() {
            val ip = NetUtils.getLanIp()
            tvHostIp.text = "● HOST $ip:${HostServerService.PORT}"
            mainHandler.postDelayed(this, 2500L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_host)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        val svcIntent = Intent(this, HostServerService::class.java)
        ContextCompat.startForegroundService(this, svcIntent)

        topBar = findViewById(R.id.hostTopBar)
        tvHostIp = findViewById(R.id.tvHostIp)
        btnTabControl = findViewById(R.id.btnTabControl)
        btnTabTv = findViewById(R.id.btnTabTv)
        btnTabRef = findViewById(R.id.btnTabRef)
        btnCopyIp = findViewById(R.id.btnCopyIp)
        webView = findViewById(R.id.hostWebView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(false)
        }
        webView.addJavascriptInterface(HostBridge(), "HostBridge")
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    val accepts = params?.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()
                    type = when {
                        accepts.any { it.contains("audio") } -> "audio/*"
                        accepts.any { it.contains("image") } -> "image/*"
                        else -> "*/*"
                    }
                }
                try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Select File"))
                } catch (_: Exception) {
                    filePathCallback = null
                    return false
                }
                return true
            }
        }

        btnTabControl.setOnClickListener { loadTab("control") }
        btnTabTv.setOnClickListener { loadTab("tv") }
        btnTabRef.setOnClickListener { loadTab("referee") }
        btnCopyIp.setOnClickListener {
            val ip = NetUtils.getLanIp()
            val url = "http://$ip:${HostServerService.PORT}/referee?auto=1"
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("SUV Tech Referee URL", url))
            Toast.makeText(this, "Copied Referee URL:\n$url\nTV URL: http://$ip:${HostServerService.PORT}/tv", Toast.LENGTH_LONG).show()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (activeTab != "control") {
                    loadTab("control")
                } else {
                    AlertDialog.Builder(this@HostActivity)
                        .setTitle("SUV Tech Solutions Host")
                        .setMessage("Keep Host Server running in background, or Stop Server & Exit?")
                        .setPositiveButton("Minimize (Keep Running)") { _, _ -> moveTaskToBack(true) }
                        .setNegativeButton("Stop & Exit") { _, _ ->
                            stopService(Intent(this@HostActivity, HostServerService::class.java))
                            finish()
                        }
                        .setNeutralButton("Cancel", null)
                        .show()
                }
            }
        })

        // Wait briefly for ForegroundService socket bind, then load local Control Console
        mainHandler.post(statusTicker)
        mainHandler.postDelayed({ loadTab("control") }, 450L)
    }

    private fun loadTab(tab: String) {
        activeTab = tab
        val url = when (tab) {
            "tv" -> "http://127.0.0.1:${HostServerService.PORT}/tv"
            "referee" -> "http://127.0.0.1:${HostServerService.PORT}/referee?auto=1"
            else -> "http://127.0.0.1:${HostServerService.PORT}/control"
        }
        btnTabControl.alpha = if (tab == "control") 1.0f else 0.65f
        btnTabTv.alpha = if (tab == "tv") 1.0f else 0.65f
        btnTabRef.alpha = if (tab == "referee") 1.0f else 0.65f
        webView.loadUrl(url)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(statusTicker)
        super.onDestroy()
    }

    inner class HostBridge {
        @JavascriptInterface
        fun openTvView() {
            runOnUiThread {
                val ip = NetUtils.getLanIp()
                AlertDialog.Builder(this@HostActivity)
                    .setTitle("Broadcast TV Display")
                    .setMessage("Open TV Mode on THIS device, or open on any Smart TV / Laptop / Tablet browser at:\n\nhttp://$ip:${HostServerService.PORT}/tv")
                    .setPositiveButton("Open TV Here") { _, _ -> loadTab("tv") }
                    .setNegativeButton("Copy TV URL") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("SUV Tech TV URL", "http://$ip:${HostServerService.PORT}/tv"))
                        Toast.makeText(this@HostActivity, "Copied: http://$ip:${HostServerService.PORT}/tv", Toast.LENGTH_LONG).show()
                    }
                    .setNeutralButton("Cancel", null)
                    .show()
            }
        }

        @JavascriptInterface
        fun openRefereeView() {
            runOnUiThread { loadTab("referee") }
        }

        @JavascriptInterface
        fun saveCsv(filename: String, csvContent: String) {
            runOnUiThread {
                try {
                    val safe = File(filename).name.ifEmpty { "SUV_Tech_Export.csv" }
                    val exportDir = File(getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir, "exports").apply { mkdirs() }
                    val outFile = File(exportDir, safe)
                    outFile.writeText(csvContent, Charsets.UTF_8)
                    val uri = FileProvider.getUriForFile(this@HostActivity, "${packageName}.fileprovider", outFile)
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/csv"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, safe)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(share, "Save / Share $safe"))
                } catch (e: Exception) {
                    Toast.makeText(this@HostActivity, "Export error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun printHtml(title: String, fullHtml: String) {
            runOnUiThread {
                try {
                    val pw = WebView(this@HostActivity)
                    pw.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
                            val jobName = title.ifBlank { "SUV_Tech_Record" }
                            val adapter = pw.createPrintDocumentAdapter(jobName)
                            pm.print(jobName, adapter, PrintAttributes.Builder().build())
                            printWebView = null
                        }
                    }
                    printWebView = pw
                    pw.loadDataWithBaseURL("http://127.0.0.1:${HostServerService.PORT}/", fullHtml, "text/html", "UTF-8", null)
                } catch (e: Exception) {
                    Toast.makeText(this@HostActivity, "Print error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
