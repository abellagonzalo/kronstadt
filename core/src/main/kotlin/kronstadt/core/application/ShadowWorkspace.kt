package kronstadt.core.application

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kronstadt.core.domain.Diagnostic
import kronstadt.core.domain.FileLayout
import kronstadt.core.domain.ImportDirective
import kronstadt.core.domain.Position
import kronstadt.core.domain.Severity
import kronstadt.core.domain.AnalysedFile
import kronstadt.core.domain.TextDocument
import kronstadt.core.domain.TextEdit
import kronstadt.core.domain.Validation
import kronstadt.core.port.AnalysisSession
import kronstadt.core.port.CodeIntelligence
import kronstadt.core.port.ContentHash
import kronstadt.core.port.FileStore
import kronstadt.core.port.HashedDocument
import kronstadt.core.port.WriteResult
import java.nio.file.Path
import kotlin.time.Duration

/**
 * The files one Edit touches, as the code intelligence sees them (ADR 0003), and the engine that applies the Edit's
 * Operations to them: it replaces spans, validates every touched file at once and writes them back all-or-nothing. It is
 * also the view [SymbolResolver] looks the Edit's Symbol Paths up in, with the text earlier Operations left (see
 * [DocumentSource]).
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

    /** The file [path] names, as [FileStore.classify] finds it on disk, or one an earlier [create] of this Edit made. */
    override suspend fun kotlinFile(path: String): Outcome<Path> {
        val onDisk = files.classify(path)
        if (onDisk is Outcome.Failed && onDisk.failure is LookupFailure.FileNotFound) {
            val created = files.resolve(path)?.takeIf { current(it) != null }
            if (created != null) return Outcome.Ok(created)
        }
        return onDisk
    }

    override suspend fun base(file: Path): AnalysedFile? {
        val target = touched[file]?.takeIf { it.isChanged } ?: return null
        return analyse(file, target.base)
    }

    override fun changed(): List<Path> = touched.filterValues { it.isChanged }.keys.toList()

    /** [file]'s current text, loading it from disk on first touch; null if there's no such file. */
    suspend fun current(file: Path): TextDocument? = touch(file)?.current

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
     * preferring those on its edited lines. A file's diagnostics depend on the other files' text, so every current one is
     * pulled at the current Edit State, then every base one at the base Edit State. Validation compares only the errors and
     * warnings a file has now, so only a file with one of them now has its base pulled (#231): any other file, and a created
     * one, which had nothing before the Edit, gets no base diagnostics, and when no file has one the base is never switched
     * to. [inBase] rewrites a base diagnostic's message as it would read after the Edit (e.g. with a renamed Symbol's new
     * name), so a message that merely quotes the change isn't taken for a new error. Diagnostics the build never reports
     * (see [Validation.isSpurious]) are left out of both. All diagnostics share one [validationTimeout].
     */
    private suspend fun validate(inBase: (String) -> String): Validated {
        val edited = touched.filterValues { it.isChanged }.entries.toList()
        val pulled = withTimeoutOrNull(validationTimeout) {
            val after = states.atCurrent { diagnostics(edited.map { (file, it) -> file to it.current }) }
                .mapIndexed { i, diagnostics -> Validation.withoutSpurious(edited[i].key, diagnostics) }
            val analysed = edited.map { (file, it) -> analysedAs(file, it.current) }
            val needingBase = edited.indices.filter { i -> !edited[i].value.isCreated && after[i].any { it.severity in COMPARED_SEVERITIES } }
            val pulledAtBase = needingBase.zip(states.atBase { diagnostics(needingBase.map { i -> edited[i].key to edited[i].value.base }) }).toMap()
            val before = edited.indices.map { i ->
                Validation.withoutSpurious(edited[i].key, pulledAtBase[i].orEmpty()).map { d -> d.copy(message = inBase(d.message)) }
            }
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

    companion object {
        private const val MAX_WARNINGS = 5
        private const val CHANGED_ON_DISK = "changed on disk since read"
        private const val TARGET_EXISTS = "its new path already exists"

        /** The severities Validation compares: a file with neither now needs no base diagnostics. */
        private val COMPARED_SEVERITIES = setOf(Severity.ERROR, Severity.WARNING)

        /**
         * Opens the tool call's session (see [CodeIntelligence.session]) and runs [block] on a Shadow Workspace over it, so
         * a use case never binds the untracked session: it can only call [session], which keeps the Edit States right
         * about each file's text. Tests build a Shadow Workspace over a session they hold themselves.
         */
        suspend fun <T> open(
            intelligence: CodeIntelligence,
            files: FileStore,
            validationTimeout: Duration,
            pinned: Map<Path, ContentHash?> = emptyMap(),
            block: suspend (ShadowWorkspace) -> T,
        ): T = intelligence.session { session -> block(ShadowWorkspace(files, session, validationTimeout, pinned)) }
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
