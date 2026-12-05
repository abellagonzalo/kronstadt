package kronstadt.core.application

import kotlinx.coroutines.test.runTest
import kronstadt.core.domain.CodeSymbol
import kronstadt.core.domain.Position
import kronstadt.core.domain.SymbolCandidate
import kronstadt.core.domain.SymbolKind
import kronstadt.core.domain.SymbolLocation
import kronstadt.core.domain.SymbolPath
import kronstadt.core.domain.SymbolSpan
import kronstadt.core.domain.TextRange
import kronstadt.core.domain.range
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** The lookup module every tool goes through: parsing a Symbol Path, checking its file, and resolving it. */
class SymbolResolverTest {
    private val root = Path.of("/project")

    private fun function(name: String, line: Int) =
        CodeSymbol(name, SymbolKind.FUNCTION, range(line, 0, line, 20), range(line, 4, line, 4 + name.length), parameterTypes = "", type = "(): Int")

    private val aKt = "src/com/a/Greeter.kt"
    private val aSource = "package com.a\n\nfun greet(): Int = 1\n"
    private val bKt = "src/com/b/Greeter.kt"
    private val bSource = "package com.b\n\nfun greet(): Int = 2\n"
    private val greet = function("greet", 2)

    private val files = FakeFileStore(root, mapOf(aKt to aSource, bKt to bSource, "README.md" to "# readme\n"))

    private fun intelligence(notReadyPhase: String? = null) = FakeCodeIntelligence(
        index = listOf(
            SymbolLocation("greet", SymbolKind.FUNCTION, root.resolve(aKt), greet.range),
            SymbolLocation("greet", SymbolKind.FUNCTION, root.resolve(bKt), greet.range),
        ),
        symbolsByFile = mapOf(root.resolve(aKt) to listOf(greet), root.resolve(bKt) to listOf(greet)),
        notReadyPhase = notReadyPhase,
    )

    private fun parsed(file: String?, symbol: String) = assertIs<Outcome.Ok<ParsedLookup>>(SymbolResolver.parse(file, symbol)).value

    private suspend fun resolve(file: String?, symbol: String, intelligence: FakeCodeIntelligence = intelligence()) =
        intelligence.session { SymbolResolver(files, intelligence).resolve(it, parsed(file, symbol)) }

    @Test
    fun `parsing keeps the path as passed, with its file`() {
        val parsed = parsed(aKt, "greet")
        assertEquals("greet", parsed.symbol)
        assertEquals(aKt, parsed.file)
        assertEquals("com.a", parsed(null, "com.a/greet").path.packageName)
    }

    @Test
    fun `parsing rejects malformed paths, and a package prefix with a file`() {
        assertIs<LookupFailure.InvalidPath>(assertIs<Outcome.Failed>(SymbolResolver.parse(null, "(Int)x")).failure)
        assertEquals(
            Outcome.Failed(LookupFailure.InvalidPath("com.a/greet", "a package prefix is only for paths without a file; drop it or the file")),
            SymbolResolver.parse(aKt, "com.a/greet"),
        )
    }

    @Test
    fun `a file is checked in order - inside the project, then Kotlin, then existing`() = runTest {
        assertEquals(Outcome.Failed(LookupFailure.OutsideProject("../other/README.md")), files.classify("../other/README.md"))
        assertEquals(Outcome.Failed(LookupFailure.NotKotlin("README.md")), files.classify("README.md"))
        assertEquals(Outcome.Failed(LookupFailure.FileNotFound("src/Missing.kt")), files.classify("src/Missing.kt"))
        assertEquals(Outcome.Ok(root.resolve(aKt)), files.classify(aKt))
    }

    @Test
    fun `resolving in a file reports the file's checks as lookup failures`() = runTest {
        assertEquals(Outcome.Failed(LookupFailure.OutsideProject("../other/B.kt")), resolve("../other/B.kt", "greet"))
        assertEquals(Outcome.Failed(LookupFailure.NotKotlin("README.md")), resolve("README.md", "greet"))
        assertEquals(Outcome.Failed(LookupFailure.FileNotFound("src/Missing.kt")), resolve("src/Missing.kt", "greet"))
    }

    @Test
    fun `in a file, Ambiguous and NotFound name the file as shown, and project-wide they name none`() = runTest {
        assertEquals(Outcome.Failed(LookupFailure.NotFound("gret", aKt, listOf(SymbolCandidate("greet", aKt)))), resolve(aKt, "gret"))
        assertEquals(
            Outcome.Failed(LookupFailure.Ambiguous("greet", null, listOf(SymbolCandidate("greet", aKt), SymbolCandidate("greet", bKt)))),
            resolve(null, "greet"),
        )
        assertEquals(root.resolve(bKt), assertIs<Outcome.Ok<SymbolResolver.Found>>(resolve(null, "com.b/greet")).value.analysed.file)
    }

    @Test
    fun `the lookup module never waits for the index - the tool does`() = runTest {
        val intelligence = intelligence(notReadyPhase = "Indexing")

        resolve(null, "com.a/greet", intelligence)
        resolve(aKt, "greet", intelligence)

        assertEquals(0, intelligence.readinessAwaits)
    }

    // In the Shadow Workspace: what earlier Operations of an Edit left.

    private val a = "src/A.kt"
    private val b = "src/B.kt"

    private val source = """
    |package a
    |
    |fun one(): Int = 1
    |
    |fun four(): Int = 4
    |""".trimMargin()
    private val renamed = source.replace("fun one(): Int = 1", "fun two(): Int = 2")
    private val ones = source.replace("fun one(", "fun ones(")

    private val declaration = Regex("""^fun (\w+)\(([^)]*)\): Int""")

    /** The top-level functions `fun <name>(<parameters>): Int = …` in each of [texts], one per line. */
    private fun symbolsOf(vararg texts: String) = texts.associateWith { text ->
        text.lines().mapIndexedNotNull { line, code ->
            val (name, parameters) = declaration.find(code)?.destructured ?: return@mapIndexedNotNull null
            val types = parameters.split(", ").filter { it.isNotEmpty() }.joinToString(", ") { it.substringAfter(": ") }
            CodeSymbol(
                name,
                SymbolKind.FUNCTION,
                TextRange(Position(line, 0), Position(line, code.length)),
                range(line, 4, 4 + name.length),
                emptyList(),
                parameterTypes = types,
                type = "($types): Int",
            )
        }
    }

    /** The project index's entries for each function [name] declares in [file], whose text on disk is [text]. */
    private fun indexed(file: String, text: String, name: String) = symbolsOf(text).getValue(text)
        .filter { it.name == name }
        .map { SymbolLocation(name, SymbolKind.FUNCTION, root.resolve(file), it.range) }

    /** A resolver and the Shadow Workspace it looks Symbols up in, as an Edit has them. */
    private class InShadow(val resolver: SymbolResolver, val shadow: ShadowWorkspace) {
        suspend fun resolve(symbol: String, file: String? = null) =
            resolver.resolve(shadow.session, ParsedLookup(symbol, SymbolPath.parse(symbol).getOrThrow(), file), shadow)

        fun span(found: SymbolResolver.Found) = assertIs<Outcome.Ok<SymbolSpan>>(resolver.span(found)).value

        /** An earlier Operation: replaces [symbol] in [file] with [code]. */
        suspend fun replace(file: String, symbol: String, code: String) {
            val found = assertIs<Outcome.Ok<SymbolResolver.Found>>(resolve(symbol, file), symbol).value
            val span = span(found)
            shadow.replaceLines(found.analysed.file, span.firstLine..span.lastLine, code.lines())
        }
    }

    /**
     * Runs [block] on a Shadow Workspace over [files], whose functions the index lists as [index], with every text in [texts]
     * analysable, in one session that must close everything it opened.
     */
    private fun inShadow(files: Map<String, String>, index: List<SymbolLocation>, vararg texts: String, block: suspend InShadow.() -> Unit) =
        runTest {
            val store = FakeFileStore(root, files)
            val intelligence = FakeCodeIntelligence(symbolsByText = symbolsOf(*texts), index = index)
            val resolver = SymbolResolver(store, intelligence)
            intelligence.session { session -> InShadow(resolver, ShadowWorkspace(store, session, 15.seconds)).block() }
            intelligence.assertOneSessionClosedEverything()
        }

    @Test
    fun `a later Operation resolves against the text the earlier ones left`() = inShadow(mapOf(a to source), emptyList(), source, renamed) {
        replace(a, "one", "fun two(): Int = 2")

        val found = assertIs<Outcome.Ok<SymbolResolver.Found>>(resolve("two", a)).value
        assertEquals(root.resolve(a), found.analysed.file)
        assertEquals("two", found.canonical)
        assertEquals(2..2, span(found).let { it.firstLine..it.lastLine })
        assertIs<LookupFailure.RemovedEarlier>(assertIs<Outcome.Failed>(resolve("one", a)).failure)
        assertIs<LookupFailure.NotFound>(assertIs<Outcome.Failed>(resolve("three", a)).failure)
    }

    @Test
    fun `a Symbol an earlier Operation removed or renamed is said to be, with close names, whether its path has a file or not`() =
        inShadow(mapOf(a to source), indexed(a, source, "one"), source, ones) {
            replace(a, "one", "fun ones(): Int = 1")

            val removed = Outcome.Failed(LookupFailure.RemovedEarlier("one", listOf(a), listOf(SymbolCandidate("ones", a))))
            assertEquals(removed, resolve("one", a))
            assertEquals(removed, resolve("one"))
        }

    @Test
    fun `a Symbol without a file whose several disk matches earlier Operations all renamed away is said to be removed in each file`() =
        inShadow(mapOf(a to source, b to source), indexed(a, source, "one") + indexed(b, source, "one"), source, ones) {
            replace(a, "one", "fun ones(): Int = 1")
            replace(b, "one", "fun ones(): Int = 1")

            assertEquals(
                Outcome.Failed(
                    LookupFailure.RemovedEarlier("one", listOf(a, b), listOf(SymbolCandidate("ones", a), SymbolCandidate("ones", b))),
                ),
                resolve("one"),
            )
        }

    @Test
    fun `a Symbol without a file whose overloads in one file earlier Operations all renamed away is said to be removed once, in that file`() {
        val overloads = "package a\n\nfun one(): Int = 1\n\nfun one(n: Int): Int = n\n"
        val oneRenamed = overloads.replace("fun one(): Int", "fun ones(): Int")
        val bothRenamed = oneRenamed.replace("fun one(n: Int)", "fun ones(n: Int)")
        inShadow(mapOf(a to overloads), indexed(a, overloads, "one"), overloads, oneRenamed, bothRenamed) {
            replace(a, "one()", "fun ones(): Int = 1")
            replace(a, "one(Int)", "fun ones(n: Int): Int = n")

            assertEquals(
                Outcome.Failed(
                    LookupFailure.RemovedEarlier("one", listOf(a), listOf(SymbolCandidate("ones()", a), SymbolCandidate("ones(Int)", a))),
                ),
                resolve("one"),
            )
        }
    }

    @Test
    fun `a Symbol without a file that only an earlier Operation made needs its file, and is told where it is`() =
        inShadow(mapOf(a to source), emptyList(), source, renamed) {
            replace(a, "one", "fun two(): Int = 2")

            assertEquals(Outcome.Failed(LookupFailure.NeedsFile("two", listOf(SymbolCandidate("two", a)))), resolve("two"))
        }

    @Test
    fun `a Symbol without a file that is on disk in an unedited file and was made earlier in another is ambiguous between both`() =
        inShadow(mapOf(a to source, b to renamed), indexed(b, renamed, "two"), source, renamed) {
            replace(a, "one", "fun two(): Int = 2")

            assertEquals(
                Outcome.Failed(LookupFailure.Ambiguous("two", null, listOf(SymbolCandidate("two", b), SymbolCandidate("two", a)))),
                resolve("two"),
            )
        }

    @Test
    fun `a Symbol without a file in a file an earlier Operation edited is found in that file's current text`() {
        val three = source.replace("fun one(): Int = 1", "fun one(): Int = 1\n\nfun three(): Int = 3")
        inShadow(mapOf(a to source), indexed(a, source, "four"), source, three) {
            replace(a, "one", "fun one(): Int = 1\n\nfun three(): Int = 3")

            val found = assertIs<Outcome.Ok<SymbolResolver.Found>>(resolve("four")).value
            assertEquals(root.resolve(a), found.analysed.file)
            assertEquals(three, found.analysed.document.text)
            assertEquals("four", found.canonical)
            assertEquals(6..6, span(found).let { it.firstLine..it.lastLine })
        }
    }

    @Test
    fun `a Symbol without a file that earlier Operations renamed away on disk and made in another file needs that file`() =
        inShadow(mapOf(a to source, b to renamed), indexed(b, renamed, "two"), source, renamed) {
            replace(b, "two", "fun one(): Int = 1")
            replace(a, "one", "fun two(): Int = 2")

            assertEquals(Outcome.Failed(LookupFailure.NeedsFile("two", listOf(SymbolCandidate("two", a)))), resolve("two"))
        }

    @Test
    fun `a Symbol without a file that is ambiguous on disk also lists the one an earlier Operation made`() {
        val c = "src/C.kt"
        inShadow(mapOf(a to source, b to renamed, c to renamed), indexed(b, renamed, "two") + indexed(c, renamed, "two"), source, renamed) {
            replace(a, "one", "fun two(): Int = 2")

            assertEquals(
                Outcome.Failed(
                    LookupFailure.Ambiguous("two", null, listOf(SymbolCandidate("two", b), SymbolCandidate("two", c), SymbolCandidate("two", a))),
                ),
                resolve("two"),
            )
        }
    }
}
