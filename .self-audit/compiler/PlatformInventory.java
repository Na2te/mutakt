import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/** Observe exact Jupiter IDs and platform-disabled cases in the genuine compiled tests. */
public class PlatformInventory {
    public static void main(String[] arguments) throws Exception {
        List<DiscoverySelector> selectors = Files.readAllLines(Path.of(arguments[0])).stream()
                .<DiscoverySelector>map(DiscoverySelectors::selectClass).toList();
        var request = LauncherDiscoveryRequestBuilder.request().selectors(selectors).build();
        Map<String,String> states = new TreeMap<>();
        var observer = new TestExecutionListener() {
            @Override public void executionSkipped(TestIdentifier test, String reason) {
                if (test.isTest()) states.put(test.getUniqueId(), "SKIPPED");
            }
            @Override public void executionFinished(TestIdentifier test, TestExecutionResult result) {
                if (test.isTest() || result.getStatus() != TestExecutionResult.Status.SUCCESSFUL) {
                    states.put(test.getUniqueId(), result.getStatus().name());
                }
            }
        };
        LauncherFactory.create().execute(request, observer);
        List<String> output = new ArrayList<>();
        output.add("id\tstate");
        states.forEach((id,status) -> output.add(id+"\t"+status));
        Files.write(Path.of(arguments[1]), output);
    }
}
