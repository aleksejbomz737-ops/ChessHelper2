package com.swin.chesshelper

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.atan2

// 1. ЛОГИКА (шахматные утилиты + классификация ходов)

data class Analysis(
    val bestMove: Move?,
    val evalWhite: Int,
    val pv: List<Move>,
    val onlyMove: Boolean,
    val turn: Side,
)

fun pieceValue(pt: PieceType): Int = when (pt) {
    PieceType.PAWN -> 1
    PieceType.KNIGHT, PieceType.BISHOP -> 3
    PieceType.ROOK -> 5
    PieceType.QUEEN -> 9
    else -> 0
}

fun material(board: Board, side: Side): Int {
    var t = 0
    for (sq in Square.values()) {
        val p = board.getPiece(sq) ?: continue
        if (p === Piece.NONE) continue
        if (p.pieceSide == side) t += pieceValue(p.pieceType)
    }
    return t
}

fun fenKey(board: Board): String =
    board.fen.split(" ").take(4).joinToString(" ")

fun findMove(board: Board, targetKey: String): Move? {
    for (m in board.legalMoves()) {
        val c = Board(); c.loadFromFen(board.fen); c.doMove(m)
        if (fenKey(c) == targetKey) return m
    }
    return null
}

fun moveUci(m: Move): String =
    m.from.value.lowercase() + m.to.value.lowercase()

fun parseUci(uci: String): Move? {
    if (uci.length < 4) return null
    return try {
        val from = Square.valueOf(uci.substring(0, 2).uppercase())
        val to = Square.valueOf(uci.substring(2, 4).uppercase())
        if (uci.length >= 5) {
            val p = when (uci[4].lowercaseChar()) {
                'q' -> PieceType.QUEEN
                'r' -> PieceType.ROOK
                'b' -> PieceType.BISHOP
                'n' -> PieceType.KNIGHT
                else -> null
            }
            if (p != null) Move(from, to, p) else Move(from, to)
        } else Move(from, to)
    } catch (e: Exception) { null }
}

fun cpLoss(bestWhite: Int, afterWhite: Int, mover: Side): Int =
    if (mover == Side.WHITE) bestWhite - afterWhite else afterWhite - bestWhite

fun isSacrifice(mover: Side, before: Board, after: Board, newA: Analysis): Boolean {
    if (material(before, mover) - material(after, mover) >= 3) return true
    val reply = newA.pv.firstOrNull() ?: return false
    val cap = after.getPiece(reply.to) ?: return false
    return cap !== Piece.NONE && pieceValue(cap.pieceType) >= 3
}

fun classifyMove(
    loss: Int, prev: Analysis, mover: Side,
    before: Board, after: Board, newA: Analysis
): String {
    if (loss >= 300) return "Blunder"
    if (loss >= 150) return "Mistake"
    if (loss >= 70)  return "Inaccuracy"
    if (loss >= 25)  return "Good"
    if (loss <= 30 && isSacrifice(mover, before, after, newA)) return "Brilliant"
    if (prev.onlyMove) return "Great"
    if (loss <= 5) return "Best"
    return "Excellent"
}

fun placementToFen(p: Array<Array<Char?>>, turn: Char): String {
    val rows = mutableListOf<String>()
    for (rank in 7 downTo 0) {
        var row = ""; var empty = 0
        for (file in 0..7) {
            val ch = p[rank][file]
            if (ch == null) empty++
            else { if (empty > 0) { row += empty; empty = 0 }; row += ch }
        }
        if (empty > 0) row += empty
        rows += row
    }
    return rows.joinToString("/") + " $turn - - 0 1"
}

fun placementOf(board: Board): Array<Array<Char?>> {
    val out = Array(8) { arrayOfNulls<Char>(8) }
    for (sq in Square.values()) {
        val p = board.getPiece(sq) ?: continue
        if (p === Piece.NONE) continue
        val rank = sq.rank.ordinal
        val file = sq.file.ordinal
        val ch = when (p.pieceType) {
            PieceType.PAWN -> 'p'; PieceType.KNIGHT -> 'n'
            PieceType.BISHOP -> 'b'; PieceType.ROOK -> 'r'
            PieceType.QUEEN -> 'q'; PieceType.KING -> 'k'
            else -> '?'
        }
        out[rank][file] = if (p.pieceSide == Side.WHITE) ch.uppercaseChar() else ch
    }
    return out
}

fun placementEquals(a: Array<Array<Char?>>, b: Array<Array<Char?>>): Boolean {
    for (r in 0..7) for (f in 0..7) if (a[r][f] != b[r][f]) return false
    return true
}

// 2. РАСПОЗНАВАНИЕ ДОСКИ

class BoardRecognizer(private val context: Context) {
    private val size = 16
    private val templates = mutableMapOf<String, FloatArray>()
    private val names = listOf("empty_light","empty_dark",
        "wP","wN","wB","wR","wQ","wK","bP","bN","bB","bR","bQ","bK")
    private val file = File(context.filesDir, "templates.bin")
    private val starting = arrayOf(
        "RNBQKBNR","PPPPPPPP","........","........",
        "........","........","pppppppp","rnbqkbnr"
    )

    fun loaded(): Boolean = templates.isNotEmpty()

    fun load(): Boolean {
        if (!file.exists()) return false
        return try {
            DataInputStream(file.inputStream().buffered()).use { dis ->
                for (n in names) {
                    val len = dis.readInt()
                    val arr = FloatArray(len)
                    for (i in 0 until len) arr[i] = dis.readFloat()
                    templates[n] = arr
                }
            }
            true
        } catch (e: Exception) { false }
    }

    fun save() {
        DataOutputStream(file.outputStream().buffered()).use { dos ->
            for (n in names) {
                val arr = templates[n] ?: FloatArray(size*size*3)
                dos.writeInt(arr.size)
                for (v in arr) dos.writeFloat(v)
            }
        }
    }

    private fun squareFloats(bmp: Bitmap, x: Int, y: Int, w: Int, h: Int): FloatArray {
        val sq = Bitmap.createBitmap(bmp, x, y, w, h)
        val scaled = Bitmap.createScaledBitmap(sq, size, size, true)
        val px = IntArray(size*size)
        scaled.getPixels(px, 0, size, 0, 0, size, size)
        val out = FloatArray(size*size*3)
        var i = 0
        for (p in px) {
            out[i++] = ((p shr 16) and 0xFF) / 255f
            out[i++] = ((p shr 8) and 0xFF) / 255f
            out[i++] = (p and 0xFF) / 255f
        }
        return out
    }

    private fun meanOf(list: List<FloatArray>): FloatArray {
        val out = FloatArray(size*size*3)
        if (list.isEmpty()) return out
        for (a in list) for (i in out.indices) out[i] += a[i]
        for (i in out.indices) out[i] /= list.size.toFloat()
        return out
    }

    fun buildTemplates(bmp: Bitmap, rect: Rect, blackBottom: Boolean) {
        val sw = rect.width() / 8f; val sh = rect.height() / 8f
        val emptyLists = mapOf("light" to mutableListOf<FloatArray>(),
                               "dark" to mutableListOf<FloatArray>())
        val pieceLists = mutableMapOf<Char, MutableList<Pair<String, FloatArray>>>()

        for (er in 0..7) for (ec in 0..7) {
            val x = (rect.left + ec * sw).toInt()
            val y = (rect.top + er * sh).toInt()
            val w = sw.toInt(); val h = sh.toInt()
            val rank = if (!blackBottom) 7 - er else er
            val fileIdx = if (!blackBottom) ec else 7 - ec
            val color = if ((rank + fileIdx) % 2 == 0) "dark" else "light"
            val ch = starting[rank][fileIdx]
            val arr = squareFloats(bmp, x, y, w, h)
            if (ch == '.') emptyLists[color]!!.add(arr)
            else pieceLists.getOrPut(ch) { mutableListOf() }.add(color to arr)
        }

        val empty = mapOf(
            "light" to meanOf(emptyLists["light"]!!),
            "dark" to meanOf(emptyLists["dark"]!!)
        )
        templates.clear()
        templates["empty_light"] = empty["light"]!!
        templates["empty_dark"] = empty["dark"]!!

        for ((ch, list) in pieceLists) {
            val diffs = list.map { (color, arr) ->
                val e = empty[color]!!
                FloatArray(arr.size) { i -> arr[i] - e[i] }
            }
            val name = (if (ch.isUpperCase()) "w" else "b") + ch.uppercase()
            templates[name] = meanOf(diffs)
        }
        save()
    }

    private fun mse(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) { val d = a[i] - b[i]; s += d * d }
        return s / a.size
    }

    fun recognize(bmp: Bitmap, rect: Rect, blackBottom: Boolean): Array<Array<Char?>>? {
        if (!loaded() && !load()) return null
        val sw = rect.width() / 8f; val sh = rect.height() / 8f
        val out = Array(8) { arrayOfNulls<Char>(8) }

        for (er in 0..7) for (ec in 0..7) {
            val x = (rect.left + ec * sw).toInt()
            val y = (rect.top + er * sh).toInt()
            val w = sw.toInt(); val h = sh.toInt()
            if (x < 0 || y < 0 || x + w > bmp.width || y + h > bmp.height) continue
            val rank = if (!blackBottom) 7 - er else er
            val fileIdx = if (!blackBottom) ec else 7 - ec
            val color = if ((rank + fileIdx) % 2 == 0) "dark" else "light"

            val arr = squareFloats(bmp, x, y, w, h)
            val emptyT = templates["empty_$color"] ?: continue
            val diff = FloatArray(arr.size) { i -> arr[i] - emptyT[i] }
            val emptyScore = mse(diff, FloatArray(diff.size))

            var bestName: String? = null
            var bestScore = Float.MAX_VALUE
            for (n in names) {
                if (n.startsWith("empty")) continue
                val t = templates[n] ?: continue
                val s = mse(diff, t)
                if (s < bestScore) { bestScore = s; bestName = n }
            }
            val ch: Char? = if (bestName == null || emptyScore <= bestScore * 0.75f) null
            else {
                val base = bestName[1]
                if (bestName[0] == 'w') base.uppercaseChar() else base.lowercaseChar()
            }
            out[rank][fileIdx] = ch
        }
        return out
    }
}

// 3. STOCKFISH ДВИЖОК

class StockfishEngine(private val context: Context) {
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private var ready = false

    @Synchronized
    fun start(): Boolean {
        if (ready) return true
        return try {
            val bin = File(context.filesDir, "stockfish")
            if (!bin.exists()) {
                context.assets.open("stockfish").use { inp ->
                    bin.outputStream().use { out -> inp.copyTo(out) }
                }
                bin.setExecutable(true)
            }
            process = ProcessBuilder(bin.absolutePath).redirectErrorStream(true).start()
            writer = BufferedWriter(OutputStreamWriter(process!!.outputStream))
            reader = BufferedReader(InputStreamReader(process!!.inputStream))
            send("uci"); waitFor("uciok")
            send("setoption name MultiPV value 3")
            send("setoption name Threads value 2")
            send("isready"); waitFor("readyok")
            ready = true
            true
        } catch (e: Exception) { ready = false; false }
    }

    private fun send(s: String) { writer?.write(s + "\n"); writer?.flush() }

    private fun waitFor(token: String) {
        while (true) {
            val line = reader?.readLine() ?: break
            if (line.contains(token)) break
        }
    }

    @Synchronized
    fun analyse(fen: String, movetimeMs: Long, turn: Side): Analysis? {
        if (!ready && !start()) return null
        send("position fen $fen")
        send("go movetime $movetimeMs")

        data class Info(val multipv: Int, val evalWhite: Int, val pv: String)
        val infos = mutableMapOf<Int, Info>()
        var bestUci: String? = null

        while (true) {
            val line = reader?.readLine() ?: break
            if (line.startsWith("bestmove")) {
                bestUci = line.split(" ").getOrNull(1); break
            }
            if (!line.startsWith("info")) continue

            val mp = Regex("multipv (\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            val scoreCp = Regex("score cp (-?\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
            val scoreMate = Regex("score mate (-?\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
            val pvPart = line.substringAfter(" pv ", "").trim()
            if (pvPart.isEmpty()) continue

            val white: Int = when {
                scoreMate != null -> {
                    val v = if (scoreMate > 0) 3000 else -3000
                    if (turn == Side.WHITE) v else -v
                }
                scoreCp != null -> if (turn == Side.WHITE) scoreCp else -scoreCp
                else -> 0
            }
            infos[mp] = Info(mp, white, pvPart)
        }

        val sorted = infos.values.sortedBy { it.multipv }
        val first = sorted.firstOrNull() ?: return null
        val pvList = first.pv.split(" ").mapNotNull { parseUci(it) }
        val best = bestUci?.let { parseUci(it) } ?: pvList.firstOrNull()
        val onlyMove = sorted.size >= 2 &&
            abs(sorted[0].evalWhite - sorted[1].evalWhite) >= 150

        return Analysis(best, first.evalWhite, pvList, onlyMove, turn)
    }

    fun stop() {
        try { send("quit"); process?.destroy() } catch (_: Exception) {}
        ready = false
    }
}

// 4. ОВЕРЛЕЙ (рисование стрелок)

class OverlayDrawView(context: Context) : View(context) {
    var boardRect: Rect? = null
    var blackBottom = false
    var hint: Pair<Square, Square>? = null
    var reply: Pair<Square, Square>? = null
    var classification: String? = null
    var checkSquare: Square? = null
    var hintSan: String? = null
    var arrowColor = Color.GREEN
    var showLabel = true
    var calibrationMode = false
    var onCalibrationDone: ((Rect) -> Unit)? = null

    private var firstCorner: PointF? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; textSize = 36f; isFakeBoldText = true
    }

    private val classifyColors = mapOf(
        "Brilliant" to Color.rgb(0,200,255),
        "Great" to Color.rgb(0,150,255),
        "Best" to Color.rgb(0,200,0),
        "Excellent" to Color.rgb(100,200,100),
        "Good" to Color.rgb(180,200,80),
        "Inaccuracy" to Color.rgb(230,200,0),
        "Mistake" to Color.rgb(255,130,0),
        "Blunder" to Color.rgb(220,30,30),
    )

    private fun cellRect(sq: Square): RectF? {
        val r = boardRect ?: return null
        val col = if (!blackBottom) sq.file.ordinal else 7 - sq.file.ordinal
        val row = if (!blackBottom) 7 - sq.rank.ordinal else sq.rank.ordinal
        val cw = r.width() / 8f; val ch = r.height() / 8f
        return RectF(r.left + col * cw, r.top + row * ch,
                     r.left + (col + 1) * cw, r.top + (row + 1) * ch)
    }

    private fun center(sq: Square): PointF? {
        val cr = cellRect(sq) ?: return null
        return PointF(cr.centerX(), cr.centerY())
    }

    private fun drawArrow(canvas: Canvas, from: Square, to: Square, color: Int, width: Float) {
        val p1 = center(from) ?: return
        val p2 = center(to) ?: return
        val ang = atan2((p2.y - p1.y).toDouble(), (p2.x - p1.x).toDouble()).toFloat()
        val len = minOf(boardRect!!.width(), boardRect!!.height()) / 8f * 0.55f
        val xs = p2.x - len * kotlin.math.cos(ang)
        val ys = p2.y - len * kotlin.math.sin(ang)

        paint.style = Paint.Style.STROKE
        paint.color = color
        paint.strokeWidth = width
        paint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(p1.x, p1.y, xs, ys, paint)

        val spread = 0.45f
        val path = Path().apply {
            moveTo(p2.x, p2.y)
            lineTo(p2.x - len * kotlin.math.cos(ang - spread),
                   p2.y - len * kotlin.math.sin(ang - spread))
            lineTo(p2.x - len * kotlin.math.cos(ang + spread),
                   p2.y - len * kotlin.math.sin(ang + spread))
            close()
        }
        paint.style = Paint.Style.FILL
        canvas.drawPath(path, paint)

        if (showLabel && hintSan != null) {
            val cr = cellRect(from) ?: return
            val txt = hintSan!!
            val w = textPaint.measureText(txt) + 24f
            val h = 48f
            paint.color = Color.argb(220, 30, 30, 30)
            paint.style = Paint.Style.FILL
            canvas.drawRoundRect(RectF(cr.left, cr.top, cr.left + w, cr.top + h), 12f, 12f, paint)
            textPaint.color = Color.WHITE
            canvas.drawText(txt, cr.left + 12f, cr.top + 36f, textPaint)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (hint != null) drawArrow(canvas, hint!!.first, hint!!.second, arrowColor, 14f)
        if (reply != null) drawArrow(canvas, reply!!.first, reply!!.second,
            Color.argb(200, 255, 140, 0), 10f)

        checkSquare?.let { sq ->
            val cr = cellRect(sq)
            if (cr != null) {
                paint.style = Paint.Style.STROKE
                paint.color = Color.RED
                paint.strokeWidth = 8f
                canvas.drawOval(cr, paint)
            }
        }

        classification?.let { cls ->
            val color = classifyColors[cls] ?: Color.WHITE
            val w = width * 0.35f
            val h = height * 0.06f
            val left = (width - w) / 2f
            val top = height * 0.02f
            paint.style = Paint.Style.FILL
            paint.color = color
            canvas.drawRoundRect(RectF(left, top, left + w, top + h), 16f, 16f, paint)
            textPaint.color = Color.BLACK
            textPaint.textSize = h * 0.5f
            val tw = textPaint.measureText(cls)
            canvas.drawText(cls, left + (w - tw) / 2f, top + h * 0.7f, textPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!calibrationMode) return false
        if (event.action == MotionEvent.ACTION_DOWN) {
            if (firstCorner == null) {
                firstCorner = PointF(event.x, event.y)
            } else {
                val x1 = minOf(firstCorner!!.x, event.x)
                val y1 = minOf(firstCorner!!.y, event.y)
                val x2 = maxOf(firstCorner!!.x, event.x)
                val y2 = maxOf(firstCorner!!.y, event.y)
                val r = Rect(x1.toInt(), y1.toInt(), x2.toInt(), y2.toInt())
                firstCorner = null
                onCalibrationDone?.invoke(r)
            }
            return true
        }
        return true
    }
}

// 5. ПАНЕЛЬ УПРАВЛЕНИЯ

class PanelView(context: Context, private val cb: Callbacks) : LinearLayout(context) {
    interface Callbacks {
        fun onFindBoard()
        fun onManualCalibration()
        fun onHint()
        fun onReset()
        fun onColor()
        fun onFlip()
        fun onExit()
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(16, 16, 16, 16)
        background = GradientDrawable().apply {
            setColor(Color.argb(200, 25, 25, 25))
            cornerRadius = 24f
        }
        addRow(listOf(
            "Найти доску" to { cb.onFindBoard() },
            "Рамка вручную" to { cb.onManualCalibration() }
        ))
        addRow(listOf(
            "Ход?" to { cb.onHint() },
            "Сброс" to { cb.onReset() },
            "Цвет" to { cb.onColor() },
            "Поворот" to { cb.onFlip() },
            "Выход" to { cb.onExit() }
        ))
    }

    private fun addRow(items: List<Pair<String, () -> Unit>>) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
        }
        for ((text, action) in items) {
            row.addView(Button(context).apply {
                this.text = text
                textSize = 11f
                setTextColor(Color.WHITE)
                setPadding(18, 8, 18, 8)
                minimumWidth = 0
                minimumHeight = 0
                background = GradientDrawable().apply {
                    setColor(Color.argb(255, 50, 50, 55))
                    cornerRadius = 16f
                }
                setOnClickListener { action() }
            })
        }
        addView(row)
    }
}

// 6. ФОНОВЫЙ СЕРВИС — ядро

class ChessOverlayService : Service() {
    companion object {
        const val ACTION_START = "com.swin.chesshelper.START"
        const val CHANNEL_ID = "chess_helper"
    }

    private lateinit var wm: WindowManager
    private lateinit var drawView: OverlayDrawView
    private lateinit var panel: PanelView

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)

    private val recognizer by lazy { BoardRecognizer(this) }
    private val engine by lazy { StockfishEngine(this) }

    private var board = Board()
    private var prevPlacement: Array<Array<Char?>> = placementOf(Board())
    private var prevAnalysis: Analysis? = null
    private var lastBitmap: Bitmap? = null

    private var boardRect: Rect? = null
    private var blackBottom = false
    private var needTemplates = false
    private var pollMs = 800L
    private var lastFrameAt = 0L

    private val prefs by lazy { getSharedPreferences("chess_helper", Context.MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        blackBottom = prefs.getBoolean("black_bottom", false)
        loadRectFromPrefs()
        val ch = NotificationChannel(CHANNEL_ID, "Chess Helper",
            NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(ch)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            startForeground(1, NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Шахматный помощник")
                .setContentText("Работает")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .build())
            val code = intent.getIntExtra("resultCode", 0)
            val data = intent.getParcelableExtra<Intent>("data")
            if (data != null) startProjection(code, data)
            showOverlays()
            worker.execute {
                if (!engine.start()) ToastHelper.show(this, "Stockfish не найден")
            }
        }
        return START_NOT_STICKY
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(resultCode, data)
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels; val h = metrics.heightPixels
        val dpi = metrics.densityDpi
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, Handler(Looper.getMainLooper()))

        handlerThread = HandlerThread("capture").also { it.start() }
        bgHandler = Handler(handlerThread!!.looper)

        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            val now = System.currentTimeMillis()
            if (now - lastFrameAt < pollMs) { image.close(); return@setOnImageAvailableListener }
            lastFrameAt = now
            val bmp = try { imageToBitmap(image) } catch (e: Exception) { null }
            image.close()
            if (bmp != null) { lastBitmap = bmp; processFrame(bmp) }
        }, bgHandler)

        virtualDisplay = projection?.createVirtualDisplay(
            "chess", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val bmp = Bitmap.createBitmap(image.width + rowPadding / pixelStride,
            image.height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buffer)
        return Bitmap.createBitmap(bmp, 0, 0, image.width, image.height)
    }

    private fun processFrame(bmp: Bitmap) {
        if (busy.get()) return
        if (needTemplates) {
            val r = boardRect ?: return
            worker.execute {
                recognizer.buildTemplates(bmp, r, blackBottom)
                needTemplates = false
                postUi { ToastHelper.show(this, "Шаблоны сняты") }
            }
            return
        }
        val r = boardRect ?: return
        if (!recognizer.loaded()) return

        busy.set(true)
        worker.execute {
            try {
                val placement = recognizer.recognize(bmp, r, blackBottom)
                if (placement != null && !placementEquals(placement, prevPlacement)) {
                    handlePosition(placement)
                    prevPlacement = placement
                }
            } catch (e: Exception) { e.printStackTrace() }
            busy.set(false)
        }
    }

    private fun handlePosition(placement: Array<Array<Char?>>) {
        var classification: String? = null
        var currentBoard = board
        val mover = currentBoard.turn
        val targetTurn = if (mover == Side.WHITE) 'b' else 'w'
        val targetFen = placementToFen(placement, targetTurn)
        val targetKey = targetFen.split(" ").take(4).joinToString(" ")

        val mv = findMove(currentBoard, targetKey)
        if (mv != null) {
            val before = Board(); before.loadFromFen(currentBoard.fen)
            val after = Board(); after.loadFromFen(currentBoard.fen)
            after.doMove(mv)
            val newA = engine.analyse(after.fen, pollMs, after.turn)
            if (newA != null && prevAnalysis != null) {
                val loss = cpLoss(prevAnalysis!!.evalWhite, newA.evalWhite, mover)
                classification = classifyMove(loss, prevAnalysis!!, mover, before, after, newA)
            }
            currentBoard = after
            prevAnalysis = newA
        } else {
            val fen = placementToFen(placement,
                if (currentBoard.turn == Side.WHITE) 'w' else 'b')
            val nb = Board()
            try { nb.loadFromFen(fen) } catch (e: Exception) { return }
            currentBoard = nb
            prevAnalysis = engine.analyse(nb.fen, pollMs, nb.turn)
        }
        board = currentBoard

        val a = prevAnalysis ?: return
        val hint = a.bestMove?.let { it.from to it.to }
        val reply = a.pv.getOrNull(1)?.let { it.from to it.to }
        val checkSq = if (board.isCheck) board.kingSquare(board.turn) else null
        val san = a.bestMove?.let { moveUci(it) }

        postUi {
            drawView.hint = hint
            drawView.reply = reply
            drawView.classification = classification
            drawView.checkSquare = checkSq
            drawView.hintSan = san
            drawView.invalidate()
        }
    }

    private fun postUi(block: () -> Unit) {
        Handler(Looper.getMainLooper()).post(block)
    }

    private fun showOverlays() {
        drawView = OverlayDrawView(this).apply {
            blackBottom = this@ChessOverlayService.blackBottom
            boardRect = this@ChessOverlayService.boardRect
            arrowColor = prefs.getInt("arrow_color", Color.GREEN)
            showLabel = prefs.getBoolean("show_label", true)
        }
        val drawParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        wm.addView(drawView, drawParams)

        panel = PanelView(this, object : PanelView.Callbacks {
            override fun onFindBoard() = autoFindBoard()
            override fun onManualCalibration() = startManualCalibration()
            override fun onHint() = requestHint()
            override fun onReset() {
                board = Board()
                prevPlacement = placementOf(Board())
                prevAnalysis = null
                drawView.classification = null
                drawView.invalidate()
            }
            override fun onColor() {
                val colors = intArrayOf(Color.GREEN, Color.CYAN, Color.YELLOW,
                    Color.MAGENTA, Color.RED)
                val cur = prefs.getInt("arrow_color", Color.GREEN)
                val idx = (colors.indexOf(cur) + 1) % colors.size
                prefs.edit().putInt("arrow_color", colors[idx]).apply()
                drawView.arrowColor = colors[idx]
                drawView.invalidate()
            }
            override fun onFlip() {
                blackBottom = !blackBottom
                prefs.edit().putBoolean("black_bottom", blackBottom).apply()
                drawView.blackBottom = blackBottom
                drawView.invalidate()
            }
            override fun onExit() { stopSelf() }
        })

        val panelParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 60
        }
        wm.addView(panel, panelParams)
    }

    private fun startManualCalibration() {
        val lp = drawView.layoutParams as WindowManager.LayoutParams
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        wm.updateViewLayout(drawView, lp)
        drawView.calibrationMode = true
        drawView.onCalibrationDone = { rect ->
            boardRect = rect
            saveRectToPrefs(rect)
            drawView.boardRect = rect
            drawView.calibrationMode = false
            val lp2 = drawView.layoutParams as WindowManager.LayoutParams
            lp2.flags = lp2.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            wm.updateViewLayout(drawView, lp2)
            needTemplates = true
        }
        ToastHelper.show(this, "Тапни два противоположных угла доски")
    }

    private fun autoFindBoard() {
        val bmp = lastBitmap
        if (bmp == null) { ToastHelper.show(this, "Нет кадра — подожди"); return }
        val rect = autoDetect(bmp)
        if (rect != null) {
            boardRect = rect; saveRectToPrefs(rect); drawView.boardRect = rect
            needTemplates = true
            ToastHelper.show(this, "Доска найдена")
        } else ToastHelper.show(this, "Не нашёл — используй Рамка вручную")
    }

    private fun autoDetect(bmp: Bitmap): Rect? {
        val w = bmp.width; val h = bmp.height
        val side0 = minOf(w, h)
        var bestScore = 0.0
        var bestRect: Rect? = null
        for (frac in listOf(0.95, 0.9, 0.85, 0.8, 0.75)) {
            val side = (side0 * frac).toInt()
            for (dy in listOf(-0.1, -0.05, 0.0, 0.05, 0.1)) {
                val left = (w - side) / 2
                val top = ((h - side) / 2 + h * dy).toInt()
                if (top < 0 || left < 0 || left + side > w || top + side > h) continue
                val score = chessboardScore(bmp, Rect(left, top, left + side, top + side))
                if (score > bestScore) {
                    bestScore = score
                    bestRect = Rect(left, top, left + side, top + side)
                }
            }
        }
        return if (bestScore > 0.05) bestRect else null
    }

    private fun chessboardScore(bmp: Bitmap, r: Rect): Double {
        val cw = r.width() / 8; val ch = r.height() / 8
        val avg = Array(8) { DoubleArray(8) }
        for (i in 0..7) for (j in 0..7) {
            var sum = 0.0; var cnt = 0
            for (y in r.top + i * ch until r.top + (i + 1) * ch step 4)
                for (x in r.left + j * cw until r.left + (j + 1) * cw step 4) {
                    if (x < 0 || y < 0 || x >= bmp.width || y >= bmp.height) continue
                    val p = bmp.getPixel(x, y)
                    sum += ((p shr 16 and 0xFF) + (p shr 8 and 0xFF) + (p and 0xFF)) / 3.0
                    cnt++
                }
            avg[i][j] = if (cnt > 0) sum / cnt else 0.0
        }
        var score = 0.0
        for (i in 0..7) for (j in 0..7) {
            if (j < 7) score += abs(avg[i][j] - avg[i][j + 1])
            if (i < 7) score += abs(avg[i][j] - avg[i + 1][j])
        }
        return score / 1000.0
    }

    private fun requestHint() {
        val bmp = lastBitmap ?: return
        val r = boardRect ?: return
        if (busy.get()) return
        busy.set(true)
        worker.execute {
            try {
                if (!recognizer.loaded()) return@execute
                val placement = recognizer.recognize(bmp, r, blackBottom) ?: return@execute
                prevPlacement = placement
                handlePosition(placement)
            } finally { busy.set(false) }
        }
    }

    private fun loadRectFromPrefs() {
        val l = prefs.getInt("rect_l", -1)
        if (l >= 0) boardRect = Rect(l, prefs.getInt("rect_t", 0),
            prefs.getInt("rect_r", 0), prefs.getInt("rect_b", 0))
    }

    private fun saveRectToPrefs(r: Rect) {
        prefs.edit().putInt("rect_l", r.left).putInt("rect_t", r.top)
            .putInt("rect_r", r.right).putInt("rect_b", r.bottom).apply()
    }

    override fun onDestroy() {
        try { engine.stop() } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        handlerThread?.quitSafely()
        worker.shutdownNow()
        try { wm.removeView(drawView) } catch (_: Exception) {}
        try { wm.removeView(panel) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

object ToastHelper {
    fun show(ctx: Context, msg: String) {
        Handler(Looper.getMainLooper()).post {
            android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}

// 7. MAIN ACTIVITY — запуск и разрешения

class MainActivity : AppCompatActivity() {
    private lateinit var mpm: MediaProjectionManager

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK && res.data != null) {
            val i = Intent(this, ChessOverlayService::class.java).apply {
                action = ChessOverlayService.ACTION_START
                putExtra("resultCode", res.resultCode)
                putExtra("data", res.data)
            }
            ContextCompat.startForegroundService(this, i)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        root.addView(TextView(this).apply {
            text = "Шахматный помощник"; textSize = 22f; setPadding(0, 0, 0, 32)
        })
        root.addView(Button(this).apply {
            text = "1. Разрешить поверх других окон"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")))
            }
        })
        root.addView(Button(this).apply {
            text = "2. Запустить помощник"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")))
                    return@setOnClickListener
                }
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            }
        })
        root.addView(Button(this).apply {
            text = "Остановить"
            setOnClickListener {
                stopService(Intent(this@MainActivity, ChessOverlayService::class.java))
            }
        })
        setContentView(root)
    }
}
