package com.duckchess.live.vision

import android.graphics.Bitmap
import android.graphics.Rect
import com.duckchess.live.chess.ChessPosition
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Multi-theme 8x8 piece & opening vision engine ported from Desktop duckchess v1.2+:
 * - 384x384 canonical board, 36x36 2-channel signed local-contrast signatures
 * - +/-3px two-stage shift search
 * - CIE LAB interior scanline two-army clustering (theme-free, immune to cartoon outlines & textures)
 * - 0..4 ply opening inference & orientation auto-detection
 * - Persistent 12-Theme Bank + UniversalPiecePriors fallback
 * - GeometricArrowMask neutralization + Coral-Red Premove filter + 3-square Check cosine pair + Checked-King repair
 */
class DuckVisionEngine(private val themeBankFile: File? = null) {
    data class OpeningDetection(
        val fen: String,
        val boardFen: String,
        val orientation: String,
        val movesUci: List<String>,
        val confidence: Float
    )

    data class RecognitionOutput(
        val boardFen: String,
        val labels: CharArray,
        val confidence: Float,
        val whiteBitboard: Long,
        val blackBitboard: Long,
        val occupiedBitboard: Long,
        val highlightedPair: Pair<Int, Int>?,
        val singleHighlightSquare: Int? = null
    )

    private data class ThemeProfile(
        val prototypes: MutableMap<Char, MutableList<FloatArray>>,
        var orientation: String,
        val meanVec: FloatArray
    )

    private var activePrototypes: MutableMap<Char, MutableList<FloatArray>> = HashMap()
    private val themeBank: ArrayList<ThemeProfile> = ArrayList()
    private val builtInThemes: List<ThemeProfile> by lazy { loadBuiltInThemeProfiles() }
    private val universalPriors: Map<Char, List<FloatArray>> by lazy { UniversalPiecePriors.buildBaselinePrototypes() }

    @Volatile
    var orientation: String = "white"

    val isCalibrated: Boolean
        get() = activePrototypes.isNotEmpty()

    val learnedThemeCount: Int
        get() = themeBank.size

    init {
        loadThemeBank()
    }

    fun clearThemeBank() {
        themeBank.clear()
        activePrototypes.clear()
        themeBankFile?.delete()
    }

    fun cropAndCanonicalize(bitmap: Bitmap, boardRect: Rect): IntArray {
        val left = boardRect.left.coerceIn(0, max(0, bitmap.width - 1))
        val top = boardRect.top.coerceIn(0, max(0, bitmap.height - 1))
        val cw = boardRect.width().coerceIn(1, bitmap.width - left)
        val ch = boardRect.height().coerceIn(1, bitmap.height - top)
        val raw = IntArray(cw * ch)
        bitmap.getPixels(raw, 0, cw, left, top, cw, ch)
        return BoardDetector.resizeBox(raw, cw, ch, BOARD_SIZE, BOARD_SIZE)
    }

    fun cropAndCanonicalize(pixels: IntArray, w: Int, h: Int, left: Int, top: Int, size: Int): IntArray {
        val l = left.coerceIn(0, max(0, w - 1))
        val t = top.coerceIn(0, max(0, h - 1))
        val s = min(size, min(w - l, h - t)).coerceAtLeast(1)
        val cropped = IntArray(s * s)
        for (y in 0 until s) {
            System.arraycopy(pixels, (t + y) * w + l, cropped, y * s, s)
        }
        return BoardDetector.resizeBox(cropped, s, s, BOARD_SIZE, BOARD_SIZE)
    }

    /**
     * Calibrate prototypes from a known FEN & orientation and store into 12-Theme Bank.
     */
    fun calibrate(canonicalPixels: IntArray, boardFen: String, ori: String, arrowMask: BooleanArray? = null): Boolean {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return false
        orientation = if (ori == "black") "black" else "white"
        val sigs = extractAllSignatures(canonicalPixels, arrowMask)
        val protos = HashMap<Char, MutableList<FloatArray>>()

        // Prefer interior files (col 1..6) first so calibrated pawn/piece prototypes avoid edge rank/file labels
        val orderedVis = (0 until 64).sortedBy { vi ->
            val col = vi % 8
            val row = vi / 8
            (if (col == 0 || col == 7) 2 else 0) + (if (row == 0 || row == 7) 1 else 0)
        }
        for (visIdx in orderedVis) {
            val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
            val label = pos.pieceAt(sq)
            val list = protos.getOrPut(label) { ArrayList(4) }
            if (list.size < 4) {
                list.add(sigs[visIdx])
            }
        }
        if (!protos.containsKey('.') || protos.size < 4) return false

        activePrototypes = protos
        upsertThemeBank(protos, orientation)
        saveThemeBank()
        return true
    }

    /**
     * Auto-select the closest matching learned or built-in theme for this board frame.
     * Always runs CIE LAB mid-game orientation auto-detection when keepOrientation is false,
     * even before any user game has been calibrated from Move 1!
     */
    fun selectBestTheme(
        canonicalPixels: IntArray,
        arrowMask: BooleanArray? = null,
        keepOrientation: Boolean = false
    ): Boolean {
        val sigs = extractAllSignatures(canonicalPixels, arrowMask)
        val inferredOri = if (!keepOrientation) {
            inferMidGameOrientation(canonicalPixels, sigs, arrowMask)
        } else null

        fun findClosest(candidates: List<ThemeProfile>): Pair<ThemeProfile?, Float> {
            var bestProf: ThemeProfile? = null
            var bestMeanDist = Float.MAX_VALUE
            for (profile in candidates) {
                var sum = 0f
                for (visIdx in 0 until 64) {
                    var minD = Float.MAX_VALUE
                    for (protoList in profile.prototypes.values) {
                        for (p in protoList) {
                            val d = zeroShiftMse(sigs[visIdx], p)
                            if (d < minD) minD = d
                        }
                    }
                    sum += minD
                }
                val mean = sum / 64f
                if (mean < bestMeanDist) {
                    bestMeanDist = mean
                    bestProf = profile
                }
            }
            return bestProf to bestMeanDist
        }

        val (bestUser, userDist) = findClosest(themeBank)
        if (bestUser != null && userDist < 0.048f) {
            activePrototypes = bestUser.prototypes
            if (!keepOrientation) {
                orientation = inferredOri ?: bestUser.orientation
            }
            return true
        }

        val (bestBuiltIn, builtInDist) = findClosest(builtInThemes)
        if (bestBuiltIn != null && builtInDist < 0.056f) {
            activePrototypes = bestBuiltIn.prototypes
            if (!keepOrientation) {
                orientation = inferredOri ?: bestBuiltIn.orientation
            }
            return true
        }

        if (!keepOrientation && inferredOri != null) {
            orientation = inferredOri
        }
        return false
    }

    private fun inferMidGameOrientation(
        canonicalPixels: IntArray,
        sigs: Array<FloatArray>,
        arrowMask: BooleanArray?
    ): String? {
        val features = extractBoardColorFeatures(canonicalPixels, sigs, arrowMask)
        val order = (0 until 64).sortedByDescending { features.occScores[it] }
        var bestK = 0
        var bestRatio = 0f
        for (k in 6..32) {
            val occMin = features.occScores[order[k - 1]]
            val empMax = features.occScores[order[k]]
            if (occMin < 0.10f || empMax > occMin * 0.56f) continue
            val ratio = (occMin + 0.01f) / (empMax + 0.01f)
            if (ratio > bestRatio) {
                bestRatio = ratio
                bestK = k
            }
        }
        if (bestK < 6 || bestRatio < 1.85f) return null
        val occVis = IntArray(bestK) { order[it] }
        val army = classifyTwoArmyColors(features.fillLabs, occVis)
        if (army.size != bestK) return null

        var whiteBottomScore = 0
        for (vi in occVis) {
            val row = vi / 8
            val isW = army[vi]?.first == 'w'
            when {
                row <= 1 -> whiteBottomScore += if (isW) -2 else 2
                row == 2 -> whiteBottomScore += if (isW) -1 else 1
                row == 5 -> whiteBottomScore += if (isW) 1 else -1
                row >= 6 -> whiteBottomScore += if (isW) 2 else -2
            }
        }
        return when {
            whiteBottomScore >= 3 -> "white"
            whiteBottomScore <= -3 -> "black"
            else -> null
        }
    }

    /**
     * Theme-free 0..5 ply opening position & orientation detection in CIE LAB.
     */
    fun inferOpeningPosition(canonicalPixels: IntArray, maxPlies: Int = 5, arrowMask: BooleanArray? = null): OpeningDetection? {
        val sigs = extractAllSignatures(canonicalPixels, arrowMask)
        val features = extractBoardColorFeatures(canonicalPixels, sigs, arrowMask)

        // 1. Exact 0-ply starting position check
        val energies = FloatArray(64) { idx -> edgeEnergy(sigs[idx]) }
        if (isStandardStartEnergies(energies)) {
            val outer = IntArray(32) { i -> if (i < 16) i else 48 + (i - 16) }
            val army = classifyTwoArmyColors(features.fillLabs, outer)
            if (army.size == 32) {
                var topW = 0; var botW = 0; var confSum = 0f
                for (i in 0 until 16) {
                    if (army[i]?.first == 'w') topW++
                    confSum += army[i]?.second ?: 0f
                }
                for (i in 48 until 64) {
                    if (army[i]?.first == 'w') botW++
                    confSum += army[i]?.second ?: 0f
                }
                val topB = 16 - topW
                val botB = 16 - botW
                val meanConf = confSum / 32f
                if (botW >= 14 && topB >= 14) {
                    return OpeningDetection(
                        ChessPosition.STARTING_FEN,
                        ChessPosition.STARTING_BOARD_FEN,
                        "white",
                        emptyList(),
                        meanConf
                    )
                }
                if (botB >= 14 && topW >= 14) {
                    return OpeningDetection(
                        ChessPosition.STARTING_FEN,
                        ChessPosition.STARTING_BOARD_FEN,
                        "black",
                        emptyList(),
                        meanConf
                    )
                }
            }
        }

        if (maxPlies < 1) return null

        // 2. Early opening 1..maxPlies check (28..32 pieces)
        val order = (0 until 64).sortedByDescending { features.occScores[it] }
        var bestK = 0
        var bestRatio = 0f
        for (k in 28..32) {
            val occMin = features.occScores[order[k - 1]]
            val empMax = features.occScores[order[k]]
            if (occMin < 0.12f || empMax > occMin * 0.52f) continue
            val ratio = (occMin + 0.01f) / (empMax + 0.01f)
            if (ratio > bestRatio) {
                bestRatio = ratio
                bestK = k
            }
        }
        if (bestK < 28 || bestRatio < 2.0f) return null

        val occVis = IntArray(bestK) { order[it] }
        val armyMap = classifyTwoArmyColors(features.fillLabs, occVis)
        if (armyMap.size != bestK) return null
        val minConf = armyMap.values.minOfOrNull { it.second } ?: 0f
        if (minConf < 0.50f) return null

        val wVis = armyMap.filter { it.value.first == 'w' }.keys
        val bVis = armyMap.filter { it.value.first == 'b' }.keys
        if (wVis.size !in 14..16 || bVis.size !in 14..16) return null

        val topW = wVis.count { it < 16 }
        val topB = bVis.count { it < 16 }
        val botW = wVis.count { it >= 48 }
        val botB = bVis.count { it >= 48 }
        val inferredOri = when {
            botW >= 12 && topB >= 12 && topW == 0 && botB == 0 -> "white"
            botB >= 12 && topW >= 12 && topB == 0 && botW == 0 -> "black"
            else -> return null
        }

        var obsWhite = 0L
        for (vi in wVis) obsWhite = obsWhite or (1L shl ChessPosition.visualIndexToSquare(vi, inferredOri))
        var obsBlack = 0L
        for (vi in bVis) obsBlack = obsBlack or (1L shl ChessPosition.visualIndexToSquare(vi, inferredOri))

        val hlVis = inferHighlightedVisualPair(canonicalPixels, arrowMask)
        val hlSet = if (hlVis != null) {
            setOf(
                ChessPosition.visualIndexToSquare(hlVis.first, inferredOri),
                ChessPosition.visualIndexToSquare(hlVis.second, inferredOri)
            )
        } else emptySet()

        data class Node(val pos: ChessPosition, val moves: List<ChessPosition.Move>)
        var frontier = listOf(Node(ChessPosition.start(), emptyList()))
        for (depth in 1..maxPlies) {
            val rem = maxPlies - depth
            val nextFrontier = ArrayList<Node>()
            var matches = ArrayList<Node>()
            for (parent in frontier) {
                for (mv in parent.pos.legalMoves()) {
                    val cand = parent.pos.applyMove(mv)
                    val diffBits = java.lang.Long.bitCount(cand.whiteBitboard xor obsWhite) +
                        java.lang.Long.bitCount(cand.blackBitboard xor obsBlack)
                    if (diffBits == 0) {
                        matches.add(Node(cand, parent.moves + mv))
                    } else if (rem > 0 && diffBits <= 3 * rem && nextFrontier.size < 3000) {
                        nextFrontier.add(Node(cand, parent.moves + mv))
                    }
                }
            }
            if (matches.isNotEmpty()) {
                if (hlSet.isNotEmpty()) {
                    val hlMatches = matches.filter { setOf(it.moves.last().from, it.moves.last().to) == hlSet }
                    if (hlMatches.isNotEmpty()) {
                        matches = ArrayList(hlMatches)
                    } else if (depth < maxPlies) {
                        frontier = nextFrontier
                        continue
                    }
                }
                val unique = LinkedHashMap<String, Node>()
                for (m in matches) unique.putIfAbsent(m.pos.posKey(), m)
                if (unique.size == 1) {
                    val chosen = unique.values.first()
                    val bfen = chosen.pos.boardFen()
                    if ("PNBRQKpnbrqk".all { it in bfen }) {
                        val meanConf = armyMap.values.map { it.second }.average().toFloat()
                        return OpeningDetection(
                            chosen.pos.toFen(),
                            bfen,
                            inferredOri,
                            chosen.moves.map { it.uci() },
                            meanConf
                        )
                    }
                }
                return null
            }
            frontier = nextFrontier
            if (frontier.isEmpty()) break
        }
        return null
    }

    /**
     * Full frame recognition: prototype +/-3px shift search + CIE LAB occupancy/colors +
     * highlight/premove filtering + universal legal chess piece-count & back-rank repair.
     */
    fun recognize(canonicalPixels: IntArray, arrowMask: BooleanArray? = null): RecognitionOutput {
        val sigs = extractAllSignatures(canonicalPixels, arrowMask)
        val features = extractBoardColorFeatures(canonicalPixels, sigs, arrowMask)
        val (whiteBb, blackBb, occBb) = computeBitboards(features)

        // Auto-resolve built-in theme prototypes when uncalibrated so mid-game sync works out-of-the-box
        var protos: Map<Char, List<FloatArray>>? = if (activePrototypes.isNotEmpty()) activePrototypes else null
        if (protos == null && builtInThemes.isNotEmpty()) {
            var bestProf: ThemeProfile? = null
            var bestMean = Float.MAX_VALUE
            for (profile in builtInThemes) {
                var sum = 0f
                for (visIdx in 0 until 64) {
                    var minD = Float.MAX_VALUE
                    for (protoList in profile.prototypes.values) {
                        for (p in protoList) {
                            val d = zeroShiftMse(sigs[visIdx], p)
                            if (d < minD) minD = d
                        }
                    }
                    sum += minD
                }
                val mean = sum / 64f
                if (mean < bestMean) {
                    bestMean = mean
                    bestProf = profile
                }
            }
            if (bestProf != null && bestMean < 0.056f) {
                protos = bestProf.prototypes
            }
        }

        val labels = CharArray(64) { '.' }
        val sqClassDists = Array(64) { HashMap<Char, Float>(8) }
        var confSum = 0f

        if (protos != null) {
            val allClasses = protos.keys.toList()
            val whiteClasses = allClasses.filter { it != '.' && it.isUpperCase() }
            val blackClasses = allClasses.filter { it != '.' && it.isLowerCase() }
            val step = BOARD_SIZE / 8

            for (visIdx in 0 until 64) {
                val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
                val bit = 1L shl sq
                val maskFrac = if (arrowMask != null) squareMaskFraction(arrowMask, visIdx, step) else 0f
                val sqMask36 = if (arrowMask != null && maskFrac in 0.08f..0.88f) {
                    buildSquareMask36(arrowMask, visIdx, step)
                } else null

                // CIE LAB 2-army bitboards already exclude arrowMask pixels! As long as >=12% of
                // the inner square is unmasked (even under 3 arrows + ★ badge, ~35-40% is unmasked),
                // gate empty vs white-piece vs black-piece strictly by CIE LAB!
                if (occBb != 0L && maskFrac < 0.88f) {
                    if ((occBb and bit) == 0L) {
                        labels[visIdx] = '.'
                        confSum += 0.94f
                        continue
                    }
                    val isW = (whiteBb and bit) != 0L
                    val armyClasses = if (isW) whiteClasses else blackClasses
                    if (armyClasses.isNotEmpty()) {
                        val sqSig = sigs[visIdx]
                        var bestChar = armyClasses[0]
                        var bestDist = Float.MAX_VALUE
                        var secondDist = Float.MAX_VALUE
                        for (c in armyClasses) {
                            var classMin = Float.MAX_VALUE
                            for (p in protos[c]!!) {
                                val d = if (sqMask36 != null) maskedShiftSearchMse(sqSig, p, sqMask36) else shiftSearchMse(sqSig, p)
                                if (d < classMin) classMin = d
                            }
                            sqClassDists[sq][c] = classMin
                            if (classMin < bestDist) {
                                secondDist = bestDist
                                bestDist = classMin
                                bestChar = c
                            } else if (classMin < secondDist) {
                                secondDist = classMin
                            }
                        }
                        labels[visIdx] = bestChar
                        val margin = if (secondDist > 1e-6f && secondDist < Float.MAX_VALUE) {
                            ((secondDist - bestDist) / secondDist).coerceAtLeast(0f)
                        } else 1f
                        val absConf = 1f / (1f + bestDist * 12f)
                        confSum += (0.7f * margin + 0.3f * absConf).coerceIn(0f, 1f)
                        continue
                    }
                }

                val sqSig = sigs[visIdx]
                var bestChar = '.'
                var bestDist = Float.MAX_VALUE
                var secondDist = Float.MAX_VALUE
                for (c in allClasses) {
                    var classMin = Float.MAX_VALUE
                    for (p in protos[c]!!) {
                        val d = shiftSearchMse(sqSig, p)
                        if (d < classMin) classMin = d
                    }
                    if (c != '.') sqClassDists[sq][c] = classMin
                    if (classMin < bestDist) {
                        secondDist = bestDist
                        bestDist = classMin
                        bestChar = c
                    } else if (classMin < secondDist) {
                        secondDist = classMin
                    }
                }
                labels[visIdx] = bestChar
                val margin = if (secondDist > 1e-6f) ((secondDist - bestDist) / secondDist).coerceAtLeast(0f) else 1f
                val absConf = 1f / (1f + bestDist * 12f)
                confSum += (0.7f * margin + 0.3f * absConf).coerceIn(0f, 1f)
            }
        } else {
            // Uncalibrated mid-game fallback using UniversalPiecePriors + CIE LAB army colors
            for (visIdx in 0 until 64) {
                val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
                val bit = 1L shl sq
                if ((occBb and bit) == 0L) {
                    labels[visIdx] = '.'
                    confSum += 0.8f
                    continue
                }
                val isW = (whiteBb and bit) != 0L
                val sqSig = sigs[visIdx]
                val candidates = if (isW) "PNBRQK" else "pnbrqk"
                var bestChar = if (isW) 'P' else 'p'
                var bestDist = Float.MAX_VALUE
                for (c in candidates) {
                    var classMin = Float.MAX_VALUE
                    for (p in universalPriors[c].orEmpty()) {
                        val d = shiftSearchMse(sqSig, p)
                        if (d < classMin) classMin = d
                    }
                    sqClassDists[sq][c] = classMin
                    if (classMin < bestDist) {
                        bestDist = classMin
                        bestChar = c
                    }
                }
                labels[visIdx] = bestChar
                confSum += (1f / (1f + bestDist * 10f)).coerceIn(0f, 1f)
            }
        }

        val activeModel = protos ?: universalPriors
        val boardFen = repairToLegalChessBoard(
            sigs = sigs,
            protos = activeModel,
            sqClassDists = sqClassDists,
            boardFen = labelsToBoardFen(labels),
            occBb = occBb,
            whiteBb = whiteBb,
            blackBb = blackBb
        )

        val (hlVisPair, hlVisSingle) = inferHighlightedVisualSquares(canonicalPixels, arrowMask)
        val hlSquares = if (hlVisPair != null) {
            ChessPosition.visualIndexToSquare(hlVisPair.first, orientation) to
                ChessPosition.visualIndexToSquare(hlVisPair.second, orientation)
        } else null
        val singleHlSquare = if (hlVisSingle != null) {
            ChessPosition.visualIndexToSquare(hlVisSingle, orientation)
        } else null

        return RecognitionOutput(
            boardFen = boardFen,
            labels = labels,
            confidence = confSum / 64f,
            whiteBitboard = whiteBb,
            blackBitboard = blackBb,
            occupiedBitboard = occBb,
            highlightedPair = hlSquares,
            singleHighlightSquare = singleHlSquare
        )
    }

    /**
     * Ensures recognized mid-game boards (whether calibrated or uncalibrated) always satisfy
     * fundamental chess piece constraints:
     * 1) 0 pawns on Rank 1 or Rank 8
     * 2) Exactly 1 White King 'K' and 1 Black King 'k'
     * 3) At most 8 White Pawns 'P' and 8 Black Pawns 'p'
     */
    private fun repairToLegalChessBoard(
        sigs: Array<FloatArray>,
        protos: Map<Char, List<FloatArray>>,
        sqClassDists: Array<HashMap<Char, Float>>,
        boardFen: String,
        occBb: Long,
        whiteBb: Long,
        blackBb: Long
    ): String {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return boardFen
        if (pos.isPlausiblePieceCounts()) return boardFen

        val repaired = pos.board.copyOf()

        fun distFor(sq: Int, ch: Char): Float {
            sqClassDists[sq][ch]?.let { return it }
            val list = protos[ch] ?: universalPriors[ch] ?: return 1f
            val visIdx = ChessPosition.squareToVisualIndex(sq, orientation)
            var minD = Float.MAX_VALUE
            for (p in list) {
                val d = shiftSearchMse(sigs[visIdx], p)
                if (d < minD) minD = d
            }
            sqClassDists[sq][ch] = minD
            return minD
        }

        fun bestReplacement(sq: Int, candidates: String): Char {
            var bestC = candidates[0]
            var bestD = Float.MAX_VALUE
            for (c in candidates) {
                val d = distFor(sq, c)
                if (d < bestD) {
                    bestD = d
                    bestC = c
                }
            }
            return bestC
        }

        // 1. Replace any impossible pawns on Rank 1 (rank 0) or Rank 8 (rank 7)
        for (sq in 0 until 64) {
            val rank = sq shr 3
            if (rank != 0 && rank != 7) continue
            if (repaired[sq] == 'P') {
                repaired[sq] = bestReplacement(sq, "NBRQ")
            } else if (repaired[sq] == 'p') {
                repaired[sq] = bestReplacement(sq, "nbrq")
            }
        }

        // 2. Enforce exact 1 White King 'K' and 1 Black King 'k'
        for ((kingChar, isWhite, armyBb) in listOf(
            Triple('K', true, whiteBb),
            Triple('k', false, blackBb)
        )) {
            val nonKingAll = if (isWhite) "QRBNP" else "qrbnp"
            val nonKingBackRank = if (isWhite) "QRBN" else "qrbn"
            val kingSquares = (0 until 64).filter { repaired[it] == kingChar }

            if (kingSquares.size > 1) {
                // Keep the single square with strongest King preference relative to its best non-King alternative
                val keeper = kingSquares.minByOrNull { sq ->
                    val rank = sq shr 3
                    val alts = if (rank == 0 || rank == 7) nonKingBackRank else nonKingAll
                    val altBest = alts.minOf { distFor(sq, it) }
                    distFor(sq, kingChar) - altBest
                }
                for (sq in kingSquares) {
                    if (sq != keeper) {
                        val rank = sq shr 3
                        val alts = if (rank == 0 || rank == 7) nonKingBackRank else nonKingAll
                        repaired[sq] = bestReplacement(sq, alts)
                    }
                }
            } else if (kingSquares.isEmpty()) {
                var bestSq = -1
                var bestScore = Float.MAX_VALUE
                for (sq in 0 until 64) {
                    val bit = 1L shl sq
                    val existing = repaired[sq]
                    if (existing == 'K' || existing == 'k') continue
                    val occupied = if (occBb != 0L) (occBb and bit) != 0L else existing != '.'
                    if (!occupied) continue
                    val belongsToArmy = if (armyBb != 0L) {
                        (armyBb and bit) != 0L
                    } else {
                        existing != '.' && existing.isUpperCase() == isWhite
                    }
                    if (!belongsToArmy) continue
                    val rank = sq shr 3
                    val alts = if (rank == 0 || rank == 7) nonKingBackRank else nonKingAll
                    val altBest = alts.minOf { distFor(sq, it) }
                    val score = distFor(sq, kingChar) - 0.55f * altBest
                    if (score < bestScore) {
                        bestScore = score
                        bestSq = sq
                    }
                }
                if (bestSq >= 0) {
                    repaired[bestSq] = kingChar
                }
            }
        }

        // 3. Cap Pawns at <= 8 per side
        for ((pawnChar, officers) in listOf('P' to "NBRQ", 'p' to "nbrq")) {
            val pawnSqs = (0 until 64).filter { repaired[it] == pawnChar }
            if (pawnSqs.size > 8) {
                val sortedByWorstPawn = pawnSqs.sortedByDescending { sq ->
                    val bestOffDist = officers.minOf { distFor(sq, it) }
                    distFor(sq, pawnChar) - bestOffDist
                }
                for (sq in sortedByWorstPawn.take(pawnSqs.size - 8)) {
                    repaired[sq] = bestReplacement(sq, officers)
                }
            }
        }

        return ChessPosition.fromFen("${boardArrayToFen(repaired)} w - - 0 1")?.boardFen() ?: boardFen
    }

    /**
     * Coral-red + Blue/Teal premove filter + 3-square check-glow cosine pair recovery +
     * 1-square capture highlight detection (for apps like CHECKMATE! that only highlight capture origin).
     */
    fun inferHighlightedVisualPair(canonicalPixels: IntArray, arrowMask: BooleanArray? = null): Pair<Int, Int>? {
        return inferHighlightedVisualSquares(canonicalPixels, arrowMask).first
    }

    private fun inferHighlightedVisualSquares(
        canonicalPixels: IntArray,
        arrowMask: BooleanArray? = null
    ): Pair<Pair<Int, Int>?, Int?> {
        val step = BOARD_SIZE / 8
        val colors = Array(64) { FloatArray(3) } // B, G, R
        for (idx in 0 until 64) {
            val r = idx / 8
            val c = idx % 8
            colors[idx] = squareBackgroundBgr(canonicalPixels, r * step, c * step, step, arrowMask)
        }

        val deltas = Array(64) { FloatArray(3) }
        val distances = FloatArray(64)
        for (parity in 0..1) {
            val indices = (0 until 64).filter { ((it / 8) + (it % 8)) % 2 == parity }
            val medB = medianOf(indices.map { colors[it][0] })
            val medG = medianOf(indices.map { colors[it][1] })
            val medR = medianOf(indices.map { colors[it][2] })
            for (idx in indices) {
                val db = colors[idx][0] - medB
                val dg = colors[idx][1] - medG
                val dr = colors[idx][2] - medR
                deltas[idx][0] = db; deltas[idx][1] = dg; deltas[idx][2] = dr
                distances[idx] = sqrt(db * db + dg * dg + dr * dr)
            }
        }

        val ranked = (0 until 64).sortedByDescending { distances[it] }
        val first = ranked[0]; val second = ranked[1]; val third = ranked[2]; val fourth = ranked[3]

        fun isPremoveOrCheckTint(idx: Int): Boolean {
            // Coral-red premove / check glow (Chess.com & Lichess red)
            val redShift = deltas[idx][2] - max(deltas[idx][0], deltas[idx][1])
            val redAbs = colors[idx][2] - max(colors[idx][0], colors[idx][1])
            if (redShift >= 30f && redAbs >= 38f) return true

            // Blue / purple / cyan premove tint (Lichess & mobile premove squares)
            val blueShift = deltas[idx][0] - max(deltas[idx][1], deltas[idx][2])
            val blueAbs = colors[idx][0] - max(colors[idx][1], colors[idx][2])
            return blueShift >= 26f && blueAbs >= 28f
        }

        val hasPremoveTint = ranked.take(4).any { distances[it] >= 18f && isPremoveOrCheckTint(it) }
        if (hasPremoveTint) {
            val clean = ranked.take(10).filter { !isPremoveOrCheckTint(it) }
            if (clean.isEmpty()) return null to null
            if (clean.size >= 2) {
                val a = clean[0]; val b = clean[1]
                val c = if (clean.size >= 3) clean[2] else b
                if (distances[b] >= 18f) {
                    val cosAb = cosineSim(deltas[a], distances[a], deltas[b], distances[b])
                    val magRatio = min(distances[a], distances[b]) / max(distances[a], distances[b]).coerceAtLeast(1e-6f)
                    if (distances[b] >= 25f && distances[b] >= max(1f, distances[c]) * 2.2f) return (a to b) to null
                    if (distances[b] >= max(1f, distances[c]) * 1.45f && cosAb >= 0.84f && magRatio >= 0.52f) return (a to b) to null
                }
            }
            val topSingle = clean[0]
            val nextDist = if (clean.size >= 2) distances[clean[1]] else 0f
            if (distances[topSingle] >= 28f && nextDist < 16f && distances[topSingle] >= max(1f, nextDist) * 2.5f) {
                return null to topSingle
            }
            return null to null
        }

        if (distances[second] >= 25f && distances[second] >= max(1f, distances[third]) * 2.5f) {
            return (first to second) to null
        }

        if (distances[second] >= 18f && distances[second] >= max(1f, distances[third]) * 1.50f) {
            val cos01 = cosineSim(deltas[first], distances[first], deltas[second], distances[second])
            val magRatio01 = min(distances[first], distances[second]) / max(distances[first], distances[second]).coerceAtLeast(1e-6f)
            val cosThird = if (distances[third] > 8f) {
                max(
                    cosineSim(deltas[first], distances[first], deltas[third], distances[third]),
                    cosineSim(deltas[second], distances[second], deltas[third], distances[third])
                )
            } else 0f
            if (cos01 >= 0.85f && magRatio01 >= 0.55f &&
                (distances[second] >= max(1f, distances[third]) * 1.85f || cosThird < 0.70f)
            ) {
                return (first to second) to null
            }
        }

        if (distances[third] >= 18f && distances[third] >= max(1f, distances[fourth]) * 1.45f) {
            val pairs = listOf(Triple(first, second, third), Triple(first, third, second), Triple(second, third, first))
            val matching = ArrayList<Pair<Int, Int>>()
            for ((a, b, c) in pairs) {
                val cosAb = cosineSim(deltas[a], distances[a], deltas[b], distances[b])
                val cosAc = cosineSim(deltas[a], distances[a], deltas[c], distances[c])
                val cosBc = cosineSim(deltas[b], distances[b], deltas[c], distances[c])
                val magRatio = min(distances[a], distances[b]) / max(distances[a], distances[b]).coerceAtLeast(1e-6f)
                if (cosAb >= 0.84f && magRatio >= 0.52f && max(cosAc, cosBc) < 0.65f) {
                    matching.add(a to b)
                }
            }
            if (matching.size == 1) return matching[0] to null
        }

        // Single-square highlight fallback (e.g. CHECKMATE! capture 15...c5xb4 where only c5 is yellow)
        if (distances[first] >= 28f && distances[second] < 16f && distances[first] >= max(1f, distances[second]) * 2.5f) {
            return null to first
        }
        return null to null
    }

    private fun squareBackgroundBgr(
        canonical: IntArray,
        y0: Int,
        x0: Int,
        step: Int,
        arrowMask: BooleanArray?
    ): FloatArray {
        val bs = ArrayList<Float>(64)
        val gs = ArrayList<Float>(64)
        val rs = ArrayList<Float>(64)
        val m = max(2, step / 12)
        for (dy in m until step - m step 2) {
            val y = y0 + dy
            for (dx in m until step - m step 2) {
                val x = x0 + dx
                if (dy > m + 4 && dy < step - m - 4 && dx > m + 4 && dx < step - m - 4) continue
                if (arrowMask != null && arrowMask[y * BOARD_SIZE + x]) continue
                val c = canonical[y * BOARD_SIZE + x]
                rs.add(((c shr 16) and 0xFF).toFloat())
                gs.add(((c shr 8) and 0xFF).toFloat())
                bs.add((c and 0xFF).toFloat())
            }
        }
        if (bs.isEmpty()) return floatArrayOf(128f, 128f, 128f)
        return floatArrayOf(medianOf(bs), medianOf(gs), medianOf(rs))
    }

    private data class ColorFeatures(val occScores: FloatArray, val fillLabs: FloatArray)

    private fun extractBoardColorFeatures(
        canonical: IntArray,
        sigs: Array<FloatArray>,
        arrowMask: BooleanArray?
    ): ColorFeatures {
        val step = BOARD_SIZE / 8 // 48
        val margin = max(5, step / 6)
        val occScores = FloatArray(64)
        val fillLabs = FloatArray(64 * 3)
        val labBuf = FloatArray(step * step * 3)

        for (idx in 0 until 64) {
            val row = idx / 8
            val col = idx % 8
            val y0 = row * step
            val x0 = col * step
            val bgBgr = squareBackgroundBgr(canonical, y0, x0, step, arrowMask)
            val bgRgb = (bgBgr[2].roundToInt().coerceIn(0, 255) shl 16) or
                (bgBgr[1].roundToInt().coerceIn(0, 255) shl 8) or
                bgBgr[0].roundToInt().coerceIn(0, 255)
            val bgLab = FloatArray(3)
            CieLabConverter.rgbToLab(bgRgb, bgLab, 0)

            val diffs = ArrayList<Float>(step * step)
            for (dy in 0 until step) {
                val gy = y0 + dy
                for (dx in 0 until step) {
                    val gx = x0 + dx
                    val off = (dy * step + dx) * 3
                    val c = canonical[gy * BOARD_SIZE + gx]
                    CieLabConverter.rgbToLab(c, labBuf, off)
                    if (dy in margin until step - margin && dx in margin until step - margin) {
                        if (arrowMask == null || !arrowMask[gy * BOARD_SIZE + gx]) {
                            val dl = labBuf[off] - bgLab[0]
                            val da = labBuf[off + 1] - bgLab[1]
                            val db = labBuf[off + 2] - bgLab[2]
                            diffs.add(sqrt(dl * dl + da * da + db * db))
                        }
                    }
                }
            }
            diffs.sort()
            val p80 = if (diffs.isNotEmpty()) diffs[(diffs.size * 0.80f).toInt().coerceIn(0, diffs.size - 1)] else 0f
            occScores[idx] = p80 * 0.02f + edgeEnergy(sigs[idx]) * 2.5f

            // Scanline interior LAB extraction using channel 1 (edge strength) of 36x36 signature
            val sig = sigs[idx]
            val ch1Off = SIG_AREA
            var maxEdge = 0f
            val innerEdges = ArrayList<Float>(28 * 28)
            for (sy in 4 until SIG - 4) {
                for (sx in 4 until SIG - 4) {
                    val ev = sig[ch1Off + sy * SIG + sx]
                    innerEdges.add(ev)
                    if (ev > maxEdge) maxEdge = ev
                }
            }
            innerEdges.sort()
            val p82 = if (innerEdges.isNotEmpty()) innerEdges[(innerEdges.size * 0.82f).toInt().coerceIn(0, innerEdges.size - 1)] else 0f
            val thr = max(0.14f, p82 * 0.55f)

            val interiorPts = ArrayList<FloatArray>(128)
            val interiorDiffs = ArrayList<Float>(128)
            for (sy in 4 until SIG - 4) {
                var xFirst = -1
                var xLast = -1
                for (sx in 4 until SIG - 4) {
                    if (sig[ch1Off + sy * SIG + sx] >= thr) {
                        if (xFirst < 0) xFirst = sx
                        xLast = sx
                    }
                }
                if (xFirst < 0 || (xLast - xFirst) < 5) continue
                val dy = ((sy + 0.5f) * step / SIG).toInt().coerceIn(0, step - 1)
                for (sx in (xFirst + 2) until (xLast - 1)) {
                    val dx = ((sx + 0.5f) * step / SIG).toInt().coerceIn(0, step - 1)
                    if (arrowMask != null && arrowMask[(y0 + dy) * BOARD_SIZE + (x0 + dx)]) continue
                    val off = (dy * step + dx) * 3
                    val l = labBuf[off]; val a = labBuf[off + 1]; val b = labBuf[off + 2]
                    val dl = l - bgLab[0]; val da = a - bgLab[1]; val db = b - bgLab[2]
                    interiorPts.add(floatArrayOf(l, a, b))
                    interiorDiffs.add(sqrt(dl * dl + da * da + db * db))
                }
            }

            val candPts = if (interiorPts.size >= 12) {
                val medDiff = medianOf(interiorDiffs)
                val filtered = interiorPts.indices.filter { interiorDiffs[it] > 10f }.map { interiorPts[it] }
                if (medDiff > 25f && filtered.size >= 10) filtered else interiorPts
            } else {
                val fallbackPts = ArrayList<FloatArray>(64)
                for (dy in 14 until 34 step 2) {
                    for (dx in 14 until 34 step 2) {
                        val off = (dy * step + dx) * 3
                        fallbackPts.add(floatArrayOf(labBuf[off], labBuf[off + 1], labBuf[off + 2]))
                    }
                }
                fallbackPts
            }

            val sortedByL = candPts.sortedBy { it[0] }
            val lo = (sortedByL.size * 0.45f).toInt().coerceIn(0, max(0, sortedByL.size - 1))
            val hi = max(lo + 1, (sortedByL.size * 0.78f).toInt()).coerceIn(lo + 1, sortedByL.size)
            var sL = 0f; var sA = 0f; var sB = 0f
            for (k in lo until hi) {
                sL += sortedByL[k][0]; sA += sortedByL[k][1]; sB += sortedByL[k][2]
            }
            val n = (hi - lo).toFloat()
            fillLabs[idx * 3] = sL / n
            fillLabs[idx * 3 + 1] = sA / n
            fillLabs[idx * 3 + 2] = sB / n
        }
        return ColorFeatures(occScores, fillLabs)
    }

    private fun classifyTwoArmyColors(fillLabs: FloatArray, occupiedIndices: IntArray): Map<Int, Pair<Char, Float>> {
        if (occupiedIndices.size < 2) return emptyMap()
        var darkIdx = occupiedIndices[0]
        var lightIdx = occupiedIndices[0]
        for (vi in occupiedIndices) {
            if (fillLabs[vi * 3] < fillLabs[darkIdx * 3]) darkIdx = vi
            if (fillLabs[vi * 3] > fillLabs[lightIdx * 3]) lightIdx = vi
        }
        val cDark = floatArrayOf(fillLabs[darkIdx * 3], fillLabs[darkIdx * 3 + 1], fillLabs[darkIdx * 3 + 2])
        val cLight = floatArrayOf(fillLabs[lightIdx * 3], fillLabs[lightIdx * 3 + 1], fillLabs[lightIdx * 3 + 2])

        repeat(8) {
            val sumD = FloatArray(3); var nD = 0
            val sumL = FloatArray(3); var nL = 0
            for (vi in occupiedIndices) {
                val l = fillLabs[vi * 3]; val a = fillLabs[vi * 3 + 1]; val b = fillLabs[vi * 3 + 2]
                val dd = (l - cDark[0]) * (l - cDark[0]) + (a - cDark[1]) * (a - cDark[1]) + (b - cDark[2]) * (b - cDark[2])
                val dl = (l - cLight[0]) * (l - cLight[0]) + (a - cLight[1]) * (a - cLight[1]) + (b - cLight[2]) * (b - cLight[2])
                if (dd <= dl) {
                    sumD[0] += l; sumD[1] += a; sumD[2] += b; nD++
                } else {
                    sumL[0] += l; sumL[1] += a; sumL[2] += b; nL++
                }
            }
            if (nD > 0) { cDark[0] = sumD[0] / nD; cDark[1] = sumD[1] / nD; cDark[2] = sumD[2] / nD }
            if (nL > 0) { cLight[0] = sumL[0] / nL; cLight[1] = sumL[1] / nL; cLight[2] = sumL[2] / nL }
        }
        if (cDark[0] > cLight[0]) {
            val tmp = cDark.copyOf()
            System.arraycopy(cLight, 0, cDark, 0, 3)
            System.arraycopy(tmp, 0, cLight, 0, 3)
        }
        val lSep = cLight[0] - cDark[0]
        if (lSep < 36f) return emptyMap()
        val sepFactor = ((lSep - 30f) / 40f).coerceIn(0f, 1f)

        val out = HashMap<Int, Pair<Char, Float>>(occupiedIndices.size)
        for (vi in occupiedIndices) {
            val l = fillLabs[vi * 3]; val a = fillLabs[vi * 3 + 1]; val b = fillLabs[vi * 3 + 2]
            val dW = sqrt((l - cLight[0]) * (l - cLight[0]) + (a - cLight[1]) * (a - cLight[1]) + (b - cLight[2]) * (b - cLight[2]))
            val dB = sqrt((l - cDark[0]) * (l - cDark[0]) + (a - cDark[1]) * (a - cDark[1]) + (b - cDark[2]) * (b - cDark[2]))
            val label = if (dW <= dB) 'w' else 'b'
            val margin = abs(dB - dW) / max(dW, dB).coerceAtLeast(1e-6f)
            val conf = ((0.35f + 0.65f * margin) * sepFactor).coerceIn(0f, 1f)
            out[vi] = label to conf
        }
        return out
    }

    private fun computeBitboards(features: ColorFeatures): Triple<Long, Long, Long> {
        val order = (0 until 64).sortedByDescending { features.occScores[it] }
        var bestK = 0
        var bestRatio = 0f
        for (k in 2..32) {
            val occMin = features.occScores[order[k - 1]]
            val empMax = features.occScores[order[k]]
            if (occMin < 0.10f || empMax > occMin * 0.56f) continue
            val ratio = (occMin + 0.01f) / (empMax + 0.01f)
            if (ratio > bestRatio) {
                bestRatio = ratio
                bestK = k
            }
        }
        if (bestK < 2 || bestRatio < 1.85f) return Triple(0L, 0L, 0L)
        val occVis = IntArray(bestK) { order[it] }
        val army = classifyTwoArmyColors(features.fillLabs, occVis)
        if (army.size != bestK) return Triple(0L, 0L, 0L)

        var wBb = 0L
        var bBb = 0L
        for (vi in occVis) {
            val sq = ChessPosition.visualIndexToSquare(vi, orientation)
            val bit = 1L shl sq
            if (army[vi]?.first == 'w') wBb = wBb or bit else bBb = bBb or bit
        }
        return Triple(wBb, bBb, wBb or bBb)
    }

    private fun extractAllSignatures(canonical: IntArray, arrowMask: BooleanArray?): Array<FloatArray> {
        val step = BOARD_SIZE / 8 // 48
        val margin = 2
        val sqSide = step - 2 * margin // 44
        val grayTile = FloatArray(sqSide * sqSide)

        return Array(64) { idx ->
            val r = idx / 8
            val c = idx % 8
            val y0 = r * step
            val x0 = c * step
            val bgBgr = squareBackgroundBgr(canonical, y0, x0, step, arrowMask)
            val bgLuma = (0.299f * bgBgr[2] + 0.587f * bgBgr[1] + 0.114f * bgBgr[0]) / 255f

            for (dy in 0 until sqSide) {
                val gy = y0 + margin + dy
                for (dx in 0 until sqSide) {
                    val gx = x0 + margin + dx
                    val masked = arrowMask != null && arrowMask[gy * BOARD_SIZE + gx]
                    grayTile[dy * sqSide + dx] = if (masked) bgLuma else CieLabConverter.rgbToLuma(canonical[gy * BOARD_SIZE + gx])
                }
            }
            computeSquareSignature(grayTile, sqSide, null, bgLuma)
        }
    }

    private fun isStandardStartEnergies(energies: FloatArray): Boolean {
        var outerMin = Float.MAX_VALUE
        var outerSum = 0f
        var innerMax = 0f
        for (i in 0 until 64) {
            val e = energies[i]
            if (i < 16 || i >= 48) {
                outerSum += e
                if (e < outerMin) outerMin = e
            } else {
                if (e > innerMax) innerMax = e
            }
        }
        val outerAvg = outerSum / 32f
        return outerAvg >= 0.06f && outerMin >= 0.03f && outerMin > innerMax * 1.35f
    }

    private fun edgeEnergy(sig: FloatArray): Float {
        var sum = 0f
        for (i in SIG_AREA until 2 * SIG_AREA) sum += sig[i]
        return sum / SIG_AREA
    }

    private fun labelsToBoardFen(visLabels: CharArray): String {
        val board = CharArray(64) { '.' }
        for (visIdx in 0 until 64) {
            val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
            board[sq] = visLabels[visIdx]
        }
        return boardArrayToFen(board)
    }

    private fun boardArrayToFen(board: CharArray): String {
        val sb = StringBuilder(72)
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0 until 8) {
                val ch = board[rank * 8 + file]
                if (ch == '.') empty++
                else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(ch)
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 0) sb.append('/')
        }
        return sb.toString()
    }

    private fun zeroShiftMse(a: FloatArray, b: FloatArray): Float = shiftMse(a, b, 0, 0)

    private fun shiftSearchMse(a: FloatArray, b: FloatArray): Float {
        var best = shiftMse(a, b, 0, 0)
        if (best <= 0.008f) return best
        var bestDy = 0
        var bestDx = 0
        for (dy in intArrayOf(-2, 0, 2)) {
            for (dx in intArrayOf(-2, 0, 2)) {
                if (dy == 0 && dx == 0) continue
                val d = shiftMse(a, b, dy, dx)
                if (d < best) {
                    best = d; bestDy = dy; bestDx = dx
                }
            }
        }
        for (oy in -1..1) {
            for (ox in -1..1) {
                if (oy == 0 && ox == 0) continue
                val sy = (bestDy + oy).coerceIn(-SHIFT_PAD, SHIFT_PAD)
                val sx = (bestDx + ox).coerceIn(-SHIFT_PAD, SHIFT_PAD)
                val d = shiftMse(a, b, sy, sx)
                if (d < best) best = d
            }
        }
        return best
    }

    private fun squareMaskFraction(mask: BooleanArray, visIdx: Int, step: Int): Float {
        val y0 = (visIdx / 8) * step
        val x0 = (visIdx % 8) * step
        var masked = 0
        var total = 0
        for (dy in 4 until step - 4 step 2) {
            val rowOff = (y0 + dy) * BOARD_SIZE
            for (dx in 4 until step - 4 step 2) {
                total++
                if (mask[rowOff + x0 + dx]) masked++
            }
        }
        return if (total > 0) masked.toFloat() / total else 0f
    }

    private fun buildSquareMask36(mask: BooleanArray, visIdx: Int, step: Int): BooleanArray {
        val margin = 2
        val sqSide = step - 2 * margin
        val y0 = (visIdx / 8) * step + margin
        val x0 = (visIdx % 8) * step + margin
        val out = BooleanArray(SIG_AREA)
        val ratio = sqSide.toFloat() / SIG
        for (dy in 0 until SIG) {
            val sy = min(sqSide - 1, (dy * ratio).toInt())
            val rowOff = (y0 + sy) * BOARD_SIZE
            for (dx in 0 until SIG) {
                val sx = min(sqSide - 1, (dx * ratio).toInt())
                // Dilate by 1 sig-pixel so Gaussian blur halo around masked arrow doesn't pollute MSE
                var hit = mask[rowOff + x0 + sx]
                if (!hit && sx > 0) hit = mask[rowOff + x0 + sx - 1]
                if (!hit && sx + 1 < sqSide) hit = mask[rowOff + x0 + sx + 1]
                out[dy * SIG + dx] = hit
            }
        }
        return out
    }

    private fun maskedShiftSearchMse(a: FloatArray, b: FloatArray, mask36: BooleanArray): Float {
        var best = Float.MAX_VALUE
        for (dy in -2..2) {
            for (dx in -2..2) {
                var sumCh0 = 0f
                var sumCh1 = 0f
                var count = 0
                for (y in 0 until INNER_SIG) {
                    val aRow0 = (y + SHIFT_PAD + dy) * SIG + (SHIFT_PAD + dx)
                    val bRow0 = (y + SHIFT_PAD) * SIG + SHIFT_PAD
                    val aRow1 = SIG_AREA + aRow0
                    val bRow1 = SIG_AREA + bRow0
                    for (x in 0 until INNER_SIG) {
                        if (mask36[aRow0 + x]) continue
                        val d0 = a[aRow0 + x] - b[bRow0 + x]
                        val d1 = a[aRow1 + x] - b[bRow1 + x]
                        sumCh0 += d0 * d0
                        sumCh1 += d1 * d1
                        count++
                    }
                }
                if (count >= 60) {
                    val d = (0.28f * sumCh0 + 0.72f * sumCh1) / count.toFloat()
                    if (d < best) best = d
                }
            }
        }
        return if (best < Float.MAX_VALUE) best else shiftSearchMse(a, b)
    }

    private fun shiftMse(a: FloatArray, b: FloatArray, dy: Int, dx: Int): Float {
        var sumCh0 = 0f
        var sumCh1 = 0f
        for (y in 0 until INNER_SIG) {
            val aRow0 = (y + SHIFT_PAD + dy) * SIG + (SHIFT_PAD + dx)
            val bRow0 = (y + SHIFT_PAD) * SIG + SHIFT_PAD
            val aRow1 = SIG_AREA + aRow0
            val bRow1 = SIG_AREA + bRow0
            for (x in 0 until INNER_SIG) {
                val d0 = a[aRow0 + x] - b[bRow0 + x]
                val d1 = a[aRow1 + x] - b[bRow1 + x]
                sumCh0 += d0 * d0
                sumCh1 += d1 * d1
            }
        }
        val area = (INNER_SIG * INNER_SIG).toFloat()
        return (0.28f * sumCh0 + 0.72f * sumCh1) / area
    }

    private fun upsertThemeBank(protos: MutableMap<Char, MutableList<FloatArray>>, ori: String) {
        val mv = meanProtoVec(protos)
        val existingIdx = themeBank.indexOfFirst { profile ->
            var diff = 0f
            for (i in mv.indices) {
                val d = mv[i] - profile.meanVec[i]
                diff += d * d
            }
            (diff / mv.size) < 0.0045f && profile.orientation == ori
        }
        if (existingIdx >= 0) {
            themeBank.removeAt(existingIdx)
        }
        themeBank.add(0, ThemeProfile(protos, ori, mv))
        while (themeBank.size > MAX_THEME_BANK) {
            themeBank.removeAt(themeBank.size - 1)
        }
    }

    private fun meanProtoVec(protos: Map<Char, List<FloatArray>>): FloatArray {
        val out = FloatArray(2 * SIG_AREA)
        var count = 0
        for ((k, list) in protos) {
            if (k == '.') continue
            for (v in list) {
                for (i in out.indices) out[i] += v[i]
                count++
            }
        }
        if (count > 0) for (i in out.indices) out[i] = out[i] / count
        return out
    }

    private fun saveThemeBank() {
        val file = themeBankFile ?: return
        try {
            val root = JSONObject()
            val arr = JSONArray()
            for (profile in themeBank) {
                val obj = JSONObject()
                obj.put("orientation", profile.orientation)
                val pObj = JSONObject()
                for ((ch, list) in profile.prototypes) {
                    val pArr = JSONArray()
                    for (vec in list) {
                        val vArr = JSONArray()
                        for (f in vec) vArr.put(f.toDouble())
                        pArr.put(vArr)
                    }
                    pObj.put(ch.toString(), pArr)
                }
                obj.put("prototypes", pObj)
                arr.put(obj)
            }
            root.put("themes", arr)
            file.parentFile?.mkdirs()
            file.writeText(root.toString())
        } catch (_: Exception) {
        }
    }

    private fun loadThemeBank() {
        val file = themeBankFile ?: return
        if (!file.exists()) return
        try {
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("themes") ?: return
            themeBank.clear()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val ori = if (obj.optString("orientation") == "black") "black" else "white"
                val pObj = obj.optJSONObject("prototypes") ?: continue
                val protos = HashMap<Char, MutableList<FloatArray>>()
                val keys = pObj.keys()
                while (keys.hasNext()) {
                    val kStr = keys.next()
                    if (kStr.isEmpty()) continue
                    val ch = kStr[0]
                    val pArr = pObj.optJSONArray(kStr) ?: continue
                    val list = ArrayList<FloatArray>()
                    for (j in 0 until pArr.length()) {
                        val vArr = pArr.optJSONArray(j) ?: continue
                        if (vArr.length() != 2 * SIG_AREA) continue
                        val vec = FloatArray(2 * SIG_AREA) { idx -> vArr.optDouble(idx, 0.0).toFloat() }
                        list.add(vec)
                    }
                    if (list.isNotEmpty()) protos[ch] = list
                }
                if (protos.isNotEmpty()) {
                    themeBank.add(ThemeProfile(protos, ori, meanProtoVec(protos)))
                }
            }
            if (themeBank.isNotEmpty()) {
                activePrototypes = themeBank[0].prototypes
                orientation = themeBank[0].orientation
            }
        } catch (_: Exception) {
        }
    }

    private fun loadBuiltInThemeProfiles(): List<ThemeProfile> {
        val stream = javaClass.classLoader?.getResourceAsStream("duckchess_builtin_themes.bin.gz") ?: return emptyList()
        val list = ArrayList<ThemeProfile>(4)
        try {
            DataInputStream(BufferedInputStream(GZIPInputStream(stream))).use { dis ->
                val b0 = dis.readUnsignedByte().toChar()
                val b1 = dis.readUnsignedByte().toChar()
                val b2 = dis.readUnsignedByte().toChar()
                val b3 = dis.readUnsignedByte().toChar()
                if ("$b0$b1$b2$b3" != "DCBT") return emptyList()
                val version = dis.readUnsignedShort()
                if (version != 1) return emptyList()
                val themeCount = dis.readUnsignedShort()
                val vecLen = 2 * SIG_AREA
                for (t in 0 until themeCount) {
                    val ori = if (dis.readUnsignedByte() == 1) "black" else "white"
                    val classCount = dis.readUnsignedByte()
                    val protos = HashMap<Char, MutableList<FloatArray>>(classCount)
                    for (cIdx in 0 until classCount) {
                        val ch = dis.readUnsignedByte().toChar()
                        val vecCount = dis.readUnsignedByte()
                        val vecs = ArrayList<FloatArray>(vecCount)
                        for (vIdx in 0 until vecCount) {
                            val vec = FloatArray(vecLen)
                            for (i in 0 until vecLen) {
                                vec[i] = dis.readUnsignedShort() / 10000f
                            }
                            vecs.add(vec)
                        }
                        if (vecs.isNotEmpty()) {
                            protos[ch] = vecs
                        }
                    }
                    if (protos.isNotEmpty()) {
                        list.add(ThemeProfile(protos, ori, meanProtoVec(protos)))
                    }
                }
            }
        } catch (_: Exception) {
        }
        return list
    }

    private fun cosineSim(a: FloatArray, normA: Float, b: FloatArray, normB: Float): Float {
        val denom = normA * normB + 1e-8f
        return (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / denom
    }

    private fun medianOf(vals: List<Float>): Float {
        if (vals.isEmpty()) return 0f
        val sorted = vals.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) 0.5f * (sorted[mid - 1] + sorted[mid]) else sorted[mid]
    }

    companion object {
        const val BOARD_SIZE = 384
        const val SIG = 36
        const val SIG_AREA = SIG * SIG
        const val SHIFT_PAD = 3
        const val INNER_SIG = SIG - 2 * SHIFT_PAD // 30
        const val INNER_DIM = 2 * INNER_SIG * INNER_SIG // 1800
        const val MAX_THEME_BANK = 12

        private val GAUSS_KERNEL = floatArrayOf(0.0545f, 0.2442f, 0.4026f, 0.2442f, 0.0545f)

        fun computeSquareSignature(
            grayTile: FloatArray,
            side: Int,
            @Suppress("UNUSED_PARAMETER") unusedMask: BooleanArray?,
            @Suppress("UNUSED_PARAMETER") unusedBg: Float
        ): FloatArray {
            // Separable Gaussian blur (5x5, sigma ~1.5)
            val tmp = FloatArray(side * side)
            val blurred = FloatArray(side * side)
            for (y in 0 until side) {
                val rOff = y * side
                for (x in 0 until side) {
                    var acc = 0f
                    for (k in -2..2) {
                        val sx = (x + k).coerceIn(0, side - 1)
                        acc += grayTile[rOff + sx] * GAUSS_KERNEL[k + 2]
                    }
                    tmp[rOff + x] = acc
                }
            }
            for (y in 0 until side) {
                for (x in 0 until side) {
                    var acc = 0f
                    for (k in -2..2) {
                        val sy = (y + k).coerceIn(0, side - 1)
                        acc += tmp[sy * side + x] * GAUSS_KERNEL[k + 2]
                    }
                    blurred[y * side + x] = acc
                }
            }

            val signed = FloatArray(side * side)
            val edge = FloatArray(side * side)
            for (i in grayTile.indices) {
                val lc = grayTile[i] - blurred[i]
                signed[i] = (lc * 4f + 0.5f).coerceIn(0f, 1f)
                edge[i] = (abs(lc) * 4f).coerceIn(0f, 1f)
            }

            val out = FloatArray(2 * SIG_AREA)
            val ratio = side.toFloat() / SIG
            for (dy in 0 until SIG) {
                val sy = min(side - 1, (dy * ratio).toInt())
                for (dx in 0 until SIG) {
                    val sx = min(side - 1, (dx * ratio).toInt())
                    val sIdx = sy * side + sx
                    val dIdx = dy * SIG + dx
                    out[dIdx] = signed[sIdx]
                    out[SIG_AREA + dIdx] = edge[sIdx]
                }
            }
            return out
        }
    }
}
