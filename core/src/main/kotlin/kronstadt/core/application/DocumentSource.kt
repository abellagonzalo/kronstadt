package kronstadt.core.application

import kronstadt.core.domain.AnalysedFile
import kronstadt.core.domain.TextDocument
import kronstadt.core.port.AnalysisSession
import kronstadt.core.port.FileStore
import java.nio.file.Path

/** [file] with [document] as its text, analysed in this session. */
internal suspend fun AnalysisSession.analyse(files: FileStore, file: Path, document: TextDocument): AnalysedFile =
    AnalysedFile(file, files.display(file), document, documentSymbols(file, document))

/** [file] as read from [files], analysed in this session; null if it doesn't exist. */
internal suspend fun AnalysisSession.analyse(files: FileStore, file: Path): AnalysedFile? =
    files.read(file)?.let { analyse(files, file, it) }

/**
 * The view [SymbolResolver] looks Symbol Paths up in: the disk for read tools, the Shadow Workspace for an Edit or a
 * rename, whose touched files are as earlier Operations left them and every other file as it is on disk.
 */
internal interface DocumentSource {
    /** The Kotlin file in the project that the agent's [path] names, if this view has it (see [FileStore.classify]). */
    suspend fun kotlinFile(path: String): Outcome<Path>

    /** [file] as this view has it, analysed; null if it doesn't exist. */
    suspend fun analysed(file: Path): AnalysedFile?

    /** [file] as read from disk, analysed, if this view changed it; null if it didn't. */
    suspend fun base(file: Path): AnalysedFile?

    /** The files this view changed from the disk, in the order it first touched them. */
    fun changed(): List<Path>

    companion object {
        /** The files as read from [files], analysed in [session], each once. */
        fun disk(files: FileStore, session: AnalysisSession): DocumentSource = object : DocumentSource {
            private val analysed = mutableMapOf<Path, AnalysedFile?>()

            override suspend fun kotlinFile(path: String) = files.classify(path)

            override suspend fun analysed(file: Path) = analysed.getOrPut(file) { session.analyse(files, file) }

            override suspend fun base(file: Path): AnalysedFile? = null

            override fun changed(): List<Path> = emptyList()
        }
    }
}
