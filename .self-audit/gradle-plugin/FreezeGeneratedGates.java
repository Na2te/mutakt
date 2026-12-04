import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/**
 * Materialize the compiler's exact generated gate decisions for one plugin-under-test.
 * Nested consumer projects still use mutakt's original, independently selected runtime.
 * Fail closed if the compiler emits an unknown call or a non-literal module/index.
 */
public class FreezeGeneratedGates {
    static String MODULE = ":gradle-plugin";
    static final String RUNTIME = "dev/mutakt/runtime/MutantSwitch";
    static String PROBE = "dev/mutakt/selfaudit/PluginGateObservation";
    static final SortedSet<Integer> observed = new TreeSet<>();
    static int sites, moduleChecks;

    static AbstractInsnNode before(AbstractInsnNode insn) {
        var prev = insn.getPrevious();
        while (prev != null && prev.getOpcode() < 0) prev = prev.getPrevious();
        return Objects.requireNonNull(prev);
    }

    static int literalIndex(AbstractInsnNode insn) {
        if (insn instanceof IntInsnNode push && (push.getOpcode() == Opcodes.BIPUSH || push.getOpcode() == Opcodes.SIPUSH)) return push.operand;
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Integer n) return n;
        int opcode = insn.getOpcode();
        if (opcode >= Opcodes.ICONST_0 && opcode <= Opcodes.ICONST_5) return opcode - Opcodes.ICONST_0;
        throw new IllegalStateException("nonliteral generated mutant index");
    }

    static byte[] freeze(byte[] bytes, int selected, String observations) {
        var cls = new ClassNode();
        new ClassReader(bytes).accept(cls, 0);
        boolean changed = false;
        for (var method : cls.methods) {
            for (var insn : method.instructions.toArray()) {
                if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(RUNTIME)) continue;
                if (call.getOpcode() != Opcodes.INVOKESTATIC) throw new IllegalStateException(call.name);
                boolean active;
                AbstractInsnNode module;
                if (call.name.equals("isGeneratedMutantActive") && call.desc.equals("(Ljava/lang/String;I)Z")) {
                    int index = literalIndex(before(insn));
                    module = before(before(insn));
                    observed.add(index);
                    active = selected == index;
                    sites++;
                    method.instructions.insertBefore(insn, new InsnNode(Opcodes.POP2));
                    if (active || (selected < 0 && MODULE.equals(":gradle-plugin"))) {
                        method.instructions.insertBefore(insn, new LdcInsnNode(index));
                        method.instructions.insertBefore(insn, new LdcInsnNode(observations));
                        method.instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, PROBE, "hit", "(ILjava/lang/String;)V", false));
                    }
                } else if (call.name.equals("hasActiveMutant") && call.desc.equals("(Ljava/lang/String;)Z")) {
                    module = before(insn);
                    active = selected >= 0;
                    moduleChecks++;
                    method.instructions.insertBefore(insn, new InsnNode(Opcodes.POP));
                } else {
                    throw new IllegalStateException("unsupported runtime call " + cls.name + "." + method.name + ": " + call.name + call.desc);
                }
                if (!(module instanceof LdcInsnNode arg) || !MODULE.equals(arg.cst)) {
                    throw new IllegalStateException("unexpected generated module in " + cls.name);
                }
                method.instructions.set(insn, new InsnNode(active ? Opcodes.ICONST_1 : Opcodes.ICONST_0));
                changed = true;
            }
            if (MODULE.equals(":runner") && nameIsRunnerMain(cls, method)) {
                var start = new InsnList();
                start.add(new LdcInsnNode(selected));
                start.add(new LdcInsnNode(observations));
                start.add(new LdcInsnNode(cls.name));
                start.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PROBE, "started", "(ILjava/lang/String;Ljava/lang/String;)V", false));
                method.instructions.insert(start);
                method.maxStack = Math.max(3, method.maxStack);
                changed = true;
            }
        }
        if (!changed) return bytes;
        // Both choices still produce the same boolean stack shape as the compiler's gate.
        var writer = new ClassWriter(0);
        cls.accept(writer);
        return writer.toByteArray();
    }

    static boolean nameIsRunnerMain(ClassNode cls, MethodNode method) {
        return cls.name.startsWith("dev/mutakt/runner/") && method.name.equals("main") &&
               method.desc.equals("([Ljava/lang/String;)V") && (method.access & Opcodes.ACC_STATIC) != 0;
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 8 && args[7].equals(":runner")) {
            MODULE = args[7];
            PROBE = "dev/mutakt/selfaudit/RunnerGateObservation";
        } else if (args.length != 7) throw new IllegalArgumentException("unexpected gate freezer arguments");
        Path generated = Path.of(args[1]);
        Set<Integer> catalog = new TreeSet<>();
        var lines = Files.readAllLines(Path.of(args[2]));
        for (String row : lines.subList(1, lines.size())) {
            String id = row.split("\t", 2)[0];
            if (!id.startsWith(MODULE + "#") || !catalog.add(Integer.parseInt(id.substring(MODULE.length() + 1)))) throw new IllegalArgumentException(id);
        }
        int selected = args[3].equals("off") ? -1 : Integer.parseInt(args[3]);
        if (!args[3].equals("off") && !catalog.contains(selected)) throw new IllegalArgumentException("unknown selection: " + selected);
        String observations = Path.of(args[5]).toAbsolutePath().toString();
        var files = new TreeMap<String,byte[]>();
        try (var published = new JarFile(args[0])) {
            var entries = published.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (!entry.isDirectory() && !entry.getName().endsWith(".class")) {
                    try (var stream = published.getInputStream(entry)) { files.put(entry.getName(), stream.readAllBytes()); }
                }
            }
        }
        try (var paths = Files.walk(generated)) {
            for (var file : paths.filter(Files::isRegularFile).toList()) {
                String name = generated.relativize(file).toString().replace('\\','/');
                byte[] data = Files.readAllBytes(file);
                files.put(name, name.endsWith(".class") ? freeze(data, selected, MODULE.equals(":runner") ? "" : observations) : data);
            }
        }
        if (!observed.equals(catalog)) throw new IllegalStateException("gates and catalog differ: " + observed.size() + " vs " + catalog.size());
        if (files.put(PROBE + ".class", Files.readAllBytes(Path.of(args[6]))) != null) throw new IllegalStateException("probe already exists");
        if (MODULE.equals(":runner") && files.put("META-INF/mutakt-runner-audit-path", observations.getBytes(java.nio.charset.StandardCharsets.UTF_8)) != null)
            throw new IllegalStateException("runner already contains an audit binding");
        try (var output = new JarOutputStream(Files.newOutputStream(Path.of(args[4])))) {
            for (var file : files.entrySet()) {
                var entry = new JarEntry(file.getKey());
                entry.setTime(0);
                output.putNextEntry(entry);
                output.write(file.getValue());
                output.closeEntry();
            }
        }
        System.out.printf("selection=%s ids=%d gateCalls=%d moduleChecks=%d entries=%d%n", args[3], observed.size(), sites, moduleChecks, files.size());
    }
}
