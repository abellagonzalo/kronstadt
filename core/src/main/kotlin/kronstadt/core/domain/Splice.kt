package kronstadt.core.domain

/**
 * What an Operation does to a document's lines (ADR 0004): the [LineReplacement] it makes around a Symbol Span, or in a
 * whole file for an `edit_in` without a Symbol, or why an `edit_in` can't make it.
 */
public object Splice {
    /** What an Operation does: [Done], or one of the ways an `edit_in`'s `old` fails to point at one place. */
    public sealed interface Result {
        /** The Operation replaces [replacement]'s lines, which are what Validation and the result see as edited. */
        public data class Done(val replacement: LineReplacement) : Result

        /** `old` doesn't occur exactly once: [miss] says how often and where. */
        public data class NotExactlyOnce(val miss: Snippet.Miss) : Result

        /** `old` starts inside [line]'s (0-based) indentation: after some of its leading whitespace, not all of it. */
        public data class StartsInIndentation(val line: Int) : Result
    }

    /**
     * [operation] on the Symbol whose Symbol Span in [document] is [span]. A replace, insert or delete lays out its lines
     * around the span (see [SymbolSpan]), its code re-indented to the span's column. An `edit_in` replaces the one
     * occurrence of its `old` in the span with its `new` as written, and the whole span counts as edited. A [Create] has no
     * span.
     */
    public fun of(document: TextDocument, span: SymbolSpan, operation: Operation): Result {
        fun reindented(code: String) = FileLayout.of(document).reindent(code, FileLayout.indentOf(document.line(span.firstLine))).lines()
        val replacement = when (operation) {
            is Replace -> span.replacedBy(reindented(operation.code))
            is InsertBefore -> span.siblingBefore(reindented(operation.code))
            is InsertAfter -> span.siblingAfter(reindented(operation.code))
            is Delete -> span.deletion(document)
            is EditIn -> return editIn(document, span.firstLine..span.lastLine, operation) { span.firstLine..span.lastLine }
            is Create -> throw IllegalArgumentException("a create has no Symbol Span")
        }
        return Result.Done(replacement)
    }

    /**
     * An `edit_in` on [analysed]'s whole file: its `old` must occur once in the whole text. The lines replaced are the
     * innermost Symbol Span holding the lines it changes, as an `edit_in` on that Symbol would replace (#62, #129), or only
     * those lines if no Symbol Span holds them; they are what Validation and the result see as edited.
     */
    public fun inFile(analysed: AnalysedFile, operation: EditIn): Result {
        val document = analysed.document
        return when (val result = editIn(document, 0 until document.lineCount, operation) { it }) {
            is Result.Done -> Result.Done(narrowed(analysed, result.replacement))
            else -> result
        }
    }

    /** Whether [operation] is an insert whose code has no non-blank line (BlankCode): it would add nothing but blank lines. */
    public fun blankCode(operation: Operation): Boolean = when (operation) {
        is InsertBefore -> operation.code.isBlank()
        is InsertAfter -> operation.code.isBlank()
        else -> false
    }

    /**
     * Replaces the one occurrence of [operation]'s `old` within [scope] lines of [document] with its `new`, in the
     * [replaced] lines (given the occurrence's).
     */
    private fun editIn(document: TextDocument, scope: IntRange, operation: EditIn, replaced: (IntRange) -> IntRange): Result {
        val text = document.text
        val start = document.offsetOf(Position(scope.first, 0))
        val end = document.offsetOf(Position(scope.last, Int.MAX_VALUE))
        val match = when (val found = Snippet.find(document, operation.old, start until end)) {
            is Snippet.Match -> found.range
            is Snippet.Miss -> return Result.NotExactlyOnce(found)
        }
        val at = document.positionOf(match.first)
        if (FileLayout.isInsideIndent(document.line(at.line), at.character)) return Result.StartsInIndentation(at.line)
        val lines = replaced(at.line..document.positionOf(match.last + 1).line)
        val linesStart = document.offsetOf(Position(lines.first, 0))
        val linesEnd = document.offsetOf(Position(lines.last, Int.MAX_VALUE))
        val spliced = text.substring(linesStart, match.first) + operation.new + text.substring(match.last + 1, linesEnd)
        return Result.Done(LineReplacement(lines, spliced.lines()))
    }

    /**
     * [replacement] of [analysed]'s lines cut to the lines it changes, which may be none (a pure insertion), then widened to
     * the innermost Symbol Span holding the lines that must lie in one for it to count as that Symbol's edit, or none wider
     * if none holds them. The text it leaves is the same.
     *
     * Lines only inserted or deleted, where the other side is all shared lines, could as well be placed anywhere from the
     * earliest place the shared lines below them allow to the latest the shared lines above them allow: every such place
     * must lie in the span, and lines only inserted also the lines on both sides of them. They are placed at the latest, as
     * agents add code after the lines they quote.
     */
    private fun narrowed(analysed: AnalysedFile, replacement: LineReplacement): LineReplacement {
        val document = analysed.document
        val (lines, newLines) = replacement
        val before = lines.map(document::line)
        val shorter = minOf(before.size, newLines.size)
        val prefix = sharedLines(before, newLines, shorter)
        val suffix = sharedLines(before.asReversed(), newLines.asReversed(), shorter)
        val pure = prefix + suffix >= shorter
        val kept = if (pure) shorter - prefix else suffix
        val beforeEnd = before.size - kept
        val changed = (lines.first + prefix) until (lines.first + beforeEnd)
        val earliest = lines.first + if (pure) maxOf(0, shorter - suffix) else prefix
        // Lines outside the document (before the first, after the last) lie in no Symbol Span.
        val held = if (changed.isEmpty()) (earliest - 1)..changed.first else earliest until changed.last + 1
        val widened = analysed.innermostSpanHolding(held)?.let { it.firstLine..it.lastLine } ?: changed
        val written = newLines.subList(prefix, newLines.size - kept)
        return LineReplacement(
            widened,
            (widened.first until changed.first).map(document::line) + written + (changed.last + 1..widened.last).map(document::line),
        )
    }

    /** How many of the first [most] lines [a] and [b] share, from their start. */
    private fun sharedLines(a: List<String>, b: List<String>, most: Int): Int =
        (0 until most).firstOrNull { a[it] != b[it] } ?: most
}
