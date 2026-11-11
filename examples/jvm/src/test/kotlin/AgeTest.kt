import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AgeTest {
    @Test fun adult() = assertTrue(isAdult(30))
}
