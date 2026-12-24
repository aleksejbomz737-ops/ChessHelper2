package com.swin.chesshelper

import android.app.*
import android.content.*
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
import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Piece
import com.github.bhlangonijr.chesslib.PieceType
import com.github.bhlangonijr.chesslib.Side
import com.github.bhlangonijr.chesslib.Square
import com.github.bhlangonijr.chesslib.move.Move
import java.io.*
import java.util.concurrent.Executors
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

data class Ana(val best: Move?, val eval: Int, val pv: List<Move>, val only: Boolean, val side: Side)

fun ptVal(t: PieceType) = when (t) {
    PieceType.PAWN -> 1; PieceType.KNIGHT, PieceType.BISHOP -> 3
    PieceType.ROOK -> 5; PieceType.QUEEN -> 9; else -> 0
}

fun mat(b: Board, s: Side) = Square.values().sumOf { sq ->
    val p = b.getPiece(sq)
    if (p !== Piece.NONE && p.pieceSide == s) ptVal(p.pieceType) else 0
}

fun fenKey(b: Board) = b.fen.split(" ").take(4).joinToString(" ")

fun parseUci(u: String): Move? = try {
    val f = Square.valueOf(u.substring(0, 2).uppercase())
    val t = Square.valueOf(u.substring(2, 4).uppercase())
    if (u.length >= 5) Move(f, t, when (u[4].lowercaseChar()) {
        'q' -> PieceType.QUEEN; 'r' -> PieceType.ROOK; 'b' -> PieceType.BISHOP; else -> PieceType.KNIGHT
    }) else Move(f, t)
} catch (e: Exception) { null }

fun plToFen(p: Array<Array<Char?>>, turn: Char): String {
    val rows = mutableListOf<String>()
    for (r in 7 downTo 0) {
        var row = ""; var empty = 0
        for (f in 0..7) {
            val ch = p[r][f]
            if (ch == null) empty++ else { if (empty > 0) { row += empty; empty = 0 }; row += ch }
        }
        if (empty > 0) row += empty
        rows += row
    }
    return rows.joinToString("/") + " $turn - - 0 1"
}

fun boardToPl(b: Board): Array<Array<Char?>> {
    val out = Array(8) { arrayOfNulls<Char>(8) }
    for (sq in Square.values()) {
        val p = b.getPiece(sq)
        if (p === Piece.NONE) continue
        val ch = when (p.pieceType) {
            PieceType.PAWN -> 'p'; PieceType.KNIGHT -> 'n'; PieceType.BISHOP -> 'b'
            PieceType.ROOK -> 'r'; PieceType.QUEEN -> 'q'; PieceType.KING -> 'k'; else -> '?'
        }
        out[sq.rank.ordinal][sq.file.ordinal] = if (p.pieceSide == Side.WHITE) ch.uppercaseChar() else ch
    }
    return out
}

fun plEq(a: Array<Array<Char?>>, b: Array<Array<Char?>>): Boolean {
    for (r in 0..7) for (f in 0..7) if (a[r][f] != b[r][f]) return false
    return true
}

fun findMove(b: Board, target: String): Move? {
    for (m in b.legalMoves()) {
        val c = Board(); c.loadFromFen(b.fen); c.doMove(m)
        if (fenKey(c) == target) return m
    }
    return null
}

fun classify(loss: Int, prev: Ana, mover: Side, before: Board, after: Board, na: Ana): String {
    if (loss >= 300) return "Blunder"
    if (loss >= 150) return "Mistake"
    if (loss >= 70) return "Inaccuracy"
    if (loss >= 25) return "Good"
    if (loss <= 30) {
        val sacMat = mat(before, mover) - mat(after, mover) >= 3
        val reply = na.pv.firstOrNull()
        val cap = reply?.let { after.getPiece(it.to) }
        val sacPv = cap != null && cap !== Piece.NONE && ptVal(cap.pieceType) >= 3
        if (sacMat || sacPv) return "Brilliant"
    }
    if (prev.only) return "Great"
    if (loss <= 5) return "Best"
    return "Excellent"
}

class Recognizer(private val ctx: Context) {
    private val sz = 16
    private val tpl = mutableMapOf<String, FloatArray>()
    private val names = listOf("empty_light","empty_dark","wP","wN","wB","wR","wQ","wK","bP","bN","bB","bR","bQ","bK")
    private val file = File(ctx.filesDir, "tpl.bin")
    private val start = arrayOf("RNBQKBNR","PPPPPPPP","........","........","........","........","pppppppp","rnbqkbnr")

    fun load(): Boolean {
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

    fun build(bmp: Bitmap, r: Rect, black: Boolean) {
        val sw = r.width() / 8f; val sh = r.height() / 8f
        val emp = mapOf("light" to mutableListOf<FloatArray>(), "dark" to mutableListOf<FloatArray>())
        val pcs = mutableMapOf<Char, MutableList<Pair<String, FloatArray>>>()
        for (er in 0..7) for (ec in 0..7) {
            val rank = if (!black) 7 - er else er
            val fileI = if (!black) ec else 7 - ec
            val col = if ((rank + fileI) % 2 == 0) "dark" else "light"
            val ch = start[rank][fileI]
            val arr = sqF(bmp, (r.left + ec * sw).toInt(), (r.top + er * sh).toInt(), sw.toInt(), sh.toInt())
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

    private fun mse(a: FloatArray, b: FloatArray): Float {
        var s = 0f; for (i in a.indices) { val d = a[i] - b[i]; s += d * d }; return s / a.size
    }

    fun rec(bmp: Bitmap, r: Rect, black: Boolean): Array<Array<Char?>>? {
        if (!load()) return null
        val sw = r.width() / 8f; val sh = r.height() / 8f
        val out = Array(8) { arrayOfNulls<Char>(8) }
        for (er in 0..7) for (ec in 0..7) {
            val rank = if (!black) 7 - er else er
            val fileI = if (!black) ec else 7 - ec
            val col = if ((rank + fileI) % 2 == 0) "dark" else "light"
            val arr = sqF(bmp, (r.left + ec * sw).toInt(), (r.top + er * sh).toInt(), sw.toInt(), sh.toInt())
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

    @Synchronized fun analyse(fen: String, ms: Long, side: Side): Ana? {
        if (!ok && !start()) return null
        cmd("position fen $fen"); cmd("go movetime $ms")
        val infos = mutableMapOf<Int, Pair<Int, String>>()
        var bestU: String? = null
        while (true) {
            val l = r?.readLine() ?: break
            if (l.startsWith("bestmove")) { bestU = l.split(" ").getOrNull(1); break }
            if (!l.startsWith("info")) continue
            val mp = Regex("multipv (\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val cp = Regex("score cp (-?\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull()
            val mt = Regex("score mate (-?\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull()
            val pv = l.substringAfter(" pv ", "").trim(); if (pv.isEmpty()) continue
            val ew = when {
                mt != null -> (if (mt > 0) 3000 else -3000).let { if (side == Side.WHITE) it else -it }
                cp != null -> if (side == Side.WHITE) cp else -cp
                else -> 0
            }
            infos[mp] = ew to pv
        }
        val sorted = infos.entries.sortedBy { it.key }
        val first = sorted.firstOrNull() ?: return null
        val pvList = first.value.second.split(" ").mapNotNull { parseUci(it) }
        val best = bestU?.let { parseUci(it) } ?: pvList.firstOrNull()
        val only = sorted.size >= 2 && kotlin.math.abs(sorted[0].value.first - sorted[1].value.first) >= 150
        return Ana(best, first.value.first, pvList, only, side)
    }

    fun stop() { try { cmd("quit"); proc?.destroy() } catch (_: Exception) {} ok = false }
}

class DrawView(ctx: Context) : View(ctx) {
    var rect: Rect? = null; var black = false
    var hint: Pair<Square, Square>? = null; var reply: Pair<Square, Square>? = null
    var cls: String? = null; var checkSq: Square? = null; var label: String? = null
    var color = Color.GREEN; var calib = false; var onCalib: ((Rect) -> Unit)? = null
    private var corner: PointF? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 34f; isFakeBoldText = true }

    private fun cell(sq: Square): RectF? {
        val r = rect ?: return null
        val c = if (!black) sq.file.ordinal else 7 - sq.file.ordinal
        val row = if (!black) 7 - sq.rank.ordinal else sq.rank.ordinal
        val cw = r.width() / 8f; val ch = r.height() / 8f
        return RectF(r.left + c * cw, r.top + row * ch, r.left + (c + 1) * cw, r.top + (row + 1) * ch)
    }

    private fun arrow(c: Canvas, a: Square, b: Square, col: Int, w: Float) {
        val r1 = cell(a) ?: return; val r2 = cell(b) ?: return
        val x1 = r1.centerX(); val y1 = r1.centerY(); val x2 = r2.centerX(); val y2 = r2.centerY()
        val ang = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble()).toFloat()
        val len = minOf(rect!!.width(), rect!!.height()) / 8f * 0.55f
        p.style = Paint.Style.STROKE; p.color = col; p.strokeWidth = w; p.strokeCap = Paint.Cap.ROUND
        c.drawLine(x1, y1, x2 - len * cos(ang), y2 - len * sin(ang), p)
        val path = Path().apply {
            moveTo(x2, y2)
            lineTo(x2 - len * cos(ang - 0.45f), y2 - len * sin(ang - 0.45f))
            lineTo(x2 - len * cos(ang + 0.45f), y2 - len * sin(ang + 0.45f))
            close()
        }
        p.style = Paint.Style.FILL; c.drawPath(path, p)
        if (label != null) {
            val tw = tp.measureText(label) + 20f
            p.color = Color.argb(220, 30, 30, 30)
            c.drawRoundRect(RectF(r1.left, r1.top, r1.left + tw, r1.top + 44f), 10f, 10f, p)
            tp.color = Color.WHITE; c.drawText(label, r1.left + 10f, r1.top + 32f, tp)
        }
    }

    override fun onDraw(c: Canvas) {
        hint?.let { arrow(c, it.first, it.second, color, 14f) }
        reply?.let { arrow(c, it.first, it.second, Color.argb(200, 255, 140, 0), 10f) }
        checkSq?.let { sq ->
            cell(sq)?.let {
                p.style = Paint.Style.STROKE; p.color = Color.RED; p.strokeWidth = 8f; c.drawOval(it, p)
            }
        }
        cls?.let {
            val col = when (it) {
                "Brilliant" -> Color.CYAN; "Great" -> Color.BLUE; "Best" -> Color.GREEN
                "Inaccuracy" -> Color.YELLOW; "Mistake" -> Color.rgb(255, 130, 0); "Blunder" -> Color.RED
                else -> Color.LTGRAY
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

class Panel(ctx: Context, private val act: (String) -> Unit) : LinearLayout(ctx) {
    init {
        orientation = VERTICAL; setPadding(12, 12, 12, 12)
        background = GradientDrawable().apply { setColor(Color.argb(200, 25, 25, 25)); cornerRadius = 24f }
        addRow(listOf("Найти" to "find", "Рамка" to "calib", "Ход?" to "hint", "Сброс" to "reset", "Цвет" to "color", "Поворот" to "flip", "Выход" to "exit"))
    }
    private fun addRow(items: List<Pair<String, String>>) {
        val row = LinearLayout(context).apply { orientation = HORIZONTAL }
        for ((t, a) in items) row.addView(Button(context).apply {
            text = t; textSize = 11f; setTextColor(Color.WHITE); setPadding(12, 6, 12, 6); minWidth = 0; minHeight = 0
            background = GradientDrawable().apply { setColor(Color.rgb(50, 50, 55)); cornerRadius = 14f }
            setOnClickListener { act(a) }
        })
        addView(row)
    }
}

class Svc : Service() {
    companion object { const val START = "com.swin.chesshelper.START"; const val CH = "chess_helper" }
    private lateinit var wm: WindowManager
    private lateinit var dv: DrawView
    private lateinit var pn: Panel
    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var ir: ImageReader? = null
    private var th: HandlerThread? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val rec = Recognizer(this)
    private val eng = Engine(this)
    private var board = Board()
    private var prev = boardToPl(Board())
    private var prevAna: Ana? = null
    private var rect: Rect? = null
    private var black = false
    private var needTpl = false
    private var lastBmp: Bitmap? = null
    private var busy = false
    private val prefs by lazy { getSharedPreferences("ch", Context.MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        black = prefs.getBoolean("black", false)
        val l = prefs.getInt("l", -1)
        if (l >= 0) rect = Rect(l, prefs.getInt("t", 0), prefs.getInt("r", 0), prefs.getInt("b", 0))
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
            NotificationChannel(CH, "Chess Helper", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == START) {
            startForeground(1, NotificationCompat.Builder(this, CH).setContentTitle("Chess Helper")
                .setContentText("Работает").setSmallIcon(android.R.drawable.ic_menu_compass).build())
            val data = intent.getParcelableExtra<Intent>("data")
            if (data != null) startProj(intent.getIntExtra("code", 0), data)
            showUi()
            worker.execute { eng.start() }
        }
        return START_NOT_STICKY
    }

    private fun startProj(code: Int, data: Intent) {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        proj = mpm.getMediaProjection(code, data)
        val m = resources.displayMetrics
        th = HandlerThread("cap").also { it.start() }
        ir = ImageReader.newInstance(m.widthPixels, m.heightPixels, PixelFormat.RGBA_8888, 2)
        ir?.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            val pl = img.planes[0]
            val bmp = Bitmap.createBitmap(img.width + (pl.rowStride - pl.pixelStride * img.width) / pl.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(pl.buffer)
            val crop = Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
            img.close(); lastBmp = crop; frame(crop)
        }, Handler(th!!.looper))
        vd = proj?.createVirtualDisplay("ch", m.widthPixels, m.heightPixels, m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir?.surface, null, null)
    }

    private fun frame(bmp: Bitmap) {
        if (busy) return
        val r = rect ?: return
        busy = true
        worker.execute {
            try {
                if (needTpl) {
                    rec.build(bmp, r, black); needTpl = false
                    post { Toast.makeText(this, "Шаблоны сняты", Toast.LENGTH_SHORT).show() }
                } else {
                    val pl = rec.rec(bmp, r, black)
                    if (pl != null && !plEq(pl, prev)) { step(pl); prev = pl }
                }
            } catch (e: Exception) { e.printStackTrace() }
            busy = false
        }
    }

    private fun step(pl: Array<Array<Char?>>) {
        var cls: String? = null
        val mover = board.sideToMove
        val targetKey = plToFen(pl, if (mover == Side.WHITE) 'b' else 'w').split(" ").take(4).joinToString(" ")
        val mv = findMove(board, targetKey)
        if (mv != null) {
            val before = Board().apply { loadFromFen(board.fen) }
            val after = Board().apply { loadFromFen(board.fen); doMove(mv) }
            val na = eng.analyse(after.fen, 600, after.sideToMove)
            if (na != null && prevAna != null) {
                val loss = if (mover == Side.WHITE) prevAna!!.eval - na.eval else na.eval - prevAna!!.eval
                cls = classify(loss, prevAna!!, mover, before, after, na)
            }
            board = after; prevAna = na
        } else {
            val fen = plToFen(pl, if (board.sideToMove == Side.WHITE) 'w' else 'b')
            val nb = Board().apply { try { loadFromFen(fen) } catch (e: Exception) { return } }
            board = nb; prevAna = eng.analyse(nb.fen, 600, nb.sideToMove)
        }
        val a = prevAna ?: return
        post {
            dv.hint = a.best?.let { it.from to it.to }
            dv.reply = a.pv.getOrNull(1)?.let { it.from to it.to }
            dv.cls = cls
            dv.checkSq = if (board.isKingAttacked) board.getKingSquare(board.sideToMove) else null
            dv.label = a.best?.let { it.from.value.lowercase() + it.to.value.lowercase() }
            dv.invalidate()
        }
    }

    private fun post(b: () -> Unit) = Handler(Looper.getMainLooper()).post(b)

    private fun showUi() {
        dv = DrawView(this).apply { black = this@Svc.black; rect = this@Svc.rect; color = prefs.getInt("col", Color.GREEN) }
        wm.addView(dv, WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT))
        pn = Panel(this) { a ->
            when (a) {
                "calib" -> {
                    val lp = dv.layoutParams as WindowManager.LayoutParams
                    lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    wm.updateViewLayout(dv, lp); dv.calib = true
                    dv.onCalib = { r ->
                        rect = r; dv.rect = r; dv.calib = false; needTpl = true
                        prefs.edit().putInt("l", r.left).putInt("t", r.top).putInt("r", r.right).putInt("b", r.bottom).apply()
                        val lp2 = dv.layoutParams as WindowManager.LayoutParams
                        lp2.flags = lp2.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        wm.updateViewLayout(dv, lp2)
                        Toast.makeText(this, "Рамка задана, ждём кадр", Toast.LENGTH_SHORT).show()
                    }
                }
                "find" -> { val b = lastBmp; if (b != null) { rect = Rect(b.width/8, b.height/8, b.width*7/8, b.height*7/8); dv.rect = rect; needTpl = true } }
                "hint" -> lastBmp?.let { frame(it) }
                "reset" -> { board = Board(); prev = boardToPl(Board()); prevAna = null; dv.cls = null; dv.invalidate() }
                "color" -> { val cs = intArrayOf(Color.GREEN, Color.CYAN, Color.YELLOW, Color.MAGENTA); val c = cs[(cs.indexOf(prefs.getInt("col", Color.GREEN)) + 1) % cs.size]; prefs.edit().putInt("col", c).apply(); dv.color = c; dv.invalidate() }
                "flip" -> { black = !black; prefs.edit().putBoolean("black", black).apply(); dv.black = black; dv.invalidate() }
                "exit" -> stopSelf()
            }
        }
        wm.addView(pn, WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = 60 })
    }

    override fun onDestroy() {
        eng.stop(); vd?.release(); ir?.close(); proj?.stop(); th?.quitSafely(); worker.shutdownNow()
        try { wm.removeView(dv); wm.removeView(pn) } catch (_: Exception) {}
        super.onDestroy()
    }
    override fun onBind(i: Intent?): IBinder? = null
}

class MainActivity : AppCompatActivity() {
    private lateinit var mpm: MediaProjectionManager
    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK && res.data != null) {
            ContextCompat.startForegroundService(this, Intent(this, Svc::class.java).apply {
                action = Svc.START; putExtra("code", res.resultCode); putExtra("data", res.data)
            })
            finish()
        }
    }
    override fun onCreate(s: Bundle?) {
        super.onCreate(s); mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48) }
        l.addView(TextView(this).apply { text = "Шахматный помощник"; textSize = 22f })
        l.addView(Button(this).apply { text = "1. Разрешить поверх окон"; setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } })
        l.addView(Button(this).apply { text = "2. Запустить"; setOnClickListener {
            if (!Settings.canDrawOverlays(this@MainActivity)) return@setOnClickListener
            launcher.launch(mpm.createScreenCaptureIntent()) } })
        setContentView(l)
    }
}
