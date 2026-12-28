package de.autoknigge.pdfwerkstatt

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import java.util.concurrent.Executors

/** Werkzeuge für eine einzelne PDF: Aufteilen, Verkleinern, zu Bildern, Passwort & Metadaten. */
class ToolActivity : AppCompatActivity() {

    enum class Mode(val title: String, val action: String, val actionSub: String) {
        SPLIT("PDF aufteilen", "Aufteilen", "Teile in „Downloads/PDF-Profi Werkstatt“"),
        COMPRESS("PDF verkleinern", "Verkleinern", "Wird in „Downloads/PDF-Profi Werkstatt“ gespeichert"),
        IMAGES("PDF zu Bildern", "Bilder speichern", "In „Bilder/PDF-Profi Werkstatt“ (Galerie)"),
        PROTECT("Passwort & Metadaten", "Speichern", "Wird in „Downloads/PDF-Profi Werkstatt“ gespeichert"),
        STAMP("Seitenzahlen & Wasserzeichen", "Einfügen", "Wird in „Downloads/PDF-Profi Werkstatt“ gespeichert")
    }

    companion object {
        const val EXTRA_MODE = "mode"
    }

    private lateinit var mode: Mode
    private var source: PdfSource? = null
    private var busy = false
    private var loading = false

    private lateinit var adManager: AdManager
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var tvFile: TextView
    private lateinit var btnPick: View
    private lateinit var btnRun: View
    private lateinit var progress: ProgressBar
    private lateinit var tvResult: TextView

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) open(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = Mode.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_MODE) } ?: Mode.COMPRESS
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_tool)
        Ui.insets(findViewById(R.id.root))

        tvFile = findViewById(R.id.tvFile)
        btnPick = findViewById(R.id.btnPick)
        btnRun = findViewById(R.id.btnRun)
        progress = findViewById(R.id.progress)
        tvResult = findViewById(R.id.tvResult)

        findViewById<TextView>(R.id.tvTitle).text = mode.title
        findViewById<TextView>(R.id.tvAction).text = mode.action
        findViewById<TextView>(R.id.tvActionSub).text = mode.actionSub
        mapOf(
            Mode.SPLIT to R.id.secSplit,
            Mode.COMPRESS to R.id.secCompress,
            Mode.IMAGES to R.id.secImages,
            Mode.PROTECT to R.id.secProtect,
            Mode.STAMP to R.id.secStamp
        ).forEach { (m, id) -> findViewById<View>(id).visibility = if (m == mode) View.VISIBLE else View.GONE }

        if (mode == Mode.STAMP) { buildStampUi(); restoreStamp() }

        val etRanges = findViewById<EditText>(R.id.etRanges)
        findViewById<RadioGroup>(R.id.rgSplit).setOnCheckedChangeListener { _, id ->
            etRanges.visibility = if (id == R.id.rbRanges) View.VISIBLE else View.GONE
        }
        val pwBox = findViewById<View>(R.id.boxPassword)
        findViewById<CheckBox>(R.id.cbPassword).setOnCheckedChangeListener { _, on ->
            pwBox.visibility = if (on) View.VISIBLE else View.GONE
        }

        btnPick.setOnClickListener { if (!busy && !loading) picker.launch(arrayOf("application/pdf")) }
        btnRun.setOnClickListener { run() }
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }

        adManager = AdManager(this, findViewById<FrameLayout>(R.id.adContainer), null)
        Intro.run(this) {
            adManager.start()
            adManager.loadNative(findViewById(R.id.nativeSlot), 0xFFD4AF37.toInt(), 0xFFF8E7A4.toInt(), 0xFF243A2C.toInt())
        }

        updateUi()
        if (savedInstanceState == null) Flow.incomingUris(intent).firstOrNull()?.let { open(it) }
    }

    override fun onPause() {
        adManager.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        adManager.resume()
    }

    override fun onDestroy() {
        adManager.destroy()
        worker.shutdown()
        super.onDestroy()
    }

    private fun open(uri: android.net.Uri) {
        loading = true
        tvResult.visibility = View.GONE
        updateUi()
        Flow.load(this, worker, uri) { src ->
            loading = false
            if (src != null) source = src
            updateUi()
        }
    }

    private fun updateUi() {
        val src = source
        tvFile.text = when {
            loading -> "Wird geöffnet …"
            src == null -> "Tippen, um eine PDF zu wählen"
            else -> "${src.name}\n${Docs.pagesText(src.pages)} · ${Docs.formatSize(src.size)}" +
                if (src.wasEncrypted) " · Passwort entfernt" else ""
        }
        findViewById<TextView>(R.id.tvWasEncrypted).visibility =
            if (mode == Mode.PROTECT && src?.wasEncrypted == true) View.VISIBLE else View.GONE
        btnRun.isEnabled = src != null && !busy && !loading
        btnRun.alpha = if (btnRun.isEnabled) 1f else 0.5f
        btnPick.isEnabled = !busy
    }

    private fun run() {
        val src = source ?: return
        if (busy) return
        when (mode) {
            Mode.SPLIT -> runSplit(src)
            Mode.COMPRESS -> runCompress(src)
            Mode.IMAGES -> runImages(src)
            Mode.PROTECT -> runProtect(src)
            Mode.STAMP -> runStamp(src)
        }
    }

    private fun rangeError(src: PdfSource) =
        Flow.toast(this, "Ungültige Seitenangabe. Beispiel: 1-3, 5, 8-10 (die PDF hat ${Docs.pagesText(src.pages)}).")

    private fun runSplit(src: PdfSource) {
        val ranges = if (findViewById<RadioGroup>(R.id.rgSplit).checkedRadioButtonId == R.id.rbRanges) {
            Docs.parseRanges(findViewById<EditText>(R.id.etRanges).text.toString(), src.pages)
                ?: return rangeError(src)
        } else {
            (1..src.pages).map { it..it }
        }
        if (ranges.size > 500) return Flow.toast(this, "Höchstens 500 Teile auf einmal.")
        work(ranges.size, "Aufteilen fehlgeschlagen", { p -> PdfOps.split(this, src, ranges, p) }) {
            Flow.showDone(this, "Aufgeteilt", it, "application/pdf", "Downloads/${Docs.FOLDER}")
        }
    }

    private fun runCompress(src: PdfSource) {
        val level = when (findViewById<RadioGroup>(R.id.rgLevel).checkedRadioButtonId) {
            R.id.rbLight -> PdfOps.Level.LIGHT
            R.id.rbStrong -> PdfOps.Level.STRONG
            else -> PdfOps.Level.MEDIUM
        }
        val raster = findViewById<CheckBox>(R.id.cbRaster).isChecked
        work(src.pages, "Verkleinern fehlgeschlagen", { p -> PdfOps.compress(this, src, level, raster, p) }) { r ->
            val before = Docs.formatSize(r.before)
            val result = r.result
            if (result == null) {
                tvResult.text = "Diese PDF lässt sich mit dieser Einstellung nicht weiter verkleinern ($before).\n" +
                    if (raster) "Versuche die Stufe „Stark“." else "Versuche „Stark“ oder „Seiten komplett als Bild“."
                tvResult.visibility = View.VISIBLE
            } else {
                val pct = (100 - r.after * 100 / r.before).coerceAtLeast(1L)
                tvResult.text = "Vorher $before · nachher ${Docs.formatSize(r.after)} (−$pct %)"
                tvResult.visibility = View.VISIBLE
                Flow.showDone(this, "Verkleinert um $pct %", result, "application/pdf", "Downloads/${Docs.FOLDER}")
            }
        }
    }

    private fun runImages(src: PdfSource) {
        val text = findViewById<EditText>(R.id.etPages).text.toString()
        val pages = if (text.isBlank()) {
            (1..src.pages).toList()
        } else {
            Docs.parseRanges(text, src.pages)?.flatMap { it.toList() }?.distinct() ?: return rangeError(src)
        }
        val png = findViewById<RadioGroup>(R.id.rgFormat).checkedRadioButtonId == R.id.rbPng
        val dpi = when (findViewById<RadioGroup>(R.id.rgRes).checkedRadioButtonId) {
            R.id.rbResLow -> 100
            R.id.rbResHigh -> 300
            else -> 150
        }
        work(pages.size, "Bilder konnten nicht gespeichert werden", { p -> PdfOps.toImages(this, src, pages, dpi, png, p) }) {
            Flow.showDone(this, "Bilder gespeichert", it, if (png) "image/png" else "image/jpeg", "Bilder/${Docs.FOLDER}")
        }
    }

    // ------------------------------------------------------------------ Seitenzahlen, Wasserzeichen, Kopf-/Fußzeile, Bilder

    private val imgPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) saveLogo(imgSlot, uri)
    }
    private var imgSlot = 0
    private fun logoFile(slot: Int) = java.io.File(filesDir, "stamp_logo${slot + 1}.png")

    private class ImgUi(
        val label: TextView,
        val pos: android.widget.Spinner,
        val size: android.widget.Spinner,
        val first: CheckBox,
        val faint: CheckBox
    )

    private val imgUi = ArrayList<ImgUi>()
    private lateinit var etFrom: EditText
    private lateinit var spNumFmt: android.widget.Spinner
    private lateinit var etPages: EditText
    private lateinit var etHeader: EditText
    private lateinit var etFooter: EditText

    private val logoPosNames = arrayOf("Oben links", "Oben Mitte", "Oben rechts", "Mitte der Seite", "Unten links", "Unten Mitte", "Unten rechts")
    private val logoPosCol = intArrayOf(0, 1, 2, 1, 0, 1, 2)
    private val logoPosRow = intArrayOf(0, 0, 0, 1, 2, 2, 2)
    private val logoSizeNames = arrayOf("Klein (15 % der Breite)", "Mittel (25 %)", "Groß (40 %)", "Sehr groß (60 %)")
    private val logoSizeFrac = floatArrayOf(0.15f, 0.25f, 0.40f, 0.60f)
    private val numFmtNames = arrayOf("Nur die Zahl (3)", "Mit Strichen (– 3 –)", "Römisch (iii)")

    private fun dpx(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun stampSpinner(items: Array<String>): android.widget.Spinner {
        val sp = android.widget.Spinner(this)
        sp.adapter = object : android.widget.ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply { setTextColor(getColor(R.color.text_hell)); textSize = 14f }
            override fun getDropDownView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                (super.getDropDownView(position, convertView, parent) as TextView).apply { setTextColor(0xFF1A2C20.toInt()); textSize = 15f; setPadding(32, 24, 32, 24) }
        }
        return sp
    }

    private fun stampTitle(t: String) = TextView(this).apply {
        text = t; textSize = 13f; setTextColor(getColor(R.color.gold)); setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun stampField(hint: String, maxLen: Int, number: Boolean = false) = EditText(this).apply {
        this.hint = hint
        setHintTextColor(0xFFC9D8CE.toInt()); setTextColor(getColor(R.color.text_hell)); textSize = 14f
        backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.gold))
        inputType = if (number) android.text.InputType.TYPE_CLASS_NUMBER else android.text.InputType.TYPE_CLASS_TEXT
        filters = arrayOf(android.text.InputFilter.LengthFilter(maxLen))
        maxLines = 1
        setSingleLine()
    }

    private fun stampCheck(t: String) = CheckBox(this).apply {
        text = t; setTextColor(getColor(R.color.text_hell)); textSize = 14f
        buttonTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.gold))
    }

    private fun stampButton(t: String, onClick: () -> Unit) = TextView(this).apply {
        text = t; textSize = 14f; setTextColor(0xFF2A1B08.toInt()); setTypeface(typeface, android.graphics.Typeface.BOLD)
        setBackgroundResource(R.drawable.bg_tile_yellow); setPadding(dpx(16), dpx(8), dpx(16), dpx(14))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun buildStampUi() {
        val box = findViewById<android.widget.LinearLayout>(R.id.logoBox)
        fun lp(top: Int) = android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpx(top) }
        // Seitenzahlen: Anfang und Format
        box.addView(stampTitle("Seitenzahlen: Anfang und Format"))
        etFrom = stampField("Erste Seitenzahl (leer = 1)", 4, true)
        box.addView(etFrom, lp(2))
        spNumFmt = stampSpinner(numFmtNames)
        box.addView(spNumFmt, lp(2))
        // Seitenbereich
        box.addView(stampTitle("Nur auf diesen Seiten (leer = alle)"), lp(14))
        etPages = stampField("z. B. 2-5 oder 2- (alle außer der ersten)", 40)
        box.addView(etPages, lp(2))
        // Kopf- und Fußzeile
        box.addView(stampTitle("Kopfzeile (oben Mitte) und Fußzeile (unten links)"), lp(14))
        etHeader = stampField("Kopfzeile, z. B. Muster GmbH · {datum}", 80)
        etFooter = stampField("Fußzeile, z. B. Vertraulich · {datum}", 80)
        box.addView(etHeader, lp(2)); box.addView(etFooter, lp(2))
        box.addView(TextView(this).apply {
            text = "{datum} wird durch das heutige Datum ersetzt."; textSize = 11f; setTextColor(0xFFC9D8CE.toInt())
        })
        // Zwei Bilder
        for (slot in 0..1) {
            box.addView(stampTitle(if (slot == 0) "Bild 1 (PNG oder JPEG)" else "Bild 2 (optional)"), lp(14))
            val row = android.widget.LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            row.addView(stampButton("Bild wählen") { imgSlot = slot; imgPicker.launch("image/*") }, android.widget.LinearLayout.LayoutParams(-2, -2))
            val label = TextView(this).apply {
                textSize = 13f; setTextColor(getColor(R.color.text_hell)); setPadding(dpx(12), 0, dpx(8), 0)
                setOnClickListener { val f = logoFile(slot); if (f.exists()) { f.delete(); refreshImages(); Flow.toast(this@ToolActivity, "Bild entfernt.") } }
            }
            row.addView(label, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            box.addView(row, lp(6))
            val pos = stampSpinner(logoPosNames).apply { setSelection(if (slot == 0) 2 else 4) }
            val size = stampSpinner(logoSizeNames).apply { setSelection(1) }
            box.addView(pos, lp(6)); box.addView(size, lp(2))
            val first = stampCheck("Nur auf der ersten Seite")
            val faint = stampCheck("Durchscheinend (Wasserzeichen-Wirkung)")
            box.addView(first, lp(2)); box.addView(faint)
            imgUi.add(ImgUi(label, pos, size, first, faint))
        }
        // Vorlagen
        box.addView(stampTitle("Vorlagen"), lp(16))
        val tr = android.widget.LinearLayout(this)
        tr.addView(stampButton("Vorlage speichern") { askTemplateName() }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        tr.addView(android.view.View(this), android.widget.LinearLayout.LayoutParams(dpx(8), 1))
        tr.addView(stampButton("Vorlage laden") { chooseTemplate() }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(tr, lp(6))
        refreshImages()
    }

    private fun refreshImages() {
        for ((i, u) in imgUi.withIndex()) {
            u.label.text = if (logoFile(i).exists()) "Bild gewählt ✓ (zum Entfernen hier tippen)" else "Kein Bild gewählt"
        }
    }

    /** Verkleinert das gewählte Bild (höchstens 1200 Pixel) und legt es als PNG mit Transparenz im App-Speicher ab. */
    private fun saveLogo(slot: Int, uri: Uri) {
        try {
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (opts.outWidth / sample > 2400 || opts.outHeight / sample > 2400) sample *= 2
            val bmp = contentResolver.openInputStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return Flow.toast(this, "Das Bild konnte nicht gelesen werden.")
            val k = minOf(1f, 1200f / maxOf(bmp.width, bmp.height))
            val out = if (k < 1f) android.graphics.Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt().coerceAtLeast(1), (bmp.height * k).toInt().coerceAtLeast(1), true) else bmp
            logoFile(slot).outputStream().use { out.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            refreshImages()
        } catch (e: Exception) {
            Flow.toast(this, "Das Bild konnte nicht gelesen werden.")
        }
    }

    /** Alle Einstellungen dieses Fensters als Text (für „zuletzt benutzt“ und für Vorlagen). */
    private fun stampState(): org.json.JSONObject = org.json.JSONObject().apply {
        put("numbers", findViewById<CheckBox>(R.id.cbNumbers).isChecked)
        put("pos", when (findViewById<RadioGroup>(R.id.rgNumPos).checkedRadioButtonId) { R.id.rbPosRight -> 1; R.id.rbPosTop -> 2; else -> 0 })
        put("total", findViewById<CheckBox>(R.id.cbNumTotal).isChecked)
        put("watermark", findViewById<EditText>(R.id.etWatermark).text.toString())
        put("from", etFrom.text.toString())
        put("fmt", spNumFmt.selectedItemPosition)
        put("pages", etPages.text.toString())
        put("header", etHeader.text.toString())
        put("footer", etFooter.text.toString())
        put("imgs", org.json.JSONArray().apply {
            imgUi.forEach { u -> put(org.json.JSONObject().put("pos", u.pos.selectedItemPosition).put("size", u.size.selectedItemPosition).put("first", u.first.isChecked).put("faint", u.faint.isChecked)) }
        })
    }

    private fun applyStampState(o: org.json.JSONObject) {
        findViewById<CheckBox>(R.id.cbNumbers).isChecked = o.optBoolean("numbers", true)
        findViewById<RadioGroup>(R.id.rgNumPos).check(when (o.optInt("pos", 0)) { 1 -> R.id.rbPosRight; 2 -> R.id.rbPosTop; else -> R.id.rbPosCenter })
        findViewById<CheckBox>(R.id.cbNumTotal).isChecked = o.optBoolean("total", false)
        findViewById<EditText>(R.id.etWatermark).setText(o.optString("watermark", ""))
        etFrom.setText(o.optString("from", ""))
        spNumFmt.setSelection(o.optInt("fmt", 0).coerceIn(0, numFmtNames.size - 1))
        etPages.setText(o.optString("pages", ""))
        etHeader.setText(o.optString("header", ""))
        etFooter.setText(o.optString("footer", ""))
        val arr = o.optJSONArray("imgs")
        if (arr != null) for (i in 0 until minOf(arr.length(), imgUi.size)) {
            val e = arr.getJSONObject(i)
            imgUi[i].pos.setSelection(e.optInt("pos", 0).coerceIn(0, logoPosNames.size - 1))
            imgUi[i].size.setSelection(e.optInt("size", 1).coerceIn(0, logoSizeNames.size - 1))
            imgUi[i].first.isChecked = e.optBoolean("first", false)
            imgUi[i].faint.isChecked = e.optBoolean("faint", false)
        }
    }

    private fun saveStamp() {
        getSharedPreferences("stamp", MODE_PRIVATE).edit().putString("state", stampState().toString()).apply()
    }

    private fun restoreStamp() {
        val txt = getSharedPreferences("stamp", MODE_PRIVATE).getString("state", null) ?: return
        try { applyStampState(org.json.JSONObject(txt)) } catch (e: Exception) { /* alte Einstellungen ignorieren */ }
    }

    // Vorlagen: Einstellungen und Bilder unter einem Namen merken
    private fun templates() = getSharedPreferences("stamp_templates", MODE_PRIVATE)
    private fun safeName(n: String) = n.replace(Regex("[^A-Za-z0-9ÄÖÜäöüß_-]"), "_").take(40)
    private fun tplDir() = java.io.File(filesDir, "stamp_tpl").apply { mkdirs() }

    private fun askTemplateName() {
        val input = stampField("Name der Vorlage, z. B. Briefkopf", 30).apply { setTextColor(0xFF1A2C20.toInt()); setHintTextColor(0xFF7A8A80.toInt()) }
        android.app.AlertDialog.Builder(this)
            .setTitle("Vorlage speichern")
            .setView(input.also { it.setPadding(dpx(24), dpx(12), dpx(24), dpx(12)) })
            .setPositiveButton("Speichern") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton Flow.toast(this, "Bitte einen Namen eingeben.")
                val key = safeName(name)
                for (slot in 0..1) {
                    val dst = java.io.File(tplDir(), "${key}_${slot + 1}.png")
                    val src = logoFile(slot)
                    if (src.exists()) src.copyTo(dst, true) else dst.delete()
                }
                templates().edit().putString(name, stampState().toString()).apply()
                Flow.toast(this, "Vorlage „$name“ gespeichert.")
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun chooseTemplate() {
        val names = templates().all.keys.sorted()
        if (names.isEmpty()) return Flow.toast(this, "Noch keine Vorlage gespeichert.")
        android.app.AlertDialog.Builder(this)
            .setTitle("Vorlage laden")
            .setItems(names.toTypedArray()) { _, i ->
                val name = names[i]
                val key = safeName(name)
                try {
                    for (slot in 0..1) {
                        val src = java.io.File(tplDir(), "${key}_${slot + 1}.png")
                        if (src.exists()) src.copyTo(logoFile(slot), true) else logoFile(slot).delete()
                    }
                    applyStampState(org.json.JSONObject(templates().getString(name, "{}")!!))
                    refreshImages()
                    Flow.toast(this, "Vorlage „$name“ geladen.")
                } catch (e: Exception) {
                    Flow.toast(this, "Die Vorlage konnte nicht geladen werden.")
                }
            }
            .setNeutralButton("Löschen") { _, _ -> deleteTemplate(names) }
            .setNegativeButton("Schließen", null)
            .show()
    }

    private fun deleteTemplate(names: List<String>) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Welche Vorlage löschen?")
            .setItems(names.toTypedArray()) { _, i ->
                val key = safeName(names[i])
                templates().edit().remove(names[i]).apply()
                for (slot in 0..1) java.io.File(tplDir(), "${key}_${slot + 1}.png").delete()
                Flow.toast(this, "Vorlage gelöscht.")
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun runStamp(src: PdfSource) {
        val numbers = findViewById<CheckBox>(R.id.cbNumbers).isChecked
        val wm = findViewById<EditText>(R.id.etWatermark).text.toString().trim()
        val header = etHeader.text.toString().trim()
        val footer = etFooter.text.toString().trim()
        val logos = ArrayList<PdfOps.Logo>()
        for ((i, u) in imgUi.withIndex()) {
            val f = logoFile(i)
            if (!f.exists()) continue
            val lp = u.pos.selectedItemPosition
            logos.add(PdfOps.Logo(f, logoPosCol[lp], logoPosRow[lp], logoSizeFrac[u.size.selectedItemPosition], u.first.isChecked, if (u.faint.isChecked) 0.3f else 1f))
        }
        if (!numbers && wm.isEmpty() && header.isEmpty() && footer.isEmpty() && logos.isEmpty()) {
            return Flow.toast(this, "Wähle Seitenzahlen, gib einen Text ein oder wähle ein Bild.")
        }
        val pagesText = etPages.text.toString().trim()
        val ranges = if (pagesText.isEmpty()) null else (Docs.parseRanges(pagesText, src.pages) ?: return rangeError(src))
        val start = etFrom.text.toString().trim().toIntOrNull() ?: 1
        if (start < 0 || start > 9999) return Flow.toast(this, "Die erste Seitenzahl muss zwischen 0 und 9999 liegen.")
        val pos = when (findViewById<RadioGroup>(R.id.rgNumPos).checkedRadioButtonId) {
            R.id.rbPosRight -> PdfOps.NumPos.BOTTOM_RIGHT
            R.id.rbPosTop -> PdfOps.NumPos.TOP_RIGHT
            else -> PdfOps.NumPos.BOTTOM_CENTER
        }
        val spec = PdfOps.StampSpec(
            numbers, pos, findViewById<CheckBox>(R.id.cbNumTotal).isChecked, spNumFmt.selectedItemPosition, start,
            wm, header, footer, logos, ranges
        )
        saveStamp()
        work(src.pages, "Einfügen fehlgeschlagen", { p -> PdfOps.stamp(this, src, spec, p) }) {
            Flow.showDone(this, "PDF beschriftet", it, "application/pdf", "Downloads/${Docs.FOLDER}")
        }
    }

    private fun runProtect(src: PdfSource) {
        val strip = findViewById<CheckBox>(R.id.cbMeta).isChecked
        var password: String? = null
        if (findViewById<CheckBox>(R.id.cbPassword).isChecked) {
            val p1 = findViewById<EditText>(R.id.etPw1).text.toString()
            val p2 = findViewById<EditText>(R.id.etPw2).text.toString()
            if (p1.length < 4) return Flow.toast(this, "Das Passwort muss mindestens 4 Zeichen haben.")
            if (p1 != p2) return Flow.toast(this, "Die beiden Passwörter stimmen nicht überein.")
            password = p1
        }
        if (!strip && password == null && !src.wasEncrypted) {
            return Flow.toast(this, "Bitte wähle aus, was geändert werden soll.")
        }
        val title = when {
            password != null -> "PDF geschützt"
            src.wasEncrypted && !strip -> "Passwort entfernt"
            else -> "PDF bereinigt"
        }
        work(0, "PDF konnte nicht gespeichert werden", { PdfOps.protect(this, src, strip, password) }) {
            val note = if (password != null) "Ohne das Passwort lässt sich die PDF nicht öffnen. Gut aufbewahren!" else ""
            Flow.showDone(this, title, SaveResult(it.uris, it.names, note), "application/pdf", "Downloads/${Docs.FOLDER}")
        }
    }

    /** Führt [task] im Hintergrund aus, mit Fortschrittsbalken ([steps] = 0: ohne Zähler). */
    private fun <T> work(steps: Int, failText: String, task: ((Int) -> Unit) -> T, onSuccess: (T) -> Unit) {
        busy = true
        tvResult.visibility = View.GONE
        progress.isIndeterminate = steps == 0
        progress.max = maxOf(1, steps)
        progress.progress = 0
        progress.visibility = View.VISIBLE
        updateUi()
        worker.execute {
            val r = runCatching { task { done -> runOnUiThread { progress.progress = done } } }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                progress.visibility = View.GONE
                updateUi()
                r.onSuccess(onSuccess).onFailure { Flow.error(this, failText, it) }
            }
        }
    }
}
