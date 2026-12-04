package dev.mutakt.selfaudit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.util.jar.JarFile;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Record the gate embedded in this runner, including when an inner fixture selects its own mutant. */
public final class RunnerGateObservation {
    private static final Set<String> recorded = ConcurrentHashMap.newKeySet();
    private static final Path directory = binding();

    private static Path binding() {
        try {
            Path code = Path.of(RunnerGateObservation.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            try (JarFile source = new JarFile(code.toFile())) {
                try (var stream = source.getInputStream(source.getJarEntry("META-INF/mutakt-runner-audit-path"))) {
                    return Path.of(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }

    private static void write(String event, int selection, String target) {
        if (!recorded.add(target + "\t" + event)) return;
        ProcessHandle process = ProcessHandle.current();
        long birth = process.info().startInstant().orElseThrow().toEpochMilli();
        Path file = directory.resolve(process.pid() + "-" + birth + ".tsv");
        String record = String.join("\t", event, Integer.toString(selection), Long.toString(process.pid()),
                System.getProperty("mutakt.mutant", ""), System.getenv().getOrDefault("MUTAKT_MUTANT", "")) + "\n";
        // Fixture processes may be terminated deliberately. A newly observed gate is flushed immediately.
        synchronized (RunnerGateObservation.class) {
            try {
                Files.writeString(file, record, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) { throw new IllegalStateException("Cannot record the runner's gate", e); }
        }
    }

    public static void hit(int index, String target) { write("hit", index, target); }
    public static void started(int selection, String target, String main) { write("start:" + main, selection, target); }
}
