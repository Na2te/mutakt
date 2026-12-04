import java.nio.file.Path;
import java.util.Collection;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.opentest4j.AssertionFailedError;
import org.opentest4j.ValueWrapper;
import dev.mutakt.runtime.MutantSwitch;

class RunnerOracle {
    static String printable(ValueWrapper wrapper) {
        Object value = wrapper.getEphemeralValue();
        if (value instanceof Collection<?>) {
            return ((Collection<?>) value).stream().map(String::valueOf).sorted()
                    .collect(java.util.stream.Collectors.joining(","));
        }
        return wrapper.getStringRepresentation();
    }
    static Path location(String name) throws Exception {
        return Path.of(Class.forName(name).getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
    }
    public static void main(String[] args) throws Exception {
        System.out.println("selection=" + MutantSwitch.getActiveMutant());
        System.out.println("production=" + location(args[2]));
        System.out.println("tests=" + location(args[0]));
        var selector = args.length == 4 && args[3].equals("no-args")
                ? DiscoverySelectors.selectMethod(args[0], args[1])
                : DiscoverySelectors.selectMethod(args[0], args[1], "java.io.File");
        var request = LauncherDiscoveryRequestBuilder.request().selectors(selector).build();
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        var summary = listener.getSummary();
        System.out.println("outcome=" + summary.getTestsSucceededCount() + "/" + summary.getTestsFailedCount());
        if (summary.getTestsFoundCount() != 1 || summary.getTestsStartedCount() != 1
                || summary.getTestsSkippedCount() != 0 || summary.getTestsAbortedCount() != 0) System.exit(2);
        for (var failure : summary.getFailures()) {
            System.out.println("id=" + failure.getTestIdentifier().getUniqueId());
            System.out.println("exception=" + failure.getException().getClass().getName());
            if (failure.getException() instanceof AssertionFailedError) {
                var error = (AssertionFailedError) failure.getException();
                System.out.println("expected=" + (error.isExpectedDefined() ? printable(error.getExpected()) : "<undefined>"));
                System.out.println("actual=" + (error.isActualDefined() ? printable(error.getActual()) : "<undefined>"));
                System.out.println("message=" + error.getMessage().replace('\r', ' ').replace('\n', ' '));
            }
        }
        if (summary.getTestsFailedCount() != 0) System.exit(1);
    }
}
