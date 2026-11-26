package io.yamsergey.dta.studio.data

import junit.framework.TestCase

/** Feature 075 FR-005..007: the words the Data tab says, and the strip's actions by card. */
class DataCaptionsTest : TestCase() {
    fun `test the facts line has the right numbers and the read time`() {
        assertEquals("4 columns · 3 rows · read 10:58:12", DataCaptions.facts(4, 3, null, "10:58:12"))
        assertEquals("1 column · 1 row · read 10:58:12", DataCaptions.facts(1, 1, 1, "10:58:12"))
        assertEquals("4 columns · 100 of 1,204 rows · read 10:58:12", DataCaptions.facts(4, 100, 1204, "10:58:12"))
        assertEquals("2 columns · no rows · read 10:58:12", DataCaptions.facts(2, 0, 0, "10:58:12"))
    }

    fun `test preferences and folders count in their own nouns`() {
        assertEquals("6 keys · read 10:58:12", DataCaptions.keys(6, "10:58:12"))
        assertEquals("1 key · read 10:58:12", DataCaptions.keys(1, "10:58:12"))
        assertEquals("no keys · read 10:58:12", DataCaptions.keys(0, "10:58:12"))
        assertEquals("3 entries · read 10:58:12", DataCaptions.entries(3, "10:58:12"))
        assertEquals("1 entry · read 10:58:12", DataCaptions.entries(1, "10:58:12"))
    }

    fun `test stores found are said in the right number`() {
        assertEquals("1 store", DataCaptions.stores(1))
        assertEquals("8 stores", DataCaptions.stores(8))
        assertEquals("No stores found in this app.", DataCaptions.noStores)
    }

    fun `test the strip's actions follow the card shown`() {
        assertEquals(listOf("Read again"), DataCard.EMPTY.shown().map { it.second })
        assertEquals(
            listOf("Read again", "Run the query (Ctrl+Enter)", "Previous page", "Next page", "Add a row", "Delete the selected row…", "Save as CSV…"),
            DataCard.TABLE.shown().map { it.second },
        )
        assertEquals(listOf("Read again", "Add a key…", "Delete the selected key…"), DataCard.PREFS.shown().map { it.second })
        assertEquals(listOf("Read again", "New folder…", "Delete the selected entry…", "Upload a file…"), DataCard.FOLDER.shown().map { it.second })
        assertEquals(listOf("Read again", "Delete this file…", "Replace from a file…", "Save to a file…"), DataCard.FILE.shown().map { it.second })
        assertEquals(listOf("Read again", "Replace with JSON…"), DataCard.PROTO.shown().map { it.second })
    }

    fun `test a table opened in the grid is csv`() {
        assertEquals("id,title\r\n1,\"Milk, 2%\"\r\n2,\"say \"\"hi\"\"\"\r\n3,\r\n", DataCaptions.csv(listOf("id", "title"), listOf(listOf("1", "Milk, 2%"), listOf("2", "say \"hi\""), listOf("3", ""))))
    }
}
