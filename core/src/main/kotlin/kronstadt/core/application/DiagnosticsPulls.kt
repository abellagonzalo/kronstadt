package kronstadt.core.application

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kronstadt.core.domain.Diagnostic
import kronstadt.core.domain.TextDocument
import kronstadt.core.port.AnalysisSession
import java.nio.file.Path

/**
 * How many diagnostics pulls one round of Validation or of the collateral check has in flight at once (#225). kotlin-lsp
 * overlaps concurrent pulls only partly (#222: about 25-30% faster than one by one), runs with a 2 GB heap, and the
 * collateral check can pull up to [CollateralErrors.MAX_FILES] files, so a few at a time gain about as much as all of
 * them would, without loading the server with every file's analysis at once.
 */
internal const val MAX_CONCURRENT_PULLS = 4

/**
 * The diagnostics of each of [documents], in their order, pulled concurrently, at most [MAX_CONCURRENT_PULLS] at a time.
 * A file's diagnostics depend on the other files' text, and a pull syncs only its own file, so the caller first brings
 * every file of the round to the round's text. A failing pull fails the round and cancels the others.
 */
internal suspend fun AnalysisSession.diagnosticsOf(documents: List<Pair<Path, TextDocument>>): List<List<Diagnostic>> =
    coroutineScope {
        val permits = Semaphore(MAX_CONCURRENT_PULLS)
        documents.map { (file, document) -> async { permits.withPermit { diagnostics(file, document) } } }.awaitAll()
    }
