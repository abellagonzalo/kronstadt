package kronstadt.core.domain

/**
 * Whole [lines] of a [TextDocument] (zero-based, inclusive; empty to insert before `lines.first`) and the [newLines] that
 * take their place, without line breaks, as [TextDocument.replaceLines] takes them: how an Operation, or adding or removing
 * imports, lays out its change.
 */
public data class LineReplacement(val lines: IntRange, val newLines: List<String>)
