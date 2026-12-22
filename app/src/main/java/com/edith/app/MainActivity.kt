package com.edith.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.speech.RecognizerIntent
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.view.Gravity
import android.widget.*
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

// ===== Settings: change ONE thing at a time =====
const val BAUD = 2000000              // must equal "#define BAUD" in edith_esp32cam_usb.ino
const val ROTATE_DEG = -90f           // -90 = turn left (counter-clockwise), 90 = right, 180 = upside down, 0 = none
const val MODEL = "gemini-3.5-flash-lite"   // copy the exact model name from your describe.py if different
const val PROMPT = "انت عيون لشخص كفيف. اوصف اللي قدامه بالعربي المصري البسيط في جملتين أو تلاتة بالكتير. " +
    "قول الأخطار الأول (سلم، حفرة، عربية، باب). اذكر اليمين والشمال من وجهة نظر الشخص. من غير مقدمات."
const val TTS_RATE = 0.8f             // voice speed: 1.0 normal, lower = slower (0.7 very slow)
const val ACTION_USB = "com.edith.app.USB_PERMISSION"

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var preview: ImageView
    private lateinit var status: TextView
    private lateinit var answer: TextView
    private lateinit var keyBox: EditText
    private lateinit var tts: TextToSpeech
    private var ttsReady = false
    @Volatile private var lastJpeg: ByteArray? = null
    @Volatile private var running = false
    @Volatile private var frames = 0
    private var shown: ByteArray? = null
    private var lastCount = 0
    private var lastT = System.currentTimeMillis()
    private var port: UsbSerialPort? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { connect() }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B1B33")); setPadding(24, 48, 24, 24) }
        status = TextView(this).apply { setTextColor(Color.parseColor("#22D3EE")); textSize = 14f; text = "جاري التوصيل بالكاميرا..." }
        preview = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
        answer = TextView(this).apply { setTextColor(Color.WHITE); textSize = 20f; gravity = Gravity.END; setPadding(0, 16, 0, 16); text = "" }
        val sc = ScrollView(this).apply { addView(answer) }
        fun styled(t: String, col: String, f: () -> Unit) = Button(this).apply {
            text = t; textSize = 20f; setTextColor(Color.parseColor("#0B1B33")); setOnClickListener { f() }
            background = GradientDrawable().apply { setColor(Color.parseColor(col)); cornerRadius = 36f } }
        val btn = styled("اوصف لي اللي قدامي", "#22D3EE") { describe("") }
        val ask = styled("🎤 اسأل بصوتك", "#F5B301") { listen(1, "اسأل سؤالك") }
        val nav = styled("🗺️ خريطة: روح مكان", "#22D3EE") { listen(2, "قول اسم المكان") }
        keyBox = EditText(this).apply { hint = "مفتاح Gemini (مرة واحدة)"; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); setSingleLine() }
        keyBox.setText(getSharedPreferences("e", 0).getString("key", ""))
        val save = Button(this).apply { text = "احفظ المفتاح"; setOnClickListener {
            getSharedPreferences("e", 0).edit().putString("key", keyBox.text.toString().trim()).apply(); toast("اتحفظ") } }
        root.addView(status)
        root.addView(preview, LinearLayout.LayoutParams(-1, 0, 3f))
        root.addView(sc, LinearLayout.LayoutParams(-1, 0, 2f))
        for (b in listOf(btn, ask, nav)) root.addView(b, LinearLayout.LayoutParams(-1, 170).apply { topMargin = 14 })
        root.addView(keyBox); root.addView(save)
        setContentView(root)

        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                var r = tts.setLanguage(Locale("ar", "EG"))
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) r = tts.setLanguage(Locale("ar"))
                tts.setSpeechRate(TTS_RATE)
                ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
                if (!ttsReady) toast("مفيش صوت عربي: نزّل Arabic من إعدادات Google Text-to-speech")
            }
        }
        val f = IntentFilter(ACTION_USB)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(usbReceiver, f)
        connect()
        ui.post(object : Runnable { override fun run() {
            showFrame()
            val now = System.currentTimeMillis()
            if (now - lastT >= 1000) { val f = frames; if (running) status.text = "متصل — " + (f - lastCount) + " صورة/ثانية"; lastCount = f; lastT = now }
            ui.postDelayed(this, 40) } })
    }

    private fun toast(s: String) { ui.post { Toast.makeText(this, s, Toast.LENGTH_LONG).show() } }
    private fun setStatus(s: String) { ui.post { status.text = s } }

    private fun connect() {
        if (running) return
        val mgr = getSystemService(Context.USB_SERVICE) as UsbManager
        val driver = UsbSerialProber.getDefaultProber().findAllDrivers(mgr).firstOrNull()
        if (driver == null) { setStatus("الكاميرا مش موصلة (فعّل OTG من إعدادات الموبايل)"); ui.postDelayed({ connect() }, 2000); return }
        if (!mgr.hasPermission(driver.device)) {
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB).setPackage(packageName), PendingIntent.FLAG_MUTABLE)
            mgr.requestPermission(driver.device, pi); setStatus("اضغط موافق على إذن USB"); return
        }
        val conn = mgr.openDevice(driver.device) ?: run { setStatus("فشل فتح الجهاز"); return }
        try {
            val p = driver.ports[0]; p.open(conn)
            p.setParameters(BAUD, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            p.dtr = false; p.rts = false
            port = p; running = true; setStatus("متصل بالكاميرا")
            Thread { readLoop(p) }.start()
        } catch (e: Exception) { setStatus("خطأ: " + e.message) }
    }

    // each picture on the cable:  "EDTH" + 4 bytes length (little-endian) + JPEG
    private fun readLoop(p: UsbSerialPort) {
        var acc = ByteArray(1 shl 20); var len = 0
        val tmp = ByteArray(16384)
        try {
            while (running) {
                val n = p.read(tmp, 500)
                if (n <= 0) continue
                if (len + n > acc.size) acc = acc.copyOf(maxOf(acc.size * 2, len + n))
                System.arraycopy(tmp, 0, acc, len, n); len += n
                while (true) {
                    var i = -1
                    for (k in 0..len - 4) if (acc[k] == 'E'.code.toByte() && acc[k + 1] == 'D'.code.toByte() && acc[k + 2] == 'T'.code.toByte() && acc[k + 3] == 'H'.code.toByte()) { i = k; break }
                    if (i < 0) { if (len > 3) { System.arraycopy(acc, len - 3, acc, 0, 3); len = 3 }; break }
                    if (len < i + 8) { System.arraycopy(acc, i, acc, 0, len - i); len -= i; break }
                    val sz = (acc[i + 4].toInt() and 255) or ((acc[i + 5].toInt() and 255) shl 8) or ((acc[i + 6].toInt() and 255) shl 16) or ((acc[i + 7].toInt() and 255) shl 24)
                    if (sz < 100 || sz > 300000) { System.arraycopy(acc, i + 1, acc, 0, len - i - 1); len -= i + 1; continue }
                    if (len < i + 8 + sz) { System.arraycopy(acc, i, acc, 0, len - i); len -= i; break }
                    val jpg = acc.copyOfRange(i + 8, i + 8 + sz)
                    System.arraycopy(acc, i + 8 + sz, acc, 0, len - i - 8 - sz); len -= i + 8 + sz
                    if (jpg[0] == 0xFF.toByte() && jpg[1] == 0xD8.toByte() && jpg[sz - 2] == 0xFF.toByte() && jpg[sz - 1] == 0xD9.toByte()) { lastJpeg = jpg; frames++ }
                }
            }
        } catch (e: Exception) { setStatus("انقطع الاتصال: " + e.message) }
        running = false; try { p.close() } catch (_: Exception) {}
        ui.postDelayed({ connect() }, 2000)
    }

    private fun rotated(jpg: ByteArray): Bitmap? {
        val bm = BitmapFactory.decodeByteArray(jpg, 0, jpg.size) ?: return null
        if (ROTATE_DEG == 0f) return bm
        return Bitmap.createBitmap(bm, 0, 0, bm.width, bm.height, Matrix().apply { postRotate(ROTATE_DEG) }, true)
    }

    private fun showFrame() { val j = lastJpeg ?: return; if (j === shown) return; shown = j; rotated(j)?.let { preview.setImageBitmap(it) } }

    private fun describe(question: String) {
        val jpg = lastJpeg ?: run { toast("مفيش صورة من الكاميرا لسه"); return }
        val key = getSharedPreferences("e", 0).getString("key", "") ?: ""
        if (key.isEmpty()) { toast("اكتب مفتاح Gemini الأول"); return }
        answer.text = "ثواني..."
        Thread {
            try {
                val bm = rotated(jpg)!!
                val bos = ByteArrayOutputStream(); bm.compress(Bitmap.CompressFormat.JPEG, 85, bos)
                val b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
                    .put(JSONObject().put("text", PROMPT + (if (question.isNotEmpty()) " سؤال الشخص: $question" else "")))
                    .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", b64))))))
                val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15000; c.readTimeout = 30000
                c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("x-goog-api-key", key)
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                val txt = (if (c.responseCode in 200..299) c.inputStream else c.errorStream).bufferedReader().readText()
                if (c.responseCode !in 200..299) throw Exception("Gemini ${c.responseCode}: " + txt.take(200))
                val out = JSONObject(txt).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text").trim()
                ui.post { answer.text = out; if (ttsReady) tts.speak(out, TextToSpeech.QUEUE_FLUSH, null, "d") }
            } catch (e: Exception) { ui.post { answer.text = "خطأ: " + e.message } }
        }.start()
    }

    private fun listen(code: Int, prompt: String) {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG").putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
        try { startActivityForResult(i, code) } catch (e: Exception) { toast("التعرف على الصوت مش متاح على الموبايل") }
    }

    override fun onActivityResult(rc: Int, res: Int, d: Intent?) {
        super.onActivityResult(rc, res, d)
        if (res != RESULT_OK) return
        val said = d?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: return
        if (rc == 1) describe(said) else if (rc == 2) navigate(said)
    }

    // opens Google Maps walking navigation: free, no API key, no card
    private fun navigate(place: String) {
        answer.text = "رايح: $place"
        val uri = Uri.parse("google.navigation:q=" + Uri.encode(place) + "&mode=w")
        try { startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.apps.maps")) } catch (e: Exception) { toast("محتاج تطبيق Google Maps") }
    }

    override fun onDestroy() { running = false; try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}; tts.shutdown(); super.onDestroy() }
}
