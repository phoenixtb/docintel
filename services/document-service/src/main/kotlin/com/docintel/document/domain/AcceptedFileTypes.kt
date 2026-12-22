package com.docintel.document.domain

/**
 * The file types an upload may have, by the extension of its name, compared without case.
 *
 * The list is of what ingestion has a reader for. The ingestion suite proves txt, md, docx,
 * pdf, pptx and xlsx from upload to a cited answer, and the hard-page set csv; doc, rtf and odt
 * are accepted without such a proof. The web UI's upload form offers its own, shorter list.
 */
object AcceptedFileTypes {
    val EXTENSIONS: Set<String> = linkedSetOf("pdf", "docx", "doc", "txt", "csv", "md", "rtf", "odt", "pptx", "xlsx")

    /** The extension of [filename], lower case, without the dot; empty when it has none. */
    fun extensionOf(filename: String?): String =
        filename?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.let { name -> if ('.' in name) name.substringAfterLast('.').lowercase() else "" }
            ?: ""

    fun accepts(filename: String?): Boolean = extensionOf(filename) in EXTENSIONS

    /** The accepted extensions as a reader sees them: ".pdf, .docx, …". */
    fun described(): String = EXTENSIONS.joinToString(", ") { ".$it" }
}
