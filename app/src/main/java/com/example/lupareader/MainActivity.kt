package com.example.lupareader

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.InputType
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.GridView
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.math.roundToInt

private fun SeekBar.onChange(cb: (Int) -> Unit) {
    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = cb(p)
        override fun onStartTrackingTouch(s: SeekBar?) {}
        override fun onStopTrackingTouch(s: SeekBar?) {}
    })
}

class MainActivity : AppCompatActivity() {

    class Recent(val uri: String, val name: String, val type: String)

    companion object {
        private val LENS_SIZES = floatArrayOf(70f, 90f, 120f)
        private val SENSITIVITIES = floatArrayOf(1f, 1.5f, 2.5f, 4f)
    }

    private lateinit var reader: ReaderView
    private lateinit var hint: TextView
    private lateinit var tvPage: TextView
    private lateinit var tvZoom: TextView
    private lateinit var swPointer: SwitchCompat
    private lateinit var swLens: SwitchCompat
    private lateinit var seekZoom: SeekBar
    private lateinit var seekPage: SeekBar
    private lateinit var home: View
    private lateinit var bottomBar: View
    private lateinit var emptyView: View
    private lateinit var warmOverlay: View
    private lateinit var dimOverlay: View
    private lateinit var prefs: SharedPreferences
    private lateinit var adapter: RecentAdapter

    // Estes três só são usados na thread "io".
    private val io = Executors.newSingleThreadExecutor()
    private var renderer: PdfRenderer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var epub: EpubBook? = null

    private val covers = HashMap<String, Bitmap>()
    private var homeVisible = true
    private var isEpub = false
    private var pageCount = 0
    private var currentPage = 0
    private var currentUri: Uri? = null
    @Volatile private var requestId = 0

    private val openDoc =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {
                }
                openDocument(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("lupa", MODE_PRIVATE)

        reader = findViewById(R.id.reader)
        hint = findViewById(R.id.hint)
        tvPage = findViewById(R.id.tvPage)
        tvZoom = findViewById(R.id.tvZoom)
        swPointer = findViewById(R.id.swPointer)
        swLens = findViewById(R.id.swLens)
        seekZoom = findViewById(R.id.seekZoom)
        seekPage = findViewById(R.id.seekPage)
        home = findViewById(R.id.home)
        bottomBar = findViewById(R.id.bottomBar)
        emptyView = findViewById(R.id.emptyView)
        warmOverlay = findViewById(R.id.warmOverlay)
        dimOverlay = findViewById(R.id.dimOverlay)

        reader.themeMode = prefs.getInt("theme", 0)
        reader.lensStyle = ReaderView.LensStyle.values()[prefs.getInt("style", 0)]
        reader.lensRadiusDp = LENS_SIZES[prefs.getInt("size", 1)]
        reader.sensitivity = SENSITIVITIES[prefs.getInt("sens", 1)]
        reader.pointerMode = prefs.getBoolean("pointer", true)
        reader.lensEnabled = prefs.getBoolean("lens", true)
        val zoom = prefs.getFloat("zoom", 2.5f)
        reader.lensZoom = zoom
        swPointer.isChecked = reader.pointerMode
        swLens.isChecked = reader.lensEnabled
        seekZoom.progress = ((zoom - 1.5f) * 10).roundToInt().coerceIn(0, 35)
        tvZoom.text = zoomLabel(zoom)

        swPointer.setOnCheckedChangeListener { _, on ->
            reader.pointerMode = on
            prefs.edit().putBoolean("pointer", on).apply()
        }
        swLens.setOnCheckedChangeListener { _, on ->
            reader.lensEnabled = on
            prefs.edit().putBoolean("lens", on).apply()
        }
        reader.onLensToggled = { on -> swLens.isChecked = on }
        seekZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                val z = 1.5f + p * 0.1f
                reader.lensZoom = z
                tvZoom.text = zoomLabel(z)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}

            override fun onStopTrackingTouch(sb: SeekBar?) {
                prefs.edit().putFloat("zoom", 1.5f + (sb?.progress ?: 10) * 0.1f).apply()
            }
        })
        seekPage.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) goToPage(p)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        reader.onPageSwipe = { dir -> goToPage(currentPage + dir) }
        reader.onTap = {
            if (prefs.getBoolean("fullscreen", false) && !homeVisible) {
                prefs.edit().putBoolean("fullscreen", false).apply()
                applyChrome()
            }
        }
        findViewById<Button>(R.id.btnPrev).setOnClickListener { goToPage(currentPage - 1) }
        findViewById<Button>(R.id.btnNext).setOnClickListener { goToPage(currentPage + 1) }
        tvPage.setOnClickListener { askPage() }

        // Tela inicial
        adapter = RecentAdapter()
        val grid = findViewById<GridView>(R.id.grid)
        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, pos, _ ->
            openDocument(Uri.parse(adapter.items[pos].uri))
        }
        grid.setOnItemLongClickListener { _, _, pos, _ ->
            confirmRemove(adapter.items[pos])
            true
        }
        findViewById<Button>(R.id.btnOpenFile).setOnClickListener { launchPicker() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!homeVisible && pageCount > 0) showHome() else finish()
            }
        })

        applyFilters()
        showHome()

        // "Abrir com": entra direto no documento (depois do primeiro layout).
        reader.post { intent?.data?.let { openDocument(it) } }
    }

    // ---------- Utilidades ----------

    private fun zoomLabel(z: Float) = String.format("%.1fx", z)

    private fun pageKey(uri: Uri) = "page_" + uri.toString().hashCode()
    private fun fracKeyS(s: String) = "frac_" + s.hashCode()
    private fun fracKey(uri: Uri) = fracKeyS(uri.toString())

    private fun coverFile(uriStr: String) = File(filesDir, "covers/" + uriStr.hashCode() + ".jpg")

    private fun targetWidth() =
        (resources.displayMetrics.widthPixels * 2.5f).toInt().coerceIn(1200, 2800)

    private fun displayName(uri: Uri): String? = try {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0) c.getString(i) else null
            } else null
        }
    } catch (e: Exception) {
        null
    }

    private fun epubFont() = prefs.getInt("epub_font", 17).toFloat()
    private fun epubSpacing() = prefs.getInt("epub_spacing", 130) / 100f
    private fun epubLines() = prefs.getInt("epub_lines", 0)

    /** ZIP começa com "PK"; PDF começa com "%PDF". */
    private fun looksLikeEpub(uri: Uri): Boolean {
        val head = ByteArray(4)
        contentResolver.openInputStream(uri)?.use { it.read(head) }
        return head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
    }

    private fun closeDocs() {
        try { renderer?.close() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        try { epub?.close() } catch (_: Exception) {}
        renderer = null
        pfd = null
        epub = null
    }

    // ---------- Recentes e tela inicial ----------

    private fun loadRecents(): List<Recent> {
        val out = ArrayList<Recent>()
        try {
            val arr = JSONArray(prefs.getString("recents", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Recent(o.getString("uri"), o.optString("name", "Documento"), o.optString("type", "PDF")))
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun saveRecents(list: List<Recent>) {
        val arr = JSONArray()
        for (r in list.take(30)) {
            arr.put(JSONObject().put("uri", r.uri).put("name", r.name).put("type", r.type))
        }
        prefs.edit().putString("recents", arr.toString()).apply()
    }

    private fun addRecent(uri: Uri, name: String, type: String) {
        val list = ArrayList(loadRecents().filter { it.uri != uri.toString() })
        list.add(0, Recent(uri.toString(), name, type))
        saveRecents(list)
    }

    private fun confirmRemove(r: Recent) {
        AlertDialog.Builder(this)
            .setTitle("Remover da lista?")
            .setMessage(r.name)
            .setPositiveButton("Remover") { _, _ ->
                saveRecents(loadRecents().filter { it.uri != r.uri })
                coverFile(r.uri).delete()
                showHome()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showHome() {
        homeVisible = true
        covers.clear()
        adapter.items = loadRecents()
        adapter.notifyDataSetChanged()
        emptyView.visibility = if (adapter.items.isEmpty()) View.VISIBLE else View.GONE
        home.visibility = View.VISIBLE
        supportActionBar?.subtitle = null
        applyChrome()
    }

    private fun hideHome() {
        homeVisible = false
        home.visibility = View.GONE
        applyChrome()
    }

    /** Esconde/mostra a barra superior, a inferior e as barras do sistema. */
    private fun applyChrome() {
        val hide = prefs.getBoolean("fullscreen", false) && !homeVisible
        bottomBar.visibility = if (hide) View.GONE else View.VISIBLE
        if (hide) supportActionBar?.hide() else supportActionBar?.show()
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (hide) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyChrome()
    }

    private fun launchPicker() {
        openDoc.launch(arrayOf("application/pdf", "application/epub+zip", "application/octet-stream"))
    }

    private inner class RecentAdapter : BaseAdapter() {
        var items: List<Recent> = emptyList()

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_recent, parent, false)
            val r = items[position]
            val iv = v.findViewById<ImageView>(R.id.cover)
            val label = v.findViewById<TextView>(R.id.coverLabel)

            var bmp = covers[r.uri]
            if (bmp == null) {
                val f = coverFile(r.uri)
                if (f.exists()) {
                    bmp = BitmapFactory.decodeFile(f.path)
                    if (bmp != null) covers[r.uri] = bmp
                }
            }
            iv.setImageBitmap(bmp)
            label.visibility = if (bmp == null) View.VISIBLE else View.GONE
            label.text = r.type
            v.findViewById<TextView>(R.id.title).text = r.name
            val pct = (prefs.getFloat(fracKeyS(r.uri), 0f) * 100).roundToInt()
            v.findViewById<TextView>(R.id.progress).text = "${r.type} · $pct% lido"
            return v
        }
    }

    // ---------- Abrir e renderizar ----------

    private fun writeCover(uri: Uri, bmp: Bitmap?) {
        if (bmp == null) return
        try {
            val f = coverFile(uri.toString())
            f.parentFile?.mkdirs()
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        } catch (_: Exception) {
        }
    }

    private fun pdfCover(r: PdfRenderer): Bitmap? = try {
        val pg = r.openPage(0)
        try {
            val w = 360
            val h = (w.toFloat() * pg.height / pg.width).toInt().coerceIn(1, 900)
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            b.eraseColor(Color.WHITE)
            pg.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            b
        } finally {
            pg.close()
        }
    } catch (e: Exception) {
        null
    }

    private fun openDocument(uri: Uri) {
        val vw = reader.width
        val vh = reader.height
        val targetW = targetWidth()
        val unit = targetW / resources.displayMetrics.widthPixels.toFloat()
        val font = epubFont()
        val spacing = epubSpacing()
        val lines = epubLines()

        io.execute {
            try {
                closeDocs()
                val asEpub = looksLikeEpub(uri)
                val count: Int
                if (asEpub) {
                    runOnUiThread {
                        Toast.makeText(this, "Abrindo livro…", Toast.LENGTH_SHORT).show()
                    }
                    val ratio = if (vw > 0 && vh > 0) vh.toFloat() / vw else 1.6f
                    val pageH = (targetW * ratio).toInt().coerceIn(targetW, 5000)
                    val book = EpubBook(this, uri, targetW, pageH, unit)
                    book.paginate(font, spacing, lines)
                    if (book.pageCount == 0) {
                        book.close()
                        throw IllegalStateException("livro vazio")
                    }
                    epub = book
                    count = book.pageCount
                    if (!coverFile(uri.toString()).exists()) writeCover(uri, book.coverBitmap(360))
                } else {
                    val fd = contentResolver.openFileDescriptor(uri, "r")
                        ?: throw IllegalStateException("sem descritor")
                    val r = PdfRenderer(fd)
                    pfd = fd
                    renderer = r
                    count = r.pageCount
                    if (!coverFile(uri.toString()).exists()) writeCover(uri, pdfCover(r))
                }
                runOnUiThread {
                    isEpub = asEpub
                    currentUri = uri
                    pageCount = count
                    seekPage.max = (count - 1).coerceAtLeast(1)
                    prefs.edit().putString("last_uri", uri.toString()).apply()
                    val name = displayName(uri) ?: "Documento"
                    addRecent(uri, name, if (asEpub) "EPUB" else "PDF")
                    supportActionBar?.subtitle = name
                    hint.visibility = View.GONE
                    hideHome()
                    val start = if (asEpub) {
                        (prefs.getFloat(fracKey(uri), 0f) * (count - 1)).roundToInt()
                    } else {
                        prefs.getInt(pageKey(uri), 0)
                    }
                    goToPage(start)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    pageCount = 0
                    currentUri = null
                    Toast.makeText(
                        this,
                        "Não foi possível abrir o arquivo (inválido, protegido ou sem permissão).",
                        Toast.LENGTH_LONG
                    ).show()
                    showHome()
                }
            }
        }
    }

    private fun renderPdf(p: Int, targetW: Int): Bitmap? {
        val r = renderer ?: return null
        val page = r.openPage(p)
        try {
            var w = targetW
            var h = (w.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
            if (h > 5000) {
                w = (w * 5000f / h).toInt().coerceAtLeast(1)
                h = 5000
            }
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bmp
        } finally {
            page.close()
        }
    }

    private fun goToPage(index: Int) {
        if (pageCount == 0) return
        val p = index.coerceIn(0, pageCount - 1)
        currentPage = p
        tvPage.text = "${p + 1} / $pageCount"
        if (seekPage.progress != p) seekPage.progress = p
        currentUri?.let {
            prefs.edit()
                .putInt(pageKey(it), p)
                .putFloat(fracKey(it), if (pageCount > 1) p.toFloat() / (pageCount - 1) else 0f)
                .apply()
        }

        val id = ++requestId
        val targetW = targetWidth()
        io.execute {
            if (id != requestId) return@execute
            try {
                val book = epub
                val bmp = (if (book != null) book.render(p) else renderPdf(p, targetW))
                    ?: return@execute
                runOnUiThread {
                    if (id == requestId) reader.setBitmap(bmp) else bmp.recycle()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Erro ao renderizar a página.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** Repagina o EPUB (nova fonte/espaçamento/linhas) mantendo a posição aproximada. */
    private fun reflow() {
        val frac = if (pageCount > 1) currentPage.toFloat() / (pageCount - 1) else 0f
        val font = epubFont()
        val spacing = epubSpacing()
        val lines = epubLines()
        Toast.makeText(this, "Reorganizando páginas…", Toast.LENGTH_SHORT).show()
        io.execute {
            val book = epub ?: return@execute
            book.paginate(font, spacing, lines)
            val n = book.pageCount
            runOnUiThread {
                pageCount = n
                seekPage.max = (n - 1).coerceAtLeast(1)
                goToPage((frac * (n - 1)).roundToInt())
            }
        }
    }

    // ---------- Diálogos ----------

    private fun askPage() {
        if (pageCount == 0) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1 a $pageCount"
        }
        AlertDialog.Builder(this)
            .setTitle("Ir para a página")
            .setView(input)
            .setPositiveButton("Ir") { _, _ ->
                input.text.toString().toIntOrNull()?.let { goToPage(it - 1) }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun choose(title: String, items: Array<String>, current: Int, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(items, current) { d, which ->
                onPick(which)
                d.dismiss()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun applyFilters() {
        val warm = prefs.getInt("warm", 0)
        val dim = prefs.getInt("dim", 0)
        warmOverlay.setBackgroundColor(Color.argb((warm * 1.28f).toInt(), 255, 120, 0))
        dimOverlay.setBackgroundColor(Color.argb((dim * 2.55f).toInt(), 0, 0, 0))
        val b = prefs.getInt("bright", -1)
        val lp = window.attributes
        lp.screenBrightness = if (b < 0) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else b / 100f
        window.attributes = lp
    }

    private fun showFilters() {
        val v = layoutInflater.inflate(R.layout.dialog_filters, null)
        val sbWarm = v.findViewById<SeekBar>(R.id.sbWarm)
        val sbDim = v.findViewById<SeekBar>(R.id.sbDim)
        val sbBright = v.findViewById<SeekBar>(R.id.sbBright)
        val swSys = v.findViewById<SwitchCompat>(R.id.swSys)
        val tvWarm = v.findViewById<TextView>(R.id.tvWarm)
        val tvDim = v.findViewById<TextView>(R.id.tvDim)
        val tvBright = v.findViewById<TextView>(R.id.tvBright)

        val b0 = prefs.getInt("bright", -1)
        sbWarm.progress = prefs.getInt("warm", 0)
        sbDim.progress = prefs.getInt("dim", 0)
        swSys.isChecked = b0 < 0
        sbBright.progress = if (b0 < 0) 50 else b0
        sbBright.isEnabled = b0 >= 0

        fun labels() {
            tvWarm.text = "Luz quente (menos luz azul): ${sbWarm.progress}%"
            tvDim.text = "Escurecer a tela: ${sbDim.progress}%"
            tvBright.text = if (swSys.isChecked) "Brilho: do sistema" else "Brilho: ${sbBright.progress}%"
        }

        sbWarm.onChange {
            prefs.edit().putInt("warm", it).apply()
            applyFilters(); labels()
        }
        sbDim.onChange {
            prefs.edit().putInt("dim", it).apply()
            applyFilters(); labels()
        }
        sbBright.onChange {
            if (!swSys.isChecked) {
                prefs.edit().putInt("bright", it.coerceAtLeast(1)).apply()
                applyFilters()
            }
            labels()
        }
        swSys.setOnCheckedChangeListener { _, sys ->
            sbBright.isEnabled = !sys
            prefs.edit().putInt("bright", if (sys) -1 else sbBright.progress.coerceAtLeast(1)).apply()
            applyFilters(); labels()
        }
        v.findViewById<Button>(R.id.btnNight).setOnClickListener {
            sbWarm.progress = 60; sbDim.progress = 20
        }
        v.findViewById<Button>(R.id.btnPaper).setOnClickListener {
            sbWarm.progress = 25; sbDim.progress = 0
        }
        v.findViewById<Button>(R.id.btnOff).setOnClickListener {
            sbWarm.progress = 0; sbDim.progress = 0
        }
        labels()

        AlertDialog.Builder(this)
            .setTitle("Filtros de tela")
            .setView(v)
            .setPositiveButton("Fechar", null)
            .show()
    }

    private fun showEpubSettings() {
        val v = layoutInflater.inflate(R.layout.dialog_epub, null)
        val sbFont = v.findViewById<SeekBar>(R.id.sbFont)
        val sbSpacing = v.findViewById<SeekBar>(R.id.sbSpacing)
        val sbLines = v.findViewById<SeekBar>(R.id.sbLines)
        val tvFont = v.findViewById<TextView>(R.id.tvFont)
        val tvSpacing = v.findViewById<TextView>(R.id.tvSpacing)
        val tvLines = v.findViewById<TextView>(R.id.tvLines)

        sbFont.progress = (prefs.getInt("epub_font", 17) - 12).coerceIn(0, 24)
        sbSpacing.progress = (prefs.getInt("epub_spacing", 130) - 100).coerceIn(0, 100)
        val l0 = epubLines()
        sbLines.progress = if (l0 == 0) 0 else (l0 - 7).coerceIn(1, 33)

        fun labels() {
            tvFont.text = "Tamanho da fonte: ${12 + sbFont.progress} sp"
            tvSpacing.text = "Espaçamento entre linhas: " + String.format("%.2f", 1f + sbSpacing.progress / 100f) + "x"
            tvLines.text = if (sbLines.progress == 0) {
                "Linhas por página: automático"
            } else {
                "Linhas por página: ${sbLines.progress + 7}"
            }
            sbSpacing.isEnabled = sbLines.progress == 0
        }
        sbFont.onChange { labels() }
        sbSpacing.onChange { labels() }
        sbLines.onChange { labels() }
        labels()

        AlertDialog.Builder(this)
            .setTitle("Layout do EPUB")
            .setView(v)
            .setPositiveButton("Aplicar") { _, _ ->
                prefs.edit()
                    .putInt("epub_font", 12 + sbFont.progress)
                    .putInt("epub_spacing", 100 + sbSpacing.progress)
                    .putInt("epub_lines", if (sbLines.progress == 0) 0 else sbLines.progress + 7)
                    .apply()
                if (isEpub && pageCount > 0) reflow()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ---------- Menu e teclas ----------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_open -> launchPicker()
            R.id.action_home -> showHome()
            R.id.action_bars -> {
                prefs.edit().putBoolean("fullscreen", true).apply()
                applyChrome()
                Toast.makeText(this, "Toque na tela para mostrar as barras", Toast.LENGTH_SHORT).show()
            }
            R.id.action_filters -> showFilters()
            R.id.action_epub -> showEpubSettings()
            R.id.action_theme -> choose(
                "Tema da página", arrayOf("Claro", "Escuro", "Sépia"), prefs.getInt("theme", 0)
            ) {
                reader.themeMode = it
                prefs.edit().putInt("theme", it).apply()
            }
            R.id.action_style -> choose(
                "Estilo da lupa",
                arrayOf("Flutuante (círculo no ponteiro)", "Fixa (faixa no topo/rodapé)"),
                prefs.getInt("style", 0)
            ) {
                reader.lensStyle = ReaderView.LensStyle.values()[it]
                prefs.edit().putInt("style", it).apply()
            }
            R.id.action_size -> choose(
                "Tamanho da lupa", arrayOf("Pequena", "Média", "Grande"), prefs.getInt("size", 1)
            ) {
                reader.lensRadiusDp = LENS_SIZES[it]
                prefs.edit().putInt("size", it).apply()
            }
            R.id.action_sens -> choose(
                "Sensibilidade do ponteiro",
                arrayOf("Baixa", "Média", "Alta", "Muito alta"),
                prefs.getInt("sens", 1)
            ) {
                reader.sensitivity = SENSITIVITIES[it]
                prefs.edit().putInt("sens", it).apply()
            }
            R.id.action_fit -> reader.resetView()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (homeVisible) return super.onKeyDown(keyCode, event)
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> { goToPage(currentPage + 1); true }
            KeyEvent.KEYCODE_VOLUME_UP -> { goToPage(currentPage - 1); true }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        io.execute { closeDocs() }
        io.shutdown()
    }
}
