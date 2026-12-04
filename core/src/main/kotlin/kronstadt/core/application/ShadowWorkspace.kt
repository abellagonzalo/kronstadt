package kronstadt.core.application

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kronstadt.core.domain.Diagnostic
import kronstadt.core.domain.FileLayout
import kronstadt.core.domain.ImportDirective
import kronstadt.core.domain.Position
import kronstadt.core.domain.PreferredOverFunctions
import kronstadt.core.domain.Severity
import kronstadt.core.domain.AnalysedFile
import kronstadt.core.domain.SymbolCandidate
import kronstadt.core.domain.SymbolSpan
import kronstadt.core.domain.TextDocument
import kronstadt.core.domain.TextEdit
import kronstadt.core.domain.Validation
import kronstadt.core.domain.packageName
import kronstadt.core.port.AnalysisSession
import kronstadt.core.port.ContentHash
import kronstadt.core.port.FileStore
import kronstadt.core.port.HashedDocument
import kronstadt.core.port.WriteResult
import java.nio.file.Path
import kotlin.time.Duration

/**
 * The files one Edit touches, as the code intelligence sees them (ADR 0003), and the engine that applies the Edit's
 * Operations to them: it resolves Symbol Paths against the text earlier Operations left, replaces spans, validates
 * every touched file at once and writes them back all-or-nothing.
 *
 * It lives in the tool call's [AnalysisSession], which closes every document it opened when the call ends. A file is
 * read from disk the first time it's touched; that read is its base, which Validation compares with and whose hash
 * Write-back checks. A file the Edit creates has an empty base, and Write-back checks that it is still absent. The
 * changed files' base and current text are its [states]: every question that depends on other files' text is asked at
 * one of them, and every call of the Edit goes through [session], so they know each file's text.
 */
internal class ShadowWorkspace(
    private val files: FileStore,
    session: AnalysisSession,
    private val resolver: SymbolResolver,
    /** One budget for all of Validation's diagnostics: base and current text, across every touched file. */
    private val validationTimeout: Duration,
    /**
     * The content hash each of these files must still have on disk, null for one that must still be absent: those an
     * amended Rejected Edit read. One that differs fails the Edit as [Finished.ChangedOnDisk] (see [changedOnDisk]).
     */
    private val pinned: Map<Path, ContentHash?> = emptyMap(),
) : DocumentSource {
    /**
     * A touched file: its [base] as read from disk with the [baseHash] Write-back checks, its [current] text and the line
     * ranges edited in [current]. [isChanged] says whether the Edit changed the file at all, which [edited] can't: a
     * deletion or a move changes it but leaves no edited lines. A file the Edit creates has an
     * empty [base] and no [baseHash]: Write-back checks that it is still absent instead.
     */
    private class Touched(val base: TextDocument, val baseHash: ContentHash?) {
        var current: TextDocument = base
        val edited = mutableListOf<IntRange>()
        var isChanged = false

        /** Where Write-back moves the file to, if it is renamed. */
        var movedTo: Path? = null

        val isCreated: Boolean get() = baseHash == null
    }

    /** In the order the Edit first touched them. */
    private val touched = linkedMapOf<Path, Touched>()

    /** The Edit's base and current text of each file it changed, and the questions asked at one of them. */
    val states = EditStates(session) { changedFiles() }

    /** The tool call's session, through [states], so they know the text every call left each file at. */
    val session: AnalysisSession = states.session

    /** Each file the Edit changed so far, in the order it first touched them. */
    private fun changedFiles(): List<ChangedFile> =
        touched.filterValues { it.isChanged }.map { (file, it) -> ChangedFile(file, it.base, it.current, it.isCreated) }

    private suspend fun touch(file: Path): Touched? =
        touched[file] ?: readHashed(file)?.let { Touched(it.document, it.hash).also { touched[file] = it } }

    /** The pinned files read so far, whether or not they were found changed. */
    private val pinsRead = mutableSetOf<Path>()

    /** The first pinned file read with another hash than its pinned one, or that exists while pinned as absent. */
    private var changedPin: Path? = null

    /** [file] as on disk, checked against its pinned hash on its first read. */
    private suspend fun readHashed(file: Path): HashedDocument? {
        val read = files.readHashed(file)
        if (file in pinned && pinsRead.add(file) && read?.hash != pinned[file] && changedPin == null) changedPin = file
        return read
    }

    /**
     * The first pinned file found changed on disk so far, as shown; null if none was. An Operation that failed after one
     * was failed by it, since the Edit it amends was read before.
     */
    val changedOnDisk: String? get() = changedPin?.let(files::display)

    /** Why [create] made no file. */
    enum class NotCreated {
        /** The file exists on disk. */
        ON_DISK,

        /** An earlier Operation of this Edit created or touched it. */
        IN_EDIT,
    }

    /**
     * Adds [file], which mustn't exist, with [lines] joined by `\n` as its text: its base is empty, so every line is edited
     * and every error in it is new, and Write-back creates it only if it is still absent. Null once created.
     */
    suspend fun create(file: Path, lines: List<String>): NotCreated? {
        if (file in touched) return NotCreated.IN_EDIT
        if (readHashed(file) != null) return NotCreated.ON_DISK
        touched[file] = Touched(TextDocument(""), baseHash = null)
        replaceLines(file, 0..0, lines)
        return null
    }

    override suspend fun analysed(file: Path): AnalysedFile? {
        val document = touch(file)?.current ?: return null
        return analyse(file, document)
    }

    private suspend fun analyse(file: Path, document: TextDocument): AnalysedFile =
        session.analyse(files, file, document).also { analysedTexts[file to document.text] = it }

    /** Each file analysed so far, by file and exact text: a file's Symbols depend on its text alone. */
    private val analysedTexts = mutableMapOf<Pair<Path, String>, AnalysedFile>()

    /** [file] analysed with [document] as its text, unless it was before. */
    private suspend fun analysedAs(file: Path, document: TextDocument): AnalysedFile =
        analysedTexts[file to document.text] ?: analyse(file, document)

    /** The Edit's Collateral Errors, once Validation passed and before Write-back (see [CollateralCheck]), within [timeout]. */
    private suspend fun collateralErrors(timeout: Duration): CollateralErrors {
        return CollateralCheck(files, states, ::analysedAs, timeout).run(changedFiles())
    }

    /** Where an Operation's Symbol Path is in the Edit's current view of the project, or why it can't be targeted there. */
    sealed interface Located {
        /**
         * The Symbol at [canonical] and its [span] in [document], [file]'s current text. [preferred] is set when a bare
         * name chose it over same-named functions (ADR 0002).
         */
        data class Found(
            val file: Path,
            val document: TextDocument,
            val canonical: String,
            val span: SymbolSpan,
            val preferred: PreferredOverFunctions? = null,
        ) : Located

        /** Only ever an [OperationFailure.LookupFailed], [OperationFailure.NeedsFile] or [OperationFailure.RemovedEarlier]. */
        data class Failed(val failure: OperationFailure) : Located
    }

    /**
     * The Symbol [parsed] names in the Edit's current view of the project: in the text earlier Operations left, and in
     * files an earlier [create] made. A Symbol on disk that an earlier Operation removed or renamed fails as
     * [OperationFailure.RemovedEarlier].
     */
    suspend fun locate(parsed: ParsedLookup): Located {
        val path = parsed.file ?: return locateWithoutFile(parsed)
        val file = fileNamed(path).getOrElse { return Located.Failed(OperationFailure.LookupFailed(it)) }
        return resolve(file, parsed)
    }

    /** The file [path] names, as [FileStore.classify] finds it on disk, or one an earlier [create] of this Edit made. */
    suspend fun fileNamed(path: String): Outcome<Path> {
        val onDisk = files.classify(path)
        if (onDisk is Outcome.Failed && onDisk.failure is LookupFailure.FileNotFound) {
            val created = files.resolve(path)?.takeIf { current(it) != null }
            if (created != null) return Outcome.Ok(created)
        }
        return onDisk
    }

    /**
     * Where [parsed], which has no file, is. The project lookup sees only the disk, so its candidates in files this Edit has edited
     * give way to those in their current text ([findInEdited]). One candidate left is the target if the disk has it too,
     * else it needs its file; several are ambiguous. None leaves the disk lookup's answer: a Symbol it found in an edited
     * file, or in several that all were, is then said to be removed earlier.
     */
    private suspend fun locateWithoutFile(parsed: ParsedLookup): Located {
        val lookup = resolver.resolve(session, parsed)
        val onDisk: List<Pair<SymbolCandidate, Path?>> = when (lookup) {
            is Outcome.Ok -> listOf(lookup.value.let { it.analysed.candidate(it.node) to it.analysed.file })
            is Outcome.Failed -> when (val failure = lookup.failure) {
                is LookupFailure.Ambiguous -> failure.candidates.map { it to files.resolve(it.file) }
                is LookupFailure.NotFound -> emptyList()
                else -> return Located.Failed(OperationFailure.LookupFailed(failure))
            }
        }
        val candidates = onDisk.filterNot { (_, file) -> file != null && isChanged(file) }.map { it.first } + findInEdited(parsed)
        val candidate = candidates.singleOrNull()
        val file = when {
            candidates.size > 1 -> return Located.Failed(OperationFailure.LookupFailed(LookupFailure.Ambiguous(parsed.symbol, null, candidates)))
            candidate != null -> onDisk.firstOrNull { (shown, _) -> shown.file == candidate.file }?.second
                ?: return Located.Failed(OperationFailure.NeedsFile(parsed.symbol, candidates))
            lookup is Outcome.Ok -> lookup.value.analysed.file
            lookup is Outcome.Failed && lookup.failure is LookupFailure.NotFound -> return Located.Failed(OperationFailure.LookupFailed(lookup.failure))
            else -> return Located.Failed(
                removedEarlier(parsed, onDisk) ?: OperationFailure.LookupFailed(LookupFailure.NotFound(parsed.symbol, null, emptyList())),
            )
        }
        return resolve(file, parsed)
    }

    /**
     * The failure for [parsed] when earlier Operations removed or renamed it in every file of [onDisk], its matches on
     * disk, with close names in each file's current text. Null if there are none, or any is still there or unreadable.
     */
    private suspend fun removedEarlier(parsed: ParsedLookup, onDisk: List<Pair<SymbolCandidate, Path?>>): OperationFailure.RemovedEarlier? {
        val removals = onDisk.distinctBy { (shown, _) -> shown.file }.map { (_, file) ->
            val failed = file?.let { resolve(it, parsed) } as? Located.Failed ?: return null
            failed.failure as? OperationFailure.RemovedEarlier ?: return null
        }
        if (removals.isEmpty()) return null
        return OperationFailure.RemovedEarlier(parsed.symbol, removals.flatMap { it.files }, removals.flatMap { it.suggestions })
    }

    /** [file]'s current text, loading it from disk on first touch; null if there's no such file. */
    suspend fun current(file: Path): TextDocument? = touch(file)?.current

    /** Resolves [parsed] against [file]'s current text, loading the file from disk on first touch. */
    private suspend fun resolve(file: Path, parsed: ParsedLookup): Located {
        fun failed(failure: LookupFailure) = Located.Failed(OperationFailure.LookupFailed(failure))
        val resolution = resolver.resolveIn(this, file, parsed)
            ?: return failed(LookupFailure.FileNotFound(parsed.file ?: files.display(file)))
        val found = resolution.getOrElse { failure ->
            if (failure is LookupFailure.NotFound && inBase(file, parsed)) {
                return Located.Failed(OperationFailure.RemovedEarlier(parsed.symbol, listOf(files.display(file)), failure.suggestions))
            }
            return failed(failure)
        }
        val span = resolver.span(found).getOrElse { return failed(it) }
        return Located.Found(file, found.analysed.document, found.canonical, span, found.preferred)
    }

    /** Whether [parsed] resolves in [file] as read from disk, which differs from its current text only once edited. */
    private suspend fun inBase(file: Path, parsed: ParsedLookup): Boolean {
        val target = touched[file]?.takeIf { it.isChanged } ?: return false
        val base = DocumentSource { analyse(file, target.base) }
        val resolution = resolver.resolveIn(base, file, parsed)
        return !(resolution is Outcome.Failed && resolution.failure is LookupFailure.NotFound)
    }

    /** Whether an Operation of this Edit has changed [file], so that its current text, not the disk's, is what counts. */
    private fun isChanged(file: Path): Boolean = touched[file]?.isChanged == true

    /**
     * Where [parsed] is in the current text of the files this Edit has edited, in its package if it names one: what
     * a project-wide lookup, which sees only the disk, can't find.
     */
    private suspend fun findInEdited(parsed: ParsedLookup): List<SymbolCandidate> =
        touched.filterValues { it.isChanged }.keys.flatMap { file ->
            val current = touched.getValue(file).current
            val packageName = parsed.path.packageName
            if (packageName != null && current.packageName != packageName) return@flatMap emptyList()
            when (val resolution = resolver.resolveIn(this, file, parsed)) {
                is Outcome.Ok -> listOf(resolution.value.let { it.analysed.candidate(it.node) })
                is Outcome.Failed -> (resolution.failure as? LookupFailure.Ambiguous)?.candidates.orEmpty()
                null -> emptyList()
            }
        }

    /**
     * Replaces whole [lines] (0-based; empty to insert before `lines.first`) of [file]'s current text with [newLines],
     * already laid out for the file. Edited ranges below the splice move with it; ones it overlaps merge into the new
     * range.
     */
    fun replaceLines(file: Path, lines: IntRange, newLines: List<String>) {
        val target = checkNotNull(touched[file]) { "$file was never resolved in this Shadow Workspace" }
        target.current = target.current.replaceLines(lines, newLines, FileLayout.of(target.current).lineSeparator)
        target.isChanged = true
        val written = lines.first until lines.first + newLines.size
        val shift = newLines.size - lines.count()
        var merged = written
        val kept = target.edited.mapNotNull { range ->
            when {
                range.last < lines.first -> range
                range.first > lines.last -> (range.first + shift)..(range.last + shift)
                else -> {
                    merged = minOf(merged.first, range.first)..maxOf(merged.last, range.last + shift)
                    null
                }
            }
        }
        target.edited.clear()
        target.edited += (kept + listOf(merged)).filterNot { it.isEmpty() }.sortedBy { it.first }
    }

    /**
     * Applies [edits] to [file]'s current text at once, each against the text before any of them and none overlapping;
     * the lines they touch count as edited. [file] must have been touched (see [current]).
     */
    fun applyEdits(file: Path, edits: List<TextEdit>) {
        for (edit in edits.sortedByDescending { it.range.start }) {
            val document = checkNotNull(touched[file]) { "$file was never touched in this Shadow Workspace" }.current
            val lines = edit.range.start.line..edit.range.end.line
            val linesStart = document.offsetOf(Position(lines.first, 0))
            val linesEnd = document.offsetOf(Position(lines.last, Int.MAX_VALUE))
            val text = document.text
            val spliced = text.substring(linesStart, document.offsetOf(edit.range.start)) + edit.newText +
                text.substring(document.offsetOf(edit.range.end), linesEnd)
            replaceLines(file, lines, spliced.lines())
        }
    }

    /** Write-back moves [file] to [target], loading it from disk on first touch. False if there's no such file. */
    suspend fun move(file: Path, target: Path): Boolean {
        val moved = touch(file) ?: return false
        moved.movedTo = target
        moved.isChanged = true
        return true
    }

    /** How [finish] treats the change: which imports its cleanup may remove, how Validation reads base messages, and whether to look for Collateral Errors. */
    class Policy(
        /** Of a file's base imports, those the cleanup may remove if the change made them unused (see [removeImportsMadeUnused]). */
        val eligible: (file: Path, imports: Set<ImportDirective>) -> Set<ImportDirective>,
        /** Whether an import whose name the current code still refers to counts as used without asking (see [removeImportsMadeUnused]). */
        val referredIsUsed: Boolean,
        /** The budget for looking for Collateral Errors once Validation passed; null not to look. Running out of it never fails the change. */
        val collateralTimeout: Duration? = null,
        /** Rewrites a base diagnostic's message as it would read after the change (see [validate]). */
        val inBase: (String) -> String = { it },
    )

    /** What [finish] made of the change. */
    sealed interface Finished {
        /**
         * Every edited file was written: what each looks like now, with the imports the cleanup removed from it and those it
         * kept unchecked, in the order the change touched them, and its [collateral] errors if [Policy.collateralTimeout] asked.
         */
        data class Written(val files: List<EditedFile>, val collateral: CollateralErrors?) : Finished

        /** Validation found new errors, so nothing was written; [bases] are the content hashes of every file read, null for a created one. */
        data class Rejected(val failure: ValidationFailure.Rejected, val bases: Map<Path, ContentHash?>) : Finished

        /** Validation's diagnostics took longer than its timeout; nothing was written. */
        data object TimedOut : Finished

        /** Write-back didn't write every file. */
        data class WriteBackFailed(val failure: WriteBackFailure) : Finished

        /** Pinned [file] changed on disk since the Edit it amends read it; nothing was written. */
        data class ChangedOnDisk(val file: String) : Finished
    }

    /**
     * Finishes the change, once its Operations are applied: checks that no pinned file changed on disk, the ones it never
     * read included; removes the imports it made unused ([Policy.eligible], [Policy.referredIsUsed]); validates every edited
     * file, as cleaned ([Policy.inBase]); then, only if Validation passed, looks for Collateral Errors if the [policy] asks
     * and writes every edited file back.
     */
    suspend fun finish(policy: Policy): Finished {
        for (file in pinned.keys - pinsRead) readHashed(file)
        changedOnDisk?.let { return Finished.ChangedOnDisk(it) }
        val cleanup = removeImportsMadeUnused(states, changedFiles(), ::replaceLines, validationTimeout, policy.referredIsUsed, policy.eligible)
        val removed = cleanup.removed.mapKeys { files.display(it.key) }
        val unchecked = cleanup.unchecked.mapKeys { files.display(it.key) }
        val passed = when (val validated = validate(policy.inBase)) {
            is Validated.Passed -> validated
            is Validated.Failed -> return when (val failure = validated.failure) {
                is ValidationFailure.Rejected -> Finished.Rejected(failure, touched.mapValues { it.value.baseHash })
                ValidationFailure.TimedOut -> Finished.TimedOut
            }
        }
        val collateral = policy.collateralTimeout?.let { collateralErrors(it) }
        writeBack()?.let { return Finished.WriteBackFailed(it) }
        val written = passed.files.map { it.copy(importsRemoved = removed[it.file].orEmpty(), importsUnchecked = unchecked[it.file].orEmpty()) }
        return Finished.Written(written, collateral)
    }

    private sealed interface Validated {
        /** No errors were introduced; what each touched file looks like now, in the order the Edit touched them. */
        data class Passed(val files: List<EditedFile>) : Validated
        data class Failed(val failure: ValidationFailure) : Validated
    }

    /**
     * Errors the Edit introduced, across every touched file: each file's base diagnostics against its current text's,
     * preferring those on its edited lines. A file's diagnostics depend on the other files' text, so every base is pulled
     * at the base Edit State, and every current one at the current one. [inBase]
     * rewrites a base diagnostic's message as it would read after the Edit (e.g. with a renamed Symbol's new name), so a
     * message that merely quotes the change isn't taken for a new error. Diagnostics the build never reports (see
     * [Validation.isSpurious]) are left out of both. All diagnostics share one [validationTimeout].
     */
    private suspend fun validate(inBase: (String) -> String): Validated {
        val edited = touched.filterValues { it.isChanged }.entries.toList()
        val pulled = withTimeoutOrNull(validationTimeout) {
            // A created file had no errors before the Edit.
            val before = states.atBase { diagnostics(edited.map { (file, it) -> file to it.base }) }.mapIndexed { i, diagnostics ->
                val (file, it) = edited[i]
                if (it.isCreated) emptyList() else Validation.withoutSpurious(file, diagnostics).map { d -> d.copy(message = inBase(d.message)) }
            }
            val after = states.atCurrent { diagnostics(edited.map { (file, it) -> file to it.current }) }
                .mapIndexed { i, diagnostics -> Validation.withoutSpurious(edited[i].key, diagnostics) }
            val analysed = edited.map { (file, it) -> analysedAs(file, it.current) }
            Triple(before, analysed, after)
        } ?: return Validated.Failed(ValidationFailure.TimedOut)
        val (before, analysed, after) = pulled
        val checked = edited.mapIndexed { i, (_, touched) -> Checked(touched, analysed[i], before[i], after[i]) }
        val newErrors = checked.flatMap { file -> file.newErrors.map(file::problem) }
        if (newErrors.isNotEmpty()) return Validated.Failed(ValidationFailure.Rejected(newErrors))
        return Validated.Passed(checked.map { it.report() })
    }

    /** One edited file during Validation, [analysed] at its current text, with its diagnostics [before] and [after] the Edit. */
    private class Checked(
        private val touched: Touched,
        private val analysed: AnalysedFile,
        private val before: List<Diagnostic>,
        private val after: List<Diagnostic>,
    ) {
        val newErrors = Validation.introduced(before, after, Severity.ERROR, touched.edited)

        /** The file's top-most Symbols that lie within an edited range, new warnings and the errors it already had. */
        fun report(): EditedFile {
            val resulting = analysed.nodes.filter { node ->
                val lines = analysed.listedLines(node)
                touched.edited.any { lines.first >= it.first && lines.last <= it.last }
            }
            val topMost = resulting.filter { node -> resulting.none { it.symbol in node.ancestors } }
            val newWarnings = Validation.introduced(before, after, Severity.WARNING, touched.edited)
            val preexistingErrors = Validation.preexisting(before, after, Severity.ERROR, touched.edited)
            return EditedFile(
                file = analysed.shown,
                symbols = topMost.map { node -> analysed.listing(node).let { EditedSymbol(it.path.toString(), it.firstLine, it.lastLine) } },
                newWarnings = newWarnings.take(MAX_WARNINGS).map(::problem),
                moreWarnings = maxOf(newWarnings.size - MAX_WARNINGS, 0),
                preexistingErrors = preexistingErrors.take(MAX_WARNINGS).map(::problem),
                morePreexistingErrors = maxOf(preexistingErrors.size - MAX_WARNINGS, 0),
                created = touched.isCreated,
            )
        }

        /** [diagnostic], attributed to the innermost Symbol whose range holds it. */
        fun problem(diagnostic: Diagnostic): Problem = problem(analysed, diagnostic)
    }

    /**
     * Write-back of every edited file, all-or-nothing as far as it can be: every hash, that every created file is still
     * absent, and that no file is moved onto an existing one, is checked before anything is written; then each file is
     * written (a moved one at its new path, its old one deleted; a created one with its missing parent directories),
     * then the code intelligence is told each file written in place is saved. Null once every file is written. A write
     * that fails after others succeeded leaves those on disk (ADR 0003, Consequences); one that fails first throws.
     */
    private suspend fun writeBack(): WriteBackFailure? {
        val edited = touched.filterValues { it.isChanged }
        for ((file, it) in edited) {
            // A created file has no base hash, so this also checks that it is still absent.
            if (files.readHashed(file)?.hash != it.baseHash) return WriteBackFailure.ChangedOnDisk(files.display(file))
            val target = it.movedTo ?: continue
            if (files.read(target) != null) return WriteBackFailure.TargetExists(files.display(file), files.display(target))
        }
        val written = mutableListOf<Path>()
        try {
            for ((file, it) in edited) {
                val target = it.movedTo
                val reason = try {
                    val baseHash = it.baseHash
                    val result = when {
                        baseHash == null -> files.writeIfAbsent(file, it.current)
                        target == null -> files.writeIfUnchanged(file, baseHash, it.current)
                        else -> files.moveIfUnchanged(file, baseHash, target, it.current)
                    }
                    when (result) {
                        WriteResult.Written -> null
                        WriteResult.ChangedOnDisk -> if (written.isEmpty()) return WriteBackFailure.ChangedOnDisk(files.display(file)) else CHANGED_ON_DISK
                        WriteResult.TargetExists -> if (written.isEmpty()) {
                            return WriteBackFailure.TargetExists(files.display(file), files.display(checkNotNull(target)))
                        } else {
                            TARGET_EXISTS
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Before anything is written, a failed write is an ordinary failure: nothing to report as partial.
                    if (written.isEmpty()) throw e
                    e.message ?: e.toString()
                }
                if (reason != null) return WriteBackFailure.PartiallyWritten(written.map(files::display), files.display(file), reason)
                written.add(file)
            }
            return null
        } finally {
            // A moved file is gone from where the code intelligence has it open; closing it hands it to the file watcher.
            written.filter { touched.getValue(it).movedTo == null }.forEach { session.writtenBack(it, touched.getValue(it).current) }
        }
    }

    private companion object {
        const val MAX_WARNINGS = 5
        const val CHANGED_ON_DISK = "changed on disk since read"
        const val TARGET_EXISTS = "its new path already exists"
    }
}

/** [diagnostic] in [analysed], attributed to the innermost Symbol whose range holds it. */
internal fun problem(analysed: AnalysedFile, diagnostic: Diagnostic): Problem {
    val start = diagnostic.range.start
    val enclosing = analysed.nodes.filter { start in it.symbol.range }.maxByOrNull { it.ancestors.size }
    return Problem(
        file = analysed.shown,
        symbol = enclosing?.let { analysed.path(it).toString() },
        line = start.line + 1,
        message = diagnostic.message,
        source = analysed.document.line(start.line).trim(),
    )
}
