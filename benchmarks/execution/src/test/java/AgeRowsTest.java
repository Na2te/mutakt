import static org.junit.Assert.assertTrue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.BitSet;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.AfterClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@RunWith(Parameterized.class)
public class AgeRowsTest {
    private static final int ROWS = Integer.getInteger("bench.rows");
    private static final BitSet visited = new BitSet();
    private final int row;

    public AgeRowsTest(int row, String label) { this.row = row; }

    @Parameterized.Parameters(name = "{1}")
    public static List<Object[]> rows() {
        String longLabel = "a".repeat(Integer.getInteger("bench.labelLength"));
        return IntStream.range(0, ROWS).mapToObj(i ->
            new Object[] { i, "adult age case " + i + (i == 0 ? longLabel : "") }
        ).collect(Collectors.toList());
    }

    @Test public void adult() {
        visited.set(row);
        assertTrue(AgeKt.isAdult(19 + row % 80));
    }

    @AfterClass public static void completed() throws Exception {
        assertTrue("missing parameter rows", visited.nextClearBit(0) == ROWS && visited.cardinality() == ROWS);
        record("matrix", visited.cardinality());
    }

    static void record(String suite, int count) throws Exception {
        Path dir = Path.of(System.getProperty("bench.witness"));
        String run = System.getProperty("mutakt.runId");
        Files.writeString(dir.resolve(run + "." + suite), System.getProperty("mutakt.mutant") + "\n" + count,
            StandardOpenOption.CREATE_NEW);
    }
}
