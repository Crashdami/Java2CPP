package ru.wudeno.j2cpp.core;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import ru.wudeno.j2cpp.generator.CppClassOutput;
import ru.wudeno.j2cpp.generator.JavaBridgeRegistry;
import ru.wudeno.j2cpp.util.NameUtil;
import java.util.ArrayList;

public final class NativeClassRewriter implements Opcodes {
    private static final String CALL = "(Ljava/lang/String;Ljava/lang/Class;)J";
    private static final String BOOTSTRAP =
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/"
        + "String;Ljava/lang/String;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/CallSite;";

    public ClassRewrite rewrite(byte[] bytes, CppClassOutput output) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        if (!node.name.equals(output.internalName()))
            throw new IllegalArgumentException("Native plan does not match class " + node.name);
        ArrayList<MethodNode> generated = new ArrayList<>();
        for (MethodNode method : node.methods) {
            if (!NativeMethodCollector.selected(method))
                continue;
            String nativeName = NameUtil.nativeMethodName(method.name, method.desc);
            boolean isStatic = (method.access & ACC_STATIC) != 0;
            String erased = JavaBridgeRegistry.nativeDescriptor(method.desc, isStatic);
            String nativeDesc = "(J" + erased.substring(1);
            generated.add(new MethodNode(ASM9, ACC_PRIVATE | ACC_STATIC | ACC_NATIVE | ACC_SYNTHETIC,
                nativeName, nativeDesc, null, null));
            method.instructions.clear();
            method.tryCatchBlocks.clear();
            method.localVariables = null;
            method.visibleLocalVariableAnnotations = null;
            method.invisibleLocalVariableAnnotations = null;
            NativeMethodCollector.removeAnnotation(method);
            var binding = output.bindings()
                              .stream()
                              .filter(b -> b.javaName().equals(nativeName))
                              .findFirst()
                              .orElseThrow();
            if (!binding.leafSymbol().isEmpty())
                generated.add(new MethodNode(ASM9, ACC_PRIVATE | ACC_STATIC | ACC_NATIVE | ACC_SYNTHETIC,
                    nativeName + "$bytecode", "()[B", null, null));
            Handle validation = new Handle(H_INVOKESTATIC,
                binding.validationMethod().isEmpty() ? output.runnerInternalName() : node.name,
                binding.validationMethod().isEmpty() ? "noOp" : binding.validationMethod(), "()V", false);
            int slot = 0;
            if (!isStatic) {
                method.visitVarInsn(ALOAD, 0);
                slot = 1;
            }
            for (Type arg : Type.getArgumentTypes(method.desc)) {
                method.visitVarInsn(arg.getOpcode(ILOAD), slot);
                slot += arg.getSize();
            }
            method.visitInvokeDynamicInsn(nativeName, erased,
                new Handle(H_INVOKESTATIC, output.runnerInternalName(), "bootstrap", BOOTSTRAP, false),
                output.classKey(), binding.leafSymbol(), validation);
            Type result = Type.getReturnType(method.desc);
            if (result.getSort() == Type.OBJECT || result.getSort() == Type.ARRAY)
                method.visitTypeInsn(CHECKCAST, result.getInternalName());
            method.visitInsn(result.getOpcode(IRETURN));
            method.maxLocals = slot;
            method.maxStack = 0;
        }
        node.methods.addAll(generated);
        node.methods.addAll(output.bridges());
        MethodNode clinit =
            node.methods.stream().filter(m -> m.name.equals("<clinit>")).findFirst().orElse(null);
        if (clinit == null) {
            clinit = new MethodNode(ASM9, ACC_STATIC, "<clinit>", "()V", null, null);
            clinit.visitInsn(RETURN);
            node.methods.add(clinit);
        }
        MethodNode prefix = new MethodNode();
        registerCall(prefix, node.name, output.classKey(), output.runnerInternalName());
        clinit.instructions.insert(prefix.instructions);

        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return new ClassRewrite(node.name + ".class", writer.toByteArray());
    }

    private void registerCall(MethodNode method, String owner, String key, String runner) {
        method.visitLdcInsn(key);
        method.visitLdcInsn(Type.getObjectType(owner));
        method.visitMethodInsn(INVOKESTATIC, runner, "call", CALL, false);
        method.visitInsn(POP2);
    }
}
