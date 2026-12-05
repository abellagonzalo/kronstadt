package kronstadt.core.application

import kotlinx.coroutines.test.runTest
import kronstadt.core.domain.CodeSymbol
import kronstadt.core.domain.Delete
import kronstadt.core.domain.EditIn
import kronstadt.core.domain.InsertAfter
import kronstadt.core.domain.Operation
import kronstadt.core.domain.Position
import kronstadt.core.domain.Replace
import kronstadt.core.domain.SymbolKind
import kronstadt.core.domain.TextRange
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** The imports an Operation lists: added to its file if missing, sorted in, and validated with the rest of the Edit. */
class EditImportsTest {
    private val root = Path.of("/project")
    private val path = "src/A.kt"

    private fun function(name: String, line: Int, end: Int = 20) = CodeSymbol(
        name,
        SymbolKind.FUNCTION,
        TextRange(Position(line, 0), Position(line, end)),
        TextRange(Position(line, 4), Position(line, 4 + name.length)),
        emptyList(),
        parameterTypes = "", type = "()",
    )

    /**
     * Runs [operations] on a file holding [source]; the fake reports the Symbols [symbolsByText] give for each exact
     * text, and finds the Unused Imports [unusedByText] gives for each exact text, and undecided those [undecidedByText] gives.
     */
    private suspend fun run(
        source: String,
        symbolsByText: Map<String, List<CodeSymbol>>,
        vararg operations: Operation,
        unusedByText: Map<String, Set<String>> = emptyMap(),
        undecidedByText: Map<String, Set<String>> = emptyMap(),
    ): Pair<EditResult, FakeFileStore> {
        val files = FakeFileStore(root, mapOf(path to source))
        val intelligence = FakeCodeIntelligence(symbolsByText = symbolsByText, unusedByText = unusedByText, undecidedByText = undecidedByText)
        val result = Edit(files, intelligence, WriteCalls())(operations.toList())
        intelligence.assertOneSessionClosedEverything()
        return result to files
    }

    @Test
    fun `a file without imports gets a new import block after the package line`() = runTest {
        val source = "package a\n\nfun greet(): Int = 1\n"
        val expected = "package a\n\nimport kotlin.time.Instant\n\nfun greet(): Int = 1\n\nfun later(): Instant = TODO()\n"
        val texts = mapOf(source to listOf(function("greet", 2)), expected to listOf(function("greet", 4), function("later", 6)))

        val (result, files) = run(
            source,
            texts,
            InsertAfter(path, "greet", "fun later(): Instant = TODO()", imports = listOf("kotlin.time.Instant")),
        )

        assertEquals(expected, files.content(path))
        assertEquals(EditResult.Written(listOf(EditedFile(path, listOf(EditedSymbol("later", 7, 7)), emptyList(), 0, emptyList(), 0))), result)
    }

    @Test
    fun `an import the file already has is left as it is`() = runTest {
        val source = "package a\n\nimport kotlin.time.Instant\n\nfun greet(): Int = 1\n"
        val expected = "package a\n\nimport kotlin.time.Instant\n\nfun greet(): Instant = TODO()\n"
        val texts = mapOf(source to listOf(function("greet", 4)), expected to listOf(function("greet", 4)))

        val (result, files) = run(
            source,
            texts,
            Replace(path, "greet", "fun greet(): Instant = TODO()", imports = listOf("import kotlin.time.Instant")),
        )

        assertEquals(expected, files.content(path))
        assertEquals(EditResult.Written(listOf(EditedFile(path, listOf(EditedSymbol("greet", 5, 5)), emptyList(), 0, emptyList(), 0))), result)
    }

    @Test
    fun `several Operations adding to the same file each add what is still missing, sorted in`() = runTest {
        val source = "package a\n\nimport c.Charlie\n\nfun greet(): Int = 1\n"
        val afterFirst = "package a\n\nimport b.Bravo\nimport c.Charlie\nimport d.Delta\n\nfun greet(): Int = 1\n\nfun later() = Bravo(Delta)\n"
        val expected = "package a\n\nimport a.Alpha\nimport b.Bravo\nimport c.Charlie\nimport d.Delta\n\nfun greet(): Int = Alpha.one\n\nfun later() = Bravo(Delta)\n"
        val texts = mapOf(
            source to listOf(function("greet", 4)),
            afterFirst to listOf(function("greet", 6), function("later", 8)),
            expected to listOf(function("greet", 7), function("later", 9)),
        )

        val (result, files) = run(
            source,
            texts,
            InsertAfter(path, "greet", "fun later() = Bravo(Delta)", imports = listOf("d.Delta", "b.Bravo", "c.Charlie")),
            EditIn(path, "greet", old = "= 1", new = "= Alpha.one", imports = listOf("a.Alpha", "b.Bravo")),
        )

        assertEquals(expected, files.content(path))
        assertEquals(
            EditResult.Written(listOf(EditedFile(path, listOf(EditedSymbol("greet", 8, 8), EditedSymbol("later", 10, 10)), emptyList(), 0, emptyList(), 0))),
            result,
        )
    }

    @Test
    fun `a malformed import rejects the Edit before anything is applied`() = runTest {
        val source = "package a\n\nfun greet(): Int = 1\n"

        val (result, files) = run(
            source,
            mapOf(source to listOf(function("greet", 2))),
            Delete(path, "greet", imports = listOf("b.Bravo")),
            EditIn(path, null, old = "package a", new = "package b", imports = listOf("b.Bravo", "c Charlie")),
        )

        assertEquals(EditResult.OperationFailed(1, OperationFailure.InvalidImport("c Charlie")), result)
        assertEquals(source, files.content(path))
    }

    @Test
    fun `a delete that removes an import's last use removes the import too, and reports it`() = runTest {
        val source = "package a\n\nimport b.Bravo\nimport c.Charlie\n\nfun greet(): Int = Charlie.one\n\nfun make() = Bravo()\n"
        val expected = "package a\n\nimport c.Charlie\n\nfun greet(): Int = Charlie.one\n"
        val texts = mapOf(source to listOf(function("greet", 5), function("make", 7)), expected to listOf(function("greet", 4)))

        val afterDelete = "package a\n\nimport b.Bravo\nimport c.Charlie\n\nfun greet(): Int = Charlie.one\n"
        val (result, files) = run(source, texts, Delete(path, "make"), unusedByText = mapOf(afterDelete to setOf("b.Bravo")))

        assertEquals(expected, files.content(path))
        assertEquals(EditResult.Written(listOf(EditedFile(path, emptyList(), emptyList(), 0, emptyList(), 0, importsRemoved = listOf("b.Bravo")))), result)
    }

    @Test
    fun `moving a function to another file takes its import along, and an import an Operation lists stays even if unused`() = runTest {
        val other = "src/B.kt"
        val source = "package a\n\nimport b.B\nimport c.C\n\nfun greet(): Int = 1\n\nfun make() = B(C)\n"
        val target = "package a\n\nfun hello(): Int = 2\n"
        val sourceAfter = "package a\n\nimport c.C\n\nfun greet(): Int = 1\n"
        val targetAfter = "package a\n\nimport b.B\n\nfun hello(): Int = 2\n\nfun make() = B(1)\n"
        val files = FakeFileStore(root, mapOf(path to source, other to target))
        val intelligence = FakeCodeIntelligence(
            symbolsByText = mapOf(
                source to listOf(function("greet", 5), function("make", 7)),
                target to listOf(function("hello", 2)),
                sourceAfter to listOf(function("greet", 4)),
                targetAfter to listOf(function("hello", 4), function("make", 6)),
            ),
            unusedByText = mapOf("package a\n\nimport b.B\nimport c.C\n\nfun greet(): Int = 1\n" to setOf("b.B", "c.C")),
        )

        val result = Edit(files, intelligence, WriteCalls())(
            listOf(
                Delete(path, "make", imports = listOf("c.C")),
                InsertAfter(other, "hello", "fun make() = B(1)", imports = listOf("b.B")),
            ),
        )

        intelligence.assertOneSessionClosedEverything()
        // The listed import is never asked about.
        assertEquals(setOf("b.B"), intelligence.unusedAsked.first { it.first == root.resolve(path) }.second)
        assertEquals(
            EditResult.Written(
                listOf(
                    EditedFile(path, emptyList(), emptyList(), 0, emptyList(), 0, importsRemoved = listOf("b.B")),
                    EditedFile(other, listOf(EditedSymbol("make", 7, 7)), emptyList(), 0, emptyList(), 0),
                ),
            ),
            result,
        )
        assertEquals(sourceAfter, files.content(path))
        assertEquals(targetAfter, files.content(other))
    }

    @Test
    fun `an import another edited file made unused is judged against that file's current text, and its base against its base`() = runTest {
        val other = "src/B.kt"
        val source = "package a\n\nimport x.plus\n\nfun show() = Thing() + 1\n"
        val target = "package a\n\nclass Thing {\n    fun size() = 0\n}\n"
        val targetAfter = "package a\n\nclass Thing {\n    fun size() = 0\n\n    operator fun plus(n: Int) = 2\n}\n"
        fun thing(last: Int, vararg members: CodeSymbol) = CodeSymbol(
            "Thing", SymbolKind.CLASS, TextRange(Position(2, 0), Position(last, 1)), TextRange(Position(2, 6), Position(2, 11)), members.toList(),
        )
        fun member(name: String, line: Int, nameAt: Int = 8, end: Int = 18) = CodeSymbol(
            name, SymbolKind.FUNCTION, TextRange(Position(line, 4), Position(line, end)), TextRange(Position(line, nameAt), Position(line, nameAt + name.length)),
            emptyList(), parameterTypes = "", type = "()",
        )
        val files = FakeFileStore(root, mapOf(path to source, other to target))
        val intelligence = FakeCodeIntelligence(
            symbolsByText = mapOf(
                source to listOf(function("show", 4, end = 24)),
                target to listOf(thing(4, member("size", 3))),
                targetAfter to listOf(thing(6, member("size", 3), member("plus", 5, nameAt = 17, end = 33))),
            ),
            // B.kt's operator Thing.plus, new in its current text, shadows the imported extension A.kt uses through `+`, so
            // A.kt doesn't refer to its name: x.plus is unused in A.kt exactly when B.kt is open at that text, whatever A.kt's own text.
            unusedInContext = { file, _, open ->
                if (file != root.resolve(path)) null
                else if ("fun plus(" in open.getValue(root.resolve(other))) setOf("x.plus")
                else emptySet()
            },
        )

        val result = Edit(files, intelligence, WriteCalls())(
            listOf(
                InsertAfter(path, "show", "fun other() = 1"),
                InsertAfter(other, "Thing/size", "operator fun plus(n: Int) = 2"),
            ),
        )

        intelligence.assertOneSessionClosedEverything()
        assertEquals(listOf("x.plus"), assertIs<EditResult.Written>(result, "$result").files.first { it.file == path }.importsRemoved)
        assertEquals("package a\n\nfun show() = Thing() + 1\n\nfun other() = 1\n", files.content(path))
        assertEquals(targetAfter, files.content(other))
    }

    @Test
    fun `a replace removes an import it made unused, keeps one that was already unused, and reorders nothing`() = runTest {
        val source = "package a\n\nimport d.D\nimport b.B\nimport c.Old\n\nfun greet() = D + B\n"
        val replaced = "package a\n\nimport d.D\nimport b.B\nimport c.Old\n\nfun greet() = D\n"
        val expected = "package a\n\nimport d.D\nimport c.Old\n\nfun greet() = D\n"
        val texts = mapOf(source to listOf(function("greet", 6)), expected to listOf(function("greet", 5)))
        // c.Old is unused both before and after.
        val unused = mapOf(source to setOf("c.Old"), replaced to setOf("b.B", "c.Old"))

        val (result, files) = run(source, texts, Replace(path, "greet", "fun greet() = D"), unusedByText = unused)

        assertEquals(EditResult.Written(listOf(EditedFile(path, listOf(EditedSymbol("greet", 6, 6)), emptyList(), 0, emptyList(), 0, importsRemoved = listOf("b.B")))), result)
        assertEquals(expected, files.content(path))
    }

    @Test
    fun `an Edit whose file still refers to every import's name asks nothing about Unused Imports (#224)`() = runTest {
        val source = "package a\n\nimport b.Bravo\nimport c.Charlie as Chuck\n\nfun greet() = Bravo(Chuck)\n"
        val expected = "package a\n\nimport b.Bravo\nimport c.Charlie as Chuck\n\nfun greet() = Bravo(Chuck, 2)\n"
        val files = FakeFileStore(root, mapOf(path to source))
        val intelligence = FakeCodeIntelligence(
            symbolsByText = mapOf(source to listOf(function("greet", 5, end = 26)), expected to listOf(function("greet", 5, end = 29))),
            unusedByText = mapOf(expected to setOf("b.Bravo")),
        )

        val result = Edit(files, intelligence, WriteCalls())(listOf(EditIn(path, "greet", "Chuck)", "Chuck, 2)")))

        intelligence.assertOneSessionClosedEverything()
        assertEquals(EditResult.Written(listOf(EditedFile(path, listOf(EditedSymbol("greet", 6, 6)), emptyList(), 0, emptyList(), 0))), result)
        assertEquals(expected, files.content(path))
        assertEquals(emptyList(), intelligence.unusedAsked)
    }

    @Test
    fun `an imported extension the file still calls after a dot is kept without a question (#224)`() = runTest {
        val source = "package a\n\nimport kotlin.io.path.outputStream\n\nfun greet(p: Path) = p.outputStream()\n\nfun make() = 1\n"
        val afterDelete = "package a\n\nimport kotlin.io.path.outputStream\n\nfun greet(p: Path) = p.outputStream()\n"
        val files = FakeFileStore(root, mapOf(path to source))
        val intelligence = FakeCodeIntelligence(
            symbolsByText = mapOf(source to listOf(function("greet", 4), function("make", 6)), afterDelete to listOf(function("greet", 4))),
            unusedByText = mapOf(afterDelete to setOf("kotlin.io.path.outputStream")),
        )

        val result = Edit(files, intelligence, WriteCalls())(listOf(Delete(path, "make")))

        intelligence.assertOneSessionClosedEverything()
        assertEquals(EditResult.Written(listOf(EditedFile(path, emptyList(), emptyList(), 0, emptyList(), 0))), result)
        assertEquals(afterDelete, files.content(path))
        assertEquals(emptyList(), intelligence.unusedAsked)
    }

    @Test
    fun `an import whose name occurs only in a comment, a string or another import line is still asked about (#224)`() = runTest {
        val source = "package a\n\nimport b.Bravo\nimport b.Bravo.Inner\n\n// Bravo\nfun greet() = \"Bravo \${Inner}\"\n\nfun make() = Bravo()\n"
        val afterDelete = "package a\n\nimport b.Bravo\nimport b.Bravo.Inner\n\n// Bravo\nfun greet() = \"Bravo \${Inner}\"\n"
        val files = FakeFileStore(root, mapOf(path to source))
        val intelligence = FakeCodeIntelligence(
            symbolsByText = mapOf(source to listOf(function("greet", 6), function("make", 8)), afterDelete to listOf(function("greet", 6))),
        )

        Edit(files, intelligence, WriteCalls())(listOf(Delete(path, "make")))

        intelligence.assertOneSessionClosedEverything()
        assertEquals(listOf(root.resolve(path) to setOf("b.Bravo", "b.Bravo.Inner")), intelligence.unusedAsked)
    }

    @Test
    fun `an import used only through an operator is still asked about, and kept when it is used (#224)`() = runTest {
        val source = "package a\n\nimport b.getValue\n\nval greeting by lazy { 1 }\n\nfun make() = 1\n"
        val afterDelete = "package a\n\nimport b.getValue\n\nval greeting by lazy { 1 }\n"
        val files = FakeFileStore(root, mapOf(path to source))
        val intelligence = FakeCodeIntelligence(
            symbolsByText = mapOf(source to listOf(function("greeting", 4), function("make", 6)), afterDelete to listOf(function("greeting", 4))),
        )

        val result = Edit(files, intelligence, WriteCalls())(listOf(Delete(path, "make")))

        intelligence.assertOneSessionClosedEverything()
        assertEquals(listOf(root.resolve(path) to setOf("b.getValue")), intelligence.unusedAsked)
        assertEquals(EditResult.Written(listOf(EditedFile(path, emptyList(), emptyList(), 0, emptyList(), 0))), result)
        assertEquals(afterDelete, files.content(path))
    }

    @Test
    fun `without an Unused Imports answer, every import stays`() = runTest {
        val source = "package a\n\nimport b.Bravo\n\nfun greet(): Int = 1\n\nfun make() = Bravo()\n"
        val expected = "package a\n\nimport b.Bravo\n\nfun greet(): Int = 1\n"
        val texts = mapOf(source to listOf(function("greet", 4), function("make", 6)), expected to listOf(function("greet", 4)))

        val (result, files) = run(source, texts, Delete(path, "make"))

        assertEquals(EditResult.Written(listOf(EditedFile(path, emptyList(), emptyList(), 0, emptyList(), 0))), result)
        assertEquals(expected, files.content(path))
    }

    // Which imports go is core's policy; which are Unused Imports is the code intelligence's answer (ADR 0004).
    private val pairSource = "package a\n\nimport c.C1\nimport c.C2\n\nfun greet() = C1\n\nfun make() = C2\n"
    private val pairAfterDelete = "package a\n\nimport c.C1\nimport c.C2\n\nfun greet() = C1\n"
    private val pairExpected = "package a\n\nimport c.C1\n\nfun greet() = C1\n"
    private val pairTexts = mapOf(
        pairSource to listOf(function("greet", 5), function("make", 7)),
        pairAfterDelete to listOf(function("greet", 5)),
        pairExpected to listOf(function("greet", 4)),
    )

    @Test
    fun `only the import the Edit made unused goes, and one still used stays`() = runTest {
        val (result, files) = run(pairSource, pairTexts, Delete(path, "make"), unusedByText = mapOf(pairAfterDelete to setOf("c.C2")))

        assertEquals(EditResult.Written(listOf(EditedFile(path, emptyList(), emptyList(), 0, emptyList(), 0, importsRemoved = listOf("c.C2")))), result)
        assertEquals(pairExpected, files.content(path))
    }

    @Test
    fun `an import that was already unused before the Edit stays`() = runTest {
        val source = "package a\n\nimport c.C1\nimport c.C2\n\nfun greet() = C1\n\nfun make() = 1\n"
        val texts = mapOf(source to listOf(function("greet", 5), function("make", 7)), pairAfterDelete to listOf(function("greet", 5)))
        val unused = mapOf(source to setOf("c.C2"), pairAfterDelete to setOf("c.C2"))

        val (result, files) = run(source, texts, Delete(path, "make"), unusedByText = unused)

        assertEquals(EditResult.Written(listOf(EditedFile(path, emptyList(), emptyList(), 0, emptyList(), 0))), result)
        assertEquals(pairAfterDelete, files.content(path))
    }

    @Test
    fun `an import the code intelligence can't show was used before the Edit stays, as in a file that didn't compile (#193)`() = runTest {
        // greet doesn't compile before the Edit, and nothing refers to c.C2 or c.C3 before or after it.
        val source = "package a\n\nimport c.C1\nimport c.C2\nimport c.C3\n\nfun greet() = f(C1)\n"
        val fixed = "package a\n\nimport c.C1\nimport c.C2\nimport c.C3\n\nfun greet() = C1\n"
        val texts = mapOf(source to listOf(function("greet", 6)), fixed to listOf(function("greet", 6)))

        val (result, files) = run(
            source,
            texts,
            EditIn(path, "greet", "f(C1)", "C1"),
            unusedByText = mapOf(fixed to setOf("c.C2", "c.C3")),
            undecidedByText = mapOf(source to setOf("c.C2", "c.C3")),
        )

        // Kept without an answer, so listed (#209).
        assertEquals(
            EditResult.Written(listOf(EditedFile(path, listOf(EditedSymbol("greet", 7, 7)), emptyList(), 0, emptyList(), 0, importsUnchecked = listOf("c.C2", "c.C3")))),
            result,
        )
        assertEquals(fixed, files.content(path))
    }

    @Test
    fun `of the suspects, only those the code intelligence shows were used before the Edit go`() = runTest {
        val source = "package a\n\nimport c.C1\nimport c.C2\nimport c.C3\n\nfun greet() = C1\n\nfun make() = C2 + C3\n"
        val afterDelete = "package a\n\nimport c.C1\nimport c.C2\nimport c.C3\n\nfun greet() = C1\n"
        val expected = "package a\n\nimport c.C1\nimport c.C3\n\nfun greet() = C1\n"
        val texts = mapOf(
            source to listOf(function("greet", 6), function("make", 8)),
            afterDelete to listOf(function("greet", 6)),
            expected to listOf(function("greet", 5)),
        )

        // c.C2 is used before the Edit; c.C3 may be.
        val (result, files) = run(
            source,
            texts,
            Delete(path, "make"),
            unusedByText = mapOf(afterDelete to setOf("c.C2", "c.C3")),
            undecidedByText = mapOf(source to setOf("c.C3")),
        )

        assertEquals(
            EditResult.Written(listOf(EditedFile(path, emptyList(), emptyList(), 0, emptyList(), 0, importsRemoved = listOf("c.C2"), importsUnchecked = listOf("c.C3")))),
            result,
        )
        assertEquals(expected, files.content(path))
    }

    @Test
    fun `an import the code intelligence couldn't decide after the Edit stays, and is listed as unchecked (#209)`() = runTest {
        // c.C2 is used before the Edit; after it, there is no answer about it.
        val (result, files) = run(pairSource, pairTexts, Delete(path, "make"), undecidedByText = mapOf(pairAfterDelete to setOf("c.C2")))

        assertEquals(EditResult.Written(listOf(EditedFile(path, emptyList(), emptyList(), 0, emptyList(), 0, importsUnchecked = listOf("c.C2")))), result)
        assertEquals(pairAfterDelete, files.content(path))
    }

    @Test
    fun `an import undecided after the Edit that was already unused before it is neither removed nor listed`() = runTest {
        val source = "package a\n\nimport c.C1\nimport c.C2\n\nfun greet() = C1\n\nfun make() = 1\n"
        val texts = mapOf(source to listOf(function("greet", 5), function("make", 7)), pairAfterDelete to listOf(function("greet", 5)))

        val (result, files) = run(
            source,
            texts,
            Delete(path, "make"),
            unusedByText = mapOf(source to setOf("c.C2")),
            undecidedByText = mapOf(pairAfterDelete to setOf("c.C2")),
        )

        assertEquals(EditResult.Written(listOf(EditedFile(path, emptyList(), emptyList(), 0, emptyList(), 0))), result)
        assertEquals(pairAfterDelete, files.content(path))
    }

    @Test
    fun `each edited file's questions get the whole budget, whatever the other files' took (#209)`() = runTest {
        val other = "src/B.kt"
        val files = FakeFileStore(root, mapOf(path to pairSource, other to pairSource))
        val intelligence = FakeCodeIntelligence(symbolsByText = pairTexts, unusedByText = mapOf(pairAfterDelete to setOf("c.C2")))

        val result = Edit(files, intelligence, WriteCalls(), validationTimeout = 7.seconds)(listOf(Delete(path, "make"), Delete(other, "make")))

        intelligence.assertOneSessionClosedEverything()
        assertEquals(listOf(listOf("c.C2"), listOf("c.C2")), assertIs<EditResult.Written>(result, "$result").files.map { it.importsRemoved })
        // Each file's question about its text after the Edit, then about its text before it.
        assertEquals(List(4) { 7.seconds }, intelligence.unusedBudgets)
    }

    @Test
    fun `an import an Operation lists stays, even if the Edit made it unused`() = runTest {
        val (result, files) = run(
            pairSource,
            pairTexts,
            Delete(path, "make", imports = listOf("c.C2")),
            unusedByText = mapOf(pairAfterDelete to setOf("c.C2")),
        )

        assertEquals(EditResult.Written(listOf(EditedFile(path, emptyList(), emptyList(), 0, emptyList(), 0))), result)
        assertEquals(pairAfterDelete, files.content(path))
    }
}
