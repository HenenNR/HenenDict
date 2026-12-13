package com.henen.dict

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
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
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.Inflater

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
    val entries: MutableList<DictEntry> = mutableListOf(),
    val warnings: MutableList<String> = mutableListOf()
)

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private val prefs by lazy { getSharedPreferences("henendict_prefs", Context.MODE_PRIVATE) }
    private val dictSources = mutableListOf<DictSource>()
    private val allEntries = mutableListOf<DictEntry>()
    private val filteredEntries = mutableListOf<DictEntry>()
    private val historyList = mutableListOf<String>()
    private val favoriteWords = linkedSetOf<String>()
    private val cssRulesList = mutableListOf<String>()

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var fontSizeSp = 17
    private var lineHeightPct = 155
    private var searchAllDicts = true
    private var autoPasteClipboard = false
    private var clickWordLookup = true
    private var darkMode = true
    private var selectedDictFilter: String? = null

    private lateinit var rootLayout: LinearLayout
    private lateinit var headerCard: LinearLayout
    private lateinit var searchCard: LinearLayout
    private lateinit var dictChipsContainer: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var searchInput: EditText
    private lateinit var statusText: TextView
    private lateinit var resultsListView: ListView
    private lateinit var definitionWebView: WebView
    private lateinit var resultsAdapter: ArrayAdapter<DictEntry>

    private val supportedExtensions = setOf(
        "mdx", "mdd", "dsl", "txt", "tsv", "csv", "json", "html", "htm"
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
        } else {
            showWelcomeHtml()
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
            performSearch(cleanWord, openFirstIfExact = true)
        } else if (autoPasteClipboard) {
            pasteFromClipboardIfAvailable()
        }
    }

    private fun pasteFromClipboardIfAvailable() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (!clipText.isNullOrBlank() && clipText.length <= 100) {
            searchInput.setText(clipText)
            performSearch(clipText, openFirstIfExact = true)
        }
    }

    private fun loadPreferences() {
        fontSizeSp = prefs.getInt("font_size", 17)
        lineHeightPct = prefs.getInt("line_height", 155)
        searchAllDicts = prefs.getBoolean("search_all", true)
        autoPasteClipboard = prefs.getBoolean("auto_paste", false)
        clickWordLookup = prefs.getBoolean("click_word", true)
        darkMode = prefs.getBoolean("dark_mode", true)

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
            .putStringSet("history", historyList.take(200).toSet())
            .putStringSet("favorites", favoriteWords.toSet())
            .apply()
    }

    private fun makeCardDrawable(bgColor: Int, strokeColor: Int, radiusDp: Float = 14f): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            setColor(bgColor)
            setStroke((1 * density).toInt().coerceAtLeast(1), strokeColor)
            cornerRadius = radiusDp * density
        }
    }

    private fun makeButtonDrawable(bgColor: Int, strokeColor: Int, radiusDp: Float = 10f): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            setColor(bgColor)
            setStroke((1 * density).toInt().coerceAtLeast(1), strokeColor)
            cornerRadius = radiusDp * density
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun buildUi() {
        val dp = resources.displayMetrics.density
        fun px(v: Int): Int = (v * dp).toInt()

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setPadding(px(12), px(12), px(12), px(10))
        }

        headerCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(8), px(8), px(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        titleView = TextView(this).apply {
            text = "HenenDict"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnFolder = Button(this).apply {
            text = "FOLDER"
            textSize = 12f
            setOnClickListener { folderPicker.launch(null) }
        }

        val btnDicts = Button(this).apply {
            text = "DICTS"
            textSize = 12f
            setOnClickListener { showDictionariesDialog() }
        }

        val btnMore = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_more)
            contentDescription = "Options"
            setOnClickListener { showOptionsDialog() }
        }

        headerCard.addView(titleView)
        headerCard.addView(btnFolder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(40)).apply {
            marginEnd = px(6)
        })
        headerCard.addView(btnDicts, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(40)).apply {
            marginEnd = px(4)
        })
        headerCard.addView(btnMore, LinearLayout.LayoutParams(px(40), px(40)))
        rootLayout.addView(headerCard)

        searchCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(10), px(4), px(6), px(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(8)
            }
        }

        searchInput = EditText(this).apply {
            hint = "Type a word to search..."
            textSize = 16f
            background = null
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            setPadding(px(6), px(10), px(6), px(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    performSearch(s?.toString().orEmpty(), openFirstIfExact = false)
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    val q = text.toString().trim()
                    performSearch(q, openFirstIfExact = true)
                    if (filteredEntries.isNotEmpty()) {
                        displayEntry(filteredEntries.first())
                    }
                    hideKeyboard()
                    true
                } else {
                    false
                }
            }
        }

        val btnClear = Button(this).apply {
            text = "×"
            textSize = 16f
            setOnClickListener {
                searchInput.setText("")
                performSearch("", openFirstIfExact = false)
            }
        }

        val btnSpeak = Button(this).apply {
            text = "TTS"
            textSize = 12f
            setOnClickListener {
                val word = searchInput.text.toString().trim()
                if (word.isNotEmpty() && ttsReady) {
                    tts?.speak(word, TextToSpeech.QUEUE_FLUSH, null, "word_tts")
                }
            }
        }

        searchCard.addView(searchInput)
        searchCard.addView(btnClear, LinearLayout.LayoutParams(px(44), px(38)).apply { marginEnd = px(4) })
        searchCard.addView(btnSpeak, LinearLayout.LayoutParams(px(52), px(38)))
        rootLayout.addView(searchCard)

        // Horizontal bar of dictionaries (like MDict / BlueDict list on screen)
        val chipsScroll = HorizontalScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(6)
            }
            isHorizontalScrollBarEnabled = false
        }
        dictChipsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chipsScroll.addView(dictChipsContainer)
        rootLayout.addView(chipsScroll)

        statusText = TextView(this).apply {
            text = "Select dictionary folder to load dictionaries"
            textSize = 12.5f
            setPadding(px(4), px(6), px(4), px(6))
        }
        rootLayout.addView(statusText)

        resultsAdapter = object : ArrayAdapter<DictEntry>(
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
                t1.textSize = 15.5f
                t1.setTypeface(t1.typeface, Typeface.BOLD)
                t2.text = "${item?.dictName ?: ""}  •  ${item?.format ?: ""}"
                t2.textSize = 12f
                if (darkMode) {
                    t1.setTextColor(Color.parseColor("#F3F4F6"))
                    t2.setTextColor(Color.parseColor("#93C5FD"))
                } else {
                    t1.setTextColor(Color.parseColor("#111827"))
                    t2.setTextColor(Color.parseColor("#1D4ED8"))
                }
                return view
            }
        }

        resultsListView = object : ListView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxListHeight = if (filteredEntries.isEmpty()) 0 else px(210)
                val limitedHeight = MeasureSpec.makeMeasureSpec(maxListHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, limitedHeight)
            }
        }.apply {
            adapter = resultsAdapter
            setOnItemClickListener { _, _, position, _ ->
                if (position in filteredEntries.indices) {
                    displayEntry(filteredEntries[position])
                    hideKeyboard()
                }
            }
        }
        rootLayout.addView(resultsListView)

        definitionWebView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = px(6)
                bottomMargin = px(8)
            }
            settings.javaScriptEnabled = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            addJavascriptInterface(WordLookupBridge(), "HenenBridge")
        }
        rootLayout.addView(definitionWebView)

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        val btnHistory = Button(this).apply {
            text = "HISTORY"
            textSize = 12f
            setOnClickListener { showWordListDialog("History", historyList) }
        }

        val btnFav = Button(this).apply {
            text = "FAVORITES"
            textSize = 12f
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
            text = "SETTINGS"
            textSize = 12f
            setOnClickListener { showSettingsDialog() }
        }

        bottomBar.addView(btnHistory, LinearLayout.LayoutParams(0, px(42), 1f).apply { marginEnd = px(6) })
        bottomBar.addView(btnFav, LinearLayout.LayoutParams(0, px(42), 1f).apply { marginEnd = px(6) })
        bottomBar.addView(btnSettings, LinearLayout.LayoutParams(0, px(42), 1f))
        rootLayout.addView(bottomBar)

        setContentView(rootLayout)

        listOf(btnFolder, btnDicts, btnClear, btnSpeak, btnHistory, btnFav, btnSettings).forEach { b ->
            b.background = makeButtonDrawable(
                if (darkMode) Color.parseColor("#1F2937") else Color.parseColor("#E5E7EB"),
                if (darkMode) Color.parseColor("#374151") else Color.parseColor("#CBD5E1"),
                10f
            )
            b.setTextColor(if (darkMode) Color.parseColor("#F9FAFB") else Color.parseColor("#111827"))
        }
    }

    private fun refreshDictChips() {
        val dp = resources.displayMetrics.density
        fun px(v: Int): Int = (v * dp).toInt()
        dictChipsContainer.removeAllViews()

        if (dictSources.isEmpty()) return

        fun addChip(label: String, filterName: String?) {
            val active = selectedDictFilter == filterName
            val btn = Button(this).apply {
                text = label
                textSize = 11.5f
                isAllCaps = false
                setPadding(px(10), px(4), px(10), px(4))
                background = makeButtonDrawable(
                    if (active) Color.parseColor("#2563EB")
                    else if (darkMode) Color.parseColor("#1E293B") else Color.parseColor("#E2E8F0"),
                    if (active) Color.parseColor("#60A5FA")
                    else if (darkMode) Color.parseColor("#334155") else Color.parseColor("#CBD5E1"),
                    10f
                )
                setTextColor(
                    if (active) Color.WHITE
                    else if (darkMode) Color.parseColor("#E2E8F0") else Color.parseColor("#0F172A")
                )
                setOnClickListener {
                    selectedDictFilter = filterName
                    refreshDictChips()
                    performSearch(searchInput.text.toString(), openFirstIfExact = false)
                }
            }
            dictChipsContainer.addView(
                btn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(34)).apply {
                    marginEnd = px(6)
                }
            )
        }

        addChip("All (${allEntries.size})", null)
        for (src in dictSources) {
            if (src.enabled) {
                addChip("${src.name} (${src.entries.size})", src.name)
            }
        }
    }

    private inner class WordLookupBridge {
        @JavascriptInterface
        fun onWordClicked(rawWord: String) {
            if (!clickWordLookup) return
            val cleaned = rawWord.replace(Regex("[^A-Za-z0-9'\\-]"), "").trim()
            if (cleaned.length >= 2) {
                runOnUiThread {
                    searchInput.setText(cleaned)
                    performSearch(cleaned, openFirstIfExact = true)
                }
            }
        }
    }

    private fun applyTheme() {
        val bgMain = if (darkMode) Color.parseColor("#0F172A") else Color.parseColor("#F8FAFC")
        val cardBg = if (darkMode) Color.parseColor("#1E293B") else Color.parseColor("#FFFFFF")
        val border = if (darkMode) Color.parseColor("#334155") else Color.parseColor("#CBD5E1")
        val fgMain = if (darkMode) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")
        val fgSub = if (darkMode) Color.parseColor("#94A3B8") else Color.parseColor("#475569")

        rootLayout.setBackgroundColor(bgMain)
        headerCard.background = makeCardDrawable(cardBg, border, 14f)
        searchCard.background = makeCardDrawable(cardBg, border, 12f)
        titleView.setTextColor(fgMain)
        searchInput.setTextColor(fgMain)
        searchInput.setHintTextColor(fgSub)
        statusText.setTextColor(fgSub)
        definitionWebView.setBackgroundColor(cardBg)
        refreshDictChips()
        resultsAdapter.notifyDataSetChanged()
    }

    private fun showWelcomeHtml() {
        val bg = if (darkMode) "#1E293B" else "#FFFFFF"
        val fg = if (darkMode) "#E2E8F0" else "#1E293B"
        val accent = if (darkMode) "#60A5FA" else "#2563EB"
        val html = """
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <style>
                    body { background:$bg; color:$fg; font-family:sans-serif; padding:16px; line-height:1.6; }
                    h3 { color:$accent; margin-top:0; }
                    li { margin-bottom:8px; }
                </style>
            </head>
            <body>
                <h3>HenenDict Ready</h3>
                <p>Tap <b>FOLDER</b> to select your dictionary folder (.mdx, .dsl, .json, .tsv, .csv, .txt, .html).</p>
                <ul>
                    <li>All discovered dictionaries are indexed and enabled automatically with no limit.</li>
                    <li>Type in the search box and press Search on your keyboard to find matching headwords.</li>
                    <li>Tap any word inside a definition to look it up when Click-to-Lookup is enabled.</li>
                </ul>
            </body>
            </html>
        """.trimIndent()
        definitionWebView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    private fun indexDictionariesFromUri(treeUri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) {
                statusText.text = "Scanning dictionary folder..."
            }

            val rootDoc = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
            if (rootDoc == null || !rootDoc.exists()) {
                withContext(Dispatchers.Main) {
                    statusText.text = "Cannot access folder. Tap FOLDER to select again."
                }
                return@launch
            }

            val foundFiles = mutableListOf<DocumentFile>()
            collectFilesRecursively(rootDoc, foundFiles)

            val loadedCss = mutableListOf<String>()
            for (file in foundFiles) {
                val name = file.name ?: continue
                if (name.lowercase(Locale.ROOT).endsWith(".css")) {
                    runCatching {
                        contentResolver.openInputStream(file.uri)?.use { ins ->
                            val cssText = readAllBytes(ins).toString(StandardCharsets.UTF_8)
                            if (cssText.isNotBlank()) loadedCss.add(cssText)
                        }
                    }
                }
            }

            val parsedSources = mutableListOf<DictSource>()

            for (file in foundFiles) {
                val fileName = file.name ?: continue
                val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext !in supportedExtensions) continue

                val warnings = mutableListOf<String>()
                val entriesForFile = parseDictionaryFile(file, fileName, ext, warnings)
                val source = DictSource(
                    uri = file.uri,
                    name = fileName.substringBeforeLast('.'),
                    format = ext.uppercase(Locale.ROOT),
                    enabled = true,
                    entries = entriesForFile.toMutableList(),
                    warnings = warnings
                )
                parsedSources.add(source)
            }

            withContext(Dispatchers.Main) {
                cssRulesList.clear()
                cssRulesList.addAll(loadedCss)
                dictSources.clear()
                dictSources.addAll(parsedSources)
                selectedDictFilter = null
                rebuildEntriesIndex()
                refreshDictChips()

                val warnCount = dictSources.sumOf { it.warnings.size }
                statusText.text = if (warnCount > 0) {
                    "Indexed ${dictSources.size} dicts (${allEntries.size} entries) • $warnCount format notices"
                } else {
                    "Indexed ${dictSources.size} dicts (${allEntries.size} entries)"
                }

                val currentQuery = searchInput.text.toString().trim()
                if (currentQuery.isNotEmpty()) {
                    performSearch(currentQuery, openFirstIfExact = true)
                } else if (allEntries.isNotEmpty()) {
                    performSearch("", openFirstIfExact = false)
                    displayEntry(allEntries.first())
                } else {
                    showWelcomeHtml()
                }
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

    private fun parseDictionaryFile(
        file: DocumentFile,
        fileName: String,
        ext: String,
        warnings: MutableList<String>
    ): List<DictEntry> {
        val dictTitle = fileName.substringBeforeLast('.')
        val fmt = ext.uppercase(Locale.ROOT)

        return try {
            contentResolver.openInputStream(file.uri)?.use { rawStream ->
                when (ext) {
                    "mdx" -> parseMdxStream(rawStream, dictTitle, warnings)
                    "json" -> parseJsonStream(rawStream, dictTitle, fmt)
                    "dsl" -> parseDslStream(rawStream, dictTitle, fmt)
                    else -> parseTextLinesStream(rawStream, dictTitle, fmt)
                }
            } ?: emptyList()
        } catch (e: Exception) {
            warnings.add("$dictTitle: ${e.message ?: "parse error"}")
            emptyList()
        }
    }

    private fun readAllBytes(input: InputStream): ByteArray {
        val buf = BufferedInputStream(input)
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(16384)
        while (true) {
            val n = buf.read(chunk)
            if (n <= 0) break
            out.write(chunk, 0, n)
        }
        return out.toByteArray()
    }

    private fun parseMdxStream(
        input: InputStream,
        dictTitle: String,
        warnings: MutableList<String>
    ): List<DictEntry> {
        val bytes = readAllBytes(input)
        if (bytes.size < 16) {
            warnings.add("$dictTitle: MDX file too small or empty")
            return emptyList()
        }

        val headerLen = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        if (headerLen <= 0 || 4 + headerLen + 4 > bytes.size) {
            warnings.add("$dictTitle: invalid MDX header length")
            return emptyList()
        }

        val headerBytes = bytes.copyOfRange(4, 4 + headerLen)
        val headerXml = runCatching {
            String(headerBytes, StandardCharsets.UTF_16LE)
        }.getOrElse { "" }

        val charset = detectMdxEncoding(headerXml)
        var pos = 4 + headerLen + 4

        if (pos + 4 > bytes.size) return emptyList()
        val versionMatch = Regex("""GeneratedByEngineVersion\s*=\s*["']?([\d.]+)["']?""").find(headerXml)
        val version = versionMatch?.groupValues?.getOrNull(1) ?: "2.0"
        val isV2OrAbove = version.startsWith("2.") || version.startsWith("3.")

        val keyHeaderLen = if (isV2OrAbove) 8 else 4
        if (pos + keyHeaderLen + 4 > bytes.size) return emptyList()

        val numKeyBlocks = if (isV2OrAbove) {
            ByteBuffer.wrap(bytes, pos, 8).order(ByteOrder.BIG_ENDIAN).long.toInt()
        } else {
            ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.BIG_ENDIAN).int
        }
        pos += keyHeaderLen

        val keyInfoSize = if (isV2OrAbove) 8 else 4
        val keyInfoBytes = if (isV2OrAbove) {
            ByteBuffer.wrap(bytes, pos, 8).order(ByteOrder.BIG_ENDIAN).long.toInt()
        } else {
            ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.BIG_ENDIAN).int
        }
        pos += keyInfoSize

        if (isV2OrAbove && pos + 4 <= bytes.size) {
            pos += 4
        }

        if (numKeyBlocks <= 0 || keyInfoBytes <= 0 || pos + keyInfoBytes > bytes.size) {
            warnings.add("$dictTitle: unsupported MDX key block layout")
            return emptyList()
        }

        val keyInfoData = bytes.copyOfRange(pos, pos + keyInfoBytes)
        pos += keyInfoBytes

        val blockCompSizes = mutableListOf<Long>()
        val blockDecompSizes = mutableListOf<Long>()
        var kiPos = 0
        for (i in 0 until numKeyBlocks) {
            if (isV2OrAbove) {
                if (kiPos + 32 > keyInfoData.size) break
                kiPos += 16
                val compSz = ByteBuffer.wrap(keyInfoData, kiPos, 8).order(ByteOrder.BIG_ENDIAN).long
                kiPos += 8
                val decompSz = ByteBuffer.wrap(keyInfoData, kiPos, 8).order(ByteOrder.BIG_ENDIAN).long
                kiPos += 8
                blockCompSizes.add(compSz)
                blockDecompSizes.add(decompSz)
            } else {
                if (kiPos + 8 > keyInfoData.size) break
                val compSz = ByteBuffer.wrap(keyInfoData, kiPos, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
                kiPos += 4
                val decompSz = ByteBuffer.wrap(keyInfoData, kiPos, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
                kiPos += 4
                blockCompSizes.add(compSz)
                blockDecompSizes.add(decompSz)
            }
        }

        val keyEntries = mutableListOf<Pair<Long, String>>()
        var lzoErrorSeen = false

        for (i in blockCompSizes.indices) {
            val compSz = blockCompSizes[i].toInt()
            val decompSz = blockDecompSizes[i].toInt()
            if (compSz <= 0 || pos + compSz > bytes.size) break

            val rawBlock = bytes.copyOfRange(pos, pos + compSz)
            pos += compSz

            val decompressed = decodeMdxBlock(rawBlock, decompSz) {
                lzoErrorSeen = true
            } ?: continue

            extractKeysFromBlock(decompressed, isV2OrAbove, charset, keyEntries)
        }

        if (keyEntries.isEmpty()) {
            warnings.add(
                if (lzoErrorSeen) "$dictTitle: LZO decompression failed on MDX key blocks"
                else "$dictTitle: no readable MDX entries decoded"
            )
            return emptyList()
        }

        if (pos + 16 > bytes.size) {
            return keyEntries.map { (_, word) ->
                DictEntry(word, dictTitle, "MDX", "<p><b>${escapeHtml(word)}</b></p>")
            }
        }

        val recCount = if (isV2OrAbove) {
            ByteBuffer.wrap(bytes, pos, 8).order(ByteOrder.BIG_ENDIAN).long.toInt()
        } else {
            ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.BIG_ENDIAN).int
        }
        pos += if (isV2OrAbove) 8 else 4

        val recInfoBytes = if (isV2OrAbove) {
            ByteBuffer.wrap(bytes, pos, 8).order(ByteOrder.BIG_ENDIAN).long.toInt()
        } else {
            ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.BIG_ENDIAN).int
        }
        pos += if (isV2OrAbove) 8 else 4

        pos += if (isV2OrAbove) 16 else 8

        if (recCount <= 0 || recInfoBytes <= 0 || pos + recInfoBytes > bytes.size) {
            return keyEntries.map { (_, word) ->
                DictEntry(word, dictTitle, "MDX", "<p><b>${escapeHtml(word)}</b></p>")
            }
        }

        val recInfoData = bytes.copyOfRange(pos, pos + recInfoBytes)
        pos += recInfoBytes

        val recPairs = mutableListOf<Pair<Long, Long>>()
        var riPos = 0
        for (i in 0 until recCount) {
            if (isV2OrAbove) {
                if (riPos + 16 > recInfoData.size) break
                val cSz = ByteBuffer.wrap(recInfoData, riPos, 8).order(ByteOrder.BIG_ENDIAN).long
                riPos += 8
                val dSz = ByteBuffer.wrap(recInfoData, riPos, 8).order(ByteOrder.BIG_ENDIAN).long
                riPos += 8
                recPairs.add(cSz to dSz)
            } else {
                if (riPos + 8 > recInfoData.size) break
                val cSz = ByteBuffer.wrap(recInfoData, riPos, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
                riPos += 4
                val dSz = ByteBuffer.wrap(recInfoData, riPos, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
                riPos += 4
                recPairs.add(cSz to dSz)
            }
        }

        val recordStreamBuffer = ByteArrayOutputStream()
        for ((cSzLong, dSzLong) in recPairs) {
            val cSz = cSzLong.toInt()
            val dSz = dSzLong.toInt()
            if (cSz <= 0 || pos + cSz > bytes.size) break
            val rawRecBlock = bytes.copyOfRange(pos, pos + cSz)
            pos += cSz

            val decodedRec = decodeMdxBlock(rawRecBlock, dSz) {
                lzoErrorSeen = true
            }
            if (decodedRec != null) {
                recordStreamBuffer.write(decodedRec)
            }
        }

        val allRecordsBytes = recordStreamBuffer.toByteArray()
        if (allRecordsBytes.isEmpty()) {
            if (lzoErrorSeen) {
                warnings.add("$dictTitle: LZO decompression failed on MDX records")
            }
            return keyEntries.map { (_, word) ->
                DictEntry(word, dictTitle, "MDX", "<p><b>${escapeHtml(word)}</b></p>")
            }
        }

        val entries = mutableListOf<DictEntry>()
        for (idx in keyEntries.indices) {
            val (offset, word) = keyEntries[idx]
            if (offset < 0 || offset >= allRecordsBytes.size) continue
            val nextOffset = if (idx + 1 < keyEntries.size && keyEntries[idx + 1].first > offset) {
                minOf(keyEntries[idx + 1].first, allRecordsBytes.size.toLong()).toInt()
            } else {
                minOf(offset + 16384, allRecordsBytes.size.toLong()).toInt()
            }
            val startIdx = offset.toInt()
            if (nextOffset <= startIdx) continue

            val slice = allRecordsBytes.copyOfRange(startIdx, nextOffset)
            val cleanDef = String(slice, charset)
                .replace("\u0000", "")
                .trim()
            if (cleanDef.isNotEmpty() && !looksBinaryGarbage(cleanDef)) {
                entries.add(DictEntry(word, dictTitle, "MDX", cleanDef))
            }
        }

        if (entries.isEmpty()) {
            warnings.add("$dictTitle: MDX records could not be decoded cleanly")
        }
        return entries
    }

    private fun detectMdxEncoding(headerXml: String): Charset {
        val m = Regex("""Encoding\s*=\s*["']?([A-Za-z0-9_-]+)["']?""", RegexOption.IGNORE_CASE)
            .find(headerXml)
        val name = m?.groupValues?.getOrNull(1)?.uppercase(Locale.ROOT)
        return when (name) {
            "UTF-16", "UTF-16LE" -> StandardCharsets.UTF_16LE
            "UTF-16BE" -> StandardCharsets.UTF_16BE
            else -> StandardCharsets.UTF_8
        }
    }

    private fun decodeMdxBlock(rawBlock: ByteArray, expectedDecompSize: Int, onLzoError: () -> Unit): ByteArray? {
        if (rawBlock.size < 8) return null
        val compType = ByteBuffer.wrap(rawBlock, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val payloadStart = 8
        if (payloadStart >= rawBlock.size) return null
        val payload = rawBlock.copyOfRange(payloadStart, rawBlock.size)

        return when (compType) {
            0 -> payload
            1 -> {
                val out = decompressLzo1x(payload, expectedDecompSize)
                if (out == null) onLzoError()
                out
            }
            2 -> inflateZlib(payload, expectedDecompSize)
            else -> inflateZlib(payload, expectedDecompSize) ?: decompressLzo1x(payload, expectedDecompSize) ?: payload
        }
    }

    private fun decompressLzo1x(src: ByteArray, expectedSize: Int): ByteArray? {
        return try {
            val out = ArrayList<Byte>(if (expectedSize > 0) expectedSize else src.size * 3)
            var ip = 0
            val n = src.size
            if (n == 0) return null

            var t = src[ip++].toInt() and 0xFF
            if (t > 17) {
                var run = t - 17
                while (run-- > 0 && ip < n) {
                    out.add(src[ip++])
                }
                if (ip >= n) return out.toByteArray()
                t = src[ip++].toInt() and 0xFF
                if (t < 16) t += 16
            }

            while (ip <= n) {
                if (t >= 64) {
                    val bNext = if (ip < n) (src[ip++].toInt() and 0xFF) else 0
                    val mPos = out.size - 1 - ((t shr 2) and 7) - (bNext shl 3)
                    val matchLen = (t shr 5) + 1
                    if (mPos < 0 || mPos + matchLen > out.size) return null
                    for (i in 0 until matchLen) {
                        out.add(out[mPos + i])
                    }
                    val prevByte = (src.getOrNull(ip - 1)?.toInt() ?: 0) and 0xFF
                    t = prevByte and 3
                } else if (t >= 32) {
                    var matchLen = t and 31
                    if (matchLen == 0) {
                        while (ip < n && (src[ip].toInt() and 0xFF) == 0) {
                            matchLen += 255
                            ip++
                        }
                        if (ip < n) matchLen += 31 + (src[ip++].toInt() and 0xFF)
                    }
                    if (ip + 1 >= n) break
                    val b1 = src[ip++].toInt() and 0xFF
                    val b2 = src[ip++].toInt() and 0xFF
                    val mPos = out.size - 1 - ((b1 shr 2) or (b2 shl 6))
                    matchLen += 2
                    if (mPos < 0 || mPos + matchLen > out.size) return null
                    for (i in 0 until matchLen) {
                        out.add(out[mPos + i])
                    }
                    t = b1 and 3
                } else if (t >= 16) {
                    var mOff = (t and 8) shl 11
                    var matchLen = t and 7
                    if (matchLen == 0) {
                        while (ip < n && (src[ip].toInt() and 0xFF) == 0) {
                            matchLen += 255
                            ip++
                        }
                        if (ip < n) matchLen += 7 + (src[ip++].toInt() and 0xFF)
                    }
                    if (ip + 1 >= n) break
                    val b1 = src[ip++].toInt() and 0xFF
                    val b2 = src[ip++].toInt() and 0xFF
                    mOff += (b1 shr 2) or (b2 shl 6)
                    if (mOff == 0) {
                        return out.toByteArray()
                    }
                    val mPos = out.size - mOff
                    matchLen += 2
                    if (mPos < 0 || mPos + matchLen > out.size) return null
                    for (i in 0 until matchLen) {
                        out.add(out[mPos + i])
                    }
                    t = b1 and 3
                } else {
                    var litLen = t
                    if (litLen == 0) {
                        while (ip < n && (src[ip].toInt() and 0xFF) == 0) {
                            litLen += 255
                            ip++
                        }
                        if (ip < n) litLen += 15 + (src[ip++].toInt() and 0xFF)
                    }
                    val count = litLen + 3
                    for (i in 0 until count) {
                        if (ip < n) out.add(src[ip++])
                    }
                    if (ip >= n) break
                    t = src[ip++].toInt() and 0xFF
                    if (t < 16) {
                        val b1 = if (ip < n) (src[ip++].toInt() and 0xFF) else 0
                        val b2 = if (ip < n) (src[ip++].toInt() and 0xFF) else 0
                        val mPos = out.size - 1 - (t shl 2) - (b1 shl 2) - (b2 shl 10)
                        if (mPos < 0 || mPos + 3 > out.size) return null
                        out.add(out[mPos])
                        out.add(out[mPos + 1])
                        out.add(out[mPos + 2])
                        t = b1 and 3
                    }
                }

                var trailing = t
                while (trailing-- > 0 && ip < n) {
                    out.add(src[ip++])
                }
                if (ip >= n) break
                t = src[ip++].toInt() and 0xFF
            }

            if (out.isNotEmpty()) out.toByteArray() else null
        } catch (_: Exception) {
            null
        }
    }

    private fun inflateZlib(data: ByteArray, expectedSize: Int): ByteArray? {
        return try {
            val inflater = Inflater()
            inflater.setInput(data)
            val out = ByteArrayOutputStream(if (expectedSize > 0) expectedSize else data.size * 2)
            val buf = ByteArray(8192)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                out.write(buf, 0, count)
            }
            inflater.end()
            val res = out.toByteArray()
            if (res.isNotEmpty()) res else null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractKeysFromBlock(
        block: ByteArray,
        isV2OrAbove: Boolean,
        charset: Charset,
        outKeys: MutableList<Pair<Long, String>>
    ) {
        var p = 0
        val stepChar = if (charset == StandardCharsets.UTF_16LE || charset == StandardCharsets.UTF_16BE) 2 else 1

        while (p + (if (isV2OrAbove) 8 else 4) < block.size) {
            val keyId = if (isV2OrAbove) {
                ByteBuffer.wrap(block, p, 8).order(ByteOrder.BIG_ENDIAN).long
            } else {
                ByteBuffer.wrap(block, p, 4).order(ByteOrder.BIG_ENDIAN).int.toLong()
            }
            p += if (isV2OrAbove) 8 else 4

            val startWordPos = p
            while (p + stepChar <= block.size) {
                if (stepChar == 2) {
                    if (block[p] == 0.toByte() && block[p + 1] == 0.toByte()) {
                        val word = String(block, startWordPos, p - startWordPos, charset).trim()
                        p += 2
                        if (word.isNotEmpty() && word.length <= 200 && !looksBinaryGarbage(word)) {
                            outKeys.add(keyId to word)
                        }
                        break
                    }
                    p += 2
                } else {
                    if (block[p] == 0.toByte()) {
                        val word = String(block, startWordPos, p - startWordPos, charset).trim()
                        p += 1
                        if (word.isNotEmpty() && word.length <= 200 && !looksBinaryGarbage(word)) {
                            outKeys.add(keyId to word)
                        }
                        break
                    }
                    p += 1
                }
            }
            if (p == startWordPos) break
        }
    }

    private fun looksBinaryGarbage(s: String): Boolean {
        if (s.isEmpty()) return true
        var replacementCount = 0
        var controlCount = 0
        for (ch in s) {
            if (ch == '\uFFFD') replacementCount++
            if (ch.code < 32 && ch != '\n' && ch != '\r' && ch != '\t') controlCount++
        }
        return replacementCount > 1 || controlCount > 2
    }

    private fun parseJsonStream(input: InputStream, dictTitle: String, fmt: String): List<DictEntry> {
        val rawText = readAllBytes(input).toString(StandardCharsets.UTF_8).trim()
        if (rawText.isEmpty()) return emptyList()
        val list = mutableListOf<DictEntry>()
        val arr = JSONArray(rawText)
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val w = obj.optString("word").ifBlank { obj.optString("term") }.trim()
            val d = obj.optString("definition").ifBlank { obj.optString("meaning") }.trim()
            if (w.isNotEmpty() && d.isNotEmpty()) {
                list.add(DictEntry(w, dictTitle, fmt, "<p>${escapeHtml(d).replace("\n", "<br>")}</p>"))
            }
        }
        return list
    }

    private fun parseDslStream(input: InputStream, dictTitle: String, fmt: String): List<DictEntry> {
        val rawText = readAllBytes(input).toString(StandardCharsets.UTF_8)
        if (rawText.isBlank()) return emptyList()
        val entries = mutableListOf<DictEntry>()
        var currentWord: String? = null
        val defLines = mutableListOf<String>()

        fun flushEntry() {
            val w = currentWord?.trim().orEmpty()
            val body = defLines.joinToString("<br>").trim()
            if (w.isNotEmpty() && body.isNotEmpty()) {
                entries.add(DictEntry(w, dictTitle, fmt, body))
            }
            defLines.clear()
        }

        rawText.lineSequence().forEach { rawLine ->
            if (rawLine.startsWith("#")) return@forEach
            if (rawLine.isNotEmpty() && !rawLine[0].isWhitespace()) {
                flushEntry()
                currentWord = rawLine.replace(Regex("""\[/?[a-zA-Z0-9_]+\]"""), "").trim()
            } else if (currentWord != null) {
                val cleanedLine = rawLine.trim()
                    .replace(Regex("""\[/?[a-zA-Z0-9_]+(?:\s+[^\]]*)?\]"""), "")
                    .replace(Regex("""\{\{[^}]*\}\}"""), "")
                    .trim()
                if (cleanedLine.isNotEmpty()) {
                    defLines.add(escapeHtml(cleanedLine))
                }
            }
        }
        flushEntry()
        return entries
    }

    private fun parseTextLinesStream(input: InputStream, dictTitle: String, fmt: String): List<DictEntry> {
        val rawText = readAllBytes(input).toString(StandardCharsets.UTF_8)
        if (rawText.isBlank()) return emptyList()
        val entries = mutableListOf<DictEntry>()

        rawText.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
            val parts = when {
                trimmed.contains("\t") -> trimmed.split("\t", limit = 2)
                trimmed.contains(" :: ") -> trimmed.split(" :: ", limit = 2)
                else -> return@forEach
            }
            val w = parts[0].trim()
            val def = parts.getOrElse(1) { "" }.trim()
            if (w.isNotEmpty() && def.isNotEmpty() && w.length <= 200) {
                entries.add(DictEntry(w, dictTitle, fmt, "<p>${escapeHtml(def).replace("\n", "<br>")}</p>"))
            }
        }
        return entries
    }

    private fun rebuildEntriesIndex() {
        allEntries.clear()
        for (src in dictSources) {
            if (src.enabled) {
                allEntries.addAll(src.entries)
            }
        }
    }

    private fun performSearch(query: String, openFirstIfExact: Boolean) {
        val q = query.trim().lowercase(Locale.ROOT)
        filteredEntries.clear()

        val sourcePool = if (selectedDictFilter != null) {
            allEntries.filter { it.dictName == selectedDictFilter }
        } else {
            allEntries
        }

        if (q.isEmpty()) {
            filteredEntries.addAll(sourcePool)
        } else {
            val exact = mutableListOf<DictEntry>()
            val prefix = mutableListOf<DictEntry>()
            val contains = mutableListOf<DictEntry>()

            for (entry in sourcePool) {
                val lw = entry.word.lowercase(Locale.ROOT)
                when {
                    lw == q -> exact.add(entry)
                    lw.startsWith(q) -> prefix.add(entry)
                    lw.contains(q) -> contains.add(entry)
                }
            }

            filteredEntries.addAll(exact)
            filteredEntries.addAll(prefix)
            filteredEntries.addAll(contains)

            if (openFirstIfExact && exact.isNotEmpty()) {
                displayEntry(exact.first())
            }
        }

        resultsListView.requestLayout()
        resultsAdapter.notifyDataSetChanged()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun displayEntry(entry: DictEntry) {
        if (historyList.firstOrNull() != entry.word) {
            historyList.remove(entry.word)
            historyList.add(0, entry.word)
            savePreferences()
        }

        val bg = if (darkMode) "#1E293B" else "#FFFFFF"
        val fg = if (darkMode) "#F1F5F9" else "#0F172A"
        val accent = if (darkMode) "#60A5FA" else "#1D4ED8"
        val badgeBg = if (darkMode) "#0F172A" else "#EFF6FF"
        val externalCss = cssRulesList.joinToString("\n")

        val clickScript = if (clickWordLookup) {
            """
            document.addEventListener('click', function(e) {
                var sel = window.getSelection();
                var text = sel ? sel.toString().trim() : '';
                if (!text && e.target) {
                    var range;
                    if (document.caretRangeFromPoint) {
                        range = document.caretRangeFromPoint(e.clientX, e.clientY);
                    } else if (e.rangeParent) {
                        range = document.createRange();
                        range.setStart(e.rangeParent, e.rangeOffset || 0);
                    }
                    if (range && range.startContainer && range.startContainer.nodeType === Node.TEXT_NODE) {
                        var t = range.startContainer.textContent || '';
                        var off = range.startOffset;
                        var start = off, end = off;
                        while (start > 0 && /[A-Za-z0-9'\-]/.test(t[start - 1])) start--;
                        while (end < t.length && /[A-Za-z0-9'\-]/.test(t[end])) end++;
                        text = t.slice(start, end);
                    }
                }
                if (text && window.HenenBridge && window.HenenBridge.onWordClicked) {
                    window.HenenBridge.onWordClicked(text);
                }
            }, true);
            """.trimIndent()
        } else {
            ""
        }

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
                        padding: 14px;
                        margin: 0;
                    }
                    .meta {
                        display: inline-block;
                        background-color: $badgeBg;
                        color: $accent;
                        font-size: 0.82em;
                        padding: 4px 10px;
                        border-radius: 8px;
                        margin-bottom: 10px;
                    }
                    .headword {
                        font-size: 1.4em;
                        font-weight: bold;
                        margin-bottom: 12px;
                        color: $accent;
                    }
                    img {
                        max-width: 100%;
                        height: auto;
                    }
                    $externalCss
                </style>
            </head>
            <body>
                <div class="meta">${escapeHtml(entry.dictName)} • ${escapeHtml(entry.format)}</div>
                <div class="headword">${escapeHtml(entry.word)}</div>
                <div class="body">${entry.definitionHtml}</div>
                <script>$clickScript</script>
            </body>
            </html>
        """.trimIndent()

        definitionWebView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    private fun showDictionariesDialog() {
        if (dictSources.isEmpty()) {
            Toast.makeText(this, "No dictionaries indexed yet. Tap FOLDER.", Toast.LENGTH_SHORT).show()
            return
        }
        val names = dictSources.map { src ->
            val warnTag = if (src.warnings.isNotEmpty()) " [Notice]" else ""
            "${src.name} [${src.format}] (${src.entries.size})$warnTag"
        }.toTypedArray()
        val checked = dictSources.map { it.enabled }.toBooleanArray()

        AlertDialog.Builder(this)
            .setTitle("Dictionaries (${dictSources.size})")
            .setMultiChoiceItems(names, checked) { _, index, isChecked ->
                dictSources[index].enabled = isChecked
            }
            .setPositiveButton("Apply") { _, _ ->
                rebuildEntriesIndex()
                refreshDictChips()
                performSearch(searchInput.text.toString(), openFirstIfExact = false)
                statusText.text = "Active entries: ${allEntries.size}"
            }
            .setNeutralButton("Notices") { _, _ ->
                val allWarns = dictSources.flatMap { it.warnings }
                if (allWarns.isEmpty()) {
                    Toast.makeText(this, "No format warnings", Toast.LENGTH_SHORT).show()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("Format Notices")
                        .setMessage(allWarns.joinToString("\n\n"))
                        .setPositiveButton("OK", null)
                        .show()
                }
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
            setPadding(48, 36, 48, 36)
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

        val cbClickLookup = CheckBox(this).apply {
            text = "Tap word in definition to look up"
            isChecked = clickWordLookup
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
        box.addView(cbClickLookup)
        box.addView(cbDark)
        scroll.addView(box)

        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                autoPasteClipboard = cbAutoPaste.isChecked
                clickWordLookup = cbClickLookup.isChecked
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
                performSearch(chosen, openFirstIfExact = true)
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
