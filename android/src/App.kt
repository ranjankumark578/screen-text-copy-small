package com.example.silentocr

import android.view.ViewGroup
import java.io.File
import androidx.core.content.FileProvider
import android.view.ViewConfiguration
import android.view.HapticFeedbackConstants
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

// ===== AssistSession.kt =====
/** Registered as the user's digital assistant; Android binds it when they invoke the assistant. */
class AssistService : VoiceInteractionService()

class AssistSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AssistSession(this)
}

/** Required by the assistant manifest contract; we do no speech recognition. */
class StubRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent?, cb: Callback?) { cb?.error(SpeechRecognizer.ERROR_CLIENT) }
    override fun onCancel(cb: Callback?) {}
    override fun onStopListening(cb: Callback?) {}
}

/**
 * One on-demand session: screenshot -> OCR -> selectable layer -> Copy -> disappears.
 * Always shows a visible status line, so you can tell the session started even if something fails.
 */
class AssistSession(private val ctx: Context) : VoiceInteractionSession(ctx) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var selection: SelectionView? = null
    private var status: TextView? = null
    private var toolbar: SelectionToolbar? = null
    private var panel: TranslationPanel? = null
    private var gotScreenshot = false
    private var gen = 0                       // bumped on every show/hide: late results from an older use are dropped
    private var ocrJob: Job? = null
    private var timeoutJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        // Default session window is a small bottom panel; make it full screen.
        window?.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
    }

    override fun onCreateContentView(): View {
        val sel = SelectionView(ctx).also { selection = it }
        val st = statusChip(ctx, "Reading screen…").also { status = it }
        val pn = TranslationPanel(ctx, scope).also { panel = it }
        val tb = SelectionToolbar(ctx).apply {
            addAction("Copy") { copySelection() }
            addAction("Search") { withSelection { startAssistantActivity(selection?.selectionCrop()?.let { img -> googleImageIntent(context, img) } ?: TextActions.searchIntent(context, it)); hide() } }
            addAction("Translate") { withSelection { dismiss(); pn.translate(it) } }
            addAction("Share") { withSelection { startAssistantActivity(TextActions.shareIntent(it)); hide() } }
            addAction("QR") { withSelection { QrShare.text(this, it) } }
            addAction("Select all") { selection?.selectAll() }
            addAction("Full screen") { selection?.selectFull() }
        }.also { toolbar = it }
        sel.onSelectionSettled = { r -> if (r == null) tb.dismiss() else tb.showNear(r) }
        sel.onSelectedTextChanged = { t -> if (t == null) pn.dismiss() else pn.preview(t) }
        val bt = boxToolbar(ctx, sel) { intent, done -> if (intent != null) startAssistantActivity(intent); if (done) hide() }
        return FrameLayout(ctx).apply {
            addView(sel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(st, statusChipParams(ctx))
            addView(tb, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START))
            addView(pn, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
            addView(bt, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START))
        }
    }

    /** Nothing from the last use (screenshot, selection, text, translation) may be visible or kept. */
    private fun resetUi() {
        gen++
        ocrJob?.cancel(); timeoutJob?.cancel()
        selection?.clear(); toolbar?.dismiss(); panel?.reset()
        status?.text = "Reading screen…"; status?.visibility = View.VISIBLE
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        resetUi()
        gotScreenshot = false
        timeoutJob = scope.launch {
            delay(4000)
            if (!gotScreenshot) fail("No screenshot received.\nIn assistant settings, turn on \"Use screen and app data\".")
        }
    }

    override fun onHide() { resetUi(); super.onHide() }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        gotScreenshot = true
        if (screenshot == null) { fail("Screenshot unavailable"); return }
        val g = gen
        ocrJob?.cancel()
        ocrJob = scope.launch {
            // Hardware bitmaps can't be read by ML Kit: copy to a software bitmap first.
            val bmp = try {
                if (screenshot.config == Bitmap.Config.HARDWARE) screenshot.copy(Bitmap.Config.ARGB_8888, false) else screenshot
            } catch (e: Exception) { null }
            if (bmp == null) { fail("Couldn't read the screenshot"); return@launch }

            selection?.setImage(bmp)                 // the frozen screen appears at once
            status?.text = "Reading text…"
            val words = try {
                // Words appear as soon as the first (fast) pass has them; the enhanced pass may improve them later.
                withContext(Dispatchers.Default) { WordOcr.run(bmp) { first -> scope.launch { if (g == gen) showWords(first) } } }
            } catch (e: Exception) { if (g == gen) fail("OCR failed: ${e.javaClass.simpleName}"); return@launch }

            if (g != gen) return@launch
            if (words.isEmpty()) { fail("No text found"); return@launch }
            showWords(words)
        }
    }

    private fun showWords(words: List<WordBox>) {
        status?.visibility = View.GONE
        selection?.setWords(words)
    }

    private fun withSelection(block: (String) -> Unit) {
        val t = selection?.selectedText()
        if (t == null) Toast.makeText(ctx, "Drag over the words you want first", Toast.LENGTH_SHORT).show()
        else block(t)
    }

    private fun fail(msg: String) {
        status?.text = msg
        status?.visibility = View.VISIBLE
        val g = gen
        scope.launch { delay(3000); if (g == gen) hide() }
    }

    private fun copySelection() {
        val text = selection?.selectedText() ?: return
        ctx.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Text from screen", text))
        hide()
    }

    override fun onHandleAssist(state: AssistState) { /* structure data unused: OCR only */ }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

// ===== Gtx.kt =====
/** Parses MyMemory responses; pure Kotlin so it can be tested on a plain JVM. */
object MyMemory {
    class ParseError(msg: String) : Exception(msg)

    /** [status] is MyMemory's own responseStatus (200 = ok, 429 = daily free limit reached...). [source] may be empty. */
    data class Parsed(val text: String, val source: String, val status: Int)

    /**
     * Response shape: {"responseData":{"translatedText":"...","match":1,"detectedLanguage":"hi-IN"},"responseStatus":200,...}.
     * HTTP is 200 even for errors, so the status in the body decides.
     */
    fun parse(json: String): Parsed {
        val root = MiniJson.parse(json) as? Map<*, *> ?: throw ParseError("not an object")
        val data = root["responseData"] as? Map<*, *> ?: throw ParseError("no responseData")
        val raw = data["translatedText"] as? String ?: throw ParseError("no translatedText")
        var status = when (val st = root["responseStatus"]) { is Number -> st.toInt(); is String -> st.toIntOrNull() ?: 0; else -> 0 }
        if (raw.startsWith("MYMEMORY WARNING")) status = 429           // quota message comes back as the "translation"
        return Parsed(unescape(raw), (data["detectedLanguage"] as? String) ?: "", status)
    }

    /** MyMemory returns HTML entities inside the text. */
    fun unescape(t: String) = t.replace("&#39;", "'").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
}

/** Minimal JSON reader: objects -> Map, arrays -> List, strings, numbers, booleans, null. */
object MiniJson {
    fun parse(s: String): Any? {
        val r = Reader(s)
        val v = r.value()
        r.ws()
        if (r.i != s.length) throw MyMemory.ParseError("trailing data")
        return v
    }

    private class Reader(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            if (i >= s.length) throw MyMemory.ParseError("unexpected end")
            return when (val c = s[i]) {
                '[' -> { i++; val l = ArrayList<Any?>(); ws()
                    if (s.getOrNull(i) == ']') { i++; return l }
                    while (true) { l.add(value()); ws(); when (s.getOrNull(i++)) { ',' -> {} ; ']' -> return l; else -> throw MyMemory.ParseError("bad array") } }
                    @Suppress("UNREACHABLE_CODE") l }
                '{' -> { i++; val m = LinkedHashMap<String, Any?>(); ws()
                    if (s.getOrNull(i) == '}') { i++; return m }
                    while (true) { ws(); val k = string(); ws(); if (s.getOrNull(i++) != ':') throw MyMemory.ParseError("bad object")
                        m[k] = value(); ws(); when (s.getOrNull(i++)) { ',' -> {} ; '}' -> return m; else -> throw MyMemory.ParseError("bad object") } }
                    @Suppress("UNREACHABLE_CODE") m }
                '"' -> string()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) number() else throw MyMemory.ParseError("unexpected '$c'")
            }
        }
        fun lit(w: String, v: Any?): Any? { if (!s.startsWith(w, i)) throw MyMemory.ParseError("bad literal"); i += w.length; return v }
        fun number(): Double { val st = i; while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++; return s.substring(st, i).toDouble() }
        fun string(): String {
            if (s.getOrNull(i++) != '"') throw MyMemory.ParseError("expected string")
            val sb = StringBuilder()
            while (true) {
                val c = s.getOrNull(i++) ?: throw MyMemory.ParseError("unterminated string")
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> when (val e = s.getOrNull(i++) ?: throw MyMemory.ParseError("bad escape")) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                        'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                        'u' -> { if (i + 4 > s.length) throw MyMemory.ParseError("bad unicode escape"); sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> sb.append(e)          // \" \\ \/
                    }
                    else -> sb.append(c)
                }
            }
        }
    }
}

/** Languages offered as translation targets (codes understood by the web translate endpoint). */
object Languages {
    val codes = listOf(
        "af","sq","am","ar","hy","az","eu","be","bn","bs","bg","ca","ceb","zh-CN","zh-TW","co","hr","cs","da","nl","en","eo",
        "et","fi","fr","fy","gl","ka","de","el","gu","ht","ha","haw","he","hi","hmn","hu","is","ig","id","ga","it","ja","jv",
        "kn","kk","km","rw","ko","ku","ky","lo","la","lv","lt","lb","mk","mg","ms","ml","mt","mi","mr","mn","my","ne","no",
        "ny","or","ps","fa","pl","pt","pa","ro","ru","sm","gd","sr","st","sn","sd","si","sk","sl","so","es","su","sw","sv",
        "tl","tg","ta","tt","te","th","tr","tk","uk","ur","ug","uz","vi","cy","xh","yi","yo","zu")

    fun name(code: String): String =
        Locale.forLanguageTag(code).getDisplayName(Locale.getDefault()).ifBlank { code }.replaceFirstChar { it.uppercase() }

    /** The device language if offered, else English. */
    fun defaultTarget(deviceLanguage: String): String =
        if (deviceLanguage == "zh") "zh-CN" else if (deviceLanguage in codes) deviceLanguage else "en"
}

// ===== ImageActivity.kt =====
/**
 * Opens an image (Share -> Screen Text Copy, "Open with", or picked in the app),
 * finds its text on-device, and lets you drag over words and copy them.
 * Does not depend on the assistant gesture, so it works on every phone.
 */
class ImageActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var selection: SelectionView
    private lateinit var status: TextView
    private lateinit var toolbar: SelectionToolbar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))

        selection = SelectionView(this)
        status = statusChip(this, "Reading text…")
        val panel = TranslationPanel(this, scope)
        toolbar = SelectionToolbar(this).apply {
            addAction("Copy") { copySelection() }
            addAction("Search") { withSelection { startActivity(selection?.selectionCrop()?.let { img -> googleImageIntent(context, img) } ?: TextActions.searchIntent(context, it)) } }
            addAction("Translate") { withSelection { dismiss(); panel.translate(it) } }
            addAction("Share") { withSelection { startActivity(TextActions.shareIntent(it)) } }
            addAction("QR") { withSelection { QrShare.text(this, it) } }
            addAction("Select all") { selection.selectAll() }
            addAction("Full screen") { selection.selectFull() }
        }
        selection.onSelectionSettled = { r -> if (r == null) toolbar.dismiss() else toolbar.showNear(r) }
        selection.onSelectedTextChanged = { t -> if (t == null) panel.dismiss() else panel.preview(t) }
        setContentView(FrameLayout(this).apply {
            addView(selection, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(status, statusChipParams(this@ImageActivity))
            addView(toolbar, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START))
            addView(panel, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
            addView(boxToolbar(this@ImageActivity, selection) { i, _ -> if (i != null) startActivity(i) },
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START))
        })

        val uri = imageUri()
        if (uri == null) fail("No image received") else load(uri)
    }

    private fun imageUri(): Uri? =
        if (intent.action == Intent.ACTION_SEND) {
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
        } else intent.data

    private fun load(uri: Uri) {
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { decode(uri) }
            if (bmp == null) { fail("Couldn't open this image"); return@launch }
            selection.setImage(bmp)                  // the image appears at once
            selection.original = uri
            val words = try {
                // Words appear as soon as the first (fast) pass has them; the enhanced pass may improve them later.
                withContext(Dispatchers.Default) { WordOcr.run(bmp) { first -> scope.launch { showWords(first) } } }
            } catch (e: Exception) { fail("Text reading failed"); return@launch }
            if (words.isEmpty()) { fail("No text found in this image"); return@launch }
            showWords(words)
        }
    }

    /** Software ARGB_8888 bitmap, capped to ~2400 px on the long side to save memory. */
    private fun decode(uri: Uri): Bitmap? = try {
        val raw: Bitmap? = if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { dec, info, _ ->
                dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val big = max(info.size.width, info.size.height)
                if (big > MAX_SIDE) {
                    val f = MAX_SIDE.toFloat() / big
                    dec.setTargetSize((info.size.width * f).toInt(), (info.size.height * f).toInt())
                }
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = max(1, max(bounds.outWidth, bounds.outHeight) / MAX_SIDE)
            }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }
        if (raw != null && raw.config != Bitmap.Config.ARGB_8888) raw.copy(Bitmap.Config.ARGB_8888, false) else raw
    } catch (e: Exception) { null }

    private fun withSelection(block: (String) -> Unit) {
        val t = selection.selectedText()
        if (t == null) Toast.makeText(this, "Drag over the words you want first", Toast.LENGTH_SHORT).show()
        else block(t)
    }

    private fun showWords(words: List<WordBox>) { status.visibility = View.GONE; selection.setWords(words) }

    private fun fail(msg: String) { status.text = msg; status.visibility = View.VISIBLE }

    private fun copySelection() {
        val text = selection.selectedText() ?: run {
            Toast.makeText(this, "Drag over the words you want first", Toast.LENGTH_SHORT).show(); return
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Text from image", text))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object { private const val MAX_SIDE = 2400 }
}

// ===== ImageEnhance.kt =====
/** Pure pixel maths (no Android types) that makes blurry text easier for the OCR models; unit-testable on a JVM. */
object ImageEnhance {
    /**
     * [px] is ARGB. Converts to grayscale, stretches contrast so the darkest/lightest 1% become black/white
     * (undoes the washed-out look of blur), then sharpens edges with a 3x3 kernel. Returns new ARGB pixels.
     */
    fun enhance(px: IntArray, w: Int, h: Int): IntArray {
        val n = w * h
        val gray = IntArray(n)
        val hist = IntArray(256)
        for (i in 0 until n) {
            val c = px[i]
            val l = (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000
            gray[i] = l; hist[l]++
        }
        val cut = (n * 0.01).toInt()
        var lo = 0; var acc = 0
        while (lo < 255 && acc + hist[lo] <= cut) { acc += hist[lo]; lo++ }
        var hi = 255; acc = 0
        while (hi > 0 && acc + hist[hi] <= cut) { acc += hist[hi]; hi-- }
        if (hi - lo < 16) { lo = 0; hi = 255 }                 // nearly flat image: leave contrast alone
        val k = 255f / (hi - lo)
        for (i in 0 until n) gray[i] = ((gray[i] - lo) * k).toInt().coerceIn(0, 255)

        val out = IntArray(n)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val v = if (x == 0 || y == 0 || x == w - 1 || y == h - 1) gray[i]
                    else (5 * gray[i] - gray[i - 1] - gray[i + 1] - gray[i - w] - gray[i + w]).coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        return out
    }
}

// ===== MainActivity.kt =====
/** One screen: explains the app and offers the ways to start. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(col) }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->   // edge-to-edge on Android 15+
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(pad, pad + b.top, pad, pad + b.bottom); insets
        }

        col.addView(TextView(this).apply { text = "Screen Text Copy"; textSize = 24f })
        col.addView(TextView(this).apply {
            textSize = 16f; setPadding(0, pad, 0, pad)
            text = "Copy text from any image. Reading and copying work offline; the image never leaves your phone. Translate sends only the selected text to the MyMemory translation service. Search and Share send what you choose to the browser or app you pick.\n\n" +
                "EASIEST: in Gallery, Photos, or the screenshot toolbar, tap Share and choose Screen Text Copy. " +
                "Then drag over the words and tap Copy.\n\n" +
                "Or tap the button below to pick an image."
        })
        col.addView(Button(this).apply {
            text = "Pick an image"
            setOnClickListener {
                startActivityForResult(
                    Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), REQ_PICK)
            }
        })
        col.addView(TextView(this).apply {
            textSize = 16f; setPadding(0, pad, 0, pad)
            text = "ADVANCED: set this app as your digital assistant (and turn on \"Use screen and app data\") " +
                "to copy text from the live screen with the assistant gesture."
        })
        col.addView(Button(this).apply {
            text = "Open assistant settings"
            setOnClickListener { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
        })
        col.addView(Button(this).apply {
            text = "Privacy policy"
            setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_URL))) }
        })
        setContentView(scroll)
    }

    @Deprecated("Fine for this simple screen")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == REQ_PICK && resultCode == RESULT_OK && uri != null) {
            startActivity(Intent(this, ImageActivity::class.java).setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }

    companion object {
        private const val REQ_PICK = 1
        /** Host res/privacy.html (e.g. GitHub Pages) and put its real address here. The same URL goes in the Play Console and the Microsoft Store listing. */
        private const val PRIVACY_URL = "https://YOUR-USERNAME.github.io/screen-text-copy/privacy.html"
    }
}

// ===== SelectionToolbar.kt =====
/**
 * Floating pill of text actions (Copy / Translate / ...) like the system selection toolbar.
 * Add it to a FrameLayout (TOP|START, WRAP_CONTENT) and call [showNear] with the selection's
 * bounds in the parent's coordinates: it sits just above the selection, or below it when
 * there is no room above, and stays inside the screen.
 */
class SelectionToolbar(ctx: Context) : LinearLayout(ctx) {
    private val d = ctx.resources.displayMetrics.density

    init {
        orientation = VERTICAL
        visibility = GONE
        background = GradientDrawable().apply { setColor(Color.rgb(0x2E, 0x2F, 0x33)); cornerRadius = 24 * d }
        clipToOutline = true            // rounds the ripples to the pill shape
        elevation = 8 * d
    }

    fun addAction(label: String, onClick: () -> Unit) {
        val row = (getChildAt(childCount - 1) as? LinearLayout)?.takeIf { it.childCount < 4 }
            ?: LinearLayout(context).also { it.gravity = Gravity.CENTER; addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
        row.addView(TextView(context).apply {
            text = label; textSize = 14f; setTextColor(Color.rgb(0xE8, 0xEA, 0xED))
            gravity = Gravity.CENTER; minHeight = (48 * d).toInt(); minWidth = (48 * d).toInt()
            val h = (14 * d).toInt(); setPadding(h, 0, h, 0)
            isClickable = true
            background = RippleDrawable(ColorStateList.valueOf(Color.argb(0x33, 255, 255, 255)), null, ColorDrawable(Color.WHITE))
            setOnClickListener { onClick() }
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    fun dismiss() { visibility = GONE }

    /** [anchor] is the selection rectangle in the parent view's coordinates. */
    fun showNear(anchor: RectF) {
        val p = parent as? View ?: return
        if (p.width == 0 || p.height == 0) return
        val bars = ViewCompat.getRootWindowInsets(p)?.getInsets(WindowInsetsCompat.Type.systemBars())
        val side = 8 * d
        val top = (bars?.top ?: 0) + side
        val bottom = p.height - (bars?.bottom ?: 0) - side
        val gap = 12 * d

        measure(MeasureSpec.makeMeasureSpec((p.width - 2 * side).toInt(), MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(p.height, MeasureSpec.AT_MOST))
        val w = measuredWidth.toFloat()
        val h = measuredHeight.toFloat()

        var y = anchor.top - h - gap                       // preferred: above the selection
        if (y < top) {
            y = anchor.bottom + gap                        // else below it
            if (y + h > bottom) y = anchor.top + gap       // else inside it (e.g. Select all)
        }
        y = y.coerceIn(top, max(top, bottom - h))
        val x = (anchor.centerX() - w / 2f).coerceIn(side, max(side, p.width - w - side))

        translationX = x; translationY = y
        visibility = VISIBLE
    }
}

// ===== SelectionView.kt =====
/**
 * Draws an image (fit-center, dimmed) with a transparent word layer on top.
 * Dragging selects a range of words in reading order, like normal text selection.
 */
class SelectionView(ctx: Context) : View(ctx) {
    private var bmp: Bitmap? = null
    private var words: List<WordBox> = emptyList()
    private var a = -1
    private var b = -1
    private var box: RectF? = null          // picture area, in image pixels
    private var downX = 0f
    private var downY = 0f
    var onBoxSettled: ((RectF?) -> Unit)? = null
    var original: Uri? = null            // source file of an opened/shared image

    /** The untouched source file and its type, when the box covers the whole picture. */
    fun originalFile(): Pair<ByteArray, String>? {
        val u = original ?: return null
        val bm = bmp ?: return null
        val q = box ?: return null
        if (q.left > 1 || q.top > 1 || q.right < bm.width - 1 || q.bottom < bm.height - 1) return null
        return try {
            val type = context.contentResolver.getType(u)?.takeIf { it.startsWith("image/") && !it.endsWith("*") }
                ?: BitmapFactory.Options().also { o ->
                    o.inJustDecodeBounds = true
                    context.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, o) }
                }.outMimeType ?: return null
            context.contentResolver.openInputStream(u)?.use { it.readBytes() }?.let { it to type }
        } catch (e: Exception) { null }
    }
    private val longPress = Runnable {
        a = -1; b = -1; box = RectF(); performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        onSelectedTextChanged?.invoke(null); invalidate()
    }
    private val edge = Paint().apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = 4f }

    /** The boxed part of the image, or null. */
    fun boxImage(): Bitmap? {
        val bm = bmp ?: return null
        val q = box ?: return null
        val l = q.left.toInt().coerceIn(0, bm.width - 1); val t = q.top.toInt().coerceIn(0, bm.height - 1)
        val w = q.width().toInt().coerceAtMost(bm.width - l); val h = q.height().toInt().coerceAtMost(bm.height - t)
        return if (w < 8 || h < 8) null else Bitmap.createBitmap(bm, l, t, w, h)
    }

    /** Words whose centre is inside the box, line by line. */
    fun boxText(): String? {
        val q = box ?: return null
        return words.filter { q.contains(it.rect.centerX(), it.rect.centerY()) }
            .groupBy { it.line }.values.joinToString("\n") { l -> l.joinToString(" ") { it.text } }.ifEmpty { null }
    }

    /** Boxes the whole picture. */
    fun selectFull() {
        val bm = bmp ?: return
        metrics(bm)
        a = -1; b = -1
        onSelectionSettled?.invoke(null); onSelectedTextChanged?.invoke(null)
        box = RectF(0f, 0f, bm.width.toFloat(), bm.height.toFloat()); invalidate()
        onBoxSettled?.invoke(RectF(ox, oy, ox + bm.width * scale, oy + bm.height * scale))
    }

    /** The part of the picture covered by the selected words. */
    fun selectionCrop(): Bitmap? {
        val bm = bmp ?: return null
        if (a < 0 || b < 0) return null
        val u = RectF(words[a].rect)
        for (i in minOf(a, b)..maxOf(a, b)) u.union(words[i].rect)
        u.inset(-12f, -12f)
        if (!u.intersect(0f, 0f, bm.width.toFloat(), bm.height.toFloat())) return null
        return Bitmap.createBitmap(bm, u.left.toInt(), u.top.toInt(), u.width().toInt().coerceAtLeast(1), u.height().toInt().coerceAtLeast(1))
    }

    private fun clearBox() { removeCallbacks(longPress); box = null; onBoxSettled?.invoke(null) }

    private val dim = Paint().apply { color = Color.argb(0x55, 0, 0, 0) }
    private val outline = Paint().apply {
        style = Paint.Style.STROKE; color = Color.argb(0x66, 255, 255, 255); strokeWidth = 1f
    }
    private val fill = Paint().apply { color = Color.argb(0x99, 63, 140, 255) }
    private val dst = RectF()
    private val r = RectF()
    private var scale = 1f
    private var ox = 0f
    private var oy = 0f

    /**
     * Fires with the selection's bounds (this view's coordinates) once it settles, i.e. the finger
     * lifts or "Select all" is used; fires with null when the selection is cleared or being dragged.
     */
    var onSelectionSettled: ((RectF?) -> Unit)? = null

    /** Fires with the selected text every time it changes while dragging (null when nothing is selected). */
    var onSelectedTextChanged: ((String?) -> Unit)? = null

    /** Shows the image straight away, before any text is known. */
    fun setImage(image: Bitmap) {
        clearBox()
        bmp = image; words = emptyList(); a = -1; b = -1; invalidate()
        onSelectionSettled?.invoke(null); onSelectedTextChanged?.invoke(null)
    }

    /**
     * Supplies the recognized words. Ignored (returns false) once the user has started selecting,
     * so a late, better result never moves words under their finger.
     */
    fun setWords(w: List<WordBox>): Boolean {
        if (a >= 0 || box != null) return false
        words = w; invalidate(); return true
    }

    /** Forget everything (image, words, selection): nothing from the last session may stay visible. */
    fun clear() {
        clearBox()
        bmp = null; words = emptyList(); a = -1; b = -1; invalidate()
        onSelectionSettled?.invoke(null); onSelectedTextChanged?.invoke(null)
    }

    fun setContent(image: Bitmap, w: List<WordBox>) {
        clearBox()
        bmp = image; words = w; a = -1; b = -1; invalidate()
        onSelectionSettled?.invoke(null); onSelectedTextChanged?.invoke(null)
    }

    fun selectAll() {
        clearBox()
        if (words.isNotEmpty()) { a = 0; b = words.lastIndex; invalidate()
            onSelectionSettled?.invoke(selectionBounds()); onSelectedTextChanged?.invoke(selectedText())
        }
    }

    /** Union of the selected words' boxes in view space, or null if nothing is selected. */
    private fun selectionBounds(): RectF? {
        val bm = bmp ?: return null
        if (a < 0 || b < 0) return null
        metrics(bm)
        val out = RectF()
        for (i in min(a, b)..max(a, b)) {
            val w = words[i].rect
            val box = RectF(ox + w.left * scale, oy + w.top * scale, ox + w.right * scale, oy + w.bottom * scale)
            if (i == min(a, b)) out.set(box) else out.union(box)
        }
        return out
    }

    fun selectedText(): String? {
        if (a < 0 || b < 0) return null
        val lo = min(a, b); val hi = max(a, b)
        return buildString {
            for (i in lo..hi) {
                if (i > lo) {
                    val prev = words[i - 1].text
                    val sameLine = words[i].line == words[i - 1].line
                    // Chinese/Japanese are written without spaces between words.
                    append(if (!sameLine) "\n" else if (TextPrep.isCjk(prev.last()) && TextPrep.isCjk(words[i].text.first())) "" else " ")
                }
                append(words[i].text)
            }
        }
    }

    /** Fit the image inside the view, keeping its aspect ratio. */
    private fun metrics(bm: Bitmap) {
        scale = min(width / bm.width.toFloat(), height / bm.height.toFloat())
        ox = (width - bm.width * scale) / 2f
        oy = (height - bm.height * scale) / 2f
    }

    override fun onDraw(c: Canvas) {
        val bm = bmp ?: return
        metrics(bm)
        dst.set(ox, oy, ox + bm.width * scale, oy + bm.height * scale)
        c.drawBitmap(bm, null, dst, null)
        c.drawRect(dst, dim)
        val lo = if (a >= 0) min(a, b) else 1
        val hi = if (a >= 0) max(a, b) else 0
        for ((i, w) in words.withIndex()) {
            r.set(ox + w.rect.left * scale, oy + w.rect.top * scale, ox + w.rect.right * scale, oy + w.rect.bottom * scale)
            c.drawRect(r, if (i in lo..hi) fill else outline)
        }
        box?.let { r.set(ox + it.left * scale, oy + it.top * scale, ox + it.right * scale, oy + it.bottom * scale)
            c.drawRect(r, edge) }
    }

    /** Word under (x,y) in view space; nearest word within a finger-sized slop, else -1. */
    private fun hit(x: Float, y: Float): Int {
        val bm = bmp ?: return -1
        metrics(bm)
        val px = (x - ox) / scale
        val py = (y - oy) / scale
        val slop = 48f / scale
        var best = -1; var bestD = Float.MAX_VALUE
        for ((i, w) in words.withIndex()) {
            val dx = max(max(w.rect.left - px, px - w.rect.right), 0f)
            val dy = max(max(w.rect.top - py, py - w.rect.bottom), 0f)
            val d = hypot(dx, dy)
            if (d < bestD && d <= slop) { bestD = d; best = i }
        }
        return best
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val bm = bmp ?: return true
        metrics(bm)
        val moved = hypot(e.x - downX, e.y - downY) > ViewConfiguration.get(context).scaledTouchSlop
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                clearBox(); downX = e.x; downY = e.y
                val i = hit(e.x, e.y); a = i; b = i
                // Starting away from text draws a box; holding still on text does too.
                if (i < 0) box = RectF() else postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                invalidate()
                onSelectionSettled?.invoke(null)          // hide the toolbar while selecting
                onSelectedTextChanged?.invoke(selectedText())
            }
            MotionEvent.ACTION_MOVE -> {
                if (moved) removeCallbacks(longPress)
                if (box != null) {
                    fun ix(x: Float) = ((x - ox) / scale).coerceIn(0f, bm.width.toFloat())
                    fun iy(y: Float) = ((y - oy) / scale).coerceIn(0f, bm.height.toFloat())
                    box = RectF(ix(downX), iy(downY), ix(e.x), iy(e.y)).apply { sort() }
                    invalidate()
                } else if (a >= 0) {
                    val i = hit(e.x, e.y); if (i >= 0 && i != b) { b = i; invalidate(); onSelectedTextChanged?.invoke(selectedText()) }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                val q = box
                if (q == null) onSelectionSettled?.invoke(selectionBounds())
                else if (q.width() * scale < 24 || q.height() * scale < 24) { box = null; invalidate() }
                else onBoxSettled?.invoke(RectF(ox + q.left * scale, oy + q.top * scale, ox + q.right * scale, oy + q.bottom * scale))
            }
        }
        return true
    }
}

/** Opens [img] in the Google app (Lens), or null if the app is unavailable. */
fun googleImageIntent(ctx: Context, img: Bitmap): Intent? {
    val f = File(File(ctx.cacheDir, "shared").apply { mkdirs() }, "search.png")
    f.outputStream().use { img.compress(Bitmap.CompressFormat.PNG, 100, it) }
    val u = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    val i = Intent(Intent.ACTION_SEND).setType("image/png").setPackage("com.google.android.googlequicksearchbox")
        .putExtra(Intent.EXTRA_STREAM, u)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    i.clipData = ClipData.newRawUri("image", u)
    return i.takeIf { it.resolveActivity(ctx.packageManager) != null }
}

// ===== BoxToolbar =====
/** Actions for a boxed picture area. [run] gets an intent to start (or null) and whether we are done. */
fun boxToolbar(ctx: Context, sel: SelectionView, run: (Intent?, Boolean) -> Unit): SelectionToolbar {
    fun toast(m: String) = Toast.makeText(ctx, m, Toast.LENGTH_SHORT).show()
    var mime = "image/png"
    fun uri(): Uri? {
        val dir = File(ctx.cacheDir, "shared").apply { mkdirs() }
        val src = sel.originalFile()
        mime = src?.second ?: "image/png"
        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "png"
        val f = File(dir, "selection.$ext")
        if (src != null) f.writeBytes(src.first)
        else {
            val img = sel.boxImage() ?: return null
            f.outputStream().use { img.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        return FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    }
    fun send(title: String) {
        val u = uri() ?: return
        val i = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, u)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = ClipData.newRawUri("image", u)
        // Search goes straight to the Google app (Lens) when it is installed.
        val google = Intent(i).setPackage("com.google.android.googlequicksearchbox").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (title.startsWith("Search") && google.resolveActivity(ctx.packageManager) != null) { run(google, true); return }
        run(Intent.createChooser(i, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION), true)
    }
    val tb = SelectionToolbar(ctx).apply {
        addAction("Copy image") {
            val u = uri() ?: return@addAction
            ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newUri(ctx.contentResolver, "image", u))
            toast("Image copied"); run(null, true)
        }
        addAction("Copy text") {
            val t = sel.boxText()
            if (t == null) toast("No text in this box") else { TextActions.copy(ctx, t); toast("Copied"); run(null, true) }
        }
        addAction("Search image") { send("Search with (e.g. Google Lens)") }
        addAction("Share") { send("Share image") }
        addAction("QR") {
            val src = sel.originalFile()
            if (src != null) {
                val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(src.second) ?: "img"
                QrShare.serve(this, src.first, src.second, "selection.$ext")
                return@addAction
            }
            val img = sel.boxImage() ?: return@addAction
            val png = java.io.ByteArrayOutputStream().also { img.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            QrShare.serve(this, png, "image/png", "selection.png")
        }
        addAction("Full screen") { sel.selectFull() }
    }
    sel.onBoxSettled = { r -> if (r == null) tb.dismiss() else tb.showNear(r) }
    return tb
}

// ===== StatusChip.kt =====
/** Small rounded status message ("Reading text…"), so the screen underneath stays visible while OCR runs. */
fun statusChip(ctx: Context, text: String): TextView {
    val d = ctx.resources.displayMetrics.density
    return TextView(ctx).apply {
        this.text = text; textSize = 16f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        setPadding((18 * d).toInt(), (10 * d).toInt(), (18 * d).toInt(), (10 * d).toInt())
        background = GradientDrawable().apply { setColor(Color.argb(0xDD, 0x20, 0x21, 0x24)); cornerRadius = 100 * d }
        elevation = 8 * d
    }
}

fun statusChipParams(ctx: Context): FrameLayout.LayoutParams =
    FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
        Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (120 * ctx.resources.displayMetrics.density).toInt() }

// ===== TextActions.kt =====
/** Copy / Translate / Share for the selected text. Translate and Share use the phone's own chooser. */
object TextActions {
    fun copy(ctx: Context, text: String) {
        ctx.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Text from screen", text))
    }

    /** Search in the Google app; the browser if it is missing or disabled. */
    fun searchIntent(ctx: Context, text: String): Intent {
        val q = text.take(1500)
        val google = Intent(Intent.ACTION_WEB_SEARCH).setPackage("com.google.android.googlequicksearchbox")
            .putExtra("query", q).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (google.resolveActivity(ctx.packageManager) != null) return google
        return Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Opens the share sheet. */
    fun shareIntent(text: String): Intent = Intent.createChooser(
        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Lists installed apps that can translate text (Google Translate, Samsung, etc.). */
    fun translateIntent(text: String): Intent = Intent.createChooser(
        Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
            .putExtra(Intent.EXTRA_PROCESS_TEXT, text)
            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true), "Translate with"
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

// ===== TextPrep.kt =====
/** Pure text helpers (no Android types) so they can be unit-tested on a plain JVM. */
object TextPrep {
    private const val BREAKS = ".!?;, \u0964\u3002"
    private const val SENTENCE_END = ".!?:;।॥。！？"   // includes the Devanagari danda and CJK stops

    /** Chinese/Japanese are written without spaces between words. */
    fun isCjk(c: Char): Boolean =
        Character.UnicodeScript.of(c.code) in CJK_SCRIPTS || c.code in 0x3000..0x303F || c.code in 0xFF00..0xFFEF

    private val CJK_SCRIPTS = setOf(
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA)

    /**
     * OCR returns one text line per visual line, so a wrapped sentence arrives cut in the middle.
     * Translators do much better on whole sentences: glue lines together unless the previous line
     * ended a sentence (then the line break is kept).
     */
    fun reflow(s: String): String {
        val sb = StringBuilder()
        for (raw in s.split('\n')) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (sb.isNotEmpty()) {
                val prev = sb.last()
                when {
                    prev in SENTENCE_END -> sb.append('\n')
                    isCjk(prev) && isCjk(line.first()) -> {}
                    else -> sb.append(' ')
                }
            }
            sb.append(line)
        }
        return sb.toString()
    }

    /** Splits [s] into pieces of at most [max] characters, preferably at line breaks (MyMemory accepts about 500 characters per request). */
    fun chunks(s: String, max: Int = 450): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        fun flush() { if (cur.isNotEmpty()) { out.add(cur.toString()); cur.setLength(0) } }
        for (line in s.split('\n')) {
            var rest = line
            while (rest.length > max) {
                flush()
                var cut = rest.lastIndexOfAny(BREAKS.toCharArray(), max - 1)        // cut at punctuation or a space if possible
                if (cut < max / 4) cut = max - 1
                out.add(rest.substring(0, cut + 1)); rest = rest.substring(cut + 1)
            }
            if (cur.isNotEmpty() && cur.length + 1 + rest.length > max) flush()
            if (cur.isNotEmpty()) cur.append('\n')
            cur.append(rest)
        }
        flush()
        return out
    }
}

// ===== TextTranslator.kt =====
/**
 * Online translation through MyMemory (api.mymemory.translated.net): free, no API key, detects the
 * source language. The selected text IS sent to MyMemory.
 * Anonymous use allows roughly 5,000 characters a day; putting a real email in [EMAIL] raises that
 * to roughly 50,000. See mymemory.translated.net/doc for the current limits.
 */
object TextTranslator {
    /** Optional: your email, sent as MyMemory's "de" parameter to raise the free daily limit. */
    private const val EMAIL = ""

    /** [source] is the detected language (may be empty). */
    data class Result(val text: String, val source: String, val target: String)

    /** The server could not be reached normally: HTTP error code. */
    class HttpError(val code: Int) : Exception("HTTP $code")

    /** MyMemory answered but refused: [status] 429 means the daily free limit is used up. */
    class ServiceError(val status: Int) : Exception("MyMemory status $status")

    private const val ENDPOINT = "https://api.mymemory.translated.net/get"

    suspend fun translate(text: String, target: String): Result = withContext(Dispatchers.IO) {
        var r = request(text, target)
        // Already in the target language: show English instead (unless English was the target).
        if (r.source.isNotEmpty() && r.source.substringBefore('-') == target.substringBefore('-') && target != "en") r = request(text, "en")
        r
    }

    private fun request(text: String, target: String): Result {
        var source = ""
        val out = StringBuilder()
        for ((i, part) in TextPrep.chunks(text).withIndex()) {
            val p = MyMemory.parse(get(part, target))
            if (p.status != 200) throw ServiceError(p.status)
            if (i == 0) source = p.source else out.append('\n')
            out.append(p.text)
        }
        return Result(out.toString().trim(), source, target)
    }

    private fun get(q: String, target: String): String {
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val url = URL("$ENDPOINT?q=${enc(q)}&langpair=Autodetect%7C${enc(target)}" + if (EMAIL.isNotEmpty()) "&de=${enc(EMAIL)}" else "")
        val c = url.openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000; c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (c.responseCode != 200) throw HttpError(c.responseCode)
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            c.disconnect()
        }
    }
}

// ===== TranslationPanel.kt =====
/**
 * Bottom sheet. While the user drags it shows the selected text live ([preview]);
 * after Translate it shows the text, the translation ([translate]).
 * Add to a FrameLayout with MATCH_PARENT x WRAP_CONTENT and Gravity.BOTTOM.
 * Tap the language line to change the target language.
 */
class TranslationPanel(ctx: Context, private val scope: CoroutineScope) : LinearLayout(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val maxH = (ctx.resources.displayMetrics.heightPixels * 0.25f).toInt()
    private val prefs = ctx.getSharedPreferences("translate", Context.MODE_PRIVATE)
    private var target: String = prefs.getString("target", null) ?: Languages.defaultTarget(Locale.getDefault().language)
    private var original = ""
    private var translated: String? = null
    private var job: Job? = null

    private val fg = Color.rgb(0xE8, 0xEA, 0xED)
    private val dim = Color.rgb(0x9A, 0xA0, 0xA6)
    private val accent = Color.rgb(0x8A, 0xB4, 0xF8)

    private class CappedScroll(ctx: Context, val maxH: Int) : ScrollView(ctx) {
        override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
    }

    private val langLabel = TextView(ctx).apply {
        textSize = 14f; setTextColor(accent); setPadding(0, (4 * d).toInt(), 0, (8 * d).toInt())
        setOnClickListener { togglePicker() }
    }
    private val source = TextView(ctx).apply {            // the selected text, as read from the screen
        textSize = 14f; setTextColor(dim); maxLines = 3; ellipsize = TextUtils.TruncateAt.END
        setPadding(0, 0, 0, (8 * d).toInt())
    }
    private val body = TextView(ctx).apply { textSize = 20f; setTextColor(fg) }
    private val previewText = TextView(ctx).apply { textSize = 18f; setTextColor(fg) }
    private val previewScroll = CappedScroll(ctx, maxH).apply { addView(previewText); visibility = GONE }
    private val actions = LinearLayout(ctx)
    private val consentRow = LinearLayout(ctx)

    private var collapsed = false
    private var previewMode = true

    /** Tap the handle, or swipe it down / up, to minimize / restore the sheet. */
    private val handleArea = FrameLayout(ctx).apply {
        addView(View(ctx).apply {
            background = GradientDrawable().apply { setColor(Color.rgb(0x80, 0x84, 0x89)); cornerRadius = 3 * d }
        }, FrameLayout.LayoutParams((44 * d).toInt(), (5 * d).toInt(), Gravity.CENTER))
        var downY = 0f
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> downY = e.rawY
                MotionEvent.ACTION_UP -> {
                    val dy = e.rawY - downY
                    when {
                        dy > 24 * d -> setCollapsed(true)
                        dy < -24 * d -> setCollapsed(false)
                        kotlin.math.abs(dy) < 10 * d -> setCollapsed(!collapsed)
                    }
                }
            }
            true
        }
    }

    private fun setCollapsed(c: Boolean) { collapsed = c; showMode(previewMode) }
    private val bodyScroll = CappedScroll(ctx, maxH).apply { addView(body) }
    private val list = LinearLayout(ctx).apply { orientation = VERTICAL }
    private val pickerScroll = CappedScroll(ctx, maxH * 2).apply { addView(list); visibility = GONE }

    init {
        orientation = VERTICAL
        visibility = GONE
        background = GradientDrawable().apply {
            setColor(Color.rgb(0x20, 0x21, 0x24)); val r = 24 * d
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        elevation = 16 * d
        isClickable = true                      // keep touches off the image underneath
        addView(handleArea, LayoutParams(LayoutParams.MATCH_PARENT, (28 * d).toInt()))
        addView(previewScroll)
        addView(langLabel)
        addView(source)
        addView(bodyScroll)
        addView(pickerScroll)
        addView(actions.apply {
            gravity = Gravity.END
            addView(action("Copy") { copy() })
            addView(action("Close") { dismiss() })
        })
        addView(consentRow.apply {
            gravity = Gravity.END; visibility = GONE
            addView(action("Not now") { dismiss() })
            addView(action("Allow") {
                prefs.edit().putBoolean("online_consent", true).apply()
                translate(original)
            })
        })
        applyPadding(0)
    }

    private fun applyPadding(navBar: Int) {
        val p = (16 * d).toInt()
        setPadding(p, (12 * d).toInt(), p, (4 * d).toInt() + navBar)
    }

    /** Live view of the text being selected: text only, no translation yet. */
    fun preview(selected: String) {
        job?.cancel()
        previewText.text = selected
        placeAboveNavBar()
        showMode(preview = true)
        visibility = VISIBLE
    }

    /** Forget everything: nothing from the previous use may show when the sheet next appears. */
    fun reset() {
        job?.cancel(); visibility = GONE
        collapsed = false; previewMode = true; translated = null; original = ""
        previewText.text = ""; source.text = ""; body.text = ""
    }

    fun translate(selected: String) {
        collapsed = false                       // the user asked for a result: open the sheet
        original = selected
        source.text = selected
        if (!prefs.getBoolean("online_consent", false)) { askConsent(); return }
        placeAboveNavBar()
        showMode(preview = false)
        visibility = VISIBLE
        run()
    }

    fun dismiss() { job?.cancel(); visibility = GONE }

    private fun placeAboveNavBar() {
        val bars = (parent as? View)?.let { ViewCompat.getRootWindowInsets(it)?.getInsets(WindowInsetsCompat.Type.systemBars()) }
        applyPadding(bars?.bottom ?: 0)
    }

    private fun showMode(preview: Boolean) {
        previewMode = preview
        val full = if (preview || collapsed) GONE else VISIBLE
        previewScroll.visibility = if (preview && !collapsed) VISIBLE else GONE
        langLabel.visibility = full; source.visibility = full; bodyScroll.visibility = full; actions.visibility = full
        pickerScroll.visibility = GONE; consentRow.visibility = GONE
    }

    /** Shown once, before the first text is ever sent to the translation service. */
    private fun askConsent() {
        job?.cancel()
        placeAboveNavBar()
        showMode(preview = false)
        langLabel.text = "Online translation"
        body.text = "Translate sends the text you selected to the MyMemory translation service over the internet. " +
            "Nothing else is sent. Reading and copying text stay on your phone."
        actions.visibility = GONE; consentRow.visibility = VISIBLE
        visibility = VISIBLE
    }

    private fun run() {
        job?.cancel()
        translated = null
        body.text = "Translating…"
        langLabel.text = "Detecting language…"
        job = scope.launch {
            try {
                val r = TextTranslator.translate(TextPrep.reflow(original), target)
                translated = r.text
                body.text = r.text
                langLabel.text = (if (r.source.isEmpty()) "" else "${Languages.name(r.source)} → ") + "${Languages.name(r.target)}  ▾"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                langLabel.text = "→ ${Languages.name(target)}  ▾"
                body.text = when {
                    e is TextTranslator.ServiceError && e.status == 429 -> "Today's free translation limit is used up. Try again tomorrow."
                    e is TextTranslator.ServiceError -> "The translation service refused the request (${e.status})."
                    e is TextTranslator.HttpError -> "The translation service returned an error (${e.code}). Try again later."
                    e is MyMemory.ParseError -> "The translation service sent an unexpected reply. Try again."
                    e is java.io.IOException -> "No internet connection. Translate needs to be online."
                    else -> "Couldn't translate this text."
                }
            }
        }
    }

    private fun togglePicker() {
        if (pickerScroll.visibility == VISIBLE) { showBody(); return }
        list.removeAllViews()
        for (tag in Languages.codes.sortedBy { Languages.name(it) }) {
            list.addView(TextView(context).apply {
                this.text = Languages.name(tag); textSize = 16f
                setTextColor(if (tag == target) accent else fg)
                setPadding(0, (10 * d).toInt(), 0, (10 * d).toInt())
                setOnClickListener {
                    target = tag; prefs.edit().putString("target", tag).apply()
                    showBody(); run()
                }
            })
        }
        source.visibility = GONE; bodyScroll.visibility = GONE; pickerScroll.visibility = VISIBLE
    }

    private fun showBody() { pickerScroll.visibility = GONE; source.visibility = VISIBLE; bodyScroll.visibility = VISIBLE }

    private fun copy() {
        val t = translated ?: return
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Translation", t))
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }

    private fun action(label: String, onClick: () -> Unit) = TextView(context).apply {
        this.text = label; textSize = 14f; setTextColor(accent); gravity = Gravity.CENTER
        minHeight = (48 * d).toInt(); setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
        setOnClickListener { onClick() }
    }
}

// ===== WordOcr.kt =====
/** One recognized word. [rect] is in the source bitmap's pixel space; [line] is its reading-order line index. */
data class WordBox(val text: String, val rect: RectF, val line: Int)

/**
 * Word-level OCR used by the on-demand selection layer.
 * ML Kit has one on-device model per script: Latin, Devanagari, Chinese, Japanese and Korean.
 * Pass 1 runs all of them at once on the image as is and keeps the result they are most confident about.
 * Pass 2 re-reads an upscaled, contrast-stretched, sharpened copy with the winning model, which
 * recovers text that blur or low resolution hid; it wins only if it clearly finds more.
 */
object WordOcr {
    private val recognizers: List<TextRecognizer> by lazy {
        listOf(
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS),
            TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build()),
            TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()),
            TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()),
            TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()),
        )
    }

    private class Pass(val words: List<WordBox>, val score: Float, val model: Int)

    /**
     * [onFirst] is called as soon as the fast first pass has words (from a background thread), so the
     * caller can show them at once; the returned list is the final, possibly improved, result.
     */
    suspend fun run(bitmap: Bitmap, onFirst: (List<WordBox>) -> Unit = {}): List<WordBox> {
        var failure: Exception? = null
        val first = best(bitmap, recognizers.indices.toList()) { failure = it }
        if (first.words.isEmpty() && failure != null) throw failure!!
        if (first.words.isNotEmpty()) onFirst(first.words)

        val enhanced = (try { enhance(bitmap) } catch (e: OutOfMemoryError) { null }) ?: return first.words
        try {
            val (img, scale) = enhanced
            val models = if (first.model >= 0) listOf(first.model) else recognizers.indices.toList()
            val second = best(img, models) { }
            if (second.words.isEmpty()) return first.words
            val mapped = second.words.map { w ->                      // back to the original bitmap's pixels
                WordBox(w.text, RectF(w.rect.left / scale, w.rect.top / scale, w.rect.right / scale, w.rect.bottom / scale), w.line)
            }
            return if (first.words.isEmpty() || second.score > first.score * 1.05f) mapped else first.words
        } finally {
            enhanced.first.recycle()
        }
    }

    /** Runs the given models at the same time and keeps the most confident result. */
    private suspend fun best(bitmap: Bitmap, models: List<Int>, onError: (Exception) -> Unit): Pass = coroutineScope {
        val passes = models.map { m ->
            async {
                try {
                    val (words, score) = recognize(recognizers[m], bitmap)
                    Pass(words, score, m)
                } catch (e: Exception) { onError(e); null }     // one model failing must not hide the others
            }
        }.awaitAll().filterNotNull()
        val top = passes.maxByOrNull { it.score }
        if (top == null || top.score <= 0f) Pass(emptyList(), 0f, -1) else top
    }

    /** Upscale (up to 2x, capped at 3600 px on the long side), then contrast-stretch and sharpen. */
    private fun enhance(src: Bitmap): Pair<Bitmap, Float>? {
        val big = max(src.width, src.height)
        val scale = max(1f, min(2f, 3600f / big))
        val w = (src.width * scale).toInt(); val h = (src.height * scale).toInt()
        val scaled = if (scale == 1f) src else Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        scaled.getPixels(px, 0, w, 0, 0, w, h)
        if (scaled !== src) scaled.recycle()
        return Bitmap.createBitmap(ImageEnhance.enhance(px, w, h), w, h, Bitmap.Config.ARGB_8888) to scale
    }

    /** Words plus a score: sum of (confidence x characters). Wrong-script models give low-confidence noise. */
    private suspend fun recognize(rec: TextRecognizer, bitmap: Bitmap): Pair<List<WordBox>, Float> =
        suspendCancellableCoroutine { cont ->
            rec.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { result -> cont.resume(toWords(result)) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }

    private fun toWords(result: Text): Pair<List<WordBox>, Float> {
        val out = ArrayList<WordBox>()
        var score = 0f
        var line = 0
        for (block in result.textBlocks) for (l in block.lines) {
            for (el in l.elements) {                 // elements == words
                val bb = el.boundingBox ?: continue
                out.add(WordBox(el.text, RectF(bb), line))
                score += el.confidence * el.text.length
            }
            line++
        }
        return out to score
    }
}

// ===== QrShare.kt =====
/** Shows a QR code over the current screen. Big content is served on the local network while it is open. */
object QrShare {
    private var preview: Any? = null     // Bitmap or text shown above the code

    private fun remember(data: ByteArray, type: String) {
        preview = if (type.startsWith("text/")) String(data) else {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, o)
            o.inSampleSize = maxOf(1, maxOf(o.outWidth, o.outHeight) / 1200); o.inJustDecodeBounds = false
            BitmapFactory.decodeByteArray(data, 0, data.size, o)
        }
    }

    fun text(from: View, t: String) {
        val bytes = t.toByteArray()
        preview = t
        if (bytes.size <= 800) show(from, t, "Scan to get the text. Tap to close.", null)
        else serve(from, bytes, "text/plain; charset=utf-8", "selection.txt")
    }

    fun serve(from: View, data: ByteArray, type: String, name: String) {
        remember(data, type)
        val ip = java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { n -> n.isUp && listOf("wlan", "ap", "swlan", "eth").any { n.name.startsWith(it) } }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }
        if (ip == null) {
            show(from, null, "No Wi-Fi or hotspot. Use the button below for any network.\n\nTap elsewhere to close.", null) { upload(from, data, type, name) }
            return
        }
        val server = java.net.ServerSocket(0)
        val path = "/" + java.util.UUID.randomUUID().toString().replace("-", "")
        Thread {
            while (!server.isClosed) try {
                val client = server.accept()
                Thread {
                    try {
                        client.use { c ->
                            c.soTimeout = 10000
                            val input = c.getInputStream().bufferedReader()
                            val request = input.readLine()?.split(" ")
                            while (!input.readLine().isNullOrEmpty()) { }   // unread headers would reset the connection
                            val ok = request?.getOrNull(1) == path
                            val out = c.getOutputStream()
                            val head = if (ok) "200 OK\r\nContent-Type: $type\r\nContent-Disposition: attachment; filename=\"$name\"\r\nContent-Length: ${data.size}"
                                       else "404 Not Found\r\nContent-Length: 0"
                            out.write("HTTP/1.1 $head\r\nConnection: close\r\n\r\n".toByteArray())
                            if (ok && request?.getOrNull(0) != "HEAD") out.write(data)
                            out.flush()
                            c.shutdownOutput()
                            try { while (input.read() >= 0) { } } catch (_: java.io.IOException) { }
                        }
                    } catch (_: java.io.IOException) { }
                }.start()
            } catch (_: java.io.IOException) { }
        }.start()
        show(from, "http://${ip.hostAddress}:${server.localPort}$path",
            "Scan on a device on the same Wi-Fi or hotspot to download. Tap to close.", server) { upload(from, data, type, name) }
    }

    /** Temporary public upload (Litterbox, deleted after 1 hour); only runs when the button is tapped. */
    private fun upload(from: View, original: ByteArray, originalType: String, originalName: String) {
        val screen = show(from, null, "Preparing...", null) ?: return
        val caption = screen.findViewWithTag<TextView>("caption")
        Thread {
            val data = original; val type = originalType; val name = originalName   // never re-encoded
            val url = try {
                val edge = "stc" + java.util.UUID.randomUUID().toString().replace("-", "")
                val c = java.net.URL("https://litterbox.catbox.moe/resources/internals/api.php").openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 15000; c.readTimeout = 60000; c.doOutput = true
                c.setChunkedStreamingMode(16 * 1024)
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$edge")
                c.setRequestProperty("User-Agent", "ScreenTextCopy")
                c.outputStream.use { o ->
                    fun w(t: String) = o.write(t.toByteArray())
                    for ((k, v) in listOf("reqtype" to "fileupload", "time" to "1h"))
                        w("--$edge\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n")
                    w("--$edge\r\nContent-Disposition: form-data; name=\"fileToUpload\"; filename=\"$name\"\r\nContent-Type: $type\r\n\r\n")
                    var sent = 0
                    while (sent < data.size) {
                        if (!screen.isAttachedToWindow) throw java.io.IOException("closed")
                        val n = minOf(16 * 1024, data.size - sent)
                        o.write(data, sent, n); o.flush(); sent += n
                        val percent = sent * 100L / data.size
                        caption.post { caption.text = "Uploading $percent%" }
                    }
                    w("\r\n--$edge--\r\n")
                }
                c.inputStream.bufferedReader().use { it.readText().trim() }.takeIf { it.startsWith("https://") }
            } catch (_: java.io.IOException) { null }
            from.post {
                val parent = screen.parent as? ViewGroup ?: return@post   // closed meanwhile
                parent.removeView(screen)
                if (url != null) show(from, url, "Scan from any network. Link lasts 1 hour.", null)
                else show(from, null, "Upload failed. Check your internet and try again. Tap to close.", null)
            }
        }.start()
    }

    private fun show(from: View, content: String?, caption: String, server: java.net.ServerSocket?, online: (() -> Unit)? = null): View? {
        val root = from.rootView as? ViewGroup ?: return null
        val ctx = from.context
        val qr = content?.let {
            try {
                val hints = mapOf(com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8", com.google.zxing.EncodeHintType.MARGIN to 4)
                val m = com.google.zxing.qrcode.QRCodeWriter().encode(it, com.google.zxing.BarcodeFormat.QR_CODE, 600, 600, hints)
                val px = IntArray(600 * 600) { i -> if (m.get(i % 600, i / 600)) Color.BLACK else Color.WHITE }
                Bitmap.createBitmap(px, 600, 600, Bitmap.Config.ARGB_8888)
            } catch (e: com.google.zxing.WriterException) {
                Toast.makeText(ctx, "Couldn't make the QR code", Toast.LENGTH_LONG).show()
                server?.close(); return null
            }
        }
        val overlay = object : LinearLayout(ctx) {
            override fun onDetachedFromWindow() { super.onDetachedFromWindow(); server?.close() }
            override fun onWindowVisibilityChanged(v: Int) {
                super.onWindowVisibilityChanged(v)
                if (v != View.VISIBLE) { server?.close(); post { (parent as? ViewGroup)?.removeView(this) } }
            }
        }
        val dm = ctx.resources.displayMetrics
        fun dp(v: Int) = (v * dm.density).toInt()
        val full = LinearLayout.LayoutParams.MATCH_PARENT
        val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
        fun label(t: String, size: Float) = TextView(ctx).apply {
            text = t; textSize = size; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        val close = { server?.close(); root.removeView(overlay) }

        overlay.orientation = LinearLayout.VERTICAL
        overlay.setBackgroundColor(Color.BLACK)
        overlay.elevation = 100f
        overlay.keepScreenOn = true          // screen-off would stop the local download
        overlay.isClickable = true           // keeps touches off the picture underneath
        val bars = ViewCompat.getRootWindowInsets(root)?.getInsets(WindowInsetsCompat.Type.systemBars())
        overlay.setPadding(0, bars?.top ?: 0, 0, 0)

        overlay.addView(android.widget.FrameLayout(ctx).apply {
            addView(label("QR share", 22f), android.widget.FrameLayout.LayoutParams(full, full))
            addView(label("\u2190", 26f).apply { setOnClickListener { close() } },
                android.widget.FrameLayout.LayoutParams(dp(56), full, Gravity.START))
        }, LinearLayout.LayoutParams(full, dp(56)))

        val p = preview
        val top: View = if (p is Bitmap) android.widget.ImageView(ctx).apply { setImageBitmap(p) }
                        else label(p as? String ?: "", 16f).apply { maxLines = 8; ellipsize = android.text.TextUtils.TruncateAt.END }
        overlay.addView(top, LinearLayout.LayoutParams(full, 0, 1f).apply { setMargins(dp(24), dp(8), dp(24), dp(16)) })

        val sheet = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            val r = dp(28).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.rgb(0x22, 0x23, 0x27)); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(dp(16), dp(16), dp(16), dp(16) + (bars?.bottom ?: 0))
        }
        val side = minOf(dm.widthPixels * 0.65f, dm.heightPixels * 0.34f).toInt()
        if (qr != null) sheet.addView(android.widget.ImageView(ctx).apply { setImageBitmap(qr) },
            LinearLayout.LayoutParams(side, side))
        sheet.addView(label(caption.replace("Tap elsewhere to close.", "").replace("Tap to close.", "").trim(), 14f),
            LinearLayout.LayoutParams(full, wrap).apply { topMargin = dp(12) })
        sheet.getChildAt(sheet.childCount - 1).tag = "caption"
        if (online != null) sheet.addView(android.widget.Button(ctx).apply {
            text = "Any network: upload (public link, 1 hour)"
            setOnClickListener { close(); online() }
        }, LinearLayout.LayoutParams(wrap, wrap).apply { topMargin = dp(12) })
        overlay.addView(sheet, LinearLayout.LayoutParams(full, wrap))
        root.addView(overlay, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return overlay
    }
}
