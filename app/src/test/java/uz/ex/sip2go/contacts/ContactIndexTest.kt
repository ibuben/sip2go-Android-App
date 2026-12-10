package uz.ex.sip2go.contacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContactIndexTest {
    private fun index(vararg entries: Pair<String, String>) = ContactLookup.Index(
        entries.mapIndexed { i, (digits, name) ->
            ContactLookup.Index.Entry(digits, ContactMatch(name, i + 1L))
        },
    )

    @Test
    fun exactMatch() {
        assertEquals("Ali", index("998901234567" to "Ali").find("998901234567")?.name)
    }

    @Test
    fun incomingWithCountryCodeMatchesLocalContact() {
        assertEquals("Ali", index("901234567" to "Ali").find("998901234567")?.name)
    }

    @Test
    fun localIncomingMatchesContactWithCountryCode() {
        assertEquals("Ali", index("998901234567" to "Ali").find("901234567")?.name)
    }

    @Test
    fun shortNumbersOnlyMatchExactly() {
        val idx = index("101" to "Reception", "1101" to "Other")
        assertEquals("Reception", idx.find("101")?.name)
        assertNull(idx.find("01"))
    }

    @Test
    fun differentNumbersWithSameTailDoNotMatch() {
        assertNull(index("998911234567" to "Ali").find("998901234567"))
    }
}
