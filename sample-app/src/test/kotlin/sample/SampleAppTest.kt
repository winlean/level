package sample

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SampleAppTest {

    @Test
    fun `verified functions execute as expected`() = runBlocking {
        assertEquals("ok", fetchWithSafeCatch(false))
        assertNull(fetchWithSafeCatch(true))
        assertEquals("ok", fetchWithEnsureActive())
        assertEquals(33, safeSplit(100, 3))
    }
}
