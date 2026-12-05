package ru.wudeno.j2cpp.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import ru.wudeno.j2cpp.runtime.NativeRunner;
import ru.wudeno.j2cpp.util.NameUtil;

public final class RuntimeClassProvider {
    private static final String SOURCE_PACKAGE = NativeRunner.class.getPackageName().replace('.', '/') + "/";
    private static final List<String> CLASSES =
        List.of("NativeRunner", "NativeLibrary", "LeafClassFile", "ForeignLinker");

    public Map<String, byte[]> loadAll(String runner) throws IOException {
        String targetPackage = runner.substring(0, runner.lastIndexOf('/') + 1);
        Map<String, String> names = new LinkedHashMap<>();
        for (String name : CLASSES) {
            String target = name.equals("NativeRunner") ? runner : targetPackage + name;
            if (names.containsValue(target))
                throw new IllegalArgumentException("Runtime class collision: " + target);
            names.put(SOURCE_PACKAGE + name, target);
        }
        SimpleRemapper remapper = new SimpleRemapper(Opcodes.ASM9, names);
        Map<String, byte[]> entries = new LinkedHashMap<>();
        for (var entry : names.entrySet()) {
            ClassReader reader = new ClassReader(readClass(entry.getKey()));
            ClassWriter writer = new ClassWriter(0);
            reader.accept(new ClassRemapper(writer, remapper), 0);
            entries.put(entry.getValue() + ".class", writer.toByteArray());
        }
        return entries;
    }

    public static String sourceFingerprint() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            for (String name : CLASSES) {
                byte[] code = readClass(SOURCE_PACKAGE + name);
                output.writeUTF(name);
                output.writeInt(code.length);
                output.write(code);
            }
        }
        return NameUtil.digest(bytes.toByteArray());
    }

    private static byte[] readClass(String name) throws IOException {
        try (InputStream input = RuntimeClassProvider.class.getResourceAsStream("/" + name + ".class")) {
            if (input == null)
                throw new IOException("Runtime class not found: " + name);
            return input.readAllBytes();
        }
    }
}
