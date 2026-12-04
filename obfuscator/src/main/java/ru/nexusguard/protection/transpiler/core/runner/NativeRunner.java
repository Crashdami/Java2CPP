package ru.nexusguard.protection.transpiler.core.runner;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.WeakHashMap;

public final class NativeRunner {
    private static final Map<Class<?>, Long> CONTEXTS = new WeakHashMap<>();
    private static boolean initialized;
    private NativeRunner() {}

    public static synchronized long call(String key, Class<?> owner) {
        if (!initialized) { loadFromResource(); initialized = true; }
        Long existing = CONTEXTS.get(owner);
        if (existing != null) return existing;
        long context = registerClass(key, owner);
        if (context == 0) throw new UnsatisfiedLinkError("Native class registration failed: " + owner.getName());
        CONTEXTS.put(owner, context);
        return context;
    }

    private static native long registerClass(String key, Class<?> owner);

    private static void loadFromResource() {
        try (InputStream input = NativeRunner.class.getResourceAsStream("library.dll")) {
            if (input == null) throw new IllegalStateException("Native protection-library not found. Build C++ and repack the original jar.");
            Path directory = Files.createTempDirectory("ng-native-");
            directory.toFile().deleteOnExit();
            Path library = Files.createTempFile(directory, "library-", ".dll");
            library.toFile().deleteOnExit();
            Files.copy(input, library, StandardCopyOption.REPLACE_EXISTING);
            System.load(library.toAbsolutePath().toString());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to extract native protection-library", e);
        }
    }
}
