package dev.mutakt.runtime;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

class StartupSelectionTest {
    @Test
    void aWarmedGateObservesChangesFromAnotherThread(@TempDir File directory) throws Exception {
        String classpath = location(Probe.class) + File.pathSeparator + location(MutantSwitch.class);
        for (String startup : new String[] {"", ":app#3"}) {
            File log = new File(directory, "probe.log");
            List<String> command = new ArrayList<>();
            command.add(new File(System.getProperty("java.home"), "bin/java").getPath());
            String coverageAgent = System.getProperty("mutakt.testCoverageAgent");
            if (coverageAgent != null) command.add(coverageAgent);
            command.addAll(List.of("-Xbatch", "-Dmutakt.mutant=" + startup, "-cp", classpath, Probe.class.getName(), startup));
            Process child = new ProcessBuilder(command)
                    .redirectErrorStream(true).redirectOutput(log).start();
            if (!child.waitFor(30, TimeUnit.SECONDS)) {
                child.destroyForcibly().waitFor();
                fail("timed out waiting for selector change in a fresh JVM");
            }
            assertEquals(0, child.exitValue(), Files.readString(log.toPath()));
        }
    }

    private static File location(Class<?> type) throws Exception {
        return new File(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Own JVM so the startup selection can first be used in JIT-compiled code before any setter runs. */
    public static class Probe {
        private static boolean selected() {
            return MutantSwitch.isGeneratedMutantActive(":app", 3);
        }

        public static void main(String[] args) throws Exception {
            String startup = args[0];
            boolean enabled = !startup.isEmpty();
            CountDownLatch ready = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread reader = new Thread(() -> {
                try {
                    int hits = 0;
                    for (int i = 0; i < 1_000_000; i++) if (selected()) hits++;
                    if (hits != (enabled ? 1_000_000 : 0)) throw new AssertionError("incorrect startup gate");
                    if (!startup.equals(MutantSwitch.getActiveMutant())) throw new AssertionError("incorrect startup ID");
                    if (MutantSwitch.isGeneratedMutantActive(new String(":app"), 3) != enabled ||
                            MutantSwitch.isGeneratedMutantActive(null, -1) ||
                            MutantSwitch.isGeneratedMutantActive(":other", 3)) throw new AssertionError("incorrect module match");
                    ready.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (selected() == enabled) {
                        if (System.nanoTime() >= deadline) throw new AssertionError("still reading startup selection");
                    }
                } catch (Throwable problem) {
                    failure.set(problem);
                    ready.countDown();
                }
            });
            reader.start();
            ready.await();
            MutantSwitch.setActiveMutant(enabled ? ":other#3" : ":app#3");
            reader.join();
            if (failure.get() != null) throw new AssertionError(failure.get());
            if (MutantSwitch.hasActiveMutant(":app") == enabled) throw new AssertionError("incorrect active module");
            MutantSwitch.setActiveMutant(startup);
            if (selected() != enabled) throw new AssertionError("could not restore startup ID");
            MutantSwitch.setActiveMutant(":app#4");
            if (selected() || !MutantSwitch.isMutantActive(":app", 4)) throw new AssertionError("stale mutant index");
        }
    }
}
