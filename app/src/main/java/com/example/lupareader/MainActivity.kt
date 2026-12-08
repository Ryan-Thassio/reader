package com.example.lupareader

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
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
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        private val LENS_SIZES = floatArrayOf(70f, 90f, 120f)
        private val SENSITIVITIES = floatArrayOf(1f, 1.5f, 2.5f, 4f)
        private val FONT_SIZES = floatArrayOf(14f, 17f, 20f, 24f, 28f)
    }

    private lateinit var reader: ReaderView
    private lateinit var hint: TextView
    private lateinit var tvPage: TextView
    private lateinit var tvZoom: TextView
    private lateinit var swPointer: SwitchCompat
    private lateinit var swLens: SwitchCompat
    private lateinit var seekZoom: SeekBar
    private lateinit var prefs: SharedPreferences

    // Estes três só são usados na thread "io".
    private val io = Executors.newSingleThreadExecutor()
    private var renderer: PdfRenderer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var epub: EpubBook? = null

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
        reader.onPageSwipe = { dir -> goToPage(currentPage + dir) }
        findViewById<Button>(R.id.btnPrev).setOnClickListener { goToPage(currentPage - 1) }
        findViewById<Button>(R.id.btnNext).setOnClickListener { goToPage(currentPage + 1) }
        tvPage.setOnClickListener { askPage() }

        // Abre depois do primeiro layout, para o EPUB usar a proporção real da tela.
        reader.post {
            val viewUri = intent?.data
            if (viewUri != null) {
                openDocument(viewUri)
            } else {
                prefs.getString("last_uri", null)?.let { openDocument(Uri.parse(it)) }
            }
        }
    }

    private fun zoomLabel(z: Float) = String.format("%.1fx", z)

    private fun pageKey(uri: Uri) = "page_" + uri.toString().hashCode()
    private fun fracKey(uri: Uri) = "frac_" + uri.toString().hashCode()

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

    private fun openDocument(uri: Uri) {
        val vw = reader.width
        val vh = reader.height
        val targetW = targetWidth()
        val unit = targetW / resources.displayMetrics.widthPixels.toFloat()
        val fontSp = FONT_SIZES[prefs.getInt("epubfont", 1)]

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
                    book.paginate(fontSp)
                    if (book.pageCount == 0) {
                        book.close()
                        throw IllegalStateException("livro vazio")
                    }
                    epub = book
                    count = book.pageCount
                } else {
                    val fd = contentResolver.openFileDescriptor(uri, "r")
                        ?: throw IllegalStateException("sem descritor")
                    val r = PdfRenderer(fd)
                    pfd = fd
                    renderer = r
                    count = r.pageCount
                }
                runOnUiThread {
                    isEpub = asEpub
                    currentUri = uri
                    pageCount = count
                    prefs.edit().putString("last_uri", uri.toString()).apply()
                    supportActionBar?.subtitle = displayName(uri)
                    hint.visibility = View.GONE
                    val start = if (asEpub) {
                        (prefs.getFloat(fracKey(uri), 0f) * (count - 1)).roundToInt()
                    } else {
                        prefs.getInt(pageKey(uri), 0)
                    }
                    goToPage(start)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Não foi possível abrir o arquivo (inválido, protegido ou sem permissão).",
                        Toast.LENGTH_LONG
                    ).show()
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

    /** Repagina o EPUB (novo tamanho de fonte) mantendo a posição aproximada. */
    private fun reflow() {
        val frac = if (pageCount > 1) currentPage.toFloat() / (pageCount - 1) else 0f
        val fontSp = FONT_SIZES[prefs.getInt("epubfont", 1)]
        Toast.makeText(this, "Reorganizando páginas…", Toast.LENGTH_SHORT).show()
        io.execute {
            val book = epub ?: return@execute
            book.paginate(fontSp)
            val n = book.pageCount
            runOnUiThread {
                pageCount = n
                goToPage((frac * (n - 1)).roundToInt())
            }
        }
    }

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

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_open -> openDoc.launch(
                arrayOf("application/pdf", "application/epub+zip", "application/octet-stream")
            )
            R.id.action_theme -> choose(
                "Tema", arrayOf("Claro", "Escuro", "Sépia"), prefs.getInt("theme", 0)
            ) {
                reader.themeMode = it
                prefs.edit().putInt("theme", it).apply()
            }
            R.id.action_font -> {
                if (!isEpub) {
                    Toast.makeText(this, "Disponível apenas para EPUB.", Toast.LENGTH_SHORT).show()
                } else {
                    choose(
                        "Tamanho da fonte",
                        arrayOf("Pequena", "Média", "Grande", "Muito grande", "Enorme"),
                        prefs.getInt("epubfont", 1)
                    ) {
                        prefs.edit().putInt("epubfont", it).apply()
                        reflow()
                    }
                }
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
