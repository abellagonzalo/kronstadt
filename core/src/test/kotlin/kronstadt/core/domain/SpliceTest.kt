package kronstadt.core.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What each Operation does to a document's lines: around a Symbol Span, or for an `edit_in`, in a whole file. */
class SpliceTest {
    @Test
    fun `an insert whose code has no non-blank line has BlankCode, unlike other Operations`() {
        for (code in listOf("", "\n", "  \n\t\n")) {
            assertTrue(Splice.blankCode(InsertBefore(path, "greet", code)))
            assertTrue(Splice.blankCode(InsertAfter(path, "greet", code)))
            assertFalse(Splice.blankCode(Replace(path, "greet", code)))
        }
        assertFalse(Splice.blankCode(InsertAfter(path, "greet", "\nfun added() = 2\n")))
        assertFalse(Splice.blankCode(EditIn(path, "greet", old = "fun", new = "")))
        assertFalse(Splice.blankCode(Delete(path, "greet")))
    }

    private val greeter = TextDocument(
        """
        |package a
        |
        |class Greeter {
        |    /** Says hi. */
        |    fun greet(): Int = 1
        |
        |    fun other(): Int = 1
        |}
        |""".trimMargin(),
    )
    private val path = "src/A.kt"

    private fun TextDocument.span(first: Int, last: Int = first) = SymbolSpan(first, last, lines(first, last))

    /** This document's text once [result], which must be [Splice.Result.Done], is applied, with the file's line breaks. */
    private fun TextDocument.after(result: Splice.Result): String {
        val replacement = assertIs<Splice.Result.Done>(result).replacement
        return replaceLines(replacement.lines, replacement.newLines, FileLayout.of(this).lineSeparator).text
    }

    @Test
    fun `replace swaps the whole span for the code, re-indented to the span's column`() {
        val result = Splice.of(greeter, greeter.span(6), Replace(path, "other", "fun other(): Int {\n    return 2\n}"))

        assertEquals(Splice.Result.Done(LineReplacement(6..6, listOf("    fun other(): Int {", "        return 2", "    }"))), result)
    }

    @Test
    fun `insert_after adds a re-indented sibling one blank line below the span`() {
        val result = Splice.of(greeter, greeter.span(6), InsertAfter(path, "other", "fun added(): Int = 2\n"))

        assertEquals(
            "package a\n\nclass Greeter {\n    /** Says hi. */\n    fun greet(): Int = 1\n\n    fun other(): Int = 1\n\n    fun added(): Int = 2\n}\n",
            greeter.after(result),
        )
    }

    @Test
    fun `insert_before adds a re-indented sibling above the span's KDoc, from its first non-empty line, one blank line above it`() {
        val result = Splice.of(greeter, greeter.span(3, 4), InsertBefore(path, "greet", "\n  fun added(): Int = 2\n\n"))

        assertEquals(
            "package a\n\nclass Greeter {\n    fun added(): Int = 2\n\n    /** Says hi. */\n    fun greet(): Int = 1\n\n    fun other(): Int = 1\n}\n",
            greeter.after(result),
        )
    }

    @Test
    fun `delete removes the span and the blank line below it, or above it when there is none below`() {
        val greet = Splice.of(greeter, greeter.span(3, 4), Delete(path, "greet"))
        val other = Splice.of(greeter, greeter.span(6), Delete(path, "other"))

        assertEquals("package a\n\nclass Greeter {\n    fun other(): Int = 1\n}\n", greeter.after(greet))
        assertEquals("package a\n\nclass Greeter {\n    /** Says hi. */\n    fun greet(): Int = 1\n}\n", greeter.after(other))
    }

    @Test
    fun `code inserted two levels deep in a file indented with tabs is re-indented with tabs`() {
        val tabs = TextDocument("package a\n\nclass Outer {\n\tclass Inner {\n\t\tfun one(): Int = 1\n\t}\n}\n")

        val result = Splice.of(tabs, tabs.span(4), InsertAfter(path, "one", "    fun two(): Int {\n        return 2\n    }"))

        assertEquals("package a\n\nclass Outer {\n\tclass Inner {\n\t\tfun one(): Int = 1\n\n\t\tfun two(): Int {\n\t\t\treturn 2\n\t\t}\n\t}\n}\n", tabs.after(result))
    }

    @Test
    fun `at the file's edges, the first Symbol after the package line and the last on a line without a final newline`() {
        val document = TextDocument("package a\n\nfun one(): Int = 1\n\nfun two(): Int = 1")
        val one = document.span(2)
        val two = document.span(4)

        assertEquals("package a\n\nfun zero(): Int = 0\n\nfun one(): Int = 1\n\nfun two(): Int = 1", document.after(Splice.of(document, one, InsertBefore(path, "one", "fun zero(): Int = 0"))))
        assertEquals("package a\n\nfun one(): Int = 1\n\nfun two(): Int = 1\n\nfun three(): Int = 3", document.after(Splice.of(document, two, InsertAfter(path, "two", "fun three(): Int = 3"))))
        assertEquals("package a\n\nfun two(): Int = 1", document.after(Splice.of(document, one, Delete(path, "one"))))
        assertEquals("package a\n\nfun one(): Int = 1", document.after(Splice.of(document, two, Delete(path, "two"))))
    }

    @Test
    fun `in a CRLF file inserted lines get CRLF line breaks`() {
        val crlf = TextDocument(greeter.text.replace("\n", "\r\n"))

        val result = Splice.of(crlf, crlf.span(6), InsertAfter(path, "other", "fun added(): Int {\n    return 2\n}"))

        assertEquals(
            "package a\n\nclass Greeter {\n    /** Says hi. */\n    fun greet(): Int = 1\n\n    fun other(): Int = 1\n\n    fun added(): Int {\n        return 2\n    }\n}\n".replace("\n", "\r\n"),
            crlf.after(result),
        )
    }

    private val functions = TextDocument(
        """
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
        |""".trimMargin(),
    )
    private val greet = functions.span(4, 7)

    @Test
    fun `edit_in on a Symbol replaces the one occurrence in its span as written, and the whole span counts as edited`() {
        // "val n = 1" also occurs in other(): only greet()'s span counts.
        val result = Splice.of(functions, greet, EditIn(path, "greet", old = "val n = 1", new = "val n =\n  2"))

        assertEquals(
            Splice.Result.Done(LineReplacement(4..7, listOf("fun greet(): Int {", "    val n =", "  2", "    return n", "}"))),
            result,
        )
    }

    @Test
    fun `edit_in on a Symbol misses text that is only outside its span`() {
        val result = Splice.of(functions, greet, EditIn(path, "greet", old = "import a.b.Unused", new = ""))

        assertEquals(Splice.Result.NotExactlyOnce(Snippet.Miss("import a.b.Unused", 0, emptyList())), result)
    }

    @Test
    fun `edit_in whose old occurs nowhere as written gives the Snippet's miss, with its indentation hint`() {
        val result = Splice.of(functions, greet, EditIn(path, "greet", old = "  val n = 1\n  return n", new = ""))

        assertEquals(
            Splice.Result.NotExactlyOnce(
                Snippet.Miss("  val n = 1\n  return n", 0, emptyList(), IndentationHint(6, IndentationHint.Indents(line = 6, file = "    ", snippet = "  "))),
            ),
            result,
        )
    }

    @Test
    fun `edit_in whose old starts inside a line's indentation fails, naming the 0-based line`() {
        // greet()'s body is indented 4 spaces; this 'old' starts after 2 of them.
        val result = Splice.of(functions, greet, EditIn(path, "greet", old = "  val n = 1\n", new = "  val m = 1\n"))

        assertEquals(Splice.Result.StartsInIndentation(5), result)
    }

    @Test
    fun `edit_in whose old starts at a line's start, after its indentation or mid-line splices new as written`() {
        val atStart = Splice.of(functions, greet, EditIn(path, "greet", old = "    val n = 1\n", new = "    val m = 1\n    val n = m\n"))
        val afterIndent = Splice.of(functions, greet, EditIn(path, "greet", old = "val n = 1\n", new = "val m = 1\n"))
        val midLine = Splice.of(functions, greet, EditIn(path, "greet", old = "n\n}", new = "m + 1\n}"))

        assertEquals(functions.text.replaceFirst("    val n = 1\n", "    val m = 1\n    val n = m\n"), functions.after(atStart))
        assertEquals(functions.text.replaceFirst("    val n = 1\n", "    val m = 1\n"), functions.after(afterIndent))
        assertEquals(functions.text.replaceFirst("    return n\n}", "    return m + 1\n}"), functions.after(midLine))
    }

    @Test
    fun `edit_in old with LF line breaks matches in a CRLF file, which keeps CRLF throughout, and CRLF ones match in an LF file`() {
        val crlf = TextDocument("package a\r\n\r\nfun greet(): Int {\r\n    val n = 1\r\n    return n\r\n}\r\n")

        val inCrlf = Splice.of(crlf, crlf.span(2, 5), EditIn(path, "greet", old = "val n = 1\n    return n", new = "val n = 2\n    return n + 1"))
        val inLf = Splice.of(functions, greet, EditIn(path, "greet", old = "val n = 1\r\n    return n", new = "return 1"))

        assertEquals("package a\r\n\r\nfun greet(): Int {\r\n    val n = 2\r\n    return n + 1\r\n}\r\n", crlf.after(inCrlf))
        assertEquals(functions.text.replaceFirst("    val n = 1\n    return n\n", "    return 1\n"), functions.after(inLf))
    }

    private fun function(name: String, firstLine: Int, lastLine: Int) =
        symbol(name, SymbolKind.FUNCTION, range(firstLine, 0, lastLine, 1), firstLine, 4, parameterTypes = "", type = "(): Int")

    /** [functions] with greet() and other() as its Symbols. */
    private val analysed = analysedFile(functions, listOf(function("greet", 4, 7), function("other", 9, 12)))

    private fun inFile(old: String, new: String) = Splice.inFile(analysed, EditIn(path, null, old, new))

    @Test
    fun `edit_in on a whole file outside any Symbol replaces only the lines it changes`() {
        val result = inFile(old = "import a.b.Unused\n", new = "")

        assertEquals(Splice.Result.Done(LineReplacement(2..2, emptyList())), result)
        assertEquals(functions.text.replace("import a.b.Unused\n", ""), functions.after(result))
    }

    @Test
    fun `edit_in on a whole file that changes lines inside a Symbol replaces that Symbol's span, as one on the Symbol would`() {
        val result = inFile(old = "greet(): Int {\n    val n = 1", new = "greet(): Int {\n    val n = 2")

        assertEquals(Splice.Result.Done(LineReplacement(4..7, listOf("fun greet(): Int {", "    val n = 2", "    return n", "}"))), result)
    }

    @Test
    fun `edit_in on a whole file that changes lines inside a member replaces the member's span, not its class's`() {
        val document = TextDocument("package a\n\nclass Box {\n    fun width(): Int {\n        return 1\n    }\n}\n")
        val width = symbol("width", SymbolKind.FUNCTION, range(3, 4, 5, 5), 3, 8, parameterTypes = "", type = "(): Int")
        val box = analysedFile(document, listOf(symbol("Box", SymbolKind.CLASS, range(2, 0, 6, 1), 2, 6, children = listOf(width))))

        val result = Splice.inFile(box, EditIn(path, null, old = "return 1", new = "return 2"))

        assertEquals(Splice.Result.Done(LineReplacement(3..5, listOf("    fun width(): Int {", "        return 2", "    }"))), result)
    }

    @Test
    fun `edit_in on a whole file whose old crosses two Symbols but changes one replaces that Symbol's span`() {
        val result = inFile(old = "    return n\n}\n\nfun other", new = "    return n + 1\n}\n\nfun other")

        assertEquals(Splice.Result.Done(LineReplacement(4..7, listOf("fun greet(): Int {", "    val n = 1", "    return n + 1", "}"))), result)
    }

    @Test
    fun `edit_in on a whole file whose change crosses two Symbols replaces only the lines it changes`() {
        val result = inFile(
            old = "1\n    return n\n}\n\nfun other(): Int {\n    val n = 1",
            new = "2\n    return n\n}\n\nfun other(): Int {\n    val n = 2",
        )

        assertEquals(
            Splice.Result.Done(LineReplacement(5..10, listOf("    val n = 2", "    return n", "}", "", "fun other(): Int {", "    val n = 2"))),
            result,
        )
    }

    @Test
    fun `edit_in on a whole file whose old reaches into a Symbol but changes an import or the package line replaces only that line`() {
        val import = inFile(old = "import a.b.Unused\n\nfun greet(): Int {", new = "import a.b.Used\n\nfun greet(): Int {")
        val packageLine = inFile(old = "package a\n\nimport a.b.Unused", new = "package a.renamed\n\nimport a.b.Unused")

        assertEquals(Splice.Result.Done(LineReplacement(2..2, listOf("import a.b.Used"))), import)
        assertEquals(Splice.Result.Done(LineReplacement(0..0, listOf("package a.renamed"))), packageLine)
    }

    @Test
    fun `edit_in on a whole file that only inserts a blank line between two Symbols inserts it in neither`() {
        val result = inFile(old = "}\n\nfun other", new = "}\n\n\nfun other")

        val replacement = assertIs<Splice.Result.Done>(result).replacement
        assertEquals(9, replacement.lines.first)
        assertEquals(LineReplacement(9 until 9, listOf("")), replacement)
        assertEquals(functions.text.replace("}\n\nfun other", "}\n\n\nfun other"), functions.after(result))
    }

    @Test
    fun `edit_in on a whole file that only inserts a function after a Symbol, repeating its last lines, inserts it outside the Symbol`() {
        // The added lines could as well go before greet()'s closing brace, inside it: they count as inside only if every
        // place they could go is. They go at the latest place.
        val result = inFile(old = "    return n\n}\n\nfun other", new = "    return n\n}\n\nfun b() {\n}\n\nfun other")

        val replacement = assertIs<Splice.Result.Done>(result).replacement
        assertEquals(9, replacement.lines.first)
        assertEquals(LineReplacement(9 until 9, listOf("fun b() {", "}", "")), replacement)
    }

    @Test
    fun `edit_in on a whole file that only inserts a line inside a Symbol replaces that Symbol's span`() {
        val result = inFile(old = "greet(): Int {\n    val n = 1\n", new = "greet(): Int {\n    val n = 1\n    println(n)\n")

        assertEquals(
            Splice.Result.Done(LineReplacement(4..7, listOf("fun greet(): Int {", "    val n = 1", "    println(n)", "    return n", "}"))),
            result,
        )
    }

    @Test
    fun `edit_in on a whole file fails as one on a Symbol does, when old starts inside indentation or occurs twice`() {
        assertEquals(Splice.Result.StartsInIndentation(6), inFile(old = "  return n\n}\n\nfun other", new = "  return 2\n}\n\nfun other"))
        assertEquals(
            Splice.Result.NotExactlyOnce(Snippet.Miss("val n = 1", 2, listOf(SourceLine(6, "val n = 1"), SourceLine(11, "val n = 1")))),
            inFile(old = "val n = 1", new = "val n = 2"),
        )
    }

    @Test
    fun `edit_in on a whole CRLF file replaces only the lines its multi-line old is on`() {
        val crlf = TextDocument("package a\r\n\r\n// one\r\n// two\r\n// three\r\n\r\nfun greet(): Int = 1\r\n")
        val analysed = analysedFile(crlf, listOf(function("greet", 6, 6)))

        val result = Splice.inFile(analysed, EditIn(path, null, old = "one\n// two", new = "one and two"))

        assertEquals(Splice.Result.Done(LineReplacement(2..3, listOf("// one and two"))), result)
        assertEquals("package a\r\n\r\n// one and two\r\n// three\r\n\r\nfun greet(): Int = 1\r\n", crlf.after(result))
    }
}
