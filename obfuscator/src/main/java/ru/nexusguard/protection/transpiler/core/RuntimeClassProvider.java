package ru.nexusguard.protection.transpiler.core;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;

public final class RuntimeClassProvider {
    private static final String RUNNER_SOURCE = "ru/nexusguard/protection/transpiler/core/runner/NativeRunner";

    public Map<String, byte[]> loadAll(String target) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put(entryName(target), loadRemapped(RUNNER_SOURCE, target));
        return entries;
    }

    public static String sourceFingerprint() throws IOException {
        try (InputStream input = RuntimeClassProvider.class.getClassLoader().getResourceAsStream(RUNNER_SOURCE + ".class")) {
            if (input == null) throw new IOException("Native runner resource is missing");
            return ru.nexusguard.protection.transpiler.util.NameUtil.digest(input.readAllBytes());
        }
    }

    private String entryName(String internalName) {
        return internalName + ".class";
    }

    private byte[] loadRemapped(String sourceInternal, String targetInternal) throws IOException {
        String resource = sourceInternal + ".class";
        try (InputStream input = RuntimeClassProvider.class.getClassLoader().getResourceAsStream(resource)) {
            if (input == null) {
                throw new IOException("Runtime class not found: " + resource);
            }
            byte[] data = input.readAllBytes();
            ClassReader reader = new ClassReader(data);
            ClassWriter writer = new ClassWriter(0);
            var remapper = new SimpleRemapper(org.objectweb.asm.Opcodes.ASM9, Map.of(sourceInternal, targetInternal));
            ClassRemapper classRemapper = new ClassRemapper(writer, remapper);
            reader.accept(classRemapper, 0);
            return writer.toByteArray();
        }
    }
}
