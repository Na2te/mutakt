import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.TestMethodOrder;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class OrderedTest {
    private static int step;

    @Test @Order(1) void first() { assertEquals(0, step++); }

    @TestFactory @Order(2) List<DynamicTest> generated() {
        return List.of(
            DynamicTest.dynamicTest("following first", () -> assertEquals(1, step++)),
            DynamicTest.dynamicTest("following dynamic sibling", () -> assertEquals(2, step++))
        );
    }

    @Test @Tag("excluded") void excluded() { fail("tag filter was lost"); }

    @AfterAll static void completed() throws Exception {
        assertEquals(3, step);
        AgeRowsTest.record("ordered", step);
    }
}
