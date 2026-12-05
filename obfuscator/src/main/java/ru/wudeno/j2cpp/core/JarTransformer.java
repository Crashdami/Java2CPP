package ru.wudeno.j2cpp.core;

import ru.wudeno.j2cpp.generator.CppClassOutput;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;

public final class JarTransformer {
    private final NativeClassRewriter rewriter;
    private final RuntimeClassProvider runtime;
    public JarTransformer(NativeClassRewriter rewriter, RuntimeClassProvider runtime) {
        this.rewriter = rewriter;
        this.runtime = runtime;
    }

    public void transform(Path input, Path output, Map<String, CppClassOutput> plans) throws IOException {
        transform(input, output, plans, Map.of());
    }

    public void transform(Path input, Path output, Map<String, CppClassOutput> plans,
        Map<String, byte[]> callerClasses) throws IOException {
        if (callerClasses.keySet().stream().anyMatch(name -> !name.endsWith(".class")))
            throw new IllegalArgumentException("Caller replacements must be class entries");
        boolean rewritten = !plans.isEmpty() || !callerClasses.isEmpty();
        Set<String> remainingCallers = new HashSet<>(callerClasses.keySet());
        input = input.toAbsolutePath().normalize();
        output = output.toAbsolutePath().normalize();
        if (input.equals(output) || Files.exists(output) && Files.isSameFile(input, output))
            throw new IllegalArgumentException("Output jar must differ from input jar");
        Files.createDirectories(output.getParent());
        String runner = plans.isEmpty() ? "" : plans.values().iterator().next().runnerInternalName();
        if (plans.values().stream().anyMatch(plan -> !runner.equals(plan.runnerInternalName())))
            throw new IllegalArgumentException("Mixed native runtimes in one output");
        String libraryEntry =
            runner.isEmpty() ? "" : runner.substring(0, runner.lastIndexOf('/') + 1) + "library.dll";
        Map<String, byte[]> runtimeEntries = plans.isEmpty() ? Map.of() : runtime.loadAll(runner);
        Path library = plans.isEmpty() ? null : findLibrary(output.getParent());
        Path temporary = Files.createTempFile(output.getParent(), output.getFileName() + "-", ".tmp");
        try {
            try (JarFile jar = new JarFile(input.toFile());
                JarOutputStream target = new JarOutputStream(Files.newOutputStream(temporary))) {
                Set<String> written = new HashSet<>();
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (runtimeEntries.containsKey(name) || library != null && name.equals(libraryEntry))
                        continue;
                    if (rewritten && (signature(name) || name.equalsIgnoreCase("META-INF/INDEX.LIST")))
                        continue;
                    byte[] data;
                    try (InputStream stream = jar.getInputStream(entry)) {
                        data = stream.readAllBytes();
                    }
                    if (rewritten && name.equalsIgnoreCase("META-INF/MANIFEST.MF"))
                        data = unsignedManifest(data);
                    if (name.endsWith(".class")) {
                        byte[] caller = callerClasses.get(name);
                        if (caller != null) {
                            data = caller;
                            remainingCallers.remove(name);
                        }
                        CppClassOutput plan = plans.get(name.substring(0, name.length() - 6));
                        if (plan != null)
                            data = rewriter.rewrite(data, plan).bytecode();
                    }
                    write(target, written, name, data);
                }
                if (!remainingCallers.isEmpty())
                    throw new IOException("Caller classes missing from input jar: " + remainingCallers);
                for (var entry : runtimeEntries.entrySet())
                    write(target, written, entry.getKey(), entry.getValue());
                if (library != null) {
                    target.putNextEntry(new JarEntry(libraryEntry));
                    Files.copy(library, target);
                    target.closeEntry();
                }
            }
            try {
                Files.move(
                    temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, output, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void write(JarOutputStream target, Set<String> written, String name, byte[] bytes)
        throws IOException {
        if (!written.add(name))
            throw new IOException("Duplicate jar entry: " + name);
        target.putNextEntry(new JarEntry(name));
        target.write(bytes);
        target.closeEntry();
    }
    private static Path findLibrary(Path base) {
        Path dir = base.resolve("cpp/output");
        for (Path candidate : List.of(dir.resolve("Release/library.dll"), dir.resolve("library.dll")))
            if (Files.isRegularFile(candidate))
                return candidate;
        return null;
    }
    private static boolean signature(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("META-INF/"))
            return false;
        String file = upper.substring("META-INF/".length());
        return !file.contains("/")
            && (file.startsWith("SIG-") || file.endsWith(".SF") || file.endsWith(".RSA")
                || file.endsWith(".DSA") || file.endsWith(".EC"));
    }
    private static byte[] unsignedManifest(byte[] bytes) throws IOException {
        Manifest manifest = new Manifest(new ByteArrayInputStream(bytes));
        stripDigests(manifest.getMainAttributes());
        manifest.getEntries().entrySet().removeIf(entry -> {
            stripDigests(entry.getValue());
            return entry.getValue().isEmpty();
        });
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        manifest.write(output);
        return output.toByteArray();
    }
    private static void stripDigests(Attributes attributes) {
        attributes.keySet().removeIf(key -> key.toString().toUpperCase(Locale.ROOT).contains("-DIGEST"));
    }
}
