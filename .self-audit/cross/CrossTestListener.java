package audit.cross;

import java.nio.file.*;
import java.security.*;
import java.util.HexFormat;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.launcher.*;

/** Correlate nested test JVMs with the actual JUnit parameter invocation in the TestKit worker. */
public final class CrossTestListener implements TestExecutionListener {
    public void executionStarted(TestIdentifier id) { observe(id,"start"); }
    public void executionFinished(TestIdentifier id, TestExecutionResult result) { observe(id,result.getStatus().name()); }
    private static void observe(TestIdentifier id,String event) {
        if (!id.isTest() || !id.getUniqueId().contains("dev.mutakt.gradle.ModuleWithoutTestsTest")) return;
        try {
            var type=Class.forName("dev.mutakt.gradle.ModuleWithoutTestsTest",false,Thread.currentThread().getContextClassLoader());
            var hash=MessageDigest.getInstance("SHA-256");
            try(var in=type.getResourceAsStream("/dev/mutakt/gradle/ModuleWithoutTestsTest.class")) {
                String digest=HexFormat.of().formatHex(hash.digest(in.readAllBytes()));
                String row=String.join("\t",event,Long.toString(System.currentTimeMillis()),id.getDisplayName(),id.getUniqueId(),digest);
                Files.writeString(Path.of(System.getProperty("mutakt.cross.invocations")),row+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
            }
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
