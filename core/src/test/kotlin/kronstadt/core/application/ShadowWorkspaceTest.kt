package kronstadt.core.application

import kotlinx.coroutines.test.runTest
import kronstadt.core.domain.CodeSymbol
import kronstadt.core.domain.Diagnostic
import kronstadt.core.domain.Position
import kronstadt.core.domain.Severity
import kronstadt.core.domain.SourceLocation
import kronstadt.core.domain.SymbolCandidate
import kronstadt.core.domain.SymbolKind
import kronstadt.core.domain.SymbolLocation
import kronstadt.core.domain.SymbolPath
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

    private fun path(text: String, file: String? = null) = ParsedLookup(text, SymbolPath.parse(text).getOrThrow(), file)

    /** Runs [block] on a Shadow Workspace over [files], pinned at [pinned], in one session that must close everything it opened. */
    private fun shadow(
        files: FakeFileStore,
        intelligence: FakeCodeIntelligence,
        pinned: Map<String, ContentHash?> = emptyMap(),
        block: suspend ShadowWorkspace.() -> Unit,
    ) = runTest {
        val resolver = SymbolResolver(files, intelligence)
        val pins = pinned.mapKeys { root.resolve(it.key) }
        intelligence.session { session -> ShadowWorkspace(files, session, resolver, 15.seconds, pins).block() }
        intelligence.assertOneSessionClosedEverything()
    }

    /** Every base import may go, names still referred to count as used, and no Collateral Errors are looked for. */
    private val plain = ShadowWorkspace.Policy(eligible = { _, imports -> imports }, referredIsUsed = true)

    private suspend fun ShadowWorkspace.finished() = finish(plain)

    private suspend fun ShadowWorkspace.replace(file: String, symbol: String, code: String) {
        val found = assertIs<ShadowWorkspace.Located.Found>(locate(path(symbol, file)), symbol)
        replaceLines(found.file, found.span.firstLine..found.span.lastLine, code.lines())
    }

    @Test
    fun `a later Operation resolves against the text the earlier ones left`() {
        val renamed = source.replace("fun one(): Int = 1", "fun two(): Int = 2")
        val files = FakeFileStore(root, mapOf(a to source))
        val intelligence = FakeCodeIntelligence(
            symbolsByText = mapOf(source to sourceSymbols, renamed to listOf(function(renamed, "two", 2), function(renamed, "four", 4))),
        )

        shadow(files, intelligence) {
            replace(a, "one", "fun two(): Int = 2")

            val found = assertIs<ShadowWorkspace.Located.Found>(locate(path("two", a)))
            assertEquals(root.resolve(a), found.file)
            assertEquals("two", found.canonical)
            assertEquals(2..2, found.span.firstLine..found.span.lastLine)
            assertIs<OperationFailure.RemovedEarlier>(assertIs<ShadowWorkspace.Located.Failed>(locate(path("one", a))).failure)
            val missing = assertIs<OperationFailure.LookupFailed>(assertIs<ShadowWorkspace.Located.Failed>(locate(path("three", a))).failure)
            assertIs<LookupFailure.NotFound>(missing.failure)
        }
    }

    private val declaration = Regex("""^fun (\w+)\(([^)]*)\): Int""")

    /** The top-level functions `fun <name>(<parameters>): Int = …` in each of [texts], one per line. */
    private fun symbolsOf(vararg texts: String) = texts.associateWith { text ->
        text.lines().mapIndexedNotNull { line, code ->
            val (name, parameters) = declaration.find(code)?.destructured ?: return@mapIndexedNotNull null
            val types = parameters.split(", ").filter { it.isNotEmpty() }.joinToString(", ") { it.substringAfter(": ") }
            function(text, name, line, parameterTypes = types)
        }
    }

    /** The project index's entries for each function [name] declares in [file], whose text on disk is [text]. */
    private fun indexed(file: String, text: String, name: String) = symbolsOf(text).getValue(text)
        .filter { it.name == name }
        .map { SymbolLocation(name, SymbolKind.FUNCTION, root.resolve(file), it.range) }

    private val renamed = source.replace("fun one(): Int = 1", "fun two(): Int = 2")
    private val ones = source.replace("fun one(", "fun ones(")

    /** Runs [block] on a Shadow Workspace over [files], whose functions the index lists as [index], with every text in [texts] analysable. */
    private fun locating(files: Map<String, String>, index: List<SymbolLocation>, vararg texts: String, block: suspend ShadowWorkspace.() -> Unit) =
        shadow(FakeFileStore(root, files), FakeCodeIntelligence(symbolsByText = symbolsOf(*texts), index = index), block = block)

    @Test
    fun `a Symbol an earlier Operation removed or renamed is said to be, with close names, whether its path has a file or not`() =
        locating(mapOf(a to source), indexed(a, source, "one"), source, ones) {
            replace(a, "one", "fun ones(): Int = 1")

            val removed = ShadowWorkspace.Located.Failed(OperationFailure.RemovedEarlier("one", listOf(a), listOf(SymbolCandidate("ones", a))))
            assertEquals(removed, locate(path("one", a)))
            assertEquals(removed, locate(path("one")))
        }

    @Test
    fun `a Symbol without a file whose several disk matches earlier Operations all renamed away is said to be removed in each file`() =
        locating(mapOf(a to source, b to source), indexed(a, source, "one") + indexed(b, source, "one"), source, ones) {
            replace(a, "one", "fun ones(): Int = 1")
            replace(b, "one", "fun ones(): Int = 1")

            assertEquals(
                ShadowWorkspace.Located.Failed(
                    OperationFailure.RemovedEarlier("one", listOf(a, b), listOf(SymbolCandidate("ones", a), SymbolCandidate("ones", b))),
                ),
                locate(path("one")),
            )
        }

    @Test
    fun `a Symbol without a file whose overloads in one file earlier Operations all renamed away is said to be removed once, in that file`() {
        val overloads = "package a\n\nfun one(): Int = 1\n\nfun one(n: Int): Int = n\n"
        val oneRenamed = overloads.replace("fun one(): Int", "fun ones(): Int")
        val bothRenamed = oneRenamed.replace("fun one(n: Int)", "fun ones(n: Int)")
        locating(mapOf(a to overloads), indexed(a, overloads, "one"), overloads, oneRenamed, bothRenamed) {
            replace(a, "one()", "fun ones(): Int = 1")
            replace(a, "one(Int)", "fun ones(n: Int): Int = n")

            assertEquals(
                ShadowWorkspace.Located.Failed(
                    OperationFailure.RemovedEarlier("one", listOf(a), listOf(SymbolCandidate("ones()", a), SymbolCandidate("ones(Int)", a))),
                ),
                locate(path("one")),
            )
        }
    }

    @Test
    fun `a Symbol without a file that only an earlier Operation made needs its file, and is told where it is`() =
        locating(mapOf(a to source), emptyList(), source, renamed) {
            replace(a, "one", "fun two(): Int = 2")

            assertEquals(ShadowWorkspace.Located.Failed(OperationFailure.NeedsFile("two", listOf(SymbolCandidate("two", a)))), locate(path("two")))
        }

    @Test
    fun `a Symbol without a file that is on disk in an unedited file and was made earlier in another is ambiguous between both`() =
        locating(mapOf(a to source, b to renamed), indexed(b, renamed, "two"), source, renamed) {
            replace(a, "one", "fun two(): Int = 2")

            assertEquals(
                ShadowWorkspace.Located.Failed(
                    OperationFailure.LookupFailed(LookupFailure.Ambiguous("two", null, listOf(SymbolCandidate("two", b), SymbolCandidate("two", a)))),
                ),
                locate(path("two")),
            )
        }

    @Test
    fun `a Symbol without a file in a file an earlier Operation edited is found in that file's current text`() {
        val three = source.replace("fun one(): Int = 1", "fun one(): Int = 1\n\nfun three(): Int = 3")
        locating(mapOf(a to source), indexed(a, source, "four"), source, three) {
            replace(a, "one", "fun one(): Int = 1\n\nfun three(): Int = 3")

            val found = assertIs<ShadowWorkspace.Located.Found>(locate(path("four")))
            assertEquals(root.resolve(a), found.file)
            assertEquals(three, found.document.text)
            assertEquals("four", found.canonical)
            assertEquals(6..6, found.span.firstLine..found.span.lastLine)
        }
    }

    @Test
    fun `a Symbol without a file that earlier Operations renamed away on disk and made in another file needs that file`() =
        locating(mapOf(a to source, b to renamed), indexed(b, renamed, "two"), source, renamed) {
            replace(b, "two", "fun one(): Int = 1")
            replace(a, "one", "fun two(): Int = 2")

            assertEquals(ShadowWorkspace.Located.Failed(OperationFailure.NeedsFile("two", listOf(SymbolCandidate("two", a)))), locate(path("two")))
        }

    @Test
    fun `a Symbol without a file that is ambiguous on disk also lists the one an earlier Operation made`() {
        val c = "src/C.kt"
        locating(mapOf(a to source, b to renamed, c to renamed), indexed(b, renamed, "two") + indexed(c, renamed, "two"), source, renamed) {
            replace(a, "one", "fun two(): Int = 2")

            assertEquals(
                ShadowWorkspace.Located.Failed(
                    OperationFailure.LookupFailed(
                        LookupFailure.Ambiguous("two", null, listOf(SymbolCandidate("two", b), SymbolCandidate("two", c), SymbolCandidate("two", a))),
                    ),
                ),
                locate(path("two")),
            )
        }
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
