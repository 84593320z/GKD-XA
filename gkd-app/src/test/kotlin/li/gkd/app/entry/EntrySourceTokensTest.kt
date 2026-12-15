package li.gkd.app.entry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EntrySourceTokensTest {
    @Test fun issuedNonceCanOnlyBeConsumedOnce() {
        val nonce = EntrySourceTokens.issue("backup")
        assertEquals("backup", EntrySourceTokens.consume(nonce))
        assertNull(EntrySourceTokens.consume(nonce))
    }

    @Test fun unknownOrNullNonceCannotResolveSource() {
        assertNull(EntrySourceTokens.consume(null))
        assertNull(EntrySourceTokens.consume("not-issued"))
    }

    @Test fun eachIssueProducesDistinctNonce() {
        assertNotEquals(EntrySourceTokens.issue("one"), EntrySourceTokens.issue("two"))
    }
}
