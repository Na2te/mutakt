import java.nio.file.*;
import org.objectweb.asm.*;

public final class CrossSuiteTransform {
    public static void main(String[] args) throws Exception {
        Path root=Path.of(args[0]), dest=Path.of(args[1]);
        try (var files=Files.list(root)) {
            for (Path file: files.filter(f -> f.getFileName().toString().matches("TestRunMain(\\$.*)?\\.class")).toList()) {
                ClassReader original=new ClassReader(Files.readAllBytes(file));
                ClassWriter writer=new ClassWriter(original,0);
                original.accept(new ClassVisitor(Opcodes.ASM9,writer) {
                    @Override public MethodVisitor visitMethod(int access,String name,String descriptor,String signature,String[] exceptions) {
                        return new MethodVisitor(Opcodes.ASM9,super.visitMethod(access,name,descriptor,signature,exceptions)) {
                            @Override public void visitCode() {
                                super.visitCode();
                                if (original.getClassName().equals("dev/mutakt/runner/TestRunMain") && name.equals("main") && descriptor.equals("([Ljava/lang/String;)V"))
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC,"audit/cross/CrossSuiteGate","started","()V",false);
                            }
                            @Override public void visitMethodInsn(int opcode,String owner,String called,String desc,boolean isInterface) {
                                if (owner.equals("dev/mutakt/runtime/MutantSwitch") && (called.equals("isGeneratedMutantActive") || called.equals("hasActiveMutant")))
                                    owner="audit/cross/CrossSuiteGate";
                                super.visitMethodInsn(opcode,owner,called,desc,isInterface);
                            }
                        };
                    }
                },0);
                Files.write(dest.resolve(file.getFileName()),writer.toByteArray());
            }
        }
    }
}
