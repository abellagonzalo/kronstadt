package kronstadt.lsp

import kotlinx.coroutines.test.runTest
import kronstadt.core.domain.TextDocument
import org.eclipse.lsp4j.ApplyWorkspaceEditParams
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/** How the lsp adapter reads kotlin-lsp's answer to its organize-imports command, against a stubbed server (#226). */
class OrganizeImportsAnswerTest {
    private val file = Files.createTempDirectory("kronstadt-organize").resolve("A.kt")
    private val document = TextDocument("package a\n\nimport b.Unused\nimport b.Used\n\nval x = Used\n")
    private val refusedEdits = RefusedEdits()

    /** kotlin-lsp 271.3588.0's edit for [document], shaped as it sends it: the import list without `b.Unused`. */
    private val edit = WorkspaceEdit().apply {
        changes = emptyMap()
        documentChanges = listOf(
            Either.forLeft(
                TextDocumentEdit(
                    VersionedTextDocumentIdentifier(LspMapping.uri(file), 1),
                    listOf(Either.forLeft(TextEdit(Range(Position(2, 0), Position(4, 0)), "import b.Used\n"))),
                ),
            ),
        )
    }

    /** How many organize-imports commands the server got. */
    private var asks = 0

    /** Organizes [document]'s imports against a server whose answer to its [ask]th organize-imports command, from 1, is [answer]. */
    private suspend fun organizedWhenServer(sendsEdit: Boolean, answer: (ask: Int) -> CompletableFuture<Any>): TextDocument? {
        val server = OrganizingServer { if (sendsEdit) refusedEdits.refuse(ApplyWorkspaceEditParams(edit)); answer(++asks) }
        val lsp = LspCodeIntelligence.connected(LiveProcess(), server, requestTimeout = 5.seconds, refusedEdits = refusedEdits)
        return lsp.session { lsp.organizedImports(it, file, document) }
    }

    private fun error(code: Int): CompletableFuture<Any> =
        CompletableFuture.failedFuture(ResponseErrorException(ResponseError(code, "Kronstadt applies no edit a language server asks for", null)))

    @Test
    fun `the edit of a command answered 'edit not applied' after its edit was refused is the organized text`() = runTest {
        assertEquals(
            TextDocument("package a\n\nimport b.Used\n\nval x = Used\n"),
            organizedWhenServer(sendsEdit = true) { error(EDIT_NOT_APPLIED) },
        )
    }

    @Test
    fun `a command answered 'document changed' is asked again, and the next answer is the organized text`() = runTest {
        assertEquals(
            TextDocument("package a\n\nimport b.Used\n\nval x = Used\n"),
            organizedWhenServer(sendsEdit = true) { ask -> error(if (ask == 1) CONTENT_MODIFIED else EDIT_NOT_APPLIED) },
        )
        assertEquals(2, asks)
    }

    @Test
    fun `a command answered 'document changed' on every ask is no answer, after the last of 3 asks`() = runTest {
        assertNull(organizedWhenServer(sendsEdit = true) { error(CONTENT_MODIFIED) })
        assertEquals(3, asks)
    }

    @Test
    fun `a command answered 'edit not applied' without sending an edit is no answer`() = runTest {
        assertNull(organizedWhenServer(sendsEdit = false) { error(EDIT_NOT_APPLIED) })
    }

    private companion object {
        /** kotlin-lsp 271.3588.0's error code when the client didn't apply an edit made for the text it has. */
        const val EDIT_NOT_APPLIED = -32803

        /** LSP's `ContentModified`: kotlin-lsp 271.3588.0's error code when the edit was made for another version of the document. */
        const val CONTENT_MODIFIED = -32801
    }
}

/** A language server whose organize-imports command does [execute]; every document notification is ignored. */
private class OrganizingServer(private val execute: () -> CompletableFuture<Any>) : LanguageServer {
    override fun getTextDocumentService(): TextDocumentService = object : TextDocumentService {
        override fun didOpen(params: DidOpenTextDocumentParams) {}
        override fun didChange(params: DidChangeTextDocumentParams) {}
        override fun didClose(params: DidCloseTextDocumentParams) {}
        override fun didSave(params: DidSaveTextDocumentParams) {}
    }

    override fun getWorkspaceService(): WorkspaceService = object : WorkspaceService {
        override fun executeCommand(params: ExecuteCommandParams): CompletableFuture<Any> = execute()
        override fun didChangeConfiguration(params: DidChangeConfigurationParams) {}
        override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {}
    }

    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> = error("not stubbed")
    override fun shutdown(): CompletableFuture<Any> = CompletableFuture.completedFuture(null)
    override fun exit() {}
}
