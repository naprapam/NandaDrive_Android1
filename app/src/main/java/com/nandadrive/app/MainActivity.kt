package com.nandadrive.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.MediaStore
import android.content.ContentValues
import android.util.Base64
import java.io.File
import android.view.View
import android.webkit.*
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import java.text.DateFormat
import java.util.Date

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val results = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        filePathCallback?.onReceiveValue(results)
        filePathCallback = null
    }

    private val folderBackupPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(uri, takeFlags)
            } catch (_: SecurityException) {
            }
            BackupPrefs.addFolderUri(this, uri)
            Toast.makeText(this, "Folder backup ditambahkan", Toast.LENGTH_SHORT).show()
            if (BackupPrefs.isBackupEnabled(this)) {
                AutoBackupWorker.schedule(this)
            }
        }
    }

    private val storagePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        if (BackupPrefs.isBackupEnabled(this)) AutoBackupWorker.schedule(this) // pastikan pemantau file baru aktif

        webView = findViewById(R.id.webView)
        progressBar = findViewById(R.id.progressBar)

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = userAgentString.replace("; wv", "")
        }

        webView.addJavascriptInterface(AndroidBridge(), "NandaAndroid")

        // Injeksi ke SEMUA frame (termasuk iframe sandbox *.googleusercontent.com milik Apps Script)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                buildAllFramesTokenSyncScript(),
                setOf("*")
            )
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (isInternalWebAppUrl(url)) return false
                openExternalUrl(url)
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(buildAllFramesTokenSyncScript(), null)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                progressBar.progress = newProgress
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (e: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val tempWebView = WebView(this@MainActivity)
                tempWebView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                        val target = req?.url?.toString()
                        if (!target.isNullOrBlank()) openExternalUrl(target)
                        return true
                    }
                }
                transport.webView = tempWebView
                resultMsg.sendToTarget()
                return true
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                Toast.makeText(this, "Memproses unduhan…", Toast.LENGTH_SHORT).show()
                return@setDownloadListener
            }
            try {
                val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mimeType)
                    addRequestHeader("User-Agent", userAgent)
                    setDescription("Mengunduh file dari Nanda Drive")
                    setTitle(fileName)
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                }
                val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                dm.enqueue(request)
                Toast.makeText(this, "Unduhan dimulai", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                openExternalUrl(url)
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    showNativeQuickMenu()
                }
            }
        })

        webView.loadUrl(BackupPrefs.getWebUrl(this))
    }

    private fun cleanToken(raw: String?): String {
        var t = raw?.trim().orEmpty()
        val dq = '"'
        val sq = '\''
        while (t.length >= 2 && ((t.first() == dq && t.last() == dq) || (t.first() == sq && t.last() == sq))) {
            t = t.substring(1, t.length - 1).trim()
        }
        return if (t == "null" || t == "undefined") "" else t
    }

    private fun buildAllFramesTokenSyncScript(): String = """
        (function() {
          if (window.__ndAllFrameSyncInstalled) return;
          window.__ndAllFrameSyncInstalled = true;

          function clean(v) {
            if (!v) return '';
            v = String(v).trim();
            while (v.length >= 2 && ((v[0] === '"' && v[v.length - 1] === '"') || (v[0] === "'" && v[v.length - 1] === "'"))) {
              v = v.slice(1, -1).trim();
            }
            if (v === 'null' || v === 'undefined') return '';
            return v;
          }

          function sendToken(raw) {
            var t = clean(raw);
            if (!t) return;
            window.__ND_CAPTURED_TOKEN = t;
            try {
              if (window.NandaAndroid && window.NandaAndroid.syncToken) {
                window.NandaAndroid.syncToken(t);
              }
            } catch (e) {}
          }

          function scanStorage() {
            try {
              var keys = ['nd_token', 'cp_token', 'token', 'session_token', 'auth_token'];
              for (var i = 0; i < keys.length; i++) {
                var v1 = window.sessionStorage && window.sessionStorage.getItem(keys[i]);
                if (clean(v1)) { sendToken(v1); return; }
                var v2 = window.localStorage && window.localStorage.getItem(keys[i]);
                if (clean(v2)) { sendToken(v2); return; }
              }
              if (typeof STATE !== 'undefined' && STATE && STATE.token) {
                sendToken(STATE.token);
              }
            } catch (e) {}
          }

          try {
            var origSetItem = Storage.prototype.setItem;
            Storage.prototype.setItem = function(k, v) {
              origSetItem.apply(this, arguments);
              if (k === 'nd_token' || k === 'cp_token' || k === 'token' || k === 'session_token' || k === 'auth_token') {
                sendToken(v);
              }
            };
            var origRemoveItem = Storage.prototype.removeItem;
            Storage.prototype.removeItem = function(k) {
              origRemoveItem.apply(this, arguments);
              if (k === 'nd_token' || k === 'cp_token') {
                try {
                  if (window.NandaAndroid && window.NandaAndroid.clearToken) {
                    window.NandaAndroid.clearToken();
                  }
                } catch (e) {}
              }
            };
          } catch (e) {}

          try {
            var origFetch = window.fetch;
            if (origFetch) {
              window.fetch = function(input, init) {
                try {
                  if (init && init.body && typeof init.body === 'string') {
                    var reqObj = JSON.parse(init.body);
                    if (reqObj && reqObj.token && reqObj.method !== 'login') {
                      sendToken(reqObj.token);
                    }
                  }
                } catch (e) {}
                return origFetch.apply(this, arguments).then(function(resp) {
                  try {
                    resp.clone().json().then(function(data) {
                      if (data && data.result && data.result.token) {
                        sendToken(data.result.token);
                      }
                    }).catch(function() {});
                  } catch (e) {}
                  return resp;
                });
              };
            }
          } catch (e) {}

          // Hook google.script.run.* calls (argumen pertama adalah token sesi)
          function hookGasRun() {
            try {
              if (!window.google || !window.google.script || !window.google.script.run) return false;
              var runner = window.google.script.run;
              if (runner.__ndWrapped) return true;
              var proxy = new Proxy(runner, {
                get: function(target, prop) {
                  var val = target[prop];
                  if (prop === '__ndWrapped') return true;
                  if (typeof val !== 'function') return val;
                  if (prop === 'withSuccessHandler' || prop === 'withFailureHandler' || prop === 'withUserObject') {
                    return function() {
                      var next = val.apply(target, arguments);
                      return new Proxy(next, this);
                    }.bind(this);
                  }
                  return function() {
                    if (arguments.length > 0 && typeof arguments[0] === 'string' && prop !== 'login' && prop !== 'register' && prop !== 'getPublicFolder') {
                      sendToken(arguments[0]);
                    }
                    return val.apply(target, arguments);
                  };
                }
              });
              window.google.script.run = proxy;
              return true;
            } catch (e) {
              return false;
            }
          }

          scanStorage();
          hookGasRun();
          setInterval(function() {
            scanStorage();
            hookGasRun();
          }, 1500);
        })();
    """.trimIndent()

    private fun isInternalWebAppUrl(url: String): Boolean {
        val u = url.lowercase()
        val configured = BackupPrefs.getWebUrl(this).lowercase()
        return u.startsWith("https://script.google.com/") ||
            u.startsWith("https://script.googleusercontent.com/") ||
            u.startsWith("https://accounts.google.com/") ||
            (configured.isNotBlank() && u.startsWith(configured))
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, "Tidak ada aplikasi untuk membuka tautan", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showNativeQuickMenu() {
        val enabled = BackupPrefs.isBackupEnabled(this)
        val folderCount = BackupPrefs.getFolderUris(this).size
        val token = BackupPrefs.getSessionToken(this)
        val options = arrayOf(
            if (enabled) "Matikan Backup Otomatis (Aktif • $folderCount folder)" else "Aktifkan Backup Otomatis ($folderCount folder)",
            "Tambah Folder Backup Perangkat",
            "Jalankan Backup Sekarang",
            "Status Backup Terakhir (${if (token.isNotBlank()) "Login OK" else "Belum Login"})",
            "Hapus Daftar Folder Backup",
            "Izinkan Backup Saat Layar Mati (Optimasi Baterai)",
            "Ubah URL Web App",
            "Keluar Aplikasi"
        )
        AlertDialog.Builder(this)
            .setTitle("Nanda Drive — Pengaturan Perangkat")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val next = !enabled
                        BackupPrefs.setBackupEnabled(this, next)
                        if (next) AutoBackupWorker.schedule(this) else AutoBackupWorker.cancel(this)
                        Toast.makeText(this, if (next) "Backup otomatis aktif" else "Backup otomatis dimatikan", Toast.LENGTH_SHORT).show()
                    }
                    1 -> folderBackupPickerLauncher.launch(null)
                    2 -> {
                        AutoBackupWorker.runNow(this)
                        Toast.makeText(this, "Memulai backup di latar belakang…", Toast.LENGTH_SHORT).show()
                    }
                    3 -> showLastBackupStatusDialog()
                    4 -> {
                        BackupPrefs.clearAllFolders(this)
                        Toast.makeText(this, "Daftar folder backup dikosongkan", Toast.LENGTH_SHORT).show()
                    }
                    5 -> requestIgnoreBatteryOptimizations()
                    6 -> promptChangeUrl()
                    7 -> finish()
                }
            }
            .show()
    }

    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Sudah diizinkan berjalan di latar belakang", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun showLastBackupStatusDialog() {
        val lastTime = BackupPrefs.getLastTime(this).let {
            if (it <= 0L) "-" else DateFormat.getDateTimeInstance().format(Date(it))
        }
        val status = BackupPrefs.getLastStatus(this)
        val token = BackupPrefs.getSessionToken(this)
        val tokenPreview = when {
            BackupPrefs.getDeviceToken(this).isNotBlank() -> "Token perangkat backup aktif (berlaku ±90 hari)"
            token.isNotBlank() -> "Hanya token sesi web (berlaku 12 jam) — menunggu penukaran token perangkat"
            else -> "Belum tersimpan (login dulu di halaman utama)"
        }
        val folders = BackupPrefs.getFolderUris(this)

        val msg = buildString {
            appendLine("Token Login: $tokenPreview")
            appendLine("Jumlah Folder Terpilih: ${folders.size}")
            appendLine("Waktu Terakhir: $lastTime")
            appendLine()
            appendLine("Hasil / Catatan:")
            appendLine(status)
        }
        AlertDialog.Builder(this)
            .setTitle("Status Backup Terakhir")
            .setMessage(msg)
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun promptChangeUrl() {
        val input = android.widget.EditText(this).apply {
            setText(BackupPrefs.getWebUrl(this@MainActivity))
        }
        AlertDialog.Builder(this)
            .setTitle("URL Web App (/exec)")
            .setView(input)
            .setPositiveButton("Simpan & Muat") { _, _ ->
                val url = input.text.toString().trim()
                if (url.startsWith("https://")) {
                    BackupPrefs.setWebUrl(this, url)
                    webView.loadUrl(url)
                } else {
                    Toast.makeText(this, "URL harus diawali https://", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    @Volatile private var exchanging = false

    /**
     * Token sesi web hanya berlaku 12 jam, sedangkan backup berjalan di latar belakang tiap jam.
     * Karena itu begitu login, token sesi ditukar dengan token perangkat (±90 hari, hanya untuk backup).
     */
    private fun exchangeDeviceToken(sessionToken: String) {
        if (exchanging) return
        if (BackupPrefs.getDeviceToken(this).isNotBlank() &&
            BackupPrefs.getDeviceTokenSource(this) == sessionToken) return
        val webUrl = BackupPrefs.getWebUrl(this)
        if (webUrl.isBlank() || webUrl.contains("GANTI_DENGAN")) return
        exchanging = true
        Thread {
            try {
                val res = MasterApi.call(webUrl, sessionToken, "issueDeviceToken", JSONArray())
                val dev = res.optJSONObject("result")?.optString("token").orEmpty()
                if (dev.isNotBlank()) {
                    BackupPrefs.saveDeviceToken(this, dev, sessionToken)
                }
            } catch (e: Exception) {
                // Jika Master belum diperbarui, backup tetap memakai token sesi; alasan disimpan untuk ditampilkan.
                BackupPrefs.saveLastStatus(this, "Penukaran token perangkat gagal: ${e.message}")
            } finally {
                exchanging = false
            }
        }.start()
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun openNativeBackupMenu() {
            runOnUiThread { showNativeQuickMenu() }
        }

        @JavascriptInterface
        fun pickBackupFolder() {
            runOnUiThread { folderBackupPickerLauncher.launch(null) }
        }

        @JavascriptInterface
        fun getBackupFoldersJson(): String {
            return BackupPrefs.getFolderSummaryJson(this@MainActivity)
        }

        @JavascriptInterface
        fun syncToken(token: String) {
            val clean = cleanToken(token)
            if (clean.isNotEmpty()) {
                BackupPrefs.saveSessionToken(this@MainActivity, clean)
                exchangeDeviceToken(clean)
            }
        }

        /** Simpan file hasil download dari halaman web (base64) ke folder Download. */
        @JavascriptInterface
        fun saveFile(name: String, mime: String, b64: String): Boolean {
            return try {
                val safeName = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").ifBlank { "file" }
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val type = mime.ifBlank { "application/octet-stream" }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.MIME_TYPE, type)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("Gagal membuat file")
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                } else {
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    dir.mkdirs()
                    File(dir, safeName).writeBytes(bytes)
                }
                runOnUiThread { Toast.makeText(this@MainActivity, "Tersimpan di Download: $safeName", Toast.LENGTH_LONG).show() }
                true
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this@MainActivity, "Gagal menyimpan: ${e.message}", Toast.LENGTH_LONG).show() }
                false
            }
        }

        @JavascriptInterface
        fun clearToken() {
            BackupPrefs.clearSessionToken(this@MainActivity)
        }
    }
}
