package example.mutakt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgeTest {
    @Test fun adult() {
        assertEquals("example.mutakt", BuildConfig.LIBRARY_PACKAGE_NAME)
        assertTrue(isAdult(30))
    }
}
