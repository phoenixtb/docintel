package com.docintel.document.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AcceptedFileTypesTest {

    @Test
    fun `accepts every listed type whatever the case of its extension`() {
        for (name in listOf("a.pdf", "a.docx", "a.doc", "a.txt", "a.csv", "a.md", "a.rtf", "a.odt", "a.pptx", "a.xlsx", "Deck.PPTX", "book.XlSx")) {
            assertTrue(AcceptedFileTypes.accepts(name), name)
        }
    }

    @Test
    fun `refuses other types, a name without an extension and no name`() {
        for (name in listOf("a.exe", "a.html", "a.ppt", "a.xls", "a.tar.gz", "pdf", "a.", ".", "", null)) {
            assertFalse(AcceptedFileTypes.accepts(name), "$name")
        }
    }

    @Test
    fun `the extension is the last one of the file name, not of a folder in the path`() {
        assertEquals("gz", AcceptedFileTypes.extensionOf("archive.tar.gz"))
        assertEquals("", AcceptedFileTypes.extensionOf("reports.v2/summary"))
        assertEquals("", AcceptedFileTypes.extensionOf("reports.v2\\summary"))
        assertEquals("pptx", AcceptedFileTypes.extensionOf("reports.v2/deck.pptx"))
    }

    @Test
    fun `the description lists the accepted types with their dots`() {
        assertEquals(".pdf, .docx, .doc, .txt, .csv, .md, .rtf, .odt, .pptx, .xlsx", AcceptedFileTypes.described())
    }
}
