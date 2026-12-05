package ru.nexusguard.protection.transpiler.generator;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

/** Reads class metadata without initializing application classes in the tool VM. */
final class BytecodeHierarchy {
    static final class UnresolvedType extends RuntimeException {
        UnresolvedType(String type) {
            super("Unresolved frame hierarchy: " + type);
        }
    }

    private record Lineage(List<String> names, boolean complete) {}
    private final Map<String, ClassNode> classes;
    private final Set<String> missing = new HashSet<>();

    BytecodeHierarchy(Map<String, ClassNode> symbols) {
        classes = new HashMap<>(symbols);
    }

    String commonSuperClass(String a, String b) {
        if (a.equals(b))
            return a;
        if (a.equals("java/lang/Object") || b.equals("java/lang/Object"))
            return "java/lang/Object";
        if (a.startsWith("[") || b.startsWith("["))
            return commonArray(a, b);
        Lineage left = lineage(a), right = lineage(b);
        Set<String> ancestors = new HashSet<>(left.names());
        for (String parent : right.names())
            if (ancestors.contains(parent))
                return parent;
        if (!left.complete() || !right.complete())
            throw new UnresolvedType(a + " / " + b);
        return "java/lang/Object";
    }

    private String commonArray(String a, String b) {
        if (!a.startsWith("[") || !b.startsWith("[")) {
            String other = a.startsWith("[") ? b : a;
            return other.equals("java/lang/Cloneable") || other.equals("java/io/Serializable")
                ? other
                : "java/lang/Object";
        }
        String x = a.substring(1), y = b.substring(1);
        if (primitive(x) || primitive(y))
            return "java/lang/Object";
        String common = commonSuperClass(component(x), component(y));
        return "[" + (common.startsWith("[") ? common : "L" + common + ";");
    }

    private static boolean primitive(String descriptor) {
        return descriptor.length() == 1;
    }
    private static String component(String descriptor) {
        return descriptor.startsWith("L") ? descriptor.substring(1, descriptor.length() - 1) : descriptor;
    }

    private Lineage lineage(String name) {
        List<String> result = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        while (name != null) {
            if (!visited.add(name))
                throw new UnresolvedType("cyclic " + name);
            result.add(name);
            ClassNode type = metadata(name);
            if (type == null)
                return new Lineage(result, false);
            name = type.superName;
        }
        return new Lineage(result, true);
    }

    private ClassNode metadata(String name) {
        ClassNode known = classes.get(name);
        if (known != null || missing.contains(name))
            return known;
        try (InputStream input = BytecodeHierarchy.class.getResourceAsStream("/" + name + ".class")) {
            if (input == null) {
                missing.add(name);
                return null;
            }
            ClassNode type = new ClassNode();
            new ClassReader(input).accept(
                type, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            classes.put(name, type);
            return type;
        } catch (IOException failure) {
            throw new UnresolvedType(name);
        }
    }
}
