package kronstadt.core.application

import kotlinx.coroutines.test.runTest
import kronstadt.core.domain.AnalysedFile
import kronstadt.core.domain.CodeSymbol
import kronstadt.core.domain.Diagnostic
import kronstadt.core.domain.Position
import kronstadt.core.domain.Severity
import kronstadt.core.domain.SourceLocation
import kronstadt.core.domain.SymbolKind
import kronstadt.core.domain.SymbolPath
import kronstadt.core.domain.SymbolSpan
import kronstadt.core.domain.TextRange
import kronstadt.core.domain.range
import kronstadt.core.port.ContentHash
import java.io.IOException
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** The Shadow Workspace as the Edit engine: several Operations over several files, one Validation, one Write-back. */
class ShadowWorkspaceTest {
    private val root = Path.of("/project")
    private val a = "src/A.kt"
    private val b = "src/B.kt"

    /** A function `fun <name>(<parameters>): Int = …` in [text], declared from [line] to the end of [lastLine]. */
    private fun function(text: String, name: String, line: Int, lastLine: Int = line, parameterTypes: String = "") = CodeSymbol(
        name,
        SymbolKind.FUNCTION,
        TextRange(Position(line, 0), Position(lastLine, text.lines()[lastLine].length)),
        range(line, 4, 4 + name.length),
        emptyList(),
        parameterTypes = parameterTypes,
        type = "($parameterTypes): Int",
    )

    private fun error(line: Int, message: String) = Diagnostic(range(line, 0, 1), Severity.ERROR, message, "ERR")

    private val source = """
        |package a
        |
        |fun one(): Int = 1
        |
        |fun four(): Int = 4
        |""".trimMargin()
    private val sourceSymbols = listOf(function(source, "one", 2), function(source, "four", 4))

    /** Runs [block] on a Shadow Workspace over [files], pinned at [pinned], in one session that must close everything it opened. */
    private fun shadow(
        files: FakeFileStore,
        intelligence: FakeCodeIntelligence,
        pinned: Map<String, ContentHash?> = emptyMap(),
        block: suspend ShadowWorkspace.() -> Unit,
    ) = runTest {
        val pins = pinned.mapKeys { root.resolve(it.key) }
        intelligence.session { session -> ShadowWorkspace(files, session, 15.seconds, pins).block() }
        intelligence.assertOneSessionClosedEverything()
    }

    /** Every base import may go, names still referred to count as used, and no Collateral Errors are looked for. */
    private val plain = ShadowWorkspace.Policy(eligible = { _, imports -> imports }, referredIsUsed = true)

    private suspend fun ShadowWorkspace.finished() = finish(plain)

    /** An Operation: replaces [symbol] in [file]'s current text with [code]. */
    private suspend fun ShadowWorkspace.replace(file: String, symbol: String, code: String) {
        val analysed = checkNotNull(analysed(root.resolve(file))) { file }
        val node = assertIs<AnalysedFile.Resolution.Found>(analysed.resolve(SymbolPath.parse(symbol).getOrThrow()), symbol).node
        val span = assertIs<SymbolSpan.Computation.Computed>(analysed.span(node), symbol).span
        replaceLines(analysed.file, span.firstLine..span.lastLine, code.lines())
    }
    @Test
    fun `Validation looks at every edited range of a file, shifted by later splices above them`() {
        val bottomEdited = source.replace("fun four(): Int = 4", "fun four(): Int = 44")
        val bothEdited = bottomEdited.replace("fun one(): Int = 1", "fun one(): Int =\n    1")
        val mismatch = "Type mismatch"
        val files = FakeFileStore(root, mapOf(a to source))
        val intelligence = FakeCodeIntelligence(
            symbolsByText = mapOf(
                source to sourceSymbols,
                bottomEdited to listOf(function(bottomEdited, "one", 2), function(bottomEdited, "four", 4)),
                bothEdited to listOf(function(bothEdited, "one", 2, lastLine = 3), function(bothEdited, "four", 5)),
            ),
            // Two more mismatches than before. Line 4 (the blank line `four` was pushed below) isn't edited;
            // lines 3 and 5 are, so those are the new ones.
            diagnosticsByText = mapOf(
                source to listOf(error(0, mismatch), error(1, mismatch)),
                bothEdited to listOf(error(0, mismatch), error(3, mismatch), error(4, mismatch), error(5, mismatch)),
            ),
        )

        shadow(files, intelligence) {
            replace(a, "four", "fun four(): Int = 44")
            replace(a, "one", "fun one(): Int =\n    1")

            val rejected = assertIs<ShadowWorkspace.Finished.Rejected>(finished()).failure
            assertEquals(listOf(4, 6), rejected.newErrors.map { it.line })
            assertEquals(listOf("one", "four"), rejected.newErrors.map { it.symbol })
        }
        assertEquals(emptyList(), files.written)
    }

    private val other = """
        |package b
        |
        |fun one(): Int = 1
        |""".trimMargin()
    private val otherEdited = other.replace("= 1", "= \"1\"")
    private val aEdited = source.replace("fun one(): Int = 1", "fun one(): Int = \"1\"")

    private fun twoFiles(diagnosticsByText: Map<String, List<Diagnostic>> = emptyMap()) = FakeCodeIntelligence(
        symbolsByText = mapOf(
            source to sourceSymbols,
            aEdited to listOf(function(aEdited, "one", 2), function(aEdited, "four", 4)),
            other to listOf(function(other, "one", 2)),
            otherEdited to listOf(function(otherEdited, "one", 2)),
        ),
        diagnosticsByText = diagnosticsByText,
    )

    private suspend fun ShadowWorkspace.editBoth() {
        replace(a, "one", "fun one(): Int = \"1\"")
        replace(b, "one", "fun one(): Int = \"1\"")
    }

    @Test
    fun `one Validation reports the errors introduced in every touched file`() {
        val files = FakeFileStore(root, mapOf(a to source, b to other))
        val intelligence = twoFiles(mapOf(aEdited to listOf(error(2, "Type mismatch")), otherEdited to listOf(error(2, "Type mismatch"))))

        shadow(files, intelligence) {
            editBoth()

            val rejected = assertIs<ShadowWorkspace.Finished.Rejected>(finished()).failure
            assertEquals(listOf(a to 3, b to 3), rejected.newErrors.map { it.file to it.line })
        }
    }

    @Test
    fun `a Validation that passes reports each touched file, in the order the Edit touched them`() {
        val files = FakeFileStore(root, mapOf(a to source, b to other))

        shadow(files, twoFiles()) {
            replace(b, "one", "fun one(): Int = \"1\"")
            replace(a, "one", "fun one(): Int = \"1\"")

            val passed = assertIs<ShadowWorkspace.Finished.Written>(finished())
            assertEquals(listOf(b, a), passed.files.map { it.file })
            assertEquals(listOf(EditedSymbol("one", 3, 3)), passed.files.first().symbols)
        }
    }

    @Test
    fun `a file with no error and no warning after the Edit has no diagnostics pulled at its base`() {
        val files = FakeFileStore(root, mapOf(a to source, b to other))
        val intelligence = twoFiles()

        shadow(files, intelligence) {
            editBoth()

            assertIs<ShadowWorkspace.Finished.Written>(finished())
        }
        val current = mapOf(root.resolve(a) to aEdited, root.resolve(b) to otherEdited)
        assertEquals(listOf(root.resolve(a) to current, root.resolve(b) to current), intelligence.diagnosedWith)
    }

    @Test
    fun `a file with an error now has its base diagnostics pulled with every edited file at its base, even one not pulled there`() {
        val files = FakeFileStore(root, mapOf(a to source, b to other))
        val intelligence = twoFiles(mapOf(aEdited to listOf(error(2, "Type mismatch"))))

        shadow(files, intelligence) {
            editBoth()

            val rejected = assertIs<ShadowWorkspace.Finished.Rejected>(finished()).failure
            assertEquals(listOf(a to 3), rejected.newErrors.map { it.file to it.line })
        }
        val current = mapOf(root.resolve(a) to aEdited, root.resolve(b) to otherEdited)
        val base = mapOf(root.resolve(a) to source, root.resolve(b) to other)
        assertEquals(listOf(root.resolve(a) to current, root.resolve(b) to current, root.resolve(a) to base), intelligence.diagnosedWith)
    }

    @Test
    fun `a created file has no diagnostics pulled at its base, even with an error now`() {
        val created = "src/C.kt"
        val text = "package c\n\nval x: Int = \"x\"\n"
        val files = FakeFileStore(root, mapOf(a to source))
        val intelligence = FakeCodeIntelligence(diagnosticsByText = mapOf(text to listOf(error(2, "Type mismatch"))))

        shadow(files, intelligence) {
            create(root.resolve(created), text.lines())

            val rejected = assertIs<ShadowWorkspace.Finished.Rejected>(finished()).failure
            assertEquals(listOf(created to 3), rejected.newErrors.map { it.file to it.line })
        }
        assertEquals(listOf(root.resolve(created) to mapOf(root.resolve(created) to text)), intelligence.diagnosedWith)
    }

    @Test
    fun `the current and the base pulls share one validation timeout`() {
        val files = FakeFileStore(root, mapOf(a to source, b to other))
        // Each pull alone fits in the 15 s; a's current pull and its base pull together don't.
        val intelligence = FakeCodeIntelligence(
            symbolsByText = mapOf(source to sourceSymbols, aEdited to listOf(function(aEdited, "one", 2), function(aEdited, "four", 4))),
            diagnosticsByText = mapOf(aEdited to listOf(error(2, "Type mismatch"))),
            diagnosticsDelay = 10.seconds,
        )

        shadow(files, intelligence) {
            replace(a, "one", "fun one(): Int = \"1\"")

            assertEquals(ShadowWorkspace.Finished.TimedOut, finished())
        }
        assertEquals(emptyList(), files.written)
    }

    @Test
    fun `Write-back writes every touched file, then tells the code intelligence each is saved`() {
        val files = FakeFileStore(root, mapOf(a to source, b to other))
        val intelligence = twoFiles()

        shadow(files, intelligence) {
            editBoth()

            assertIs<ShadowWorkspace.Finished.Written>(finished())
        }
        assertEquals(listOf(a to aEdited, b to otherEdited), files.written)
        assertEquals(listOf("save A.kt", "save B.kt"), intelligence.events.filter { it.startsWith("save") })
    }

    @Test
    fun `a file changed on disk, whichever of the two it is, means neither is written`() {
        for (changed in listOf(a, b)) {
            val files = FakeFileStore(root, mapOf(a to source, b to other))
            val intelligence = twoFiles()

            shadow(files, intelligence) {
                editBoth()
                files.writeOutside(changed, "// theirs\n")

                assertEquals(ShadowWorkspace.Finished.WriteBackFailed(WriteBackFailure.ChangedOnDisk(changed)), finished(), changed)
            }
            assertEquals(emptyList(), files.written, changed)
            assertEquals(emptyList(), intelligence.events.filter { it.startsWith("save") }, changed)
        }
    }

    @Test
    fun `a write that fails after another succeeded is a partial Write-back naming the file already written`() {
        val files = FakeFileStore(root, mapOf(a to source, b to other), failingWrites = setOf(b))
        val intelligence = twoFiles()

        shadow(files, intelligence) {
            editBoth()

            val partial = assertIs<WriteBackFailure.PartiallyWritten>(assertIs<ShadowWorkspace.Finished.WriteBackFailed>(finished()).failure)
            assertEquals(listOf(a), partial.written)
            assertEquals(b, partial.failed)
        }
        assertEquals(listOf(a to aEdited), files.written)
        assertEquals(listOf("save A.kt"), intelligence.events.filter { it.startsWith("save") })
    }

    @Test
    fun `a write that fails before any other succeeded fails the Write-back, with nothing written`() {
        val files = FakeFileStore(root, mapOf(a to source, b to other), failingWrites = setOf(a))
        val intelligence = twoFiles()

        shadow(files, intelligence) {
            editBoth()

            assertFailsWith<IOException> { finished() }
        }
        assertEquals(emptyList(), files.written)
        assertEquals(emptyList(), intelligence.events.filter { it.startsWith("save") })
    }

    private val importing = "package a\n\nimport b.thing\n\nfun use(): Int = thing()\n"
    private val notUsing = importing.replace("= thing()", "= 1")

    @Test
    fun `the cleanup removes the imports the change made unused before Validation, which sees the cleaned text`() {
        val files = FakeFileStore(root, mapOf(a to importing))
        val intelligence = FakeCodeIntelligence(
            symbolsByText = mapOf(importing to listOf(function(importing, "use", 4)), notUsing to listOf(function(notUsing, "use", 4))),
            // Validation of the text still importing b.thing would reject the change.
            diagnosticsByText = mapOf(notUsing to listOf(error(4, "Unused import"))),
            unusedByText = mapOf(notUsing to setOf("b.thing")),
        )

        shadow(files, intelligence) {
            replace(a, "use", "fun use(): Int = 1")

            val written = assertIs<ShadowWorkspace.Finished.Written>(finished(), "the cleaned text has no error")
            assertEquals(listOf("b.thing"), written.files.single().importsRemoved)
        }
        assertEquals(false, files.content(a)!!.contains("import b.thing"))
    }

    /** [source] with `one` renamed to `uno`: a changed header, whose Usage in [b] the collateral check looks at. */
    private val unoInA = source.replace("fun one()", "fun uno()")

    private fun renamingOne(diagnosticsByText: Map<String, List<Diagnostic>> = emptyMap(), failingDiagnostics: Set<String> = emptySet()) =
        FakeCodeIntelligence(
            symbolsByText = mapOf(
                source to sourceSymbols,
                unoInA to listOf(function(unoInA, "uno", 2), function(unoInA, "four", 4)),
                other to listOf(function(other, "one", 2)),
            ),
            diagnosticsByText = diagnosticsByText,
            failingDiagnostics = failingDiagnostics,
            references = mapOf((root.resolve(a) to Position(2, 4)) to listOf(SourceLocation(root.resolve(b), range(2, 4, 7)))),
        )

    private val lookingForCollateral = ShadowWorkspace.Policy(eligible = { _, imports -> imports }, referredIsUsed = true, collateralTimeout = 5.seconds)

    @Test
    fun `Collateral Errors are looked for only when the policy asks, and the change is written either way`() {
        for ((policy, collateral) in listOf(plain to null, lookingForCollateral to CollateralErrors())) {
            val files = FakeFileStore(root, mapOf(a to source, b to other))
            val intelligence = renamingOne()

            shadow(files, intelligence) {
                replace(a, "one", "fun uno(): Int = 1")

                assertEquals(collateral, assertIs<ShadowWorkspace.Finished.Written>(finish(policy)).collateral)
            }
            assertEquals(collateral != null, intelligence.referenced.isNotEmpty(), "$collateral")
            assertEquals(listOf(a to unoInA), files.written)
        }
    }

    @Test
    fun `a change Validation rejects looks for no Collateral Errors and writes nothing`() {
        val files = FakeFileStore(root, mapOf(a to source, b to other))
        val intelligence = renamingOne(diagnosticsByText = mapOf(unoInA to listOf(error(2, "Type mismatch"))))

        shadow(files, intelligence) {
            replace(a, "one", "fun uno(): Int = 1")

            assertIs<ShadowWorkspace.Finished.Rejected>(finish(lookingForCollateral))
        }
        assertEquals(emptyList(), intelligence.referenced)
        assertEquals(emptyList(), files.written)
    }

    @Test
    fun `a collateral check that fails still writes the change, and says why it didn't finish`() {
        val files = FakeFileStore(root, mapOf(a to source, b to other))

        shadow(files, renamingOne(failingDiagnostics = setOf(other))) {
            replace(a, "one", "fun uno(): Int = 1")

            val written = assertIs<ShadowWorkspace.Finished.Written>(finish(lookingForCollateral))
            assertEquals(CollateralErrors.Unfinished.Failed("diagnostics failed"), written.collateral?.unfinished)
        }
        assertEquals(listOf(a to unoInA), files.written)
    }

    @Test
    fun `a pinned file changed on disk fails the change, whether it was read or not, and nothing is written`() {
        for (changed in listOf(a, b)) {
            val files = FakeFileStore(root, mapOf(a to source, b to other))
            files.writeOutside(changed, "// theirs\n")

            shadow(files, twoFiles(), pinned = mapOf(a to ContentHash(source), b to ContentHash(other))) {
                current(root.resolve(a))
                assertEquals(if (changed == a) a else null, changedOnDisk, "read $changed")

                assertEquals(ShadowWorkspace.Finished.ChangedOnDisk(changed), finished(), changed)
            }
            assertEquals(emptyList(), files.written, changed)
        }
    }

    @Test
    fun `a file pinned as absent that now exists fails the change, and nothing is written`() {
        val c = "src/C.kt"
        val files = FakeFileStore(root, mapOf(a to source))
        files.writeOutside(c, "package c\n")

        shadow(files, twoFiles(), pinned = mapOf(c to null)) {
            replace(a, "one", "fun one(): Int = \"1\"")

            assertEquals(ShadowWorkspace.Finished.ChangedOnDisk(c), finished())
        }
        assertEquals(emptyList(), files.written)
    }

    @Test
    fun `a pinned file that changes on disk after the replay read it is caught by Write-back, and nothing is written`() {
        val files = FakeFileStore(root, mapOf(a to source))

        shadow(files, twoFiles(), pinned = mapOf(a to ContentHash(source))) {
            replace(a, "one", "fun one(): Int = \"1\"")
            files.writeOutside(a, "// theirs\n")

            assertEquals(ShadowWorkspace.Finished.WriteBackFailed(WriteBackFailure.ChangedOnDisk(a)), finished())
        }
        assertEquals(emptyList(), files.written)
    }

    @Test
    fun `pinned files unchanged on disk, read or not, let the change be written`() {
        val files = FakeFileStore(root, mapOf(a to source, b to other))

        shadow(files, twoFiles(), pinned = mapOf(a to ContentHash(source), b to ContentHash(other), "src/C.kt" to null)) {
            replace(a, "one", "fun one(): Int = \"1\"")

            assertIs<ShadowWorkspace.Finished.Written>(finished())
        }
        assertEquals(listOf(a to aEdited), files.written)
    }
}
