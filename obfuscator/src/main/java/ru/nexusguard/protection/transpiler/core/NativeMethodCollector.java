package ru.nexusguard.protection.transpiler.core;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;
import ru.nexusguard.protection.transpiler.model.ClassModel;
import ru.nexusguard.protection.transpiler.model.MethodModel;
import ru.nexusguard.protection.transpiler.util.NameUtil;
import java.util.ArrayList;
import java.util.List;

public final class NativeMethodCollector {
    private static final String NATIVE = "Lru/nexusguard/protection/annotations/Native;";
    public ClassModel collect(ClassNode node) { return collect(node, java.util.Map.of()); }
    public ClassModel collect(ClassNode node, java.util.Map<String, ClassNode> classes) {
        List<MethodModel> methods = new ArrayList<>();
        for (MethodNode method : node.methods) {
            if (!selected(method)) continue;
            if (method.name.startsWith("<")) throw new IllegalArgumentException("@Native constructors and class initializers are not supported: " + node.name + "." + method.name);
            methods.add(new ru.nexusguard.protection.transpiler.generator.LambdaSpecializer(node, classes).specialize(method));
        }
        if (methods.isEmpty()) return null;
        for (MethodNode method : node.methods) if (method.name.startsWith(NameUtil.GENERATED_PREFIX))
            throw new IllegalArgumentException("Generated method already present in " + node.name + "; use the original class");
        if ((node.access & Opcodes.ACC_INTERFACE) != 0) throw new IllegalArgumentException("@Native interface methods require a companion class and are not supported: " + node.name);
        if (annotation(node.visibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;") || annotation(node.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Mixin;"))
            throw new IllegalArgumentException("@Native on Mixin classes is not supported; move the implementation to a normal mod class: " + node.name);
        for (FieldNode field : node.fields) if (field.name.startsWith(NameUtil.GENERATED_PREFIX)) throw new IllegalArgumentException("Reserved generated field in " + node.name);
        ClassWriter writer = new ClassWriter(0); node.accept(writer);
        return new ClassModel(node.name, NameUtil.digest(writer.toByteArray()), List.copyOf(methods), node.fields.stream().collect(java.util.stream.Collectors.toUnmodifiableMap(f -> f.name + ":" + f.desc, f -> f.access)));
    }
    public static boolean selected(MethodNode method) {
        return (method.access & (Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT)) == 0
                && (annotation(method.visibleAnnotations, NATIVE) || annotation(method.invisibleAnnotations, NATIVE));
    }
    public static void removeAnnotation(MethodNode method) {
        if (method.visibleAnnotations != null) method.visibleAnnotations.removeIf(a -> NATIVE.equals(a.desc));
        if (method.invisibleAnnotations != null) method.invisibleAnnotations.removeIf(a -> NATIVE.equals(a.desc));
    }
    private static boolean annotation(List<AnnotationNode> annotations, String descriptor) {
        return annotations != null && annotations.stream().anyMatch(a -> descriptor.equals(a.desc));
    }
}
