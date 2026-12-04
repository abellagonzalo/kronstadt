package kronstadt.lsp

import kotlinx.coroutines.runBlocking
import kronstadt.core.application.Create
import kronstadt.core.application.Edit
import kronstadt.core.application.EditResult
import kronstadt.core.application.FindUsages
import kronstadt.core.application.FindUsagesResult
import kronstadt.core.application.UsageLine
import kronstadt.core.application.UsagesInFile
import kronstadt.core.application.UsagesInSymbol
import kronstadt.core.application.WriteCalls
import kronstadt.core.application.RenameResult
import kronstadt.core.application.RenameSymbol
import kronstadt.core.application.RenamedFile
import kronstadt.workspace.LocalFileStore
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Seam 2, #92: does kotlin-lsp see a file that kt_edit's `create` wrote after kotlin-lsp imported the project, so that
 * kt_find_usages lists its Usages and kt_rename_symbol renames them, right away, before its file watcher could have
 * caught up?
 *
 * Each test creates the file through [Edit], the path kt_edit takes: Validation opens it, Write-back writes it and tells
 * the session it was written back. Then, in the same project, it asks for the Usages of an existing property and
 * renames it. Uses its own copy of the fixture, and so its own kotlin-lsp, because it renames fixture properties.
 *
 * Outcome (kotlin-lsp 271.2085.0 and 271.3588.0): yes, in an existing package and in a new package directory, with no
 * `workspace/didChangeWatchedFiles`. It holds even when the written-back document isn't retained but closed at the end
 * of the Edit: the `didOpen` and `didSave` kotlin-lsp got are enough, unlike the file
 * #92 reports as only written to disk.
 */
@Tag("contract")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class CreatedFileUsagesContractTest {
    @JvmField
    @RegisterExtension
    internal val kotlinLsp = KotlinLspHarness()
    private val project get() = kotlinLsp.project
    private val lsp get() = kotlinLsp.lsp
    private val files by lazy { LocalFileStore(project) }

    @Test
    @Order(1)
    fun `becomes ready`() = kotlinLsp.waitUntilReady()

    @Test
    @Order(2)
    fun `a file kt_edit created in an existing package has its Usages found and renamed`() = runBlocking<Unit> {
        val created = "src/main/kotlin/fixture/Reader.kt"
        create(created, "package fixture\n\nfun read(): Int = topLevelVal + 1\n")

        assertEquals(
            FindUsagesResult.Found(1, 1, 0, listOf(UsagesInFile(created, listOf(UsagesInSymbol("read", listOf(UsageLine(3, "fun read(): Int = topLevelVal + 1"))))))),
            FindUsages(files, lsp)("topLevelVal"),
        )

        val renamed = RenameSymbol(files, lsp, WriteCalls())("topLevelVal", "renamedVal")

        assertEquals(
            RenameResult.Renamed("renamedVal", listOf(RenamedFile(MUTABILITY, usages = 0), RenamedFile(created, usages = 1))),
            renamed,
        )
        assertEquals("package fixture\n\nfun read(): Int = renamedVal + 1\n", Files.readString(project.resolve(created)))
    }

    @Test
    @Order(3)
    fun `a file kt_edit created in a new package directory has its Usages found and renamed`() = runBlocking<Unit> {
        val created = "src/main/kotlin/fixture/fresh/Writer.kt"
        create(created, "package fixture.fresh\n\nimport fixture.topLevelVar\n\nfun write(): Int = topLevelVar * 2\n")

        assertEquals(
            FindUsagesResult.Found(1, 1, 1, listOf(UsagesInFile(created, listOf(UsagesInSymbol("write", listOf(UsageLine(5, "fun write(): Int = topLevelVar * 2"))))))),
            FindUsages(files, lsp)("topLevelVar"),
        )

        val renamed = RenameSymbol(files, lsp, WriteCalls())("topLevelVar", "renamedVar")

        assertEquals(
            RenameResult.Renamed(
                "renamedVar",
                listOf(RenamedFile(MUTABILITY, usages = 0), RenamedFile(created, usages = 1, imports = 1)),
            ),
            renamed,
        )
        assertEquals(
            "package fixture.fresh\n\nimport fixture.renamedVar\n\nfun write(): Int = renamedVar * 2\n",
            Files.readString(project.resolve(created)),
        )
    }

    private suspend fun create(file: String, text: String) {
        val result = Edit(files, lsp, WriteCalls())(Create(file, text))
        assertIs<EditResult.Written>(result, "$result")
    }

    private companion object {
        const val MUTABILITY = "src/main/kotlin/fixture/Mutability.kt"
    }
}
