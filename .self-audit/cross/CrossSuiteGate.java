package audit.cross;

import java.nio.file.*;
import java.security.*;
import java.util.*;

/** A fresh test JVM reads its runner selection once, independently of the consuming project's own mutant. */
public final class CrossSuiteGate {
    private static final int selected;
    private static final Set<String> observed;
    private static final Path evidence;
    static {
        try (var stream=CrossSuiteGate.class.getResourceAsStream("/audit-cross.properties")) {
            var cfg=new Properties();
            cfg.load(stream);
            Path root=Path.of(cfg.getProperty("root"));
            String[] trial=Files.readString(root.resolve("selection.tsv")).strip().split("\t");
            selected=Integer.parseInt(trial[1]);
            observed=Set.of(cfg.getProperty("observed").split(","));
            var process=ProcessHandle.current();
            long birth=process.info().startInstant().orElseThrow().toEpochMilli();
            evidence=root.resolve(trial[0]).resolve("forks").resolve(process.pid()+"-"+birth+".tsv");
            Path jar=Path.of(CrossSuiteGate.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar));
            var hex=new StringBuilder();
            for(byte b:digest) hex.append(String.format("%02x",b));
            String workspace=Path.of(System.getProperty("user.dir")).getFileName().toString();
            Files.writeString(evidence,String.join("\t","start",Long.toString(System.currentTimeMillis()),trial[0],trial[1],hex.toString(),workspace)+"\n",StandardOpenOption.CREATE_NEW);
        } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }
    public static void started() { }
    public static boolean hasActiveMutant(String module) {
        if (!module.equals(":runner")) throw new IllegalArgumentException(module);
        return selected>=0;
    }
    public static boolean isGeneratedMutantActive(String module,int index) {
        if (!module.equals(":runner")) throw new IllegalArgumentException(module);
        if (observed.contains(Integer.toString(index))) {
            try { Files.writeString(evidence,"gate\t"+index+"\t"+(selected==index)+"\n",StandardOpenOption.APPEND); }
            catch (Exception e) { throw new IllegalStateException(e); }
        }
        return selected==index;
    }
}
