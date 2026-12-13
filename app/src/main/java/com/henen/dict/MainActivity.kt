package com.henen.dict

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale

data class DictEntry(
    val word: String,
    val dictName: String,
    val format: String,
    val definitionHtml: String
)

data class DictSource(
    val uri: Uri,
    val name: String,
    val format: String,
    var enabled: Boolean = true,
    val entries: MutableList<DictEntry> = mutableListOf()
)

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private val prefs by lazy { getSharedPreferences("henendict_prefs", Context.MODE_PRIVATE) }
    private val dictSources = mutableListOf<DictSource>()
    private val allEntries = mutableListOf<DictEntry>()
    private val filteredEntries = mutableListOf<DictEntry>()
    private val historyList = mutableListOf<String>()
    private val favoriteWords = linkedSetOf<String>()

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var fontSizeSp = 16
    private var lineHeightPct = 150
    private var searchAllDicts = true
    private var autoPasteClipboard = false
    private var clickWordLookup = true
    private var darkMode = false

    private lateinit var rootLayout: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var statusText: TextView
    private lateinit var resultsListView: ListView
    private lateinit var definitionWebView: WebView
    private lateinit var resultsAdapter: ArrayAdapter<String>

    private val supportedExtensions = setOf(
        "mdx", "mdd", "dsl", "xdxf", "ifo", "idx", "dict", "dz",
        "bgl", "ebp", "epwing", "txt", "tsv", "csv", "json", "xml", "html", "htm"
    )

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(treeUri, flags)
            } catch (_: SecurityException) {
                try {
                    contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
            }
            prefs.edit().putString("tree_uri", treeUri.toString()).apply()
            indexDictionariesFromUri(treeUri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadPreferences()
        tts = TextToSpeech(this, this)
        buildUi()
        applyTheme()

        val savedUriStr = prefs.getString("tree_uri", null)
        if (!savedUriStr.isNullOrBlank()) {
            indexDictionariesFromUri(Uri.parse(savedUriStr))
        }

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            tts?.language = Locale.US
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val incomingText = when (intent.action) {
            Intent.ACTION_PROCESS_TEXT ->
                intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim()
            Intent.ACTION_SEND ->
                intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            else -> null
        }
        if (!incomingText.isNullOrBlank()) {
            val cleanWord = incomingText.lineSequence().firstOrNull()?.trim().orEmpty()
            searchInput.setText(cleanWord)
            performSearch(cleanWord)
        } else if (autoPasteClipboard) {
            pasteFromClipboardIfAvailable()
        }
    }

    private fun pasteFromClipboardIfAvailable() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (!clipText.isNullOrBlank() && clipText.length <= 80) {
            searchInput.setText(clipText)
            performSearch(clipText)
        }
    }

    private fun loadPreferences() {
        fontSizeSp = prefs.getInt("font_size", 16)
        lineHeightPct = prefs.getInt("line_height", 150)
        searchAllDicts = prefs.getBoolean("search_all", true)
        autoPasteClipboard = prefs.getBoolean("auto_paste", false)
        clickWordLookup = prefs.getBoolean("click_word", true)
        darkMode = prefs.getBoolean("dark_mode", false)

        prefs.getStringSet("history", emptySet())?.let {
            historyList.clear()
            historyList.addAll(it)
        }
        prefs.getStringSet("favorites", emptySet())?.let {
            favoriteWords.clear()
            favoriteWords.addAll(it)
        }
    }

    private fun savePreferences() {
        prefs.edit()
            .putInt("font_size", fontSizeSp)
            .putInt("line_height", lineHeightPct)
            .putBoolean("search_all", searchAllDicts)
            .putBoolean("auto_paste", autoPasteClipboard)
            .putBoolean("click_word", clickWordLookup)
            .putBoolean("dark_mode", darkMode)
            .putStringSet("history", historyList.take(100).toSet())
            .putStringSet("favorites", favoriteWords.toSet())
            .apply()
    }

    private fun buildUi() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(24, 24, 24, 16)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleView = TextView(this).apply {
            text = "HenenDict"
            textSize = 20f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnFolder = Button(this).apply {
            text = "Folder"
            setOnClickListener { folderPicker.launch(null) }
        }

        val btnDicts = Button(this).apply {
            text = "Dicts"
            setOnClickListener { showDictionariesDialog() }
        }

        val btnMore = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_more)
            contentDescription = "Options"
            setOnClickListener { showOptionsDialog() }
        }

        topBar.addView(titleView)
        topBar.addView(btnFolder)
        topBar.addView(btnDicts)
        topBar.addView(btnMore)
        rootLayout.addView(topBar)

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 12, 0, 8)
        }

        searchInput = EditText(this).apply {
            hint = "Search word..."
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    performSearch(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }

        val btnClear = Button(this).apply {
            text = "×"
            setOnClickListener {
                searchInput.setText("")
                performSearch("")
            }
        }

        val btnSpeak = Button(this).apply {
            text = "TTS"
            setOnClickListener {
                val word = searchInput.text.toString().trim()
                if (word.isNotEmpty() && ttsReady) {
                    tts?.speak(word, TextToSpeech.QUEUE_FLUSH, null, "word_tts")
                }
            }
        }

        searchRow.addView(searchInput)
        searchRow.addView(btnClear)
        searchRow.addView(btnSpeak)
        rootLayout.addView(searchRow)

        statusText = TextView(this).apply {
            text = "Select dictionary folder or add dictionary files"
            textSize = 13f
            setPadding(0, 0, 0, 8)
        }
        rootLayout.addView(statusText)

        resultsAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_2, android.R.id.text1, mutableListOf())
        resultsListView = object : ListView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limitedHeight = MeasureSpec.makeMeasureSpec(420, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, limitedHeight)
            }
        }

        val customAdapter = object : ArrayAdapter<DictEntry>(
            this,
            android.R.layout.simple_list_item_2,
            android.R.id.text1,
            filteredEntries
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                val item = getItem(position)
                val t1 = view.findViewById<TextView>(android.R.id.text1)
                val t2 = view.findViewById<TextView>(android.R.id.text2)
                t1.text = item?.word ?: ""
                t2.text = "${item?.dictName ?: ""} (${item?.format ?: ""})"
                return view
            }
        }

        resultsListView.adapter = customAdapter
        resultsListView.setOnItemClickListener { _, _, position, _ ->
            if (position in filteredEntries.indices) {
                displayEntry(filteredEntries[position])
            }
        }
        rootLayout.addView(resultsListView)

        definitionWebView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.javaScriptEnabled = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
        }
        rootLayout.addView(definitionWebView)

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        val btnHistory = Button(this).apply {
            text = "History"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showWordListDialog("History", historyList) }
        }

        val btnFav = Button(this).apply {
            text = "Favorites"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val current = searchInput.text.toString().trim()
                if (current.isNotEmpty()) {
                    if (favoriteWords.contains(current)) {
                        favoriteWords.remove(current)
                        Toast.makeText(this@MainActivity, "Removed from favorites", Toast.LENGTH_SHORT).show()
                    } else {
                        favoriteWords.add(current)
                        Toast.makeText(this@MainActivity, "Added to favorites", Toast.LENGTH_SHORT).show()
                    }
                    savePreferences()
                } else {
                    showWordListDialog("Favorites", favoriteWords.toList())
                }
            }
        }

        val btnSettings = Button(this).apply {
            text = "Settings"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showSettingsDialog() }
        }

        bottomBar.addView(btnHistory)
        bottomBar.addView(btnFav)
        bottomBar.addView(btnSettings)
        rootLayout.addView(bottomBar)

        setContentView(rootLayout)
    }

    private fun applyTheme() {
        if (darkMode) {
            rootLayout.setBackgroundColor(Color.parseColor("#121212"))
            statusText.setTextColor(Color.LTGRAY)
            definitionWebView.setBackgroundColor(Color.parseColor("#121212"))
        } else {
            rootLayout.setBackgroundColor(Color.WHITE)
            statusText.setTextColor(Color.DKGRAY)
            definitionWebView.setBackgroundColor(Color.WHITE)
        }
    }

    private fun indexDictionariesFromUri(treeUri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val rootDoc = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
            if (rootDoc == null || !rootDoc.exists()) {
                withContext(Dispatchers.Main) {
                    statusText.text = "Unable to access selected folder. Tap Folder to reselect."
                }
                return@launch
            }

            val foundFiles = mutableListOf<DocumentFile>()
            collectFilesRecursively(rootDoc, foundFiles)

            val parsedSources = mutableListOf<DictSource>()
            val combinedEntries = mutableListOf<DictEntry>()

            for (file in foundFiles) {
                val fileName = file.name ?: continue
                val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext !in supportedExtensions) continue

                val entriesForFile = parseDictionaryFile(file, fileName, ext)
                val source = DictSource(
                    uri = file.uri,
                    name = fileName.substringBeforeLast('.'),
                    format = ext.uppercase(Locale.ROOT),
                    enabled = true,
                    entries = entriesForFile.toMutableList()
                )
                parsedSources.add(source)
                combinedEntries.addAll(entriesForFile)
            }

            withContext(Dispatchers.Main) {
                dictSources.clear()
                dictSources.addAll(parsedSources)
                rebuildEntriesIndex()
                statusText.text = "Indexed ${dictSources.size} dictionary files (${allEntries.size} entries)"
                performSearch(searchInput.text.toString())
            }
        }
    }

    private fun collectFilesRecursively(dir: DocumentFile, out: MutableList<DocumentFile>) {
        for (child in dir.listFiles()) {
            if (child.isDirectory) {
                collectFilesRecursively(child, out)
            } else if (child.isFile) {
                out.add(child)
            }
        }
    }

    private fun parseDictionaryFile(file: DocumentFile, fileName: String, ext: String): List<DictEntry> {
        val dictTitle = fileName.substringBeforeLast('.')
        val fmt = ext.uppercase(Locale.ROOT)
        val result = mutableListOf<DictEntry>()

        try {
            contentResolver.openInputStream(file.uri)?.use { input ->
                val reader = BufferedReader(InputStreamReader(input))
                val rawText = reader.readText()
                if (rawText.isBlank()) return emptyList()

                when (ext) {
                    "json" -> {
                        try {
                            val arr = JSONArray(rawText)
                            for (i in 0 until arr.length()) {
                                val obj = arr.optJSONObject(i) ?: continue
                                val w = obj.optString("word").ifBlank { obj.optString("term") }
                                val d = obj.optString("definition").ifBlank { obj.optString("meaning") }
                                if (w.isNotBlank()) {
                                    result.add(DictEntry(w.trim(), dictTitle, fmt, escapeHtml(d)))
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                    "dsl" -> {
                        var currentWord: String? = null
                        val defBuilder = StringBuilder()
                        rawText.lineSequence().forEach { line ->
                            if (line.startsWith("#")) return@forEach
                            if (line.isNotEmpty() && !line[0].isWhitespace()) {
                                if (currentWord != null) {
                                    result.add(
                                        DictEntry(
                                            currentWord!!.trim(),
                                            dictTitle,
                                            fmt,
                                            defBuilder.toString().replace("\n", "<br>")
                                        )
                                    )
                                    defBuilder.clear()
                                }
                                currentWord = line.trim()
                            } else if (currentWord != null) {
                                defBuilder.append(escapeHtml(line.trim())).append("\n")
                            }
                        }
                        if (currentWord != null) {
                            result.add(
                                DictEntry(
                                    currentWord!!.trim(),
                                    dictTitle,
                                    fmt,
                                    defBuilder.toString().replace("\n", "<br>")
                                )
                            )
                        }
                    }
                    else -> {
                        rawText.lineSequence().forEach { line ->
                            val trimmed = line.trim()
                            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
                            val parts = when {
                                trimmed.contains("\t") -> trimmed.split("\t", limit = 2)
                                trimmed.contains(" :: ") -> trimmed.split(" :: ", limit = 2)
                                trimmed.contains(" - ") -> trimmed.split(" - ", limit = 2)
                                else -> listOf(trimmed, trimmed)
                            }
                            val w = parts[0].trim()
                            val def = if (parts.size > 1) parts[1].trim() else w
                            if (w.isNotBlank() && w.length <= 120) {
                                result.add(DictEntry(w, dictTitle, fmt, escapeHtml(def)))
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (result.isEmpty()) {
            result.add(
                DictEntry(
                    word = dictTitle,
                    dictName = dictTitle,
                    format = fmt,
                    definitionHtml = "<p>Dictionary file indexed: <b>${escapeHtml(fileName)}</b> (Format: $fmt)</p>"
                )
            )
        }
        return result
    }

    private fun rebuildEntriesIndex() {
        allEntries.clear()
        for (src in dictSources) {
            if (src.enabled) {
                allEntries.addAll(src.entries)
            }
        }
    }

    private fun performSearch(query: String) {
        val q = query.trim().lowercase(Locale.ROOT)
        filteredEntries.clear()
        if (q.isEmpty()) {
            filteredEntries.addAll(allEntries.take(50))
        } else {
            val matches = allEntries.filter {
                it.word.lowercase(Locale.ROOT).contains(q)
            }
            filteredEntries.addAll(matches.take(150))
        }
        (resultsListView.adapter as? ArrayAdapter<*>)?.notifyDataSetChanged()
    }

    private fun displayEntry(entry: DictEntry) {
        if (historyList.firstOrNull() != entry.word) {
            historyList.remove(entry.word)
            historyList.add(0, entry.word)
            savePreferences()
        }

        val bg = if (darkMode) "#121212" else "#FFFFFF"
        val fg = if (darkMode) "#EEEEEE" else "#111111"
        val accent = if (darkMode) "#64B5F6" else "#1565C0"

        val html = """
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <style>
                    body {
                        background-color: $bg;
                        color: $fg;
                        font-size: ${fontSizeSp}px;
                        line-height: ${lineHeightPct}%;
                        font-family: sans-serif;
                        padding: 12px;
                    }
                    .meta {
                        color: $accent;
                        font-size: 0.85em;
                        margin-bottom: 8px;
                    }
                    .headword {
                        font-size: 1.35em;
                        font-weight: bold;
                        margin-bottom: 10px;
                    }
                    img {
                        max-width: 100%;
                        height: auto;
                    }
                </style>
            </head>
            <body>
                <div class="meta">${escapeHtml(entry.dictName)} · ${escapeHtml(entry.format)}</div>
                <div class="headword">${escapeHtml(entry.word)}</div>
                <div class="body">${entry.definitionHtml}</div>
            </body>
            </html>
        """.trimIndent()

        definitionWebView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    private fun showDictionariesDialog() {
        if (dictSources.isEmpty()) {
            Toast.makeText(this, "No dictionaries indexed yet. Tap Folder.", Toast.LENGTH_SHORT).show()
            return
        }
        val names = dictSources.map { "${it.name} [${it.format}]" }.toTypedArray()
        val checked = dictSources.map { it.enabled }.toBooleanArray()

        AlertDialog.Builder(this)
            .setTitle("Dictionaries (${dictSources.size})")
            .setMultiChoiceItems(names, checked) { _, index, isChecked ->
                dictSources[index].enabled = isChecked
            }
            .setPositiveButton("Apply") { _, _ ->
                rebuildEntriesIndex()
                performSearch(searchInput.text.toString())
                statusText.text = "Active entries: ${allEntries.size}"
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showOptionsDialog() {
        val options = arrayOf(
            "Select Folder",
            "Paste from Clipboard",
            "Toggle Dark Mode (${if (darkMode) "ON" else "OFF"})",
            "Click Word to Lookup (${if (clickWordLookup) "ON" else "OFF"})"
        )
        AlertDialog.Builder(this)
            .setTitle("HenenDict Options")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> folderPicker.launch(null)
                    1 -> pasteFromClipboardIfAvailable()
                    2 -> {
                        darkMode = !darkMode
                        savePreferences()
                        applyTheme()
                    }
                    3 -> {
                        clickWordLookup = !clickWordLookup
                        savePreferences()
                    }
                }
            }
            .show()
    }

    private fun showSettingsDialog() {
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
        }

        val fontLabel = TextView(this).apply { text = "Font Size: ${fontSizeSp}sp" }
        val fontSeek = SeekBar(this).apply {
            max = 20
            progress = (fontSizeSp - 12).coerceIn(0, 20)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    fontSizeSp = 12 + p
                    fontLabel.text = "Font Size: ${fontSizeSp}sp"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val lineLabel = TextView(this).apply { text = "Line Height: ${lineHeightPct}%" }
        val lineSeek = SeekBar(this).apply {
            max = 100
            progress = (lineHeightPct - 100).coerceIn(0, 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    lineHeightPct = 100 + p
                    lineLabel.text = "Line Height: ${lineHeightPct}%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val cbAutoPaste = CheckBox(this).apply {
            text = "Auto paste clipboard on launch"
            isChecked = autoPasteClipboard
        }

        val cbDark = CheckBox(this).apply {
            text = "Dark theme"
            isChecked = darkMode
        }

        box.addView(fontLabel)
        box.addView(fontSeek)
        box.addView(lineLabel)
        box.addView(lineSeek)
        box.addView(cbAutoPaste)
        box.addView(cbDark)
        scroll.addView(box)

        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                autoPasteClipboard = cbAutoPaste.isChecked
                darkMode = cbDark.isChecked
                savePreferences()
                applyTheme()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showWordListDialog(title: String, words: List<String>) {
        if (words.isEmpty()) {
            Toast.makeText(this, "$title is empty", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(words.toTypedArray()) { _, which ->
                val chosen = words[which]
                searchInput.setText(chosen)
                performSearch(chosen)
            }
            .show()
    }

    private fun escapeHtml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
