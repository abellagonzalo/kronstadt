package kronstadt.core.application

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kronstadt.core.domain.ImportDirective
import kronstadt.core.domain.Position
import kronstadt.core.domain.TextDocument
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The Edit States: every question asked at the base or the current text is answered with every edited file at that text
 * in the code intelligence, whatever text earlier calls left them at.
 */
class EditStatesTest {
    private val root = Path.of("/project")
    private val a = root.resolve("src/A.kt")
    private val b = root.resolve("src/B.kt")
    private val c = root.resolve("src/C.kt")

    private val aBase = "package a\n\nfun one() = 1\n"
    private val aCurrent = "package a\n\nfun one() = \"1\"\n"
    private val bBase = "package b\n\nfun two() = 2\n"
    private val bCurrent = "package b\n\nfun two() = \"2\"\n"
    private val caller = "package c\n\nfun use() = one() + two()\n"

    private val changed = listOf(
        ChangedFile(a, TextDocument(aBase), TextDocument(aCurrent), created = false),
        ChangedFile(b, TextDocument(bBase), TextDocument(bCurrent), created = false),
    )

    /** Runs [block] on the Edit States of [edited], in one session of [intelligence] that must close everything it opened. */
    private fun states(
        intelligence: FakeCodeIntelligence,
        edited: List<ChangedFile> = changed,
        block: suspend EditStates.() -> Unit,
    ) = runTest {
        intelligence.session { session -> EditStates(session) { edited }.block() }
        intelligence.assertOneSessionClosedEverything()
    }

    @Test
    fun `diagnostics at a state are pulled with every edited file at that state, whatever text the session left them at`() {
        val intelligence = FakeCodeIntelligence()

        states(intelligence) {
            // A at its current text, B at its base: neither state.
            session.documentSymbols(a, TextDocument(aCurrent))
            session.documentSymbols(b, TextDocument(bBase))

            atBase { diagnostics(listOf(c to TextDocument(caller))) }
            atCurrent { diagnostics(listOf(c to TextDocument(caller))) }
        }

        assertEquals(
            listOf(mapOf(a to aBase, b to bBase), mapOf(a to aCurrent, b to bCurrent)),
            intelligence.diagnosedWith.map { (_, open) -> open.filterKeys { it != c } },
        )
    }

    @Test
    fun `Usages and definitions at a state are asked with every other edited file at that state`() {
        val intelligence = FakeCodeIntelligence()
        val openWhenAsked = mutableListOf<Map<Path, String>>()

        states(intelligence) {
            session.documentSymbols(b, TextDocument(bCurrent))
            atBase { references(a, TextDocument(aBase), Position(2, 4)) }
            openWhenAsked += intelligence.openTexts()
            atCurrent { definition(a, TextDocument(aCurrent), Position(2, 4)) }
            openWhenAsked += intelligence.openTexts()
        }

        assertEquals(listOf(mapOf(a to aBase, b to bBase), mapOf(a to aCurrent, b to bCurrent)), openWhenAsked)
    }

    @Test
    fun `a created file is at its empty base, so other files' base diagnostics don't see its declarations`() {
        val created = root.resolve("src/New.kt")
        val intelligence = FakeCodeIntelligence()

        states(intelligence, changed + ChangedFile(created, TextDocument(""), TextDocument("package a\n\nfun three() = 3\n"), created = true)) {
            atCurrent { diagnostics(listOf(c to TextDocument(caller))) }
            atBase { diagnostics(listOf(c to TextDocument(caller))) }
        }

        assertEquals(listOf("package a\n\nfun three() = 3\n", ""), intelligence.diagnosedWith.map { (_, open) -> open[created] })
    }

    @Test
    fun `a question at the state the edited files are already at syncs none of them again`() {
        val intelligence = FakeCodeIntelligence()

        states(intelligence) {
            atCurrent { diagnostics(listOf(c to TextDocument(caller))) }
            val synced = intelligence.analysed.size
            atCurrent {
                diagnostics(listOf(c to TextDocument(caller)))
                definition(c, TextDocument(caller), Position(2, 12))
            }
            // Analysing a file at the text it's at already moves nothing either.
            session.documentSymbols(a, TextDocument(aCurrent))
            atCurrent { references(c, TextDocument(caller), Position(2, 12)) }

            assertEquals(synced + 1, intelligence.analysed.size)
        }
        assertEquals(listOf("open A.kt v1", "open B.kt v1", "open C.kt v1"), intelligence.events.filterNot { it.startsWith("close") })
    }

    @Test
    fun `a question with nothing to pull syncs no file`() {
        val intelligence = FakeCodeIntelligence()

        states(intelligence) {
            assertEquals(emptyList(), atBase { diagnostics(emptyList()) })
        }

        assertEquals(emptyList(), intelligence.analysed)
        assertEquals(emptyList(), intelligence.events)
    }

    @Test
    fun `an edited file's Unused Imports are asked at its text at the state, with every other edited file at that state too`() {
        val withImport = "package a\n\nimport x.Y\n\nfun one() = 1\n"
        val withImportNow = "package a\n\nimport x.Y\n\nfun one() = \"1\"\n"
        val edited = listOf(
            ChangedFile(a, TextDocument(withImport), TextDocument(withImportNow), created = false),
            ChangedFile(b, TextDocument(bBase), TextDocument(bCurrent), created = false),
        )
        // x.Y is unused in A exactly while B is at its current text.
        val intelligence = FakeCodeIntelligence(unusedInContext = { _, _, open -> if (open[b] == bCurrent) setOf("x.Y") else emptySet() })

        states(intelligence, edited) {
            val among = setOf(ImportDirective.parse("x.Y").getOrThrow())
            val now = atCurrent { unusedImports(a, among, 5.seconds) }
            val before = atBase { unusedImports(a, among, 5.seconds) }

            assertEquals(among to emptySet<ImportDirective>(), now.unused to before.unused)
        }
        // A is synced by being asked about, not beforehand.
        assertEquals(listOf(b, b), intelligence.analysed.map { it.first })
    }

    @Test
    fun `diagnostics are pulled concurrently, at most 4 at a time`() {
        val callers = (1..10).map { root.resolve("src/C$it.kt") }
        var inFlight = 0
        var peak = 0
        val intelligence = FakeCodeIntelligence(
            beforeDiagnostics = {
                peak = maxOf(peak, ++inFlight)
                delay(100.milliseconds)
                inFlight--
            },
        )

        states(intelligence) {
            assertEquals(10, atCurrent { diagnostics(callers.map { it to TextDocument(caller) }) }.size)
        }

        assertEquals(MAX_CONCURRENT_PULLS, peak)
    }

    @Test
    fun `a file whose question failed is synced again before the next question`() {
        val intelligence = FakeCodeIntelligence(failingDiagnostics = setOf(aCurrent))

        states(intelligence) {
            assertFails { atCurrent { diagnostics(listOf(a to TextDocument(aCurrent))) } }
            atCurrent { diagnostics(listOf(c to TextDocument(caller))) }
        }

        assertEquals(listOf(a, b, a), intelligence.analysed.map { it.first })
    }
}
