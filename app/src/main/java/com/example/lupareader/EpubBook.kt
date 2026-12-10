package com.example.lupareader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.text.Html
import android.text.Layout
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ImageSpan
import android.util.LruCache
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.Closeable
import java.io.File
import java.io.StringReader
import java.util.zip.ZipFile

/**
 * Leitor simples de EPUB: lê o ZIP, segue a ordem do "spine", converte o XHTML em texto
 * formatado, pagina e desenha cada página em um bitmap (mesmo pipeline do PDF).
 */
class EpubBook(
    private val context: Context,
    uri: Uri,
    private val pageW: Int,
    private val pageH: Int,
    private val unit: Float
) : Closeable {

    private class PageRef(val chapter: Int, val top: Int, val bottom: Int)

    private val density = context.resources.displayMetrics.density
    private val margin = (24f * density * unit).toInt()
    private val contentW = pageW - 2 * margin
    private val contentH = pageH - 2 * margin

    private val file = File(context.cacheDir, "current.epub")
    private val zip: ZipFile
    private val texts = ArrayList<Spanned>()
    private val layouts = ArrayList<StaticLayout>()
    private val pages = ArrayList<PageRef>()
    private val imageCache = object : LruCache<String, Bitmap>(3) {
        override fun sizeOf(key: String, value: Bitmap) = 1
    }
    private var coverPath: String? = null

    val pageCount: Int get() = pages.size

    init {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("não foi possível ler o arquivo")
        input.use { i -> file.outputStream().use { o -> i.copyTo(o) } }
        zip = ZipFile(file)
        load()
    }

    // ---------- Leitura do arquivo ----------

    private fun local(name: String?) = name?.substringAfter(':') ?: ""

    private fun xml(text: String): XmlPullParser =
        Xml.newPullParser().apply { setInput(StringReader(text)) }

    private fun entry(path: String) =
        zip.getEntry(path) ?: zip.entries().asSequence()
            .firstOrNull { it.name.equals(path, ignoreCase = true) }

    private fun readText(path: String): String? {
        val e = entry(path) ?: return null
        return zip.getInputStream(e).use { it.readBytes() }
            .toString(Charsets.UTF_8).removePrefix("\uFEFF")
    }

    private fun resolve(dir: String, rel: String): String {
        val parts = ArrayList<String>()
        val full = when {
            rel.startsWith("/") -> rel.removePrefix("/")
            dir.isEmpty() -> rel
            else -> "$dir/$rel"
        }
        for (seg in full.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> { if (parts.isNotEmpty()) parts.removeAt(parts.size - 1) }
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    private fun load() {
        val container = readText("META-INF/container.xml")
            ?: throw IllegalStateException("EPUB inválido")
        var opf: String? = null
        run {
            val p = xml(container)
            var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG && local(p.name) == "rootfile") {
                    opf = p.getAttributeValue(null, "full-path")
                    break
                }
                ev = p.next()
            }
        }
        val opfPath = opf ?: throw IllegalStateException("EPUB sem OPF")
        val opfText = readText(opfPath) ?: throw IllegalStateException("EPUB sem OPF")
        val opfDir = opfPath.substringBeforeLast('/', "")

        val manifest = HashMap<String, String>()
        var coverId: String? = null
        var coverHref: String? = null
        val spine = ArrayList<String>()
        val q = xml(opfText)
        var ev = q.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                when (local(q.name)) {
                    "item" -> {
                        val id = q.getAttributeValue(null, "id")
                        val href = q.getAttributeValue(null, "href")
                        if (id != null && href != null) manifest[id] = href
                        val props = q.getAttributeValue(null, "properties")
                        if (href != null && props != null && props.contains("cover-image")) coverHref = href
                    }
                    "meta" -> {
                        if (q.getAttributeValue(null, "name") == "cover") {
                            coverId = q.getAttributeValue(null, "content")
                        }
                    }
                    "itemref" -> {
                        val ref = q.getAttributeValue(null, "idref")
                        if (ref != null) spine.add(ref)
                    }
                }
            }
            ev = q.next()
        }

        val coverRef = coverHref ?: coverId?.let { manifest[it] }
        if (coverRef != null) {
            coverPath = resolve(opfDir, Uri.decode(coverRef.substringBefore('#')))
        }

        for (id in spine) {
            val href = manifest[id] ?: continue
            val path = resolve(opfDir, Uri.decode(href.substringBefore('#')))
            val raw = readText(path) ?: continue
            val sp = toSpanned(raw, path)
            val blank = sp.toString().isBlank() &&
                sp.getSpans(0, sp.length, ImageSpan::class.java).isEmpty()
            if (!blank) texts.add(sp)
        }
    }

    private fun toSpanned(raw: String, chapterPath: String): Spanned {
        var h = Regex("<\\?xml.*?\\?>", RegexOption.DOT_MATCHES_ALL).replace(raw, "")
        val opts = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        val body = Regex("<body[^>]*>(.*)</body>", opts).find(h)?.groupValues?.get(1) ?: h
        h = Regex("<(style|script)[^>]*>.*?</\\1>", opts).replace(body, "")
        // Capas em SVG: <image xlink:href="..."> vira <img src="...">
        h = Regex("<image[^>]*?href\\s*=\\s*[\"']([^\"']+)[\"'][^>]*?>", RegexOption.IGNORE_CASE)
            .replace(h) { "<img src=\"" + it.groupValues[1] + "\"/>" }
        val getter = Html.ImageGetter { src -> imageFor(chapterPath, src) }
        return Html.fromHtml(h, Html.FROM_HTML_MODE_COMPACT, getter, null)
    }

    // ---------- Imagens ----------

    private fun imageFor(chapterPath: String, src: String?): Drawable {
        val blank = ColorDrawable(Color.TRANSPARENT).apply { setBounds(0, 0, 1, 1) }
        if (src == null || src.startsWith("data:") || src.startsWith("http")) return blank
        val path = resolve(chapterPath.substringBeforeLast('/', ""), Uri.decode(src.substringBefore('#')))
        val e = entry(path) ?: return blank
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        zip.getInputStream(e).use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0 || o.outHeight <= 0) return blank
        val sc = minOf(1f, contentW.toFloat() / o.outWidth, 0.9f * contentH / o.outHeight)
        val d = LazyImage(this, path)
        d.setBounds(
            0, 0,
            (o.outWidth * sc).toInt().coerceAtLeast(1),
            (o.outHeight * sc).toInt().coerceAtLeast(1)
        )
        return d
    }

    internal fun bitmap(path: String, maxW: Int): Bitmap? {
        imageCache.get(path)?.let { return it }
        val e = entry(path) ?: return null
        val data = zip.getInputStream(e).use { it.readBytes() }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= maxW) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        val b = BitmapFactory.decodeByteArray(data, 0, data.size, o2) ?: return null
        imageCache.put(path, b)
        return b
    }

    private class LazyImage(val book: EpubBook, val path: String) : Drawable() {
        private val p = Paint(Paint.FILTER_BITMAP_FLAG)
        override fun draw(canvas: Canvas) {
            val b = book.bitmap(path, bounds.width()) ?: return
            canvas.drawBitmap(b, null, bounds, p)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    // ---------- Paginação e desenho ----------

    fun paginate(fontSp: Float, spacing: Float, lines: Int) {
        layouts.clear()
        pages.clear()
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            linkColor = 0xFF1565C0.toInt()
            typeface = Typeface.SERIF
            textSize = fontSp * density * unit
        }
        val fm = paint.fontMetrics
        val base = (fm.descent - fm.ascent).coerceAtLeast(1f)
        // Com número fixo de linhas, o espaçamento é calculado para preencher a página.
        val mult = if (lines > 0) {
            (contentH.toFloat() / (lines * base) * 0.99f).coerceIn(1f, 4f)
        } else {
            spacing
        }
        for ((ci, t) in texts.withIndex()) {
            val layout = StaticLayout.Builder.obtain(t, 0, t.length, paint, contentW)
                .setLineSpacing(0f, mult)
                .setIncludePad(false)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NORMAL)
                .build()
            layouts.add(layout)
            var line = 0
            while (line < layout.lineCount) {
                val startTop = layout.getLineTop(line)
                var end = line
                while (end < layout.lineCount && layout.getLineBottom(end) - startTop <= contentH) end++
                if (end == line) end = line + 1
                pages.add(PageRef(ci, startTop, layout.getLineBottom(end - 1)))
                line = end
            }
        }
    }

    /** Capa do livro (miniatura) ou null se o EPUB não declara uma capa. */
    fun coverBitmap(width: Int): Bitmap? {
        val path = coverPath ?: return null
        val b = bitmap(path, width * 2) ?: return null
        if (b.width <= 0) return null
        val h = (width.toFloat() * b.height / b.width).toInt().coerceIn(1, 900)
        return Bitmap.createScaledBitmap(b, width, h, true)
    }

    fun render(p: Int): Bitmap {
        val bmp = Bitmap.createBitmap(pageW, pageH, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        val ref = pages[p.coerceIn(0, pages.size - 1)]
        val c = Canvas(bmp)
        c.translate(margin.toFloat(), margin - ref.top.toFloat())
        c.clipRect(0f, ref.top.toFloat(), contentW.toFloat(), ref.bottom.toFloat())
        layouts[ref.chapter].draw(c)
        return bmp
    }

    override fun close() {
        try { zip.close() } catch (_: Exception) {}
        file.delete()
    }
}
