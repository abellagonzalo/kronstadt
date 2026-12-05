package kronstadt.core.application

import kronstadt.core.domain.SymbolSpan

import kotlinx.coroutines.test.runTest
import kronstadt.core.domain.CodeSymbol
import kronstadt.core.domain.Delete
import kronstadt.core.domain.EditIn
import kronstadt.core.domain.InsertAfter
import kronstadt.core.domain.InsertBefore
import kronstadt.core.domain.Operation
import kronstadt.core.domain.Replace
import kronstadt.core.domain.SymbolKind
import kronstadt.core.domain.range
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** `insert_before`, `insert_after` and `delete` Operations of an Edit. */
class InsertAndDeleteTest {
    private val root = Path.of("/project")
    private val path = "src/A.kt"

    /** A function declared on one line, `fun <name>(): Int = <n>`, at [line] and [indent], plus [extraLinesAbove] of KDoc. */
    private fun function(name: String, line: Int, indent: Int, extraLinesAbove: Int = 0, n: Int = 1) = CodeSymbol(
        name,
        SymbolKind.FUNCTION,
        range(line - extraLinesAbove, indent, line, indent + "fun $name(): Int = $n".length),
        range(line, indent + 4, line, indent + 4 + name.length),
        emptyList(),
        parameterTypes = "",
        type = "(): Int",
    )

    private fun greeter(firstLine: Int, lastLine: Int, vararg members: CodeSymbol) =
        CodeSymbol("Greeter", SymbolKind.CLASS, range(firstLine, 0, lastLine, 1), range(firstLine, 6, firstLine, 13), members.toList(), null)

    private val source = """
        |package a
        |
        |class Greeter {
        |    /** Says hi. */
        |    fun greet(): Int = 1
        |
        |    fun other(): Int = 1
        |}
        |""".trimMargin()
    private val greet = function("greet", 4, 4, extraLinesAbove = 1)
    private val other = function("other", 6, 4)

    /** Runs [operations] on a file holding the first of [texts], whose Symbols the fake reports for each text. */
    private suspend fun run(texts: Map<String, List<CodeSymbol>>, vararg operations: Operation): Pair<EditResult, FakeFileStore> {
        val files = FakeFileStore(root, mapOf(path to texts.keys.first()))
        val intelligence = FakeCodeIntelligence(symbolsByText = texts)
        val result = Edit(files, intelligence, WriteCalls())(operations.toList())
        intelligence.assertOneSessionClosedEverything()
        return result to files
    }

    @Test
    fun `a KDoc goes on an annotated Symbol with edit_in on its first annotation's line, above it and in its span`() = runTest {
        val annotated = """
        |package a
        |
        |class Greeter {
        |    @Deprecated("old")
        |    fun greet(): Int = 1
        |}
        |""".trimMargin()
        val expected = """
        |package a
        |
        |class Greeter {
        |    /** Says hi. */
        |    @Deprecated("old")
        |    fun greet(): Int = 1
        |}
        |""".trimMargin()
        val texts = mapOf(
            annotated to listOf(greeter(2, 5, function("greet", 4, 4, extraLinesAbove = 1))),
            expected to listOf(greeter(2, 6, function("greet", 5, 4, extraLinesAbove = 2))),
        )

        val (result, files) = run(
            texts,
            EditIn(path, "Greeter/greet", old = "    @Deprecated(\"old\")", new = "    /** Says hi. */\n    @Deprecated(\"old\")"),
        )

        assertEquals(expected, files.content(path))
        assertEquals(EditResult.Written(listOf(EditedFile(path, listOf(EditedSymbol("greet", 4, 6)), emptyList(), 0, emptyList(), 0))), result)
        assertEquals(
            ReadSymbolResult.Found("greet", "src/A.kt", SymbolSpan(3, 5, "    /** Says hi. */\n    @Deprecated(\"old\")\n    fun greet(): Int = 1")),
            ReadSymbol(files, FakeCodeIntelligence(symbolsByText = texts))(path, "Greeter/greet"),
        )
    }

    @Test
    fun `a KDoc goes on a Symbol with edit_in on its declaration line, directly above it and in its span`() = runTest {
        val expected = """
        |package a
        |
        |class Greeter {
        |    /** Says hi. */
        |    fun greet(): Int = 1
        |
        |    /** Says it again. */
        |    fun other(): Int = 1
        |}
        |""".trimMargin()
        val texts = mapOf(
            source to listOf(greeter(2, 7, greet, other)),
            expected to listOf(greeter(2, 8, greet, function("other", 7, 4, extraLinesAbove = 1))),
        )

        val (result, files) = run(
            texts,
            EditIn(path, "Greeter/other", old = "    fun other(): Int = 1", new = "    /** Says it again. */\n    fun other(): Int = 1"),
        )

        assertEquals(expected, files.content(path))
        assertEquals(EditResult.Written(listOf(EditedFile(path, listOf(EditedSymbol("other", 7, 8)), emptyList(), 0, emptyList(), 0))), result)
        assertEquals(
            ReadSymbolResult.Found("other", "src/A.kt", SymbolSpan(6, 7, "    /** Says it again. */\n    fun other(): Int = 1")),
            ReadSymbol(files, FakeCodeIntelligence(symbolsByText = texts))(path, "Greeter/other"),
        )
    }

    @Test
    fun `insert_before and insert_after with no non-blank line of code fail with the Operation's index, writing nothing`() = runTest {
        val texts = mapOf(source to listOf(greeter(2, 7, greet, other)))

        for (code in listOf("", "\n", "  \n\t\n")) {
            val (before, beforeFiles) = run(texts, InsertBefore(path, "Greeter/greet", code))
            // Reported ahead of an earlier Operation's lookup failure: the whole batch is checked before any is applied.
            val (after, afterFiles) = run(texts, Delete(path, "Greeter/missing"), InsertAfter(path, "Greeter/other", code))

            assertEquals(EditResult.OperationFailed(0, OperationFailure.BlankCode), before)
            assertEquals(EditResult.OperationFailed(1, OperationFailure.BlankCode), after)
            assertEquals(source, beforeFiles.content(path))
            assertEquals(source, afterFiles.content(path))
        }
        // And ahead of an index that isn't ready: it is checked before the readiness wait.
        val notReady = FakeCodeIntelligence(symbolsByText = texts, notReadyPhase = "Indexing")
        val result = Edit(FakeFileStore(root, mapOf(path to source)), notReady, WriteCalls())(InsertBefore(path, "Greeter/greet", ""))
        assertEquals(EditResult.OperationFailed(0, OperationFailure.BlankCode), result)
    }

    @Test
    fun `inserts and deletes mix with replaces in one batch, a later Operation targeting what an insert added`() = runTest {
        fun withAdded(n: Int) = """
            |package a
            |
            |class Greeter {
            |    fun added(): Int = $n
            |
            |    /** Says hi. */
            |    fun greet(): Int = 1
            |
            |    fun other(): Int = 1
            |}
            |""".trimMargin()
        val expected = """
            |package a
            |
            |class Greeter {
            |    fun added(): Int = 3
            |
            |    /** Says hi. */
            |    fun greet(): Int = 1
            |}
            |""".trimMargin()
        val texts = mapOf(
            source to listOf(greeter(2, 7, greet, other)),
            withAdded(2) to listOf(greeter(2, 9, function("added", 3, 4, n = 2), function("greet", 6, 4, extraLinesAbove = 1), function("other", 8, 4))),
            withAdded(3) to listOf(greeter(2, 9, function("added", 3, 4, n = 3), function("greet", 6, 4, extraLinesAbove = 1), function("other", 8, 4))),
            expected to listOf(greeter(2, 7, function("added", 3, 4, n = 3), function("greet", 6, 4, extraLinesAbove = 1))),
        )

        val (result, files) = run(
            texts,
            InsertBefore(path, "Greeter/greet", "fun added(): Int = 2"),
            Replace(path, "Greeter/added", "fun added(): Int = 3"),
            Delete(path, "Greeter/other"),
        )

        assertEquals(expected, files.content(path))
        assertEquals(EditResult.Written(listOf(EditedFile(path, listOf(EditedSymbol("added", 4, 4)), emptyList(), 0, emptyList(), 0))), result)
    }
}
