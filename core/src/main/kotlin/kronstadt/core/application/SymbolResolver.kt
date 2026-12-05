package kronstadt.core.application

import kronstadt.core.domain.AnalysedFile
import kronstadt.core.domain.PreferredOverFunctions
import kronstadt.core.domain.Suggestions
import kronstadt.core.domain.SymbolCandidate
import kronstadt.core.domain.SymbolLocation
import kronstadt.core.domain.SymbolPath
import kronstadt.core.domain.SymbolSearch
import kronstadt.core.domain.SymbolSpan
import kronstadt.core.domain.SymbolTree
import kronstadt.core.domain.packageName
import kronstadt.core.port.AnalysisSession
import kronstadt.core.port.CodeIntelligence
import kronstadt.core.port.FileStore
import java.nio.file.Path

/**
 * A Symbol Path as the agent passed it, parsed: [symbol] as written, its [path], and the [file] to look in, if any.
 * Only [SymbolResolver.parse] makes one, so a package prefix never comes with a file.
 */
internal data class ParsedLookup(val symbol: String, val path: SymbolPath, val file: String?)

/**
 * The one lookup module every tool that accepts a Symbol Path goes through (ADR 0002): [parse] the path, [resolve] it
 * to exactly one Symbol, in a given file or, without one, project-wide, then, if the tool needs it, its [span]. Each
 * step answers a [LookupFailure] when it can't.
 *
 * It never waits for the project index: a tool that resolves project-wide awaits readiness once, up front.
 */
internal class SymbolResolver(
    private val files: FileStore,
    private val intelligence: CodeIntelligence,
) {
    /**
     * A resolved Symbol: its [node] in [analysed], whose canonical path is [path]. [preferred] is set when a bare name
     * chose it, a non-function, over same-named functions beside it (ADR 0002).
     */
    data class Found(
        val analysed: AnalysedFile,
        val node: SymbolTree.Node,
        val path: SymbolPath,
        val preferred: PreferredOverFunctions? = null,
    ) {
        val canonical: String get() = path.toString()
    }

    /**
     * Resolves [parsed] in its file or, without one, project-wide, narrowed to its package if it has one, in [source], the
     * view to look it up in: the disk if null, else the Shadow Workspace. A Symbol on disk that the view removed or renamed
     * fails as [LookupFailure.RemovedEarlier].
     */
    suspend fun resolve(session: AnalysisSession, parsed: ParsedLookup, source: DocumentSource? = null): Outcome<Found> {
        val disk = DocumentSource.disk(files, session)
        val view = source ?: disk
        val path = parsed.file ?: return resolveWithoutFile(parsed, disk, view)
        val file = view.kotlinFile(path).getOrElse { return Outcome.Failed(it) }
        return resolveIn(view, file, parsed)
    }

    /** The file [path] names, as [source] has it, analysed; the disk if [source] is null. */
    suspend fun file(session: AnalysisSession, path: String, source: DocumentSource? = null): Outcome<AnalysedFile> {
        val view = source ?: DocumentSource.disk(files, session)
        val file = view.kotlinFile(path).getOrElse { return Outcome.Failed(it) }
        return view.analysed(file)?.let { Outcome.Ok(it) } ?: Outcome.Failed(LookupFailure.FileNotFound(path))
    }

    /** Resolves [parsed] in [file] as [view] has it; removed earlier if it was in the text [view] changed. */
    private suspend fun resolveIn(view: DocumentSource, file: Path, parsed: ParsedLookup): Outcome<Found> {
        val analysed = view.analysed(file) ?: return Outcome.Failed(LookupFailure.FileNotFound(parsed.file ?: files.display(file)))
        return when (val resolution = analysed.resolve(parsed.path)) {
            is AnalysedFile.Resolution.Found -> Outcome.Ok(Found(analysed, resolution.node, resolution.path, resolution.preferred))
            is AnalysedFile.Resolution.Ambiguous ->
                Outcome.Failed(LookupFailure.Ambiguous(parsed.symbol, analysed.shown, resolution.candidates))
            is AnalysedFile.Resolution.NotFound -> Outcome.Failed(
                if (inBase(view, file, parsed)) {
                    LookupFailure.RemovedEarlier(parsed.symbol, listOf(analysed.shown), resolution.suggestions)
                } else {
                    LookupFailure.NotFound(parsed.symbol, analysed.shown, resolution.suggestions)
                },
            )
        }
    }

    /** Whether [parsed] resolves in [file] as read from disk, if [view] changed it. */
    private suspend fun inBase(view: DocumentSource, file: Path, parsed: ParsedLookup): Boolean {
        val base = view.base(file) ?: return false
        return base.resolve(parsed.path) !is AnalysedFile.Resolution.NotFound
    }

    /**
     * Where [parsed], which has no file, is in [view]. The project-wide lookup reads only the [disk], as the index sees only
     * it, so its candidates in files [view] changed give way to those in their current text ([findInChanged]). One candidate
     * left is the target if the disk has it too, else it needs its file; several are ambiguous. None leaves the disk
     * lookup's answer: a Symbol it found in a changed file, or in several that all were, is then removed earlier.
     */
    private suspend fun resolveWithoutFile(parsed: ParsedLookup, disk: DocumentSource, view: DocumentSource): Outcome<Found> {
        val lookup = resolveProjectWide(parsed, disk)
        val onDisk: List<Pair<SymbolCandidate, Path?>> = when (lookup) {
            is Outcome.Ok -> listOf(lookup.value.let { it.analysed.candidate(it.node) to it.analysed.file })
            is Outcome.Failed -> when (val failure = lookup.failure) {
                is LookupFailure.Ambiguous -> failure.candidates.map { it to files.resolve(it.file) }
                is LookupFailure.NotFound -> emptyList()
                else -> return lookup
            }
        }
        val changed = view.changed()
        val candidates = onDisk.filterNot { (_, file) -> file != null && file in changed }.map { it.first } + findInChanged(parsed, view)
        val candidate = candidates.singleOrNull()
        val file = when {
            candidates.size > 1 -> return Outcome.Failed(LookupFailure.Ambiguous(parsed.symbol, null, candidates))
            candidate != null -> onDisk.firstOrNull { (shown, _) -> shown.file == candidate.file }?.second
                ?: return Outcome.Failed(LookupFailure.NeedsFile(parsed.symbol, candidates))
            lookup is Outcome.Ok -> lookup.value.analysed.file
            lookup is Outcome.Failed && lookup.failure is LookupFailure.NotFound -> return lookup
            else -> return Outcome.Failed(removedEarlier(parsed, onDisk, view) ?: LookupFailure.NotFound(parsed.symbol, null, emptyList()))
        }
        return resolveIn(view, file, parsed)
    }

    /**
     * The failure for [parsed] when [view] removed or renamed it in every file of [onDisk], its matches on disk, with close
     * names in each file's current text. Null if there are none, or any is still there or unreadable.
     */
    private suspend fun removedEarlier(
        parsed: ParsedLookup,
        onDisk: List<Pair<SymbolCandidate, Path?>>,
        view: DocumentSource,
    ): LookupFailure.RemovedEarlier? {
        val removals = onDisk.distinctBy { (shown, _) -> shown.file }.map { (_, file) ->
            val failed = file?.let { resolveIn(view, it, parsed) } as? Outcome.Failed ?: return null
            failed.failure as? LookupFailure.RemovedEarlier ?: return null
        }
        if (removals.isEmpty()) return null
        return LookupFailure.RemovedEarlier(parsed.symbol, removals.flatMap { it.files }, removals.flatMap { it.suggestions })
    }

    /**
     * Where [parsed] is in the current text of the files [view] changed, in its package if it names one: what a
     * project-wide lookup, which sees only the disk, can't find.
     */
    private suspend fun findInChanged(parsed: ParsedLookup, view: DocumentSource): List<SymbolCandidate> =
        view.changed().flatMap { file ->
            val current = view.analysed(file) ?: return@flatMap emptyList()
            if (!inPackage(current, parsed.path)) return@flatMap emptyList()
            when (val resolution = current.resolve(parsed.path)) {
                is AnalysedFile.Resolution.Found -> listOf(current.candidate(resolution.node))
                is AnalysedFile.Resolution.Ambiguous -> resolution.candidates
                is AnalysedFile.Resolution.NotFound -> emptyList()
            }
        }

    /** The Symbol Span of [found], whole lines a replace or delete acts on, unless its range can't be trusted. */
    fun span(found: Found): Outcome<SymbolSpan> = when (val computation = found.analysed.span(found.node)) {
        is SymbolSpan.Computation.Computed -> Outcome.Ok(computation.span)
        SymbolSpan.Computation.OutOfSync -> Outcome.Failed(LookupFailure.OutOfSync(found.canonical, found.analysed.shown))
        is SymbolSpan.Computation.SharedLine ->
            Outcome.Failed(LookupFailure.SharedLine(found.canonical, found.analysed.shown, computation.line + 1))
    }

    /**
     * `workspace/symbol` only supplies candidate files: kotlin-lsp's index is lossy, so each candidate is resolved
     * through its own `documentSymbol` tree. A search that may have left out a symbol of that exact name resolves nothing.
     *
     * The outermost indexed segment is searched first: its search is cheaper than the leaf's for a common member name,
     * and every file declaring the whole path declares it too. If that search is incomplete or its files hold no match,
     * the leaf is searched as if alone, so a path the leaf finds still resolves (#215).
     */
    private suspend fun resolveProjectWide(parsed: ParsedLookup, disk: DocumentSource): Outcome<Found> {
        val symbol = parsed.path
        // Constructors and unnamed companions aren't indexed under those names; the class before them is.
        val indexed = symbol.segments.map { it.name }.filter { it !in UNINDEXED_NAMES }
        val leaf = indexed.lastOrNull() ?: return Outcome.Failed(LookupFailure.NotFound(parsed.symbol, null, emptyList()))
        val analysed: suspend (Path) -> AnalysedFile? = { file -> disk.analysed(file) }

        val outer = indexed.first()
        if (outer != leaf) {
            val search = intelligence.workspaceSymbols(outer)
            // Not a miss: the index said nothing at all, and the leaf, a commoner name, would hardly answer sooner.
            if (search.completeness == SymbolSearch.Completeness.TIMED_OUT) {
                return Outcome.Failed(LookupFailure.SearchTimedOut(parsed.symbol, outer))
            }
            if (search.completeness != SymbolSearch.Completeness.INCOMPLETE) {
                val matches = matchesIn(search.symbols, outer, symbol, analysed)
                if (matches.isNotEmpty()) return outcomeOf(parsed, matches)
            }
        }

        val search = intelligence.workspaceSymbols(leaf)
        // Not a miss: the index said nothing at all, so neither "not found" nor suggestions would be true.
        if (search.completeness == SymbolSearch.Completeness.TIMED_OUT) {
            return Outcome.Failed(LookupFailure.SearchTimedOut(parsed.symbol, leaf))
        }
        // A file the index left out may declare the name too: resolving from the rest would pick one (ADR 0002).
        if (search.completeness == SymbolSearch.Completeness.INCOMPLETE) {
            return Outcome.Failed(LookupFailure.TooManyDeclarations(parsed.symbol, leaf))
        }
        val hits = search.symbols.filter { AnalysedFile.isKotlin(it.file) }
        val matches = matchesIn(hits, leaf, symbol, analysed)
        if (matches.isNotEmpty()) return outcomeOf(parsed, matches)
        return Outcome.Failed(LookupFailure.NotFound(parsed.symbol, null, suggestionsProjectWide(symbol, leaf, hits, analysed)))
    }

    /** Every match of [symbol] in the Kotlin files the index found declaring exactly [query], among [hits]. */
    private suspend fun matchesIn(
        hits: List<SymbolLocation>,
        query: String,
        symbol: SymbolPath,
        analysed: suspend (Path) -> AnalysedFile?,
    ): List<Found> =
        hits.filter { it.name == query && AnalysedFile.isKotlin(it.file) }.map { it.file }.distinct().sorted().flatMap { file ->
            val candidate = analysed(file)?.takeIf { inPackage(it, symbol) } ?: return@flatMap emptyList()
            when (val resolution = candidate.resolve(symbol)) {
                is AnalysedFile.Resolution.Found -> listOf(Found(candidate, resolution.node, resolution.path, resolution.preferred))
                is AnalysedFile.Resolution.Ambiguous -> resolution.matches.map { Found(candidate, it, candidate.path(it)) }
                is AnalysedFile.Resolution.NotFound -> emptyList()
            }
        }

    /** One match resolves [parsed]; several are ambiguous. */
    private fun outcomeOf(parsed: ParsedLookup, matches: List<Found>): Outcome<Found> =
        if (matches.size == 1) {
            Outcome.Ok(matches.single())
        } else {
            Outcome.Failed(LookupFailure.Ambiguous(parsed.symbol, null, matches.map { it.analysed.candidate(it.node) }))
        }

    /**
     * Close names for [symbol], which matched nothing project-wide: they live in the files the index found for names
     * like [query] ([hits] and more), closest first. The index matches substrings, not typos, so a prefix of the name is
     * looked up too. Suggestions are hints, not resolutions, so a search that may be incomplete still supplies them.
     */
    private suspend fun suggestionsProjectWide(
        symbol: SymbolPath,
        query: String,
        hits: List<SymbolLocation>,
        analysed: suspend (Path) -> AnalysedFile?,
    ): List<SymbolCandidate> {
        val prefix = query.take(maxOf(MIN_PREFIX, query.length / 2))
        val similar = hits + if (prefix != query) intelligence.workspaceSymbols(prefix).symbols.filter { AnalysedFile.isKotlin(it.file) } else emptyList()
        val suggestionFiles = similar.sortedBy { Suggestions.distance(it.name.lowercase(), query.lowercase()) }
            .map { it.file }.distinct().take(Suggestions.MAX)
        val wanted = symbol.segments.last().name.lowercase()
        // Outside the wanted package too, so a wrong package still finds the Symbol.
        val unscoped = if (symbol.packageName == null) symbol else symbol.copy(anchored = false, packageName = null)
        val suggestions = suggestionFiles.flatMap { file ->
            val candidate = analysed(file) ?: return@flatMap emptyList()
            val nodes = when (val resolution = candidate.resolve(unscoped)) {
                is AnalysedFile.Resolution.NotFound -> resolution.close
                is AnalysedFile.Resolution.Found -> listOf(resolution.node)
                is AnalysedFile.Resolution.Ambiguous -> resolution.matches
            }
            nodes.map { candidate.suggestion(it, unscoped) to Suggestions.distance(wanted, it.symbol.name.lowercase()) }
        }.sortedBy { (_, distance) -> distance }.map { (suggestion, _) -> suggestion }
        return suggestions.take(Suggestions.MAX)
    }

    private fun inPackage(analysed: AnalysedFile, symbol: SymbolPath) =
        symbol.packageName == null || analysed.document.packageName == symbol.packageName

    companion object {
        private val UNINDEXED_NAMES = setOf("constructor", "Companion")
        private const val MIN_PREFIX = 3

        /**
         * Parses [symbol], to be looked up in [file] or, without one, project-wide. A package prefix narrows a
         * project-wide lookup only: with a file it is an [LookupFailure.InvalidPath].
         */
        fun parse(file: String?, symbol: String): Outcome<ParsedLookup> {
            val path = SymbolPath.parse(symbol).getOrElse { return Outcome.Failed(LookupFailure.InvalidPath(symbol, it.message.orEmpty())) }
            if (file != null && path.packageName != null) {
                return Outcome.Failed(LookupFailure.InvalidPath(symbol, "a package prefix is only for paths without a file; drop it or the file"))
            }
            return Outcome.Ok(ParsedLookup(symbol, path, file))
        }
    }
}

/**
 * The Kotlin file in the project that the agent's [path] names, if it exists: the one place these checks run, in this
 * order, for every tool that takes a file.
 */
internal suspend fun FileStore.classify(path: String): Outcome<Path> {
    val file = resolve(path) ?: return Outcome.Failed(LookupFailure.OutsideProject(path))
    if (!AnalysedFile.isKotlin(file)) return Outcome.Failed(LookupFailure.NotKotlin(path))
    if (read(file) == null) return Outcome.Failed(LookupFailure.FileNotFound(path))
    return Outcome.Ok(file)
}
