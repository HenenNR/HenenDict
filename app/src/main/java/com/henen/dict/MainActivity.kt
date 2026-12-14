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
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private val prefs by lazy { getSharedPreferences("henendict_prefs", Context.MODE_PRIVATE) }
    private val engine by lazy { DictionaryEngine(this) }

    private val dictSources = mutableListOf<DictSource>()
    private val filteredEntries = mutableListOf<DictEntryRef>()
    private val historyList = mutableListOf<String>()
    private val favoriteWords = linkedSetOf<String>()
    private val cssRulesList = mutableListOf<String>()
    private val mediaUriMap = linkedMapOf<String, Uri>()

    private var activeEntryCount = 0
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var fontSizeSp = 17
    private var lineHeightPct = 155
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
    private lateinit var resultsAdapter: ArrayAdapter<DictEntryRef>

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

        lifecycleScope.launch(Dispatchers.IO) {
            val savedSources = runCatching { engine.getSavedSources() }.getOrDefault(emptyList())
            val totalActive = runCatching { engine.getTotalActiveEntries() }.getOrDefault(0)
            withContext(Dispatchers.Main) {
                dictSources.clear()
                dictSources.addAll(savedSources)
                activeEntryCount = totalActive
                refreshDictChips()
                if (dictSources.isNotEmpty()) {
                    val warnCount = dictSources.sumOf { it.warnings.size }
                    statusText.text = if (warnCount > 0) {
                        "Ready: ${dictSources.size} dicts ($activeEntryCount entries) • $warnCount notices"
                    } else {
                        "Ready: ${dictSources.size} dicts ($activeEntryCount entries)"
                    }
                    performSearch(searchInput.text.toString(), openFirstIfExact = false)
                    if (filteredEntries.isNotEmpty() && searchInput.text.toString().isBlank()) {
                        displayEntry(filteredEntries.first())
                    }
                } else {
                    showWelcomeHtml()
                }
            }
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
            .putBoolean("auto_paste", autoPasteClipboard)
            .putBoolean("click_word", clickWordLookup)
            .putBoolean("dark_mode", darkMode)
            .putStringSet("history", historyList.take(300).toSet())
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
            text = "Tap FOLDER to select your dictionary folder"
            textSize = 12.5f
            setPadding(px(4), px(6), px(4), px(6))
        }
        rootLayout.addView(statusText)

        resultsAdapter = object : ArrayAdapter<DictEntryRef>(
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

        addChip("All ($activeEntryCount)", null)
        for (src in dictSources) {
            if (src.enabled) {
                addChip("${src.name} (${src.entryCount})", src.name)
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
                    html, body { background:$bg !important; color:$fg !important; font-family:sans-serif; padding:16px; line-height:1.6; }
                    h3 { color:$accent !important; margin-top:0; }
                    li { margin-bottom:8px; }
                </style>
            </head>
            <body>
                <h3>HenenDict Ready</h3>
                <p>Tap <b>FOLDER</b> to select your dictionary folder (.mdx, .dsl, .dsl.dz, .ifo/.idx/.dict, .json, .tsv, .txt).</p>
                <ul>
                    <li>Indexed entries are stored in a local database for fast search and stable memory usage.</li>
                    <li>Type in the search box to match headwords across all enabled dictionaries.</li>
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

            val (sources, cssList, mediaMap) = engine.scanAndIndex(rootDoc) { msg ->
                lifecycleScope.launch(Dispatchers.Main) {
                    statusText.text = msg
                }
            }

            val totalActive = engine.getTotalActiveEntries()

            withContext(Dispatchers.Main) {
                cssRulesList.clear()
                cssRulesList.addAll(cssList)
                mediaUriMap.clear()
                mediaUriMap.putAll(mediaMap)
                dictSources.clear()
                dictSources.addAll(sources)
                activeEntryCount = totalActive
                selectedDictFilter = null
                refreshDictChips()

                val warnCount = dictSources.sumOf { it.warnings.size }
                statusText.text = if (warnCount > 0) {
                    "Indexed ${dictSources.size} dicts ($activeEntryCount entries) • $warnCount format notices"
                } else {
                    "Indexed ${dictSources.size} dicts ($activeEntryCount entries)"
                }

                val q = searchInput.text.toString().trim()
                if (q.isNotEmpty()) {
                    performSearch(q, openFirstIfExact = true)
                } else {
                    performSearch("", openFirstIfExact = false)
                    if (filteredEntries.isNotEmpty()) {
                        displayEntry(filteredEntries.first())
                    } else {
                        showWelcomeHtml()
                    }
                }
            }
        }
    }

    private fun performSearch(query: String, openFirstIfExact: Boolean) {
        val q = query.trim()
        val filter = selectedDictFilter
        lifecycleScope.launch(Dispatchers.IO) {
            val matches = runCatching { engine.searchEntries(q, filter, limit = 120) }
                .getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                filteredEntries.clear()
                filteredEntries.addAll(matches)
                resultsListView.requestLayout()
                resultsAdapter.notifyDataSetChanged()

                if (openFirstIfExact && q.isNotEmpty()) {
                    val exact = filteredEntries.firstOrNull {
                        it.word.equals(q, ignoreCase = true)
                    } ?: filteredEntries.firstOrNull()
                    if (exact != null) {
                        displayEntry(exact)
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun displayEntry(entry: DictEntryRef) {
        if (historyList.firstOrNull() != entry.word) {
            historyList.remove(entry.word)
            historyList.add(0, entry.word)
            savePreferences()
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val bodyHtml = engine.loadDefinitionHtml(entry, mediaUriMap)
            withContext(Dispatchers.Main) {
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
                            html, body {
                                background-color: $bg !important;
                                color: $fg !important;
                                font-size: ${fontSizeSp}px;
                                line-height: ${lineHeightPct}%;
                                font-family: sans-serif;
                                padding: 14px;
                                margin: 0;
                            }
                            .body, .body * {
                                color: $fg !important;
                                background-color: transparent !important;
                            }
                            .meta {
                                display: inline-block;
                                background-color: $badgeBg !important;
                                color: $accent !important;
                                font-size: 0.82em;
                                padding: 4px 10px;
                                border-radius: 8px;
                                margin-bottom: 10px;
                            }
                            .headword {
                                font-size: 1.4em;
                                font-weight: bold;
                                margin-bottom: 12px;
                                color: $accent !important;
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
                        <div class="body">$bodyHtml</div>
                        <script>$clickScript</script>
                    </body>
                    </html>
                """.trimIndent()

                definitionWebView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            }
        }
    }

    private fun showDictionariesDialog() {
        if (dictSources.isEmpty()) {
            Toast.makeText(this, "No dictionaries indexed yet. Tap FOLDER.", Toast.LENGTH_SHORT).show()
            return
        }
        val names = dictSources.map { src ->
            val warnTag = if (src.warnings.isNotEmpty()) " [Notice]" else ""
            "${src.name} [${src.format}] (${src.entryCount})$warnTag"
        }.toTypedArray()
        val checked = dictSources.map { it.enabled }.toBooleanArray()

        AlertDialog.Builder(this)
            .setTitle("Dictionaries (${dictSources.size})")
            .setMultiChoiceItems(names, checked) { _, index, isChecked ->
                dictSources[index].enabled = isChecked
            }
            .setPositiveButton("Apply") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    for (src in dictSources) {
                        engine.setDictionaryEnabled(src.name, src.enabled)
                    }
                    val total = engine.getTotalActiveEntries()
                    withContext(Dispatchers.Main) {
                        activeEntryCount = total
                        if (selectedDictFilter != null &&
                            dictSources.none { it.name == selectedDictFilter && it.enabled }
                        ) {
                            selectedDictFilter = null
                        }
                        refreshDictChips()
                        performSearch(searchInput.text.toString(), openFirstIfExact = false)
                        statusText.text = "Active entries: $activeEntryCount"
                    }
                }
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
