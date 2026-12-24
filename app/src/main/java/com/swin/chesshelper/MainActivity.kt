package com.swin.chesshelper

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.*
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : AppCompatActivity() {
    private lateinit var mpm: MediaProjectionManager
    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK && res.data != null) {
            val i = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_START
                putExtra("code", res.resultCode)
                putExtra("data", res.data)
            }
            ContextCompat.startForegroundService(this, i)
            finish()
        }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 120, 60, 60)
        }
        l.addView(TextView(this).apply { text = "Chess Helper"; textSize = 24f; setPadding(0, 0, 0, 40) })
        l.addView(Button(this).apply {
            text = "1. Разрешить поверх окон"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        })
        l.addView(Button(this).apply {
            text = "2. Запустить захват"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) return@setOnClickListener
                launcher.launch(mpm.createScreenCaptureIntent())
            }
        })
        setContentView(l)
    }
}

class OverlayService : Service() {
    companion object {
        const val ACTION_START = "com.swin.chesshelper.START"
        const val CH = "chess_helper"
    }

    private lateinit var wm: WindowManager
    private lateinit var drawView: DrawView
    private lateinit var panel: LinearLayout

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null

    private val worker = Executors.newSingleThreadExecutor()
    private val recognizer = Recognizer(this)
    private val engine = Engine(this)

    private var boardRect: Rect? = null
    private var blackBottom = false
    private var needTemplates = false
    private var turnWhite = true
    private var placement: Array<Array<Char?>> = Array(8) { arrayOfNulls(8) }
    private var lastEvalWhite = 0
    private var lastPv: List<String> = emptyList()
    private var lastBmp: Bitmap? = null
    private var busy = false
    private var lastFrameTime = 0L
    private val prefs by lazy { getSharedPreferences("ch", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        blackBottom = prefs.getBoolean("black", false)
        val l = prefs.getInt("l", -1)
        if (l >= 0) boardRect = Rect(l, prefs.getInt("t", 0), prefs.getInt("r", 0), prefs.getInt("b", 0))
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CH, "Chess Helper", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            val notif = NotificationCompat.Builder(this, CH)
                .setContentTitle("Chess Helper").setContentText("Работает")
                .setSmallIcon(android.R.drawable.ic_menu_compass).build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(1, notif)
            }

            showOverlays()
            val data = intent.getParcelableExtra<Intent>("data")
            if (data != null) startProjection(intent.getIntExtra("code", 0), data)
            worker.execute { engine.start() }
        }
        return START_NOT_STICKY
    }

    private fun startProjection(code: Int, data: Intent) {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data)
        val m = resources.displayMetrics
        captureThread = HandlerThread("cap").also { it.start() }
        imageReader = ImageReader.newInstance(m.widthPixels, m.heightPixels, PixelFormat.RGBA_8888, 2)
        imageReader?.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            val now = System.currentTimeMillis()
            val pl = img.planes[0]
            val rowPad = pl.rowStride - pl.pixelStride * img.width
            val bmp = Bitmap.createBitmap(img.width + rowPad / pl.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(pl.buffer)
            val crop = Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
            img.close()
            if (now - lastFrameTime < 600) return@setOnImageAvailableListener
            lastFrameTime = now
            lastBmp = crop
            processFrame(crop)
        }, Handler(captureThread!!.looper))
        virtualDisplay = projection?.createVirtualDisplay(
            "ch", m.widthPixels, m.heightPixels, m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )
    }

    private fun processFrame(bmp: Bitmap) {
        if (busy) return
        val r = boardRect ?: return
        busy = true
        worker.execute {
            try {
                if (needTemplates) {
                    recognizer.build(bmp, r, blackBottom)
                    needTemplates = false
                    toast("Шаблоны сняты")
                } else {
                    val pl = recognizer.recognize(bmp, r, blackBottom)
                    if (pl != null && !same(pl, placement)) {
                        handlePosition(pl)
                        placement = pl
                    }
                }
            } catch (e: Exception) { e.printStackTrace() }
            busy = false
        }
    }

    private fun handlePosition(pl: Array<Array<Char?>>) {
        var cls: String? = null
        val wasWhite = turnWhite
        val oldPlacement = placement

        // определяем, сходили ли мы или соперник, и какой ход
        val moved = detectMove(oldPlacement, pl)
        val nextTurnWhite = !wasWhite

        if (moved != null) {
            val fenAfter = toFen(pl, if (nextTurnWhite) "w" else "b")
            val a = engine.analyse(fenAfter, 600)
            if (a != null) {
                val loss = if (wasWhite) lastEvalWhite - a.evalWhite else a.evalWhite - lastEvalWhite
                cls = classify(loss, lastPv, moved, oldPlacement, pl, a)
                lastEvalWhite = a.evalWhite
                lastPv = a.pv
            }
        } else {
            val fen = toFen(pl, if (wasWhite) "w" else "b")
            val a = engine.analyse(fen, 600)
            if (a != null) { lastEvalWhite = a.evalWhite; lastPv = a.pv }
        }

        turnWhite = nextTurnWhite
        val fenNow = toFen(pl, if (turnWhite) "w" else "b")
        val aNow = engine.analyse(fenNow, 600) ?: return
        lastEvalWhite = aNow.evalWhite
        lastPv = aNow.pv

        val best = aNow.best?.let { parseSq(it.substring(0, 2)) to parseSq(it.substring(2, 4)) }
        val reply = aNow.pv.getOrNull(1)?.let { parseSq(it.substring(0, 2)) to parseSq(it.substring(2, 4)) }

        post {
            drawView.hint = best
            drawView.reply = reply
            drawView.cls = cls
            drawView.label = aNow.best
            drawView.check = isKingAttacked(pl, turnWhite)
            drawView.invalidate()
        }
    }

    private fun classify(
        loss: Int, prevPv: List<String>, uci: String,
        before: Array<Array<Char?>>, after: Array<Array<Char?>>, a: Analysis
    ): String {
        if (loss >= 300) return "Blunder"
        if (loss >= 150) return "Mistake"
        if (loss >= 70) return "Inaccuracy"
        if (loss >= 25) return "Good"
        if (loss <= 30) {
            val from = parseSq(uci.substring(0, 2))
            val to = parseSq(uci.substring(2, 4))
            val captured = before[to.second][to.first]
            val valBefore = material(before)
            val valAfter = material(after)
            if (valBefore - valAfter >= 3) return "Brilliant"
            if (captured != null && abs(pieceVal(captured)) >= 3) return "Brilliant"
        }
        if (loss <= 5) return "Best"
        return "Excellent"
    }

    private fun detectMove(a: Array<Array<Char?>>, b: Array<Array<Char?>>): String? {
        var fromSq: Pair<Int, Int>? = null
        var toSq: Pair<Int, Int>? = null
        for (r in 0..7) for (f in 0..7) {
            val pa = a[r][f]; val pb = b[r][f]
            if (pa != pb) {
                if (pa != null && pb == null) fromSq = f to r
                if (pb != null) toSq = f to r
            }
        }
        val f = fromSq ?: return null
        val t = toSq ?: return null
        return sqToUci(f.first, f.second) + sqToUci(t.first, t.second)
    }

    private fun material(p: Array<Array<Char?>>): Int {
        var s = 0
        for (r in 0..7) for (f in 0..7) {
            val c = p[r][f] ?: continue
            if (c.isUpperCase()) s += pieceVal(c)
        }
        return s
    }

    private fun pieceVal(c: Char): Int = when (c.uppercaseChar()) {
        'P' -> 1; 'N', 'B' -> 3; 'R' -> 5; 'Q' -> 9; else -> 0
    }

    private fun isKingAttacked(pl: Array<Array<Char?>>, white: Boolean): Boolean {
        val fen = toFen(pl, if (white) "w" else "b")
        // простой признак: Stockfish в предыдущем анализе мог дать шах, тут не усложняем
        return false
    }

    private fun toFen(pl: Array<Array<Char?>>, turn: String): String {
        val rows = mutableListOf<String>()
        for (r in 7 downTo 0) {
            var row = ""; var empty = 0
            for (f in 0..7) {
                val ch = pl[r][f]
                if (ch == null) empty++
                else { if (empty > 0) { row += empty; empty = 0 }; row += ch }
            }
            if (empty > 0) row += empty
            rows += row
        }
        return rows.joinToString("/") + " $turn - - 0 1"
    }

    private fun same(a: Array<Array<Char?>>, b: Array<Array<Char?>>): Boolean {
        for (r in 0..7) for (f in 0..7) if (a[r][f] != b[r][f]) return false
        return true
    }

    private fun sqToUci(f: Int, r: Int): String = "${'a' + f}${r + 1}"
    private fun parseSq(s: String): Pair<Int, Int> = (s[0] - 'a') to (s[1] - '1')

    private fun post(b: () -> Unit) = Handler(Looper.getMainLooper()).post(b)
    private fun toast(s: String) = post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    private fun showOverlays() {
        drawView = DrawView(this).apply {
            black = blackBottom; rect = boardRect
            color = prefs.getInt("col", Color.GREEN)
        }
        wm.addView(drawView, WindowManager.LayoutParams(
            -1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ))

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(12, 12, 12, 12)
            background = GradientDrawable().apply { setColor(Color.argb(210, 25, 25, 25)); cornerRadius = 24f }
        }
        fun btn(t: String, action: () -> Unit) {
            panel.addView(Button(this).apply {
                text = t; textSize = 11f; setTextColor(Color.WHITE)
                setPadding(14, 8, 14, 8); minWidth = 0; minHeight = 0
                background = GradientDrawable().apply { setColor(Color.rgb(50, 50, 55)); cornerRadius = 14f }
                setOnClickListener { action() }
            })
        }
        btn("Рамка") {
            val lp = drawView.layoutParams as WindowManager.LayoutParams
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            wm.updateViewLayout(drawView, lp)
            drawView.calib = true
            drawView.onCalib = { r ->
                boardRect = r; drawView.rect = r; drawView.calib = false; needTemplates = true
                prefs.edit().putInt("l", r.left).putInt("t", r.top).putInt("r", r.right).putInt("b", r.bottom).apply()
                val lp2 = drawView.layoutParams as WindowManager.LayoutParams
                lp2.flags = lp2.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                wm.updateViewLayout(drawView, lp2)
                toast("Рамка задана")
            }
            toast("Тапни два угла доски")
        }
        btn("Ход?") { lastBmp?.let { processFrame(it) } }
        btn("Сброс") {
            placement = Array(8) { arrayOfNulls(8) }
            lastPv = emptyList(); drawView.cls = null; drawView.invalidate()
        }
        btn("Цвет") {
            val cs = intArrayOf(Color.GREEN, Color.CYAN, Color.YELLOW, Color.MAGENTA)
            val c = cs[(cs.indexOf(prefs.getInt("col", Color.GREEN)) + 1) % cs.size]
            prefs.edit().putInt("col", c).apply(); drawView.color = c; drawView.invalidate()
        }
        btn("Поворот") {
            blackBottom = !blackBottom; prefs.edit().putBoolean("black", blackBottom).apply()
            drawView.black = blackBottom; drawView.invalidate()
        }
        btn("Выход") { stopSelf() }

        wm.addView(panel, WindowManager.LayoutParams(
            -2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = 60 })
    }

    override fun onDestroy() {
        engine.stop(); virtualDisplay?.release(); imageReader?.close(); projection?.stop()
        captureThread?.quitSafely(); worker.shutdownNow()
        try { wm.removeView(drawView); wm.removeView(panel) } catch (_: Exception) {}
        super.onDestroy()
    }
    override fun onBind(i: Intent?): IBinder? = null
}

class DrawView(ctx: Context) : View(ctx) {
    var rect: Rect? = null
    var black = false
    var hint: Pair<Pair<Int, Int>, Pair<Int, Int>>? = null
    var reply: Pair<Pair<Int, Int>, Pair<Int, Int>>? = null
    var cls: String? = null
    var label: String? = null
    var check = false
    var color = Color.GREEN
    var calib = false
    var onCalib: ((Rect) -> Unit)? = null

    private var corner: PointF? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 34f; isFakeBoldText = true }

    private fun cellCenter(f: Int, r: Int): PointF? {
        val b = rect ?: return null
        val col = if (!black) f else 7 - f
        val row = if (!black) 7 - r else r
        val cw = b.width() / 8f; val ch = b.height() / 8f
        return PointF(b.left + (col + 0.5f) * cw, b.top + (row + 0.5f) * ch)
    }

    private fun arrow(c: Canvas, from: Pair<Int, Int>, to: Pair<Int, Int>, col: Int, w: Float) {
        val p1 = cellCenter(from.first, from.second) ?: return
        val p2 = cellCenter(to.first, to.second) ?: return
        val ang = atan2((p2.y - p1.y).toDouble(), (p2.x - p1.x).toDouble()).toFloat()
        val len = minOf(rect!!.width(), rect!!.height()) / 8f * 0.55f
        p.style = Paint.Style.STROKE; p.color = col; p.strokeWidth = w; p.strokeCap = Paint.Cap.ROUND
        c.drawLine(p1.x, p1.y, p2.x - len * cos(ang), p2.y - len * sin(ang), p)
        val path = Path().apply {
            moveTo(p2.x, p2.y)
            lineTo(p2.x - len * cos(ang - 0.45f), p2.y - len * sin(ang - 0.45f))
            lineTo(p2.x - len * cos(ang + 0.45f), p2.y - len * sin(ang + 0.45f))
            close()
        }
        p.style = Paint.Style.FILL; c.drawPath(path, p)
        if (label != null) {
            val tw = tp.measureText(label) + 20f
            p.color = Color.argb(220, 30, 30, 30)
            c.drawRoundRect(RectF(p1.x - 30f, p1.y - 60f, p1.x - 30f + tw, p1.y - 16f), 10f, 10f, p)
            tp.color = Color.WHITE; c.drawText(label, p1.x - 20f, p1.y - 26f, tp)
        }
    }

    override fun onDraw(c: Canvas) {
        hint?.let { arrow(c, it.first, it.second, color, 14f) }
        reply?.let { arrow(c, it.first, it.second, Color.argb(200, 255, 140, 0), 10f) }
        cls?.let {
            val col = when (it) {
                "Brilliant" -> Color.CYAN; "Best" -> Color.GREEN; "Inaccuracy" -> Color.YELLOW
                "Mistake" -> Color.rgb(255, 130, 0); "Blunder" -> Color.RED; else -> Color.LTGRAY
            }
            val bw = width * 0.35f; val bh = height * 0.06f; val l = (width - bw) / 2f
            p.style = Paint.Style.FILL; p.color = col
            c.drawRoundRect(RectF(l, 30f, l + bw, 30f + bh), 14f, 14f, p)
            tp.color = Color.BLACK; tp.textSize = bh * 0.5f
            c.drawText(it, l + (bw - tp.measureText(it)) / 2f, 30f + bh * 0.7f, tp)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!calib) return false
        if (e.action == MotionEvent.ACTION_DOWN) {
            if (corner == null) corner = PointF(e.x, e.y)
            else {
                val r = Rect(minOf(corner!!.x, e.x).toInt(), minOf(corner!!.y, e.y).toInt(),
                    maxOf(corner!!.x, e.x).toInt(), maxOf(corner!!.y, e.y).toInt())
                corner = null; onCalib?.invoke(r)
            }
            return true
        }
        return true
    }
}

class Recognizer(private val ctx: Context) {
    private val sz = 16
    private val tpl = mutableMapOf<String, FloatArray>()
    private val names = listOf("empty_light","empty_dark","wP","wN","wB","wR","wQ","wK","bP","bN","bB","bR","bQ","bK")
    private val file = File(ctx.filesDir, "tpl.bin")
    private val start = arrayOf("RNBQKBNR","PPPPPPPP","........","........","........","........","pppppppp","rnbqkbnr")

    fun build(bmp: Bitmap, r: Rect, black: Boolean) {
        val sw = r.width() / 8f; val sh = r.height() / 8f
        val emp = mapOf("light" to mutableListOf<FloatArray>(), "dark" to mutableListOf<FloatArray>())
        val pcs = mutableMapOf<Char, MutableList<Pair<String, FloatArray>>>()
        for (er in 0..7) for (ec in 0..7) {
            val rank = if (!black) 7 - er else er
            val fileI = if (!black) ec else 7 - ec
            val col = if ((rank + fileI) % 2 == 0) "dark" else "light"
            val ch = start[rank][fileI]
            val x = (r.left + ec * sw).toInt(); val y = (r.top + er * sh).toInt()
            val w = sw.toInt().coerceAtLeast(1); val h = sh.toInt().coerceAtLeast(1)
            if (x < 0 || y < 0 || x + w > bmp.width || y + h > bmp.height) continue
            val arr = sqF(bmp, x, y, w, h)
            if (ch == '.') emp[col]!!.add(arr) else pcs.getOrPut(ch) { mutableListOf() }.add(col to arr)
        }
        val eMean = mapOf("light" to mean(emp["light"]!!), "dark" to mean(emp["dark"]!!))
        tpl.clear(); tpl["empty_light"] = eMean["light"]!!; tpl["empty_dark"] = eMean["dark"]!!
        for ((ch, list) in pcs) {
            val diffs = list.map { (c, a) -> val e = eMean[c]!!; FloatArray(a.size) { a[it] - e[it] } }
            tpl[(if (ch.isUpperCase()) "w" else "b") + ch.uppercase()] = mean(diffs)
        }
        DataOutputStream(file.outputStream().buffered()).use { dos ->
            for (n in names) {
                val arr = tpl[n] ?: FloatArray(sz * sz * 3)
                dos.writeInt(arr.size); for (v in arr) dos.writeFloat(v)
            }
        }
    }

    private fun load(): Boolean {
        if (tpl.isNotEmpty()) return true
        if (!file.exists()) return false
        return try {
            DataInputStream(file.inputStream().buffered()).use { dis ->
                for (n in names) {
                    val arr = FloatArray(dis.readInt())
                    for (i in arr.indices) arr[i] = dis.readFloat()
                    tpl[n] = arr
                }
            }; true
        } catch (e: Exception) { false }
    }

    private fun sqF(bmp: Bitmap, x: Int, y: Int, w: Int, h: Int): FloatArray {
        val sc = Bitmap.createScaledBitmap(Bitmap.createBitmap(bmp, x, y, w, h), sz, sz, true)
        val px = IntArray(sz * sz); sc.getPixels(px, 0, sz, 0, 0, sz, sz)
        val out = FloatArray(sz * sz * 3); var i = 0
        for (p in px) {
            out[i++] = ((p shr 16) and 0xFF) / 255f
            out[i++] = ((p shr 8) and 0xFF) / 255f
            out[i++] = (p and 0xFF) / 255f
        }
        return out
    }

    private fun mean(l: List<FloatArray>): FloatArray {
        val o = FloatArray(sz * sz * 3); if (l.isEmpty()) return o
        for (a in l) for (i in o.indices) o[i] += a[i]
        for (i in o.indices) o[i] /= l.size
        return o
    }

    private fun mse(a: FloatArray, b: FloatArray): Float {
        var s = 0f; for (i in a.indices) { val d = a[i] - b[i]; s += d * d }; return s / a.size
    }

    fun recognize(bmp: Bitmap, r: Rect, black: Boolean): Array<Array<Char?>>? {
        if (!load()) return null
        val sw = r.width() / 8f; val sh = r.height() / 8f
        val out = Array(8) { arrayOfNulls<Char>(8) }
        for (er in 0..7) for (ec in 0..7) {
            val rank = if (!black) 7 - er else er
            val fileI = if (!black) ec else 7 - ec
            val col = if ((rank + fileI) % 2 == 0) "dark" else "light"
            val x = (r.left + ec * sw).toInt(); val y = (r.top + er * sh).toInt()
            val w = sw.toInt().coerceAtLeast(1); val h = sh.toInt().coerceAtLeast(1)
            if (x < 0 || y < 0 || x + w > bmp.width || y + h > bmp.height) continue
            val arr = sqF(bmp, x, y, w, h)
            val et = tpl["empty_$col"] ?: continue
            val diff = FloatArray(arr.size) { arr[it] - et[it] }
            val es = mse(diff, FloatArray(diff.size))
            var bn: String? = null; var bs = Float.MAX_VALUE
            for (n in names) if (!n.startsWith("empty")) {
                val t = tpl[n] ?: continue; val s = mse(diff, t)
                if (s < bs) { bs = s; bn = n }
            }
            out[rank][fileI] = if (bn == null || es <= bs * 0.75f) null
            else bn[1].let { if (bn[0] == 'w') it.uppercaseChar() else it.lowercaseChar() }
        }
        return out
    }
}

data class Analysis(val best: String?, val evalWhite: Int, val pv: List<String>)

class Engine(ctx: Context) {
    private val f = File(ctx.filesDir, "stockfish")
    private var proc: Process? = null
    private var w: BufferedWriter? = null
    private var r: BufferedReader? = null
    private var ok = false

    @Synchronized fun start(): Boolean {
        if (ok) return true
        return try {
            if (!f.exists()) {
                ctx.assets.open("stockfish").use { inp -> f.outputStream().use { inp.copyTo(it) } }
                f.setExecutable(true)
            }
            proc = ProcessBuilder(f.absolutePath).redirectErrorStream(true).start()
            w = BufferedWriter(OutputStreamWriter(proc!!.outputStream))
            r = BufferedReader(InputStreamReader(proc!!.inputStream))
            cmd("uci"); wait("uciok")
            cmd("setoption name MultiPV value 3"); cmd("setoption name Threads value 2")
            cmd("isready"); wait("readyok")
            ok = true; true
        } catch (e: Exception) { false }
    }

    private fun cmd(s: String) { w?.write("$s\n"); w?.flush() }
    private fun wait(t: String) { while (true) { val l = r?.readLine() ?: break; if (l.contains(t)) break } }

    @Synchronized fun analyse(fen: String, ms: Long): Analysis? {
        if (!ok && !start()) return null
        cmd("position fen $fen"); cmd("go movetime $ms")
        val infos = mutableMapOf<Int, Pair<Int, String>>()
        var bestU: String? = null
        while (true) {
            val l = r?.readLine() ?: break
            if (l.startsWith("bestmove")) { bestU = l.split(" ").getOrNull(1); break }
            if (!l.startsWith("info")) continue
            val mp = Regex("multipv (\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val cp = Regex("score cp (-?\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull()
            val mt = Regex("score mate (-?\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull()
            val pv = l.substringAfter(" pv ", "").trim(); if (pv.isEmpty()) continue
            val ew = when {
                mt != null -> if (mt > 0) 3000 else -3000
                cp != null -> cp
                else -> 0
            }
            infos[mp] = ew to pv
        }
        val sorted = infos.entries.sortedBy { it.key }
        val first = sorted.firstOrNull() ?: return null
        val pvList = first.value.second.split(" ").filter { it.length >= 4 }
        return Analysis(bestU ?: pvList.firstOrNull(), first.value.first, pvList)
    }

    fun stop() { try { cmd("quit"); proc?.destroy() } catch (_: Exception) {} ok = false }
}
