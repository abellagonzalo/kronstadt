package kronstadt.core.application

import kotlinx.coroutines.test.runTest
import kronstadt.core.domain.CodeSymbol
import kronstadt.core.domain.EditIn
import kronstadt.core.domain.Operation
import kronstadt.core.domain.PreferredOverFunctions
import kronstadt.core.domain.Snippet
import kronstadt.core.domain.SymbolKind
import kronstadt.core.domain.range
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** `edit_in` Operations of an Edit: an exact string replaced once, inside a Symbol Span or a whole file. */
class EditInTest {
    private val root = Path.of("/project")
    private val path = "src/A.kt"

    private fun function(name: String, firstLine: Int, lastLine: Int) = CodeSymbol(
        name,
        SymbolKind.FUNCTION,
        range(firstLine, 0, lastLine, 1),
        range(firstLine, 4, firstLine, 4 + name.length),
        emptyList(),
        parameterTypes = "",
        type = "(): Int",
    )

    private val source = """
        |package a
        |
        |import a.b.Unused
        |
        |fun greet(): Int {
        |    val n = 1
        |    return n
        |}
        |
        |fun other(): Int {
        |    val n = 1
        |    return n
        |}
        |""".trimMargin()
    private val symbols = listOf(function("greet", 4, 7), function("other", 9, 12))

    /** Runs [operations] on a file holding [source]; the fake reports [symbols] for it, else those [texts] give. */
    private suspend fun run(texts: Map<String, List<CodeSymbol>>, vararg operations: Operation): Pair<EditResult, FakeFileStore> {
        val files = FakeFileStore(root, mapOf(path to source))
        val intelligence = FakeCodeIntelligence(documentSymbols = symbols, symbolsByText = texts)
        val result = Edit(files, intelligence, WriteCalls())(operations.toList())
        intelligence.assertOneSessionClosedEverything()
        return result to files
    }

    @Test
    fun `edit_in on a Symbol replaces the one occurrence inside its span, literally`() = runTest {
        // "val n = 1" also occurs in other(): only greet()'s span counts.
        val expected = source.replaceFirst("    val n = 1\n", "    val n =\n  2\n")
        val texts = mapOf(expected to listOf(function("greet", 4, 8), function("other", 10, 13)))

        val (result, files) = run(texts, EditIn(path, "greet", old = "val n = 1", new = "val n =\n  2"))

        assertEquals(expected, files.content(path))
        assertEquals(EditResult.Written(listOf(EditedFile(path, listOf(EditedSymbol("greet", 5, 9)), emptyList(), 0, emptyList(), 0))), result)
    }

    @Test
    fun `edit_in on a whole file that changes lines inside a Symbol lists that Symbol, as one on the Symbol would`() = runTest {
        val expected = source.replaceFirst("    val n = 1\n", "    val n = 2\n")
        val texts = mapOf(expected to symbols)

        val (result, files) = run(texts, EditIn(path, null, old = "greet(): Int {\n    val n = 1", new = "greet(): Int {\n    val n = 2"))

        assertEquals(expected, files.content(path))
        assertEquals(EditResult.Written(listOf(EditedFile(path, listOf(EditedSymbol("greet", 5, 8)), emptyList(), 0, emptyList(), 0))), result)
    }

    @Test
    fun `edit_in missing in a property a bare name chose over same-named functions names its kind and the functions`() = runTest {
        val tools = "class Tools {\n    val edit = 0\n    fun edit(n: Int): Int {\n        return n\n    }\n}\n"
        val property = CodeSymbol("edit", SymbolKind.PROPERTY, range(1, 4, 1, 16), range(1, 8, 1, 12), type = ": Int")
        val function = CodeSymbol(
            "edit", SymbolKind.FUNCTION, range(2, 4, 4, 5), range(2, 8, 2, 12), parameterTypes = "Int", type = "(Int): Int",
        )
        val files = FakeFileStore(root, mapOf(path to tools))
        val intelligence = FakeCodeIntelligence(
            documentSymbols = listOf(CodeSymbol("Tools", SymbolKind.CLASS, range(0, 0, 5, 1), range(0, 6, 0, 11), listOf(property, function))),
        )

        val bare = Edit(files, intelligence, WriteCalls())(listOf(EditIn(path, "edit", old = "return n", new = "return 0")))
        val signed = Edit(files, intelligence, WriteCalls())(listOf(EditIn(path, "edit(Int)", old = "val edit", new = "")))

        assertEquals(
            EditResult.OperationFailed(
                0,
                OperationFailure.NotExactlyOnce(
                    EditInScope("edit", path, PreferredOverFunctions(SymbolKind.PROPERTY, listOf("edit(Int)"))),
                    Snippet.Miss("return n", 0, emptyList()),
                ),
            ),
            bare,
        )
        assertEquals(EditResult.OperationFailed(0, OperationFailure.NotExactlyOnce(EditInScope("edit(Int)", path), Snippet.Miss("val edit", 0, emptyList()))), signed)
        assertEquals(tools, files.content(path))
    }

    @Test
    fun `edit_in whose text starts inside a line's indentation rejects the Edit, naming the line`() = runTest {
        // greet()'s body is indented 4 spaces; this 'old' starts after 2 of them.
        val (result, files) = run(emptyMap(), EditIn(path, "greet", old = "  val n = 1\n", new = "  val m = 1\n  val n = m\n"))

        assertEquals(EditResult.OperationFailed(0, OperationFailure.StartsInIndentation(EditInScope("greet", path), 6)), result)
        assertEquals(source, files.content(path))
    }
}
