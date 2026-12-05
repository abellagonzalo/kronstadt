package kronstadt.core.application

import kronstadt.core.domain.ImportDirective
import kronstadt.core.domain.TextDocument
import kronstadt.core.domain.imports
import kronstadt.core.domain.namesInCode
import kronstadt.core.domain.removingImports
import java.nio.file.Path
import kotlin.time.Duration

/**
 * Removes from each of the [edited] files the imports the change made unused (ADR 0004), through [replaceLines]: those the code
 * intelligence finds to be Unused Imports in the file's current text and used in its base, among those [eligible] keeps
 * of the file's base imports. Being unsure keeps an import either way, and lists it as unchecked: undecided in the
 * current text counts as used, unless the base shows it was already unused, and undecided in the base as maybe already
 * unused, e.g. in a base that didn't compile (#193). Each of a file's questions has the whole [budget], so a file whose
 * checks are slow can't leave the others without an answer (#209). Shared by Edit and RenameSymbol.
 *
 * If [referredIsUsed], an import whose name the file's current code still refers to, even as a member or an extension
 * after a `.`, counts as used without asking (#224): most Edits leave every import's name in the file, and asking costs a
 * round-trip each. A name shadowing its unused import only keeps that import. An import used only through an operator or
 * a convention (`getValue` through `by`) has no name in the code, so it is still asked about. With nothing left to ask
 * about in any file, nothing is asked. A rename asks about only the imports kotlin-lsp's answer dropped, and one of
 * those whose name is still referred to is mostly one a renamed member now shadows, so it doesn't skip them.
 *
 * A file's imports can depend on another edited file, so the change is judged as a whole (#138): the current text's
 * questions are asked at the current Edit State, and the base's at the base one (see [EditStates]). Only a file with
 * suspects is asked about at its base, so most Edits take no second round-trip.
 */
internal suspend fun removeImportsMadeUnused(
    states: EditStates,
    edited: List<ChangedFile>,
    replaceLines: (file: Path, lines: IntRange, newLines: List<String>) -> Unit,
    budget: Duration,
    referredIsUsed: Boolean,
    eligible: (file: Path, imports: Set<ImportDirective>) -> Set<ImportDirective>,
): ImportsMadeUnused {
    // Only an import the base had can have been used before.
    val asked = edited.map { EditedTexts(it.file, it.base, it.current) }.mapNotNull { texts ->
        val among = eligible(texts.file, texts.baseImports).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val unreferred = if (!referredIsUsed) among else {
            val referred = texts.current.namesInCode(afterDot = true)
            among.filterTo(mutableSetOf()) { it.importedName !in referred }
        }
        unreferred.takeIf { it.isNotEmpty() }?.let { texts to it }
    }
    if (asked.isEmpty()) return ImportsMadeUnused()
    val suspected = states.atCurrent {
        asked.mapNotNull { (texts, among) ->
            val now = unusedImports(texts.file, among, budget)
            Suspected(texts, now.unused.intersect(among), now.undecided.intersect(among)).takeIf { it.suspects.isNotEmpty() || it.undecided.isNotEmpty() }
        }
    }
    // Most changes stop here, with no second round-trip.
    if (suspected.isEmpty()) return ImportsMadeUnused()
    val atBase = states.atBase { suspected.map { unusedImports(it.texts.file, it.suspects + it.undecided, budget) } }
    val removed = mutableMapOf<Path, List<String>>()
    val unchecked = mutableMapOf<Path, List<String>>()
    for ((suspect, before) in suspected.zip(atBase)) {
        val (texts, suspects, undecided) = suspect
        val kept = suspects.intersect(before.undecided) + (undecided - before.unused)
        if (kept.isNotEmpty()) unchecked[texts.file] = texts.baseImports.filter { it in kept }.map { it.text }
        val removal = texts.current.removingImports(before.usedAmong(suspects)) ?: continue
        replaceLines(texts.file, removal.replacement.lines, removal.replacement.newLines)
        removed[texts.file] = removal.removed.map { it.text }
    }
    return ImportsMadeUnused(removed, unchecked)
}

/**
 * What [removeImportsMadeUnused] did, by file: the imports it [removed], and those it kept [unchecked], for want of an
 * answer about them in time, each in the file's order.
 */
internal data class ImportsMadeUnused(
    val removed: Map<Path, List<String>> = emptyMap(),
    val unchecked: Map<Path, List<String>> = emptyMap(),
)

/** An edited [file]'s [base] and [current] text, and the imports its base had, [baseImports]. */
private class EditedTexts(val file: Path, val base: TextDocument, val current: TextDocument) {
    val baseImports: Set<ImportDirective> = base.imports.toSet()
}

/**
 * An edited file's [texts], the imports in it the change may have made unused, [suspects]: unused at its current text,
 * and those it may have but there is no answer about, [undecided].
 */
private data class Suspected(val texts: EditedTexts, val suspects: Set<ImportDirective>, val undecided: Set<ImportDirective>)
