package mutaktaudit;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import org.jetbrains.org.objectweb.asm.ClassReader;
import org.jetbrains.org.objectweb.asm.ClassVisitor;
import org.jetbrains.org.objectweb.asm.ClassWriter;
import org.jetbrains.org.objectweb.asm.MethodVisitor;
import org.jetbrains.org.objectweb.asm.Opcodes;

/** Baseline-only test prioritization. The mutation verdict JVM never loads this agent. */
public final class TraceAgent {
    private static final int siteCount = 1663;
    private static final AtomicLongArray hits = new AtomicLongArray((siteCount + 63) / 64);
    private static final AtomicInteger transformed = new AtomicInteger();

    public static void seen(String module, int id) {
        if (!":compiler-plugin".equals(module) || id < 0 || id >= siteCount) return;
        int word = id / 64;
        long bit = 1L << (id % 64);
        long old = hits.get(word);
        while ((old & bit) == 0 && !hits.compareAndSet(word, old, old | bit)) old = hits.get(word);
    }

    public static void premain(String arg, Instrumentation instrumentation) {
        Path output = Path.of(arg);
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override public byte[] transform(ClassLoader loader, String name, Class<?> previous, ProtectionDomain domain, byte[] code) {
                // Test helpers intentionally use a separate runtime to test their own generated fixtures.
                if (!"dev/mutakt/runtime/MutantSwitch".equals(name) || loader != ClassLoader.getSystemClassLoader()) return null;
                ClassReader reader = new ClassReader(code);
                ClassWriter writer = new ClassWriter(reader, 0);
                ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                    @Override public MethodVisitor visitMethod(int flags, String name, String desc, String signature, String[] exceptions) {
                        MethodVisitor original = super.visitMethod(flags, name, desc, signature, exceptions);
                        if (!"isGeneratedMutantActive".equals(name) || !"(Ljava/lang/String;I)Z".equals(desc)) return original;
                        transformed.incrementAndGet();
                        return new MethodVisitor(Opcodes.ASM9, original) {
                            @Override public void visitCode() {
                                super.visitCode();
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitVarInsn(Opcodes.ILOAD, 1);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "mutaktaudit/TraceAgent", "seen", "(Ljava/lang/String;I)V", false);
                            }
                            @Override public void visitMaxs(int stack, int locals) { super.visitMaxs(Math.max(2, stack), locals); }
                        };
                    }
                };
                reader.accept(visitor, 0);
                return writer.toByteArray();
            }
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            StringBuilder text = new StringBuilder().append("outer-transforms=").append(transformed.get()).append('\n');
            for (int id = 0; id < siteCount; id++) if ((hits.get(id / 64) & (1L << (id % 64))) != 0) text.append(id).append('\n');
            try { Files.writeString(output, text); } catch (Exception ex) { System.err.println(ex); }
        }));
    }
}
