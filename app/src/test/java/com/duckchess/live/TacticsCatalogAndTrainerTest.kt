package com.duckchess.live

import android.content.SharedPreferences
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.tactics.TacticsCatalog
import com.duckchess.live.ui.TacticsLearnTabView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Desktop-parity unit test suite for `TacticsCatalog` (`duckchess_tactics_puzzles.json`)
 * and `TacticsLearnTabView` multi-ply puzzle trainer logic & solved persistence.
 */
class TacticsCatalogAndTrainerTest {

    @Test
    fun tacticsCatalogLoadsAllCategoriesTacticsAnd100GeneralPuzzles() {
        val categories = TacticsCatalog.categories
        val tacticPuzzles = TacticsCatalog.tacticPuzzles
        val generalPuzzles = TacticsCatalog.generalPuzzles

        assertEquals(
            "Expected all 9 tactic categories ('Tất cả chủ đề' + 8 tactical motifs)",
            9,
            categories.size
        )
        assertEquals("Tất cả chủ đề", categories.first())
        assertTrue(
            "Expected >= 40 tactic puzzles from duckchess_tactics_puzzles.json, got ${tacticPuzzles.size}",
            tacticPuzzles.size >= 40
        )
        assertEquals(
            "Expected 100 progressive general puzzles from duckchess_tactics_puzzles.json",
            100,
            generalPuzzles.size
        )

        // Every specific tactical motif category must return a non-empty subset
        val allCountSum = categories
            .filter { it != "Tất cả chủ đề" }
            .sumOf { cat ->
                val filtered = TacticsCatalog.puzzlesForCategory(cat)
                assertTrue("Expected non-empty puzzle list for motif '$cat'", filtered.isNotEmpty())
                assertTrue(filtered.all { it.category == cat })
                filtered.size
            }
        assertEquals(tacticPuzzles.size, allCountSum)
        assertEquals(tacticPuzzles.size, TacticsCatalog.puzzlesForCategory("Tất cả chủ đề").size)
    }

    @Test
    fun everyTacticAndGeneralPuzzleHasValidStartingFenAnd100PercentLegalSequentialUciSolution() {
        val allPuzzles = TacticsCatalog.tacticPuzzles + TacticsCatalog.generalPuzzles
        assertTrue("Expected at least 140 combined puzzles", allPuzzles.size >= 140)

        val seenIds = HashSet<String>()
        for (puzzle in allPuzzles) {
            assertTrue("Puzzle id must not be blank", puzzle.id.isNotBlank())
            assertTrue("Duplicate puzzle id '${puzzle.id}'", seenIds.add(puzzle.id))
            assertTrue(
                "Puzzle '${puzzle.id}' must have at least 1 solution ply",
                puzzle.solution.isNotEmpty()
            )
            assertTrue(
                "Puzzle '${puzzle.id}' orientation must be 'white' or 'black'",
                puzzle.orientation == "white" || puzzle.orientation == "black"
            )

            var pos = ChessPosition.fromFen(puzzle.fen)
            assertNotNull(
                "Invalid starting FEN for puzzle '${puzzle.id}': ${puzzle.fen}",
                pos
            )
            assertTrue(
                "Starting board position is illegal for puzzle '${puzzle.id}': ${puzzle.fen}",
                pos!!.isValid()
            )

            val expectedOrientation = if (pos.whiteToMove) "white" else "black"
            assertEquals(
                "Puzzle '${puzzle.id}' orientation should match side to move at start",
                expectedOrientation,
                puzzle.orientation
            )

            for ((stepIdx, uci) in puzzle.solution.withIndex()) {
                val parsedMove = pos!!.parseUciMove(uci)
                assertNotNull(
                    "Illegal UCI move '$uci' at step $stepIdx of puzzle '${puzzle.id}' (FEN=${pos.toFen()})",
                    parsedMove
                )
                val nextPos = pos.applyUci(uci)
                assertNotNull(
                    "applyUci('$uci') returned null at step $stepIdx of puzzle '${puzzle.id}'",
                    nextPos
                )
                assertTrue(
                    "Resulting position invalid after '$uci' at step $stepIdx of puzzle '${puzzle.id}'",
                    nextPos!!.isValid()
                )
                pos = nextPos
            }
        }
    }

    @Test
    fun explainTacticMoveProducesRichVietnameseExplanationsForForkPinAndMatePuzzles() {
        val forkPuzzle = TacticsCatalog.tacticPuzzles.firstOrNull {
            it.category == "Đòn đôi (Fork)"
        }
        assertNotNull("Fork puzzle must exist", forkPuzzle)
        val forkExplanation = TacticsCatalog.explainTacticMove(forkPuzzle!!, 0)
        assertTrue(
            "Fork explanation must start with 'Vì sao đi ': $forkExplanation",
            forkExplanation.startsWith("Vì sao đi ") && forkExplanation.contains(":")
        )
        assertTrue(
            "Fork explanation must describe double-attack / fork motif: $forkExplanation",
            forkExplanation.contains("tạo đòn đôi") || forkExplanation.contains("tấn công cùng lúc")
        )

        val pinPuzzle = TacticsCatalog.tacticPuzzles.firstOrNull {
            it.category == "Ghim quân (Pin)"
        }
        assertNotNull("Pin puzzle must exist", pinPuzzle)
        val pinExplanation = TacticsCatalog.explainTacticMove(pinPuzzle!!, 0)
        assertTrue(
            "Pin explanation must start with 'Vì sao đi ': $pinExplanation",
            pinExplanation.startsWith("Vì sao đi ") && pinExplanation.contains(":")
        )
        assertTrue(
            "Pin explanation must explain pinned-piece exploitation: $pinExplanation",
            pinExplanation.contains("ghim")
        )

        val mateInOnePuzzle = TacticsCatalog.tacticPuzzles.firstOrNull {
            it.category == "Chiếu hết kinh điển (Mate)" && it.solution.size == 1
        }
        assertNotNull("1-move mate puzzle must exist", mateInOnePuzzle)
        val mateExplanation = TacticsCatalog.explainTacticMove(mateInOnePuzzle!!, 0)
        assertTrue(
            "Mate explanation must start with 'Vì sao đi ' and include checkmate '#': $mateExplanation",
            mateExplanation.startsWith("Vì sao đi ") && mateExplanation.contains("#:")
        )
        assertTrue(
            "Mate explanation must describe immediate checkmate: $mateExplanation",
            mateExplanation.contains("chiếu hết ngay lập tức")
        )
    }

    @Test
    fun trainerMoveValidationFirstUnsolvedLookupAndSolvedPersistenceWorkCorrectly() {
        val puzzles = TacticsCatalog.tacticPuzzles.take(3)
        assertEquals(3, puzzles.size)

        val backingPrefs = InMemorySharedPreferences()
        val store = SettingsStore(backingPrefs)
        assertTrue(store.getSolvedPuzzleIds().isEmpty())
        assertEquals(0, TacticsLearnTabView.findFirstUnsolvedIndex(puzzles, store.getSolvedPuzzleIds()))

        // Mark first puzzle solved and verify persistence + jump-to-first-unsolved index
        store.markPuzzleSolved(puzzles[0].id)
        val reloadedStore = SettingsStore(backingPrefs)
        assertTrue(puzzles[0].id in reloadedStore.getSolvedPuzzleIds())
        assertEquals(1, TacticsLearnTabView.findFirstUnsolvedIndex(puzzles, reloadedStore.getSolvedPuzzleIds()))

        // Formatting puzzle selector row reflects solved checkmark prefix and difficulty tag
        val solvedRow = TacticsLearnTabView.formatPuzzleSelectorRow(puzzles[0], isSolved = true)
        val unsolvedRow = TacticsLearnTabView.formatPuzzleSelectorRow(puzzles[1], isSolved = false)
        assertTrue(solvedRow.startsWith("✓ [${puzzles[0].difficulty}] "))
        assertFalse(unsolvedRow.startsWith("✓ "))
        assertTrue(unsolvedRow.startsWith("[${puzzles[1].difficulty}] "))

        // Verify exact move validation vs wrong legal move rejection
        val sample = puzzles[0]
        val pos = ChessPosition.fromFen(sample.fen)!!
        val expectedMove = pos.parseUciMove(sample.solution[0])!!
        assertTrue(TacticsLearnTabView.evaluateTrainerMove(pos, sample, 0, expectedMove))

        val wrongLegalMove = pos.legalMoves().firstOrNull { it != expectedMove }
        assertNotNull(wrongLegalMove)
        assertFalse(TacticsLearnTabView.evaluateTrainerMove(pos, sample, 0, wrongLegalMove!!))
    }

    @Test
    fun simpleJsonReader_rejectsDeepNestingAbove16WhileLoadingAll146BuiltinPuzzles() {
        val allBuiltin = TacticsCatalog.tacticPuzzles + TacticsCatalog.generalPuzzles
        assertEquals("Expected all 146 builtin puzzles (46 tactic + 100 general) to load cleanly", 146, allBuiltin.size)

        // Exactly 16 levels of nesting must succeed
        val valid16Deep = "[".repeat(16) + "42" + "]".repeat(16)
        val parsed16 = TacticsCatalog.parseJsonValueForTest(valid16Deep)
        assertNotNull(parsed16)

        // 17 levels of array nesting (> MAX_JSON_DEPTH = 16) must throw IllegalArgumentException
        val invalid17Array = "[".repeat(17) + "42" + "]".repeat(17)
        var arrayDepthRejected = false
        try {
            TacticsCatalog.parseJsonValueForTest(invalid17Array)
        } catch (e: IllegalArgumentException) {
            arrayDepthRejected = e.message?.contains("MAX_JSON_DEPTH") == true
        }
        assertTrue("Expected 17-deep JSON array to throw IllegalArgumentException(MAX_JSON_DEPTH)", arrayDepthRejected)

        // 17 levels of object nesting (> MAX_JSON_DEPTH = 16) must throw IllegalArgumentException
        val invalid17Object = "{\"k\":".repeat(17) + "1" + "}".repeat(17)
        var objectDepthRejected = false
        try {
            TacticsCatalog.parseJsonValueForTest(invalid17Object)
        } catch (e: IllegalArgumentException) {
            objectDepthRejected = e.message?.contains("MAX_JSON_DEPTH") == true
        }
        assertTrue("Expected 17-deep JSON object to throw IllegalArgumentException(MAX_JSON_DEPTH)", objectDepthRejected)

        // parseBundleJson must safely catch deep-nesting bombs without StackOverflowError
        val maliciousDeepJson = "{\"tacticPuzzles\":" + "[".repeat(128) + "]".repeat(128) + "}"
        val safeFallback = TacticsCatalog.parseBundleJson(maliciousDeepJson)
        assertTrue(safeFallback.tacticPuzzles.isNotEmpty())
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?
        ): MutableSet<String>? = (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float =
            (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {}
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private val staged = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor =
                apply { staged[key] = value }
            override fun putStringSet(
                key: String,
                values: MutableSet<String>?
            ): SharedPreferences.Editor = apply { staged[key] = values?.toSet() }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor =
                apply { staged[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor =
                apply { staged[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor =
                apply { staged[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor =
                apply { staged[key] = value }
            override fun remove(key: String): SharedPreferences.Editor =
                apply { removals.add(key) }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for (k in removals) data.remove(k)
                for ((k, v) in staged) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
