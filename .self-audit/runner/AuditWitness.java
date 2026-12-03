package audit.external;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

/** Records the selection from the worker's actual runtime without implementing its verdict. */
public final class AuditWitness implements LauncherSessionListener {
    @Override public void launcherSessionOpened(LauncherSession session) {
        String path = System.getProperty("mutakt.audit.attestation");
        if (path == null) return;
        try {
            ClassLoader tests = Thread.currentThread().getContextClassLoader();
            Class<?> runner = Class.forName("dev.mutakt.runner.MutationRunner", false, tests);
            Class<?> runtime = Class.forName("dev.mutakt.runtime.MutantSwitch", true, runner.getClassLoader());
            String active = (String)runtime.getMethod("getActiveMutant").invoke(null);
            URI location = runner.getProtectionDomain().getCodeSource().getLocation().toURI();
            String record = String.join("\t", active, System.getProperty("mutakt.mutant",""),
                    System.getenv().getOrDefault("MUTAKT_MUTANT",""), String.valueOf(ProcessHandle.current().pid()),
                    Path.of(location).toRealPath().toString(), System.getProperty("mutakt.selfRunner",""))+"\n";
            Path target=Path.of(path);
            Files.createDirectories(target.getParent());
            Files.writeString(target,record,StandardCharsets.UTF_8,StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot attest actual mutation runtime",e);
        }
    }
}
