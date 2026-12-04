package kronstadt.core.application

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kronstadt.core.domain.CodeSymbol
import kronstadt.core.domain.Definition
import kronstadt.core.domain.Diagnostic
import kronstadt.core.domain.ImportDirective
import kronstadt.core.domain.ImportUsage
import kronstadt.core.domain.Position
import kronstadt.core.domain.Rename
import kronstadt.core.domain.RenamePreparation
import kronstadt.core.domain.SourceLocation
import kronstadt.core.domain.TextDocument
import kronstadt.core.port.AnalysisSession
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/**
 * How many diagnostics pulls one question at an Edit State has in flight at once (#225). kotlin-lsp overlaps concurrent
 * pulls only partly (#222: about 25-30% faster than one by one), runs with a 2 GB heap, and the collateral check can pull
 * up to [CollateralErrors.MAX_FILES] files, so a few at a time gain about as much as all of them would, without loading
 * the server with every file's analysis at once.
 */
internal const val MAX_CONCURRENT_PULLS = 4

/**
 * An Edit's two Edit States, and the questions asked at one of them (#243). A file's diagnostics, Unused Imports,
 * references and definitions depend on the text of the other open documents, so a question at the base ([atBase]) or at
 * the current text ([atCurrent]) is answered only once every file the Edit changed, [edited] as the Edit has them now, is
 * at that text in the code intelligence. A created file's base is empty, so other files don't see its declarations there.
 *
 * Every call of the Edit's session goes through [session], which tracks the text each call left each file at: whatever
 * analysing or asking moved, a question re-syncs only the edited files that aren't at its state, and none when all are.
 * Callers never sync files themselves, nor rely on the state an earlier question left the session in.
 */
internal class EditStates(
    session: AnalysisSession,
    private val edited: () -> List<ChangedFile>,
) {
    /** Each file's text as the last call of [session] about it left it in the code intelligence. */
    private val synced = ConcurrentHashMap<Path, String>()

    /** The Edit's session: every call through it is tracked. */
    val session: AnalysisSession = Tracking(session)

    /** [block]'s questions, each answered with every edited file at its base text. */
    suspend fun <T> atBase(block: suspend At.() -> T): T = At { it.base }.block()

    /** [block]'s questions, each answered with every edited file at its current text. */
    suspend fun <T> atCurrent(block: suspend At.() -> T): T = At { it.current }.block()

    /**
     * Questions at one Edit State. A question about an edited file takes its text at that state; any other file, the
     * text the caller gives it.
     */
    inner class At internal constructor(
        /** An edited file's text at this state. */
        private val textAtState: (ChangedFile) -> TextDocument,
    ) {
        /**
         * The diagnostics of each of [documents], in their order, pulled concurrently, at most [MAX_CONCURRENT_PULLS] at a
         * time, once every edited file is at this state: a pull syncs only its own file. A failing pull fails the
         * question and cancels the others. No file is synced when there is nothing to pull.
         */
        suspend fun diagnostics(documents: List<Pair<Path, TextDocument>>): List<List<Diagnostic>> {
            if (documents.isEmpty()) return emptyList()
            val texts = bringAll(except = null)
            documents.forEach { (file, document) -> checkAtState(texts, file, document) }
            return coroutineScope {
                val permits = Semaphore(MAX_CONCURRENT_PULLS)
                documents.map { (file, document) -> async { permits.withPermit { session.diagnostics(file, document) } } }.awaitAll()
            }
        }

        /** Which of [among], imports of the edited [file], are Unused Imports at this state (see [AnalysisSession.unusedImports]). */
        suspend fun unusedImports(file: Path, among: Set<ImportDirective>, budget: Duration): ImportUsage {
            val texts = bringAll(except = file)
            val document = checkNotNull(texts[file]) { "$file isn't edited" }
            return session.unusedImports(file, document, among, budget)
        }

        /** The Usages of the Symbol named at [position] in [document], [file]'s text at this state. */
        suspend fun references(file: Path, document: TextDocument, position: Position): List<SourceLocation> {
            checkAtState(bringAll(except = file), file, document)
            return session.references(file, document, position)
        }

        /** Where the name at [position] in [document], [file]'s text at this state, is declared. */
        suspend fun definition(file: Path, document: TextDocument, position: Position): List<Definition> {
            checkAtState(bringAll(except = file), file, document)
            return session.definition(file, document, position)
        }

        /**
         * Brings every edited file but [except], which the question about it syncs itself, to this state, unless it is
         * there already. Its text at this state, by file.
         */
        private suspend fun bringAll(except: Path?): Map<Path, TextDocument> {
            val texts = edited().associate { it.file to textAtState(it) }
            texts.forEach { (file, text) -> if (file != except && synced[file] != text.text) session.documentSymbols(file, text) }
            return texts
        }

        private fun checkAtState(texts: Map<Path, TextDocument>, file: Path, document: TextDocument) {
            val text = texts[file] ?: return
            check(text.text == document.text) { "$file asked about at another text than its Edit State's" }
        }
    }

    /**
     * [delegate], noting the text each call syncs its file to. A call that fails, or is cancelled, may or may not have
     * synced its file, so the file's text is then unknown, and the next question syncs it.
     */
    private inner class Tracking(private val delegate: AnalysisSession) : AnalysisSession {
        private suspend fun <T> syncing(file: Path, document: TextDocument, call: suspend () -> T): T {
            val answer = try {
                call()
            } catch (e: Throwable) {
                synced.remove(file)
                throw e
            }
            synced[file] = document.text
            return answer
        }

        override suspend fun documentSymbols(file: Path, document: TextDocument): List<CodeSymbol> =
            syncing(file, document) { delegate.documentSymbols(file, document) }

        override suspend fun diagnostics(file: Path, document: TextDocument): List<Diagnostic> =
            syncing(file, document) { delegate.diagnostics(file, document) }

        override suspend fun references(file: Path, document: TextDocument, position: Position): List<SourceLocation> =
            syncing(file, document) { delegate.references(file, document, position) }

        override suspend fun definition(file: Path, document: TextDocument, position: Position): List<Definition> =
            syncing(file, document) { delegate.definition(file, document, position) }

        override suspend fun prepareRename(file: Path, document: TextDocument, position: Position): RenamePreparation =
            syncing(file, document) { delegate.prepareRename(file, document, position) }

        override suspend fun rename(file: Path, document: TextDocument, position: Position, newName: String): Rename =
            syncing(file, document) { delegate.rename(file, document, position, newName) }

        override suspend fun unusedImports(file: Path, document: TextDocument, among: Set<ImportDirective>, budget: Duration): ImportUsage =
            syncing(file, document) { delegate.unusedImports(file, document, among, budget) }

        override suspend fun writtenBack(file: Path, document: TextDocument) =
            syncing(file, document) { delegate.writtenBack(file, document) }
    }
}
