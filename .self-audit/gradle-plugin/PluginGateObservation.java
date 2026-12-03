package dev.mutakt.selfaudit;

import java.nio.file.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Writes one idempotent witness per reached gate across worker, TestKit and nested Gradle JVMs. */
public final class PluginGateObservation {
    private static final Set<Integer> SEEN = Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    private PluginGateObservation() {}

    public static void hit(int id, String directory) {
        if (!SEEN.add(id)) return;
        try {
            Files.createFile(Paths.get(directory).resolve(Integer.toString(id)));
        } catch (FileAlreadyExistsException alreadyReportedByAnotherProcess) {
            // A distinct class loader or process already exercised the same gate in this invocation.
        } catch (IOException failure) {
            throw new IllegalStateException("MUTAKT_SELF_AUDIT_OBSERVATION_FAILED", failure);
        }
    }
}
