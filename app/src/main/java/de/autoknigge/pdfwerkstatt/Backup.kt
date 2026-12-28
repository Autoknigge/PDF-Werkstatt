package de.autoknigge.pdfwerkstatt

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Gespeicherte Logos und Stempel (nur auf dem Gerät, als PNG, transparent bleibt erhalten). */
object LogoStore {
    private const val MAX = 12
    private fun dir(ctx: Context) = File(ctx.filesDir, "logos").apply { mkdirs() }

    fun list(ctx: Context): List<File> =
        dir(ctx).listFiles { f -> f.extension == "png" }?.sortedByDescending { it.name } ?: emptyList()

    fun add(ctx: Context, bmp: android.graphics.Bitmap): File {
        val f = File(dir(ctx), "logo_${System.currentTimeMillis()}.png")
        f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        list(ctx).drop(MAX).forEach { it.delete() }
        return f
    }

    fun delete(f: File) { f.delete() }
    fun load(f: File): android.graphics.Bitmap? = android.graphics.BitmapFactory.decodeFile(f.path)
}

/**
 * Sicherung aller Unterschriften, Logos, Stempel-Vorlagen und Einstellungen in eine Datei.
 * Mit Passwort wird sie verschlüsselt (AES-256-GCM, Schlüssel aus dem Passwort per PBKDF2).
 */
object BackupTools {
    private val MAGIC = "PWSICH1".toByteArray()
    private const val ITER = 150_000

    class Summary(val signatures: Int, val logos: Int, val templates: Int)

    /** Ist die Datei verschlüsselt? Liest nur den Anfang. */
    fun isEncrypted(ctx: Context, uri: Uri): Boolean {
        val head = ctx.contentResolver.openInputStream(uri)?.use { ins ->
            val buf = ByteArray(MAGIC.size + 1)
            var n = 0
            while (n < buf.size) { val r = ins.read(buf, n, buf.size - n); if (r < 0) break; n += r }
            buf.copyOf(n)
        } ?: return false
        return head.size > MAGIC.size && head.copyOf(MAGIC.size).contentEquals(MAGIC) && head[MAGIC.size].toInt() == 1
    }

    private fun addFile(zip: ZipOutputStream, name: String, f: File) {
        if (!f.exists()) return
        zip.putNextEntry(ZipEntry(name))
        f.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    private fun templatePrefs(ctx: Context) = ctx.getSharedPreferences("stamp_templates", Context.MODE_PRIVATE)

    /** Packt alles und schreibt es nach „Downloads/PDF-Profi Werkstatt“. */
    fun create(ctx: Context, password: String?): Pair<Uri, Summary> {
        val bos = ByteArrayOutputStream()
        var sigs = 0
        var logos = 0
        ZipOutputStream(bos).use { zip ->
            SignatureStore.list(ctx).forEach { addFile(zip, "unterschriften/${it.name}", it); sigs++ }
            LogoStore.list(ctx).forEach { addFile(zip, "logos/${it.name}", it); logos++ }
            File(ctx.filesDir, "stamp_tpl").listFiles()?.forEach { addFile(zip, "stamp_tpl/${it.name}", it) }
            for (slot in 1..2) addFile(zip, "stamp_logo$slot.png", File(ctx.filesDir, "stamp_logo$slot.png"))
            val meta = JSONObject()
            val tpl = JSONObject()
            templatePrefs(ctx).all.forEach { (k, v) -> if (v is String) tpl.put(k, v) }
            meta.put("templates", tpl)
            meta.put("stampState", ctx.getSharedPreferences("stamp", Context.MODE_PRIVATE).getString("state", null) ?: "")
            meta.put("ort", SignatureStore.place(ctx))
            zip.putNextEntry(ZipEntry("einstellungen.json"))
            zip.write(meta.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        val plain = bos.toByteArray()
        val out = if (password.isNullOrEmpty()) plain else encrypt(plain, password)
        val name = if (password.isNullOrEmpty()) "PDF-Werkstatt-Sicherung.zip" else "PDF-Werkstatt-Sicherung-geschuetzt.zip"
        val uri = Docs.save(ctx, name, "application/zip") { it.write(out) }
        val tplCount = templatePrefs(ctx).all.size
        return uri to Summary(sigs, logos, tplCount)
    }

    private fun key(password: String, salt: ByteArray): SecretKeySpec {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val k = f.generateSecret(PBEKeySpec(password.toCharArray(), salt, ITER, 256)).encoded
        return SecretKeySpec(k, "AES")
    }

    private fun encrypt(data: ByteArray, password: String): ByteArray {
        val rnd = SecureRandom()
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        val enc = c.doFinal(data)
        return MAGIC + byteArrayOf(1) + salt + iv + enc
    }

    /** Falsches Passwort oder beschädigte Datei. */
    class WrongPassword : Exception("Falsches Passwort oder beschädigte Datei.")

    /** Liest die Sicherung zurück und ergänzt die vorhandenen Daten (nichts wird gelöscht). */
    fun restore(ctx: Context, uri: Uri, password: String?): Summary {
        val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw java.io.IOException("Datei nicht lesbar.")
        val zipBytes = if (raw.size > MAGIC.size && raw.copyOf(MAGIC.size).contentEquals(MAGIC)) {
            if (password.isNullOrEmpty()) throw WrongPassword()
            val salt = raw.copyOfRange(MAGIC.size + 1, MAGIC.size + 17)
            val iv = raw.copyOfRange(MAGIC.size + 17, MAGIC.size + 29)
            val body = raw.copyOfRange(MAGIC.size + 29, raw.size)
            try {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
                c.doFinal(body)
            } catch (e: Exception) {
                throw WrongPassword()
            }
        } else raw
        var sigs = 0
        var logos = 0
        val sigDir = File(ctx.filesDir, "unterschriften").apply { mkdirs() }
        val logoDir = File(ctx.filesDir, "logos").apply { mkdirs() }
        val tplDir = File(ctx.filesDir, "stamp_tpl").apply { mkdirs() }
        var meta: JSONObject? = null
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                val name = e.name
                if (!e.isDirectory && !name.contains("..") && !name.startsWith("/")) {
                    val data = zin.readBytes()
                    val base = name.substringAfterLast('/')
                    when {
                        name.startsWith("unterschriften/") && base.endsWith(".png") -> {
                            val f = File(sigDir, base)
                            if (!f.exists()) { f.writeBytes(data); sigs++ }
                        }
                        name.startsWith("logos/") && base.endsWith(".png") -> {
                            val f = File(logoDir, base)
                            if (!f.exists()) { f.writeBytes(data); logos++ }
                        }
                        name.startsWith("stamp_tpl/") && base.endsWith(".png") -> File(tplDir, base).writeBytes(data)
                        name == "stamp_logo1.png" || name == "stamp_logo2.png" -> File(ctx.filesDir, name).writeBytes(data)
                        name == "einstellungen.json" -> meta = JSONObject(String(data, Charsets.UTF_8))
                    }
                }
                zin.closeEntry()
                e = zin.nextEntry
            }
        }
        var tpls = 0
        meta?.let { m ->
            val t = m.optJSONObject("templates")
            if (t != null) {
                val ed = templatePrefs(ctx).edit()
                t.keys().forEach { k -> ed.putString(k, t.getString(k)); tpls++ }
                ed.apply()
            }
            val st = m.optString("stampState", "")
            if (st.isNotEmpty()) ctx.getSharedPreferences("stamp", Context.MODE_PRIVATE).edit().putString("state", st).apply()
            val ort = m.optString("ort", "")
            if (ort.isNotEmpty() && SignatureStore.place(ctx).isEmpty()) SignatureStore.setPlace(ctx, ort)
        }
        if (sigs + logos + tpls == 0 && meta == null) throw java.io.IOException("Das ist keine Sicherung der PDF-Werkstatt.")
        return Summary(sigs, logos, tpls)
    }
}
