package com.henen.dict

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.inputmethod.EditorInfo
import android.webkit.WebView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import com.henen.dict.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val supportedExtensions = setOf("mdx", "mdd", "dsl", "ifo", "bgl", "epwing", "eb")
    private var dictionaryFiles: List<DocumentFile> = emptyList()

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let {
            contentResolver.takePersistableUriPermission(
                it,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            scanDictionaryFolder(it)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWebView(binding.webViewResult)
        requestStoragePermissionIfNeeded()

        binding.btnPickFolder.setOnClickListener {
            folderPicker.launch(null)
        }

        binding.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch(binding.etSearch.text?.toString().orEmpty().trim())
                true
            } else {
                false
            }
        }
    }

    private fun setupWebView(webView: WebView) {
        webView.settings.javaScriptEnabled = true
        webView.settings.allowFileAccess = true
        renderHtml(
            "<h3>HenenDict Ready</h3><p>Tap <b>Folder</b> to select your dictionaries directory.</p>"
        )
    }

    private fun requestStoragePermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                // Fallback to SAF folder picker without crashing
            }
        }
    }

    private fun scanDictionaryFolder(treeUri: Uri) {
        val root = DocumentFile.fromTreeUri(this, treeUri) ?: return
        val found = mutableListOf<DocumentFile>()

        fun walk(dir: DocumentFile) {
            for (child in dir.listFiles()) {
                if (child.isDirectory) {
                    walk(child)
                } else if (child.isFile) {
                    val ext = child.name?.substringAfterLast('.', "")?.lowercase().orEmpty()
                    if (ext in supportedExtensions) {
                        found.add(child)
                    }
                }
            }
        }

        walk(root)
        dictionaryFiles = found
        binding.tvStatus.text = "Found ${found.size} dictionary files"
        renderHtml(
            "<p>Loaded <b>${found.size}</b> dictionary files. Type a word and press Search.</p>"
        )
    }

    private fun performSearch(query: String) {
        if (query.isEmpty()) return
        val matches = dictionaryFiles.filter {
            it.name?.contains(query, ignoreCase = true) == true
        }
        val listHtml = if (matches.isEmpty()) {
            "<p>No matching dictionary files found for <b>$query</b>.</p>"
        } else {
            matches.joinToString("") { file ->
                "<div style='margin-bottom:10px;padding:8px;border-bottom:1px solid #ddd;'>" +
                    "<b>${file.name ?: "Unknown"}</b><br/>" +
                    "<small>Format: ${file.name?.substringAfterLast('.', "").orEmpty().uppercase()}</small>" +
                    "</div>"
            }
        }
        renderHtml("<h4>Results for: $query</h4>$listHtml")
    }

    private fun renderHtml(bodyHtml: String) {
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <style>
                    body { font-family: sans-serif; padding: 8px; line-height: 1.5; color: #222; }
                </style>
            </head>
            <body>$bodyHtml</body>
            </html>
        """.trimIndent()
        binding.webViewResult.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }
}
