package ru.nexusguard.protection.transpiler.core;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import ru.nexusguard.protection.transpiler.generator.CppClassOutput;
import ru.nexusguard.protection.transpiler.generator.JavaBridgeRegistry;
import ru.nexusguard.protection.transpiler.util.NameUtil;
import java.util.ArrayList;

public final class NativeClassRewriter implements Opcodes {
    private static final String CALL = "(Ljava/lang/String;Ljava/lang/Class;)J";
    private static final String CONTEXT = "$ng$context";

    public ClassRewrite rewrite(byte[] bytes, CppClassOutput output) {
        ClassNode node = new ClassNode(); new ClassReader(bytes).accept(node, 0);
        if (!node.name.equals(output.internalName())) throw new IllegalArgumentException("Native plan does not match class " + node.name);
        ArrayList<MethodNode> generated = new ArrayList<>();
        for (MethodNode method : node.methods) {
            if (!NativeMethodCollector.selected(method)) continue;
            String nativeName = NameUtil.nativeMethodName(method.name, method.desc);
            boolean isStatic = (method.access & ACC_STATIC) != 0;
            String erased = JavaBridgeRegistry.nativeDescriptor(method.desc, isStatic);
            String nativeDesc = "(J" + erased.substring(1);
            generated.add(new MethodNode(ASM9, ACC_PRIVATE | ACC_STATIC | ACC_NATIVE | ACC_SYNTHETIC, nativeName, nativeDesc, null, null));
            method.instructions.clear(); method.tryCatchBlocks.clear(); method.localVariables = null;
            method.visibleLocalVariableAnnotations = null; method.invisibleLocalVariableAnnotations = null;
            NativeMethodCollector.removeAnnotation(method);
            Label ready = new Label();
            method.visitFieldInsn(GETSTATIC, node.name, CONTEXT, "J");
            method.visitInsn(LCONST_0); method.visitInsn(LCMP); method.visitJumpInsn(IFNE, ready);
            registerCall(method, node.name, output.classKey(), output.runnerInternalName());
            method.visitLabel(ready); method.visitFrame(F_SAME, 0, null, 0, null);
            method.visitFieldInsn(GETSTATIC, node.name, CONTEXT, "J");
            int slot = 0;
            if (!isStatic) { method.visitVarInsn(ALOAD, 0); slot = 1; }
            for (Type arg : Type.getArgumentTypes(method.desc)) {
                method.visitVarInsn(arg.getOpcode(ILOAD), slot); slot += arg.getSize();
            }
            method.visitMethodInsn(INVOKESTATIC, node.name, nativeName, nativeDesc, false);
            Type result = Type.getReturnType(method.desc);
            if (result.getSort() == Type.OBJECT || result.getSort() == Type.ARRAY) method.visitTypeInsn(CHECKCAST, result.getInternalName());
            method.visitInsn(result.getOpcode(IRETURN));
            method.maxLocals = slot; method.maxStack = 0;
        }
        node.fields.add(new FieldNode(ACC_PRIVATE | ACC_STATIC | ACC_VOLATILE | ACC_SYNTHETIC, CONTEXT, "J", null, null));
        node.methods.addAll(generated); node.methods.addAll(output.bridges());
        MethodNode clinit = node.methods.stream().filter(m -> m.name.equals("<clinit>")).findFirst().orElse(null);
        if (clinit == null) {
            clinit = new MethodNode(ASM9, ACC_STATIC, "<clinit>", "()V", null, null);
            clinit.visitInsn(RETURN); node.methods.add(clinit);
        }
        MethodNode prefix = new MethodNode(); registerCall(prefix, node.name, output.classKey(), output.runnerInternalName());
        clinit.instructions.insert(prefix.instructions);
        // Existing frames remain valid: the injected prefix leaves an empty stack.
        // Computing only maxima avoids resolving Minecraft classes in the tool's loader.
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS); node.accept(writer);
        return new ClassRewrite(node.name + ".class", writer.toByteArray());
    }

    private void registerCall(MethodNode method, String owner, String key, String runner) {
        method.visitLdcInsn(key); method.visitLdcInsn(Type.getObjectType(owner));
        method.visitMethodInsn(INVOKESTATIC, runner, "call", CALL, false);
        method.visitFieldInsn(PUTSTATIC, owner, CONTEXT, "J");
    }
}
