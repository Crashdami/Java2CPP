package ru.wudeno.j2cpp.generator;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import ru.wudeno.j2cpp.model.MethodModel;
import ru.wudeno.j2cpp.util.NameUtil;
import java.util.HashMap;
import java.util.Map;

public final class LeafBytecodeEmitter implements Opcodes {
    private LeafBytecodeEmitter() {}
    public static byte[] emit(MethodModel method) {
        if (!LeafMethodAnalysis.eligible(method))
            throw new IllegalArgumentException("Not a primitive leaf: " + method.name());
        int slash = method.ownerInternalName().lastIndexOf('/');
        String prefix = slash < 0 ? "" : method.ownerInternalName().substring(0, slash + 1);
        String name = prefix + NameUtil.GENERATED_PREFIX + "jit$"
            + NameUtil.digest(method.ownerInternalName() + "." + method.name() + method.desc());
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            @Override
            protected String getCommonSuperClass(String a, String b) {
                throw new IllegalArgumentException(
                    "Unexpected reference merge in primitive leaf: " + a + ", " + b);
            }
        };
        writer.visit(V17, ACC_FINAL | ACC_SUPER | ACC_SYNTHETIC, name, null, "java/lang/Object", null);
        MethodVisitor body = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "invoke", method.desc(), null, null);
        body.visitCode();
        InsnList code = PrimitiveLeafOptimizer.optimize(method);
        if (code == null)
            code = method.node().instructions;
        Map<LabelNode, LabelNode> labels = new HashMap<>();
        for (AbstractInsnNode insn : code)
            if (insn instanceof LabelNode label)
                labels.put(label, new LabelNode());
        for (AbstractInsnNode insn : code) {
            if (!(insn instanceof FrameNode) && !(insn instanceof LineNumberNode))
                insn.clone(labels).accept(body);
        }
        body.visitMaxs(method.maxStack(), method.maxLocals());
        body.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}
