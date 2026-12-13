package com.duckchess.live.engine

import android.content.Context
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EngineLine
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Stockfish UCI engine with:
 * - Native ProcessBuilder execution on libstockfish.so when bundled/compatible
 * - Automatic fallback to WebViewStockfishEngine (Stockfish WASM / ASM.js)
 * - Pure-Kotlin alpha-beta FallbackTacticalEngine last-resort backup
 * - Synchronized LRU analysis cache keyed by (FEN, MultiPV, Elo, Movetime)
 */
class StockfishUciEngine(private val context: Context) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "duckchess-stockfish").apply { isDaemon = true }
    }
    private val wasmEngine by lazy { WebViewStockfishEngine(context) }
    private val fallback = FallbackTacticalEngine()
    private val generation = AtomicLong(0L)

    private val cacheLock = Any()
    private val analysisCache = object : LinkedHashMap<String, AnalysisSnapshot>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AnalysisSnapshot>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private var process: Process? = null
    private var reader: BufferedReader? = null
    private var writer: BufferedWriter? = null
    private var nativeFailed = false
    private var configuredElo: Int? = Int.MIN_VALUE
    private var configuredWasmElo: Int? = Int.MIN_VALUE
    private val writeLock = Any()

    @Volatile
    private var nativeSearchActive = false

    @Volatile
    private var wasmSearchActive = false

    fun stopCurrentSearch() {
        generation.incrementAndGet()
        requestActiveSearchStop()
    }

    fun clearCache() {
        synchronized(cacheLock) {
            analysisCache.clear()
        }
    }

    private fun requestActiveSearchStop() {
        if (nativeSearchActive) {
            sendCommand("stop")
        }
        if (wasmSearchActive) {
            wasmEngine.sendCommand("stop")
        }
    }

    fun analyzeAsync(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        onResult: (AnalysisSnapshot) -> Unit
    ) {
        val reqGen = generation.incrementAndGet()
        val cacheKey = buildCacheKey(pos, movetimeMs, multipv, elo)
        synchronized(cacheLock) {
            analysisCache[cacheKey]?.let { cached ->
                onResult(cached)
                return
            }
        }
        requestActiveSearchStop()
        executor.execute {
            if (reqGen != generation.get()) return@execute
            val result = analyzeSync(pos, movetimeMs, multipv, elo, reqGen)
            if (reqGen == generation.get()) {
                onResult(result)
            }
        }
    }

    fun analyzeSync(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        reqGen: Long = generation.get()
    ): AnalysisSnapshot {
        val cacheKey = buildCacheKey(pos, movetimeMs, multipv, elo)
        synchronized(cacheLock) {
            analysisCache[cacheKey]?.let { return it }
        }

        val result = computeAnalysis(pos, movetimeMs, multipv, elo, reqGen)
        if (reqGen == generation.get() && result.depth > 0) {
            synchronized(cacheLock) {
                analysisCache[cacheKey] = result
            }
        }
        return result
    }

    private fun computeAnalysis(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        reqGen: Long
    ): AnalysisSnapshot {
        if (!nativeFailed && ensureStarted()) {
            try {
                return runNativeUciSearch(pos, movetimeMs, multipv, elo, reqGen)
            } catch (_: Exception) {
                destroyProcess()
                nativeFailed = true
            }
        } else {
            nativeFailed = true
        }

        val wasReady = wasmEngine.isReady
        if (wasmEngine.ensureStarted()) {
            if (!wasReady) {
                configuredWasmElo = Int.MIN_VALUE
            }
            try {
                return runWasmUciSearch(pos, movetimeMs, multipv, elo, reqGen)
            } catch (_: Exception) {
                configuredWasmElo = Int.MIN_VALUE
                wasmEngine.destroy()
            }
        }
        return fallback.analyze(pos, movetimeMs, multipv)
    }

    private fun buildCacheKey(pos: ChessPosition, movetimeMs: Int, multipv: Int, elo: Int?): String {
        return "${pos.toFen()}|$multipv|${elo ?: -1}|$movetimeMs"
    }

    private fun ensureStarted(): Boolean {
        val existing = process
        if (existing != null) {
            if (existing.isAlive && writer != null && reader != null) {
                return true
            }
            destroyProcess()
        }
        val libDir = context.applicationInfo?.nativeLibraryDir ?: return false
        val bin = File(libDir, "libstockfish.so")
        if (!bin.exists()) return false
        if (!bin.canExecute()) {
            bin.setExecutable(true)
        }
        return try {
            val pb = ProcessBuilder(bin.absolutePath)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val r = BufferedReader(InputStreamReader(proc.inputStream))
            val w = BufferedWriter(OutputStreamWriter(proc.outputStream))
            process = proc
            reader = r
            writer = w

            sendCommand("uci")
            var gotUciOk = false
            val deadline = System.currentTimeMillis() + 1800L
            while (System.currentTimeMillis() < deadline) {
                val line = r.readLine() ?: break
                if (line.trim() == "uciok") {
                    gotUciOk = true
                    break
                }
            }
            if (!gotUciOk) {
                destroyProcess()
                return false
            }
            sendCommand("setoption name Threads value 2")
            sendCommand("setoption name Hash value 32")
            if (!awaitNativeReady(r, 1500L)) {
                destroyProcess()
                return false
            }
            configuredElo = Int.MIN_VALUE
            true
        } catch (_: Exception) {
            destroyProcess()
            false
        }
    }

    private fun terminalSnapshot(pos: ChessPosition, backend: String): AnalysisSnapshot {
        val eval = if (pos.isInCheck()) {
            EvalScore(EvalType.MATE, if (pos.whiteToMove) -1 else 1)
        } else {
            EvalScore(EvalType.CP, 0)
        }
        return AnalysisSnapshot(
            fen = pos.toFen(),
            bestMove = null,
            bestSan = null,
            evaluation = eval,
            depth = 0,
            suggestions = emptyList(),
            engineBackend = backend
        )
    }

    private fun runNativeUciSearch(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        reqGen: Long
    ): AnalysisSnapshot {
        val legalCount = pos.legalMoves().size
        if (legalCount == 0) return terminalSnapshot(pos, "Stockfish Native")

        val r = reader ?: throw IOException("Native Stockfish reader unavailable")
        if (!awaitNativeReady(r, 1500L)) {
            throw IOException("Native Stockfish failed isready sync")
        }

        if (elo != configuredElo) {
            applyEloOptions(elo) { cmd -> sendCommand(cmd) }
            configuredElo = elo
        }

        val pvCount = multipv.coerceIn(1, kotlin.math.min(6, legalCount))
        sendCommand("setoption name MultiPV value $pvCount")
        sendCommand("position fen ${pos.toFen()}")
        nativeSearchActive = true
        try {
            sendCommand("go movetime ${movetimeMs.coerceIn(50, 30_000)}")
            return executeUciLoop(
                pos = pos,
                movetimeMs = movetimeMs,
                reqGen = reqGen,
                backend = "Stockfish Native",
                sendStop = { sendCommand("stop") },
                readLine = { r.readLine() }
            )
        } finally {
            nativeSearchActive = false
        }
    }

    private fun runWasmUciSearch(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        reqGen: Long
    ): AnalysisSnapshot {
        val legalCount = pos.legalMoves().size
        if (legalCount == 0) return terminalSnapshot(pos, "Stockfish WASM")

        if (!awaitWasmReady(2200L)) {
            throw IOException("WASM Stockfish failed isready sync")
        }
        wasmEngine.clearPendingLines()

        if (elo != configuredWasmElo) {
            applyEloOptions(elo) { cmd -> wasmEngine.sendCommand(cmd) }
            configuredWasmElo = elo
        }

        val pvCount = multipv.coerceIn(1, kotlin.math.min(6, legalCount))
        wasmEngine.sendCommand("setoption name MultiPV value $pvCount")
        wasmEngine.sendCommand("position fen ${pos.toFen()}")
        wasmSearchActive = true
        try {
            wasmEngine.sendCommand("go movetime ${movetimeMs.coerceIn(80, 30_000)}")
            return executeUciLoop(
                pos = pos,
                movetimeMs = movetimeMs,
                reqGen = reqGen,
                backend = "Stockfish WASM",
                sendStop = { wasmEngine.sendCommand("stop") },
                readLine = {
                    val line = wasmEngine.pollLine(100L)
                    if (line != null && line.startsWith("__error__:")) {
                        throw IOException(line)
                    }
                    line ?: ""
                }
            )
        } finally {
            wasmSearchActive = false
        }
    }

    private inline fun executeUciLoop(
        pos: ChessPosition,
        movetimeMs: Int,
        reqGen: Long,
        backend: String,
        sendStop: () -> Unit,
        readLine: () -> String?
    ): AnalysisSnapshot {
        val pvMap = HashMap<Int, EngineLine>()
        val turnSign = if (pos.whiteToMove) 1 else -1
        var bestMove: String? = null
        var gotBestMove = false
        var sentStop = false
        val timeoutAt = System.currentTimeMillis() + movetimeMs + 2800L

        while (System.currentTimeMillis() < timeoutAt) {
            if (!sentStop && reqGen != generation.get()) {
                sendStop()
                sentStop = true
            }
            val line = readLine() ?: break
            if (line.isEmpty()) continue
            if (line.startsWith("info ") && line.contains(" pv ")) {
                val parsed = parseInfoLine(pos, line, turnSign)
                if (parsed != null) {
                    pvMap[parsed.rank] = parsed
                }
            } else if (line.startsWith("bestmove ")) {
                gotBestMove = true
                val parts = line.split(Regex("\\s+"))
                if (parts.size >= 2 && parts[1] != "(none)") {
                    bestMove = parts[1]
                }
                break
            }
        }

        if (!gotBestMove && pvMap.isEmpty()) {
            throw IOException("$backend terminated before producing analysis")
        }
        return buildSnapshotFromPvMap(pos, pvMap, bestMove, backend)
    }

    private inline fun applyEloOptions(elo: Int?, send: (String) -> Unit) {
        if (elo == null) {
            send("setoption name UCI_LimitStrength value false")
            send("setoption name UCI_AnalyseMode value true")
        } else {
            val clamped = elo.coerceIn(1320, 3190)
            send("setoption name UCI_AnalyseMode value false")
            send("setoption name UCI_LimitStrength value true")
            send("setoption name UCI_Elo value $clamped")
        }
    }

    private fun awaitNativeReady(r: BufferedReader, timeoutMs: Long): Boolean {
        sendCommand("isready")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val line = r.readLine() ?: return false
            if (line.trim() == "readyok") return true
        }
        return false
    }

    private fun awaitWasmReady(timeoutMs: Long): Boolean {
        wasmEngine.sendCommand("isready")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val line = wasmEngine.pollLine(100L) ?: continue
            if (line.startsWith("__error__:")) return false
            if (line.trim() == "readyok") return true
        }
        return false
    }

    private fun buildSnapshotFromPvMap(
        pos: ChessPosition,
        pvMap: Map<Int, EngineLine>,
        bestMove: String?,
        backend: String
    ): AnalysisSnapshot {
        val ordered = pvMap.entries.sortedBy { it.key }.map { it.value }
        val suggestions = MoveQualityClassifier.buildMoveSuggestions(pos, ordered)
        val top = ordered.firstOrNull()
        val chosenBest = bestMove ?: top?.move
        val chosenSan = chosenBest?.let { uci -> pos.parseUciMove(uci)?.let { pos.toSan(it) } } ?: top?.san

        return AnalysisSnapshot(
            fen = pos.toFen(),
            bestMove = chosenBest,
            bestSan = chosenSan,
            evaluation = top?.evaluation,
            depth = top?.depth ?: 0,
            suggestions = suggestions,
            pvLines = ordered,
            engineBackend = backend
        )
    }

    private fun parseInfoLine(pos: ChessPosition, line: String, turnSign: Int): EngineLine? {
        val tokens = line.split(' ')
        var depth = 0
        var multipv = 1
        var eval: EvalScore? = null
        var pvStart = -1
        var i = 1
        while (i < tokens.size) {
            when (tokens[i]) {
                "depth" -> if (i + 1 < tokens.size) {
                    depth = tokens[i + 1].toIntOrNull() ?: depth
                    i++
                }
                "multipv" -> if (i + 1 < tokens.size) {
                    multipv = tokens[i + 1].toIntOrNull() ?: 1
                    i++
                }
                "score" -> if (i + 2 < tokens.size) {
                    val kind = tokens[i + 1]
                    val rawVal = tokens[i + 2].toIntOrNull()
                    if (rawVal != null) {
                        eval = if (kind == "mate") {
                            EvalScore(EvalType.MATE, rawVal * turnSign)
                        } else if (kind == "cp") {
                            EvalScore(EvalType.CP, rawVal * turnSign)
                        } else null
                    }
                    i += 2
                }
                "pv" -> {
                    pvStart = i + 1
                    break
                }
            }
            i++
        }
        if (pvStart < 0 || pvStart >= tokens.size) return null
        val pvMoves = tokens.subList(pvStart, tokens.size).filter { it.length >= 4 }
        if (pvMoves.isEmpty()) return null
        val firstUci = pvMoves[0]
        val moveObj = pos.parseUciMove(firstUci) ?: return null
        return EngineLine(
            rank = multipv,
            move = moveObj.uci(),
            san = pos.toSan(moveObj),
            evaluation = eval,
            depth = depth,
            pv = pvMoves,
            pvSan = pos.formatPvSan(pvMoves, maxPlies = 6)
        )
    }

    private fun sendCommand(cmd: String) {
        synchronized(writeLock) {
            try {
                val w = writer ?: return
                w.write(cmd)
                w.write('\n'.code)
                w.flush()
            } catch (_: Exception) {
            }
        }
    }

    fun destroyProcess() {
        try {
            writer?.write("quit\n")
            writer?.flush()
        } catch (_: Exception) {
        }
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        process = null
        reader = null
        writer = null
    }

    fun shutdown() {
        stopCurrentSearch()
        destroyProcess()
        wasmEngine.destroy()
        executor.shutdownNow()
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 128
    }
}
