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
    }

    private lateinit var reader: ReaderView
    private lateinit var hint: TextView
    private lateinit var tvPage: TextView
    private lateinit var tvZoom: TextView
    private lateinit var swPointer: SwitchCompat
    private lateinit var swLens: SwitchCompat
    private lateinit var seekZoom: SeekBar
    private lateinit var prefs: SharedPreferences

    // Renderer e descritor só são usados na thread "io".
    private val io = Executors.newSingleThreadExecutor()
    private var renderer: PdfRenderer? = null
    private var pfd: ParcelFileDescriptor? = null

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
                openPdf(uri, null)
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

        // Restaurar configurações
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

        // Listeners
        swPointer.setOnCheckedChangeListener { _, on ->
            reader.pointerMode = on
            prefs.edit().putBoolean("pointer", on).apply()
        }
        swLens.setOnCheckedChangeListener { _, on ->
            reader.lensEnabled = on
            prefs.edit().putBoolean("lens", on).apply()
        }
        reader.onLensToggled = { on ->
            swLens.isChecked = on
        }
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

        // Abrir arquivo: "Abrir com" ou último documento
        val viewUri = intent?.data
        if (viewUri != null) {
            openPdf(viewUri, null)
        } else {
            prefs.getString("last_uri", null)?.let { openPdf(Uri.parse(it), null) }
        }
    }

    private fun zoomLabel(z: Float) = String.format("%.1fx", z)

    private fun pageKey(uri: Uri) = "page_" + uri.toString().hashCode()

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

    private fun closeRenderer() {
        try { renderer?.close() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        renderer = null
        pfd = null
    }

    private fun openPdf(uri: Uri, startPage: Int?) {
        io.execute {
            try {
                closeRenderer()
                val fd = contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IllegalStateException("sem descritor")
                val r = PdfRenderer(fd)
                pfd = fd
                renderer = r
                val count = r.pageCount
                runOnUiThread {
                    currentUri = uri
                    pageCount = count
                    prefs.edit().putString("last_uri", uri.toString()).apply()
                    supportActionBar?.subtitle = displayName(uri)
                    hint.visibility = View.GONE
                    goToPage(startPage ?: prefs.getInt(pageKey(uri), 0))
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Não foi possível abrir o PDF (arquivo inválido, protegido por senha ou sem permissão).",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun goToPage(index: Int) {
        if (pageCount == 0) return
        val p = index.coerceIn(0, pageCount - 1)
        currentPage = p
        tvPage.text = "${p + 1} / $pageCount"
        currentUri?.let { prefs.edit().putInt(pageKey(it), p).apply() }

        val id = ++requestId
        val targetW = (resources.displayMetrics.widthPixels * 2.5f).toInt().coerceIn(1200, 2800)
        io.execute {
            if (id != requestId) return@execute
            val r = renderer ?: return@execute
            try {
                val page = r.openPage(p)
                var w = targetW
                var h = (w.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
                if (h > 5000) {
                    w = (w * 5000f / h).toInt().coerceAtLeast(1)
                    h = 5000
                }
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                page.close()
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
            R.id.action_open -> openDoc.launch(arrayOf("application/pdf"))
            R.id.action_theme -> choose(
                "Tema", arrayOf("Claro", "Escuro", "Sépia"), prefs.getInt("theme", 0)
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
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> { goToPage(currentPage + 1); true }
            KeyEvent.KEYCODE_VOLUME_UP -> { goToPage(currentPage - 1); true }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        io.execute { closeRenderer() }
        io.shutdown()
    }
}
