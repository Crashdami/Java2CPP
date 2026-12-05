package ru.nexusguard.protection.transpiler;

import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import ru.nexusguard.protection.transpiler.core.*;
import ru.nexusguard.protection.transpiler.generator.*;
import ru.nexusguard.protection.transpiler.model.*;
import ru.nexusguard.protection.transpiler.owned.OwnedCounterCases;

final class OwnedCounterChecks implements Opcodes {
    private static int checks;
    private static final String PREFIX = OwnedCounterCases.class.getName();
    private static final String INTERNAL = PREFIX.replace('.', '/');

    private static void check(boolean value, String message) {
        checks++;
        if (!value)
            throw new AssertionError(message);
    }
    private static void collect(Class<?> type, Map<String, byte[]> classes) throws IOException {
        String path = type.getName().replace('.', '/') + ".class";
        try (InputStream input = type.getResourceAsStream("/" + path)) {
            if (input == null)
                throw new IOException(path);
            classes.put(path, input.readAllBytes());
        }
        for (Class<?> child : type.getDeclaredClasses()) collect(child, classes);
    }
    private static void writeJar(Path file, Map<String, byte[]> classes) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        Attributes digest = new Attributes();
        digest.putValue("SHA-256-Digest", "not-a-real-digest");
        manifest.getEntries().put("fixture", digest);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file), manifest)) {
            for (var entry : classes.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
            out.putNextEntry(new JarEntry("META-INF/FIXTURE.SF"));
            out.write(new byte[] {1, 2, 3});
            out.closeEntry();
        }
    }
    private static Map<String, byte[]> readJar(Path file) throws IOException {
        Map<String, byte[]> classes = new HashMap<>();
        try (JarFile jar = new JarFile(file.toFile())) {
            for (JarEntry entry : Collections.list(jar.entries()))
                if (entry.getName().endsWith(".class"))
                    try (InputStream input = jar.getInputStream(entry)) {
                        classes.put(entry.getName(), input.readAllBytes());
                    }
        }
        return classes;
    }
    private static byte[] guardedFixture(boolean missingHierarchy) {
        String counter = INTERNAL + "$Counter", sink = INTERNAL + "$Sink";
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            @Override
            protected String getCommonSuperClass(String a, String b) {
                return "missing/Parent";
            }
        };
        writer.visit(V17, ACC_PUBLIC | ACC_SUPER,
            INTERNAL + (missingHierarchy ? "$MissingHierarchy" : "$ExternalEntry"), null, "java/lang/Object",
            null);
        String descriptor =
            missingHierarchy ? "(L" + counter + ";ILmissing/A;Lmissing/B;Z)V" : "(L" + counter + ";I)V";
        MethodVisitor method = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "run", descriptor, null, null);
        method.visitCode();
        Label loop = new Label();
        if (missingHierarchy) {
            Label right = new Label(), join = new Label();
            method.visitVarInsn(ILOAD, 4);
            method.visitJumpInsn(IFEQ, right);
            method.visitVarInsn(ALOAD, 2);
            method.visitJumpInsn(GOTO, join);
            method.visitLabel(right);
            method.visitVarInsn(ALOAD, 3);
            method.visitLabel(join);
            method.visitVarInsn(ASTORE, 5);
        } else
            method.visitJumpInsn(GOTO, loop);
        method.visitLabel(loop);
        method.visitVarInsn(ALOAD, 0);
        method.visitMethodInsn(INVOKEVIRTUAL, counter, "increment", "()I", false);
        method.visitMethodInsn(INVOKESTATIC, sink, "take", "(I)V", false);
        method.visitIincInsn(1, -1);
        method.visitVarInsn(ILOAD, 1);
        method.visitJumpInsn(IFGT, loop);
        if (missingHierarchy) {
            method.visitVarInsn(ALOAD, 5);
            method.visitInsn(POP);
        }
        method.visitInsn(RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
    private static final class Loader extends ClassLoader {
        private final Map<String, byte[]> classes;
        private final Set<String> own;
        Loader(Map<String, byte[]> classes, ClassLoader parent, Set<String> own) {
            super(parent);
            this.classes = classes;
            this.own = own;
        }
        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (own == null ? name.startsWith(PREFIX) : own.contains(name))
                synchronized (getClassLoadingLock(name)) {
                    Class<?> type = findLoadedClass(name);
                    if (type == null) {
                        byte[] bytes = classes.get(name.replace('.', '/') + ".class");
                        if (bytes == null)
                            throw new ClassNotFoundException(name);
                        type = defineClass(name, bytes, 0, bytes.length);
                    }
                    if (resolve)
                        resolveClass(type);
                    return type;
                }
            return super.loadClass(name, resolve);
        }
    }
    private static void loaderFallback(Map<String, byte[]> original, Map<String, byte[]> optimized)
        throws Exception {
        Map<String, byte[]> childBytes = new HashMap<>(optimized);
        String kernel = INTERNAL + "$Kernel.class";
        ClassNode node = new ClassNode();
        new ClassReader(childBytes.get(kernel)).accept(node, 0);
        for (MethodNode method : node.methods)
            if (method.name.equals("increment")) {
                method.instructions.clear();
                method.tryCatchBlocks.clear();
                method.localVariables = null;
                method.visitVarInsn(ILOAD, 0);
                method.visitIntInsn(BIPUSH, 100);
                method.visitInsn(IADD);
                method.visitInsn(IRETURN);
                method.visitMaxs(2, 1);
            }
        MethodNode init = new MethodNode(ASM9, ACC_STATIC, "<clinit>", "()V", null, null);
        init.visitLdcInsn("j2c.owned.childInitialized");
        init.visitLdcInsn("true");
        init.visitMethodInsn(INVOKESTATIC, "java/lang/System", "setProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false);
        init.visitInsn(POP);
        init.visitInsn(RETURN);
        init.visitMaxs(2, 0);
        node.methods.add(init);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        childBytes.put(kernel, writer.toByteArray());
        Loader parent = new Loader(original, ClassLoader.getPlatformClassLoader(), null);
        Loader child = new Loader(childBytes, parent,
            Set.of(PREFIX + "$Loops", PREFIX + "$SubLoops", PREFIX + "$LocalSub", PREFIX + "$Kernel"));
        Class<?> counter = parent.loadClass(PREFIX + "$Counter"), sink = parent.loadClass(PREFIX + "$Sink");
        for (boolean subclass : new boolean[] {false, true}) {
            Class<?> actual = subclass ? child.loadClass(PREFIX + "$LocalSub") : counter;
            Class<?> loops = child.loadClass(PREFIX + (subclass ? "$SubLoops" : "$Loops"));
            Object state = actual.getConstructor(int.class).newInstance(1);
            sink.getMethod("reset", int.class).invoke(null, 0);
            System.clearProperty("j2c.owned.childInitialized");
            loops.getMethod("increment", actual, int.class).invoke(null, state, 5);
            long expected = 0;
            for (int x = 2; x <= 6; x++) expected = expected * 1000003 + x;
            check((int) counter.getMethod("value").invoke(state) == 6, "cross-loader counter value changed");
            check(sink.getField("calls").getInt(null) == 5
                    && sink.getField("checksum").getLong(null) == expected,
                "child kernel replaced original parent target");
            check(System.getProperty("j2c.owned.childInitialized") == null,
                "fallback initialized an unrelated child kernel");
        }
        System.clearProperty("j2c.owned.childInitialized");
    }
    private static byte[] accessFixture(String name) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        writer.visit(V17, ACC_PUBLIC | ACC_SUPER, name, null, "java/lang/Object", null);
        MethodVisitor method =
            writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "run", "(L" + INTERNAL + "$Counter;I)V", null, null);
        method.visitCode();
        Label loop = new Label();
        method.visitLabel(loop);
        method.visitVarInsn(ALOAD, 0);
        method.visitMethodInsn(INVOKEVIRTUAL, INTERNAL + "$Counter", "increment", "()I", false);
        method.visitMethodInsn(INVOKESTATIC, INTERNAL + "$Sink", "take", "(I)V", false);
        method.visitIincInsn(1, -1);
        method.visitVarInsn(ILOAD, 1);
        method.visitJumpInsn(IFGT, loop);
        method.visitInsn(RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
    private static void inaccessibleTargets(Path directory, Map<String, byte[]> original) throws Exception {
        String driver = INTERNAL + "/access/Driver", kernel = INTERNAL + "$Kernel.class";
        for (boolean privateMethod : new boolean[] {true, false}) {
            Map<String, byte[]> fixture = new HashMap<>(original);
            fixture.put(driver + ".class", accessFixture(driver));
            ClassNode type = new ClassNode();
            new ClassReader(fixture.get(kernel)).accept(type, 0);
            if (privateMethod) {
                for (MethodNode method : type.methods)
                    if (method.name.equals("increment"))
                        method.access = (method.access & ~ACC_PUBLIC) | ACC_PRIVATE;
            } else
                type.access &= ~ACC_PUBLIC;
            ClassWriter writer = new ClassWriter(0);
            type.accept(writer);
            fixture.put(kernel, writer.toByteArray());
            Path input = directory.resolve("access-" + privateMethod + ".jar");
            writeJar(input, fixture);
            Map<String, ClassNode> symbols = new HashMap<>();
            for (var source : new JarClassScanner().scan(input))
                symbols.put(source.internalName(), source.node());
            List<ClassModel> models = new ArrayList<>();
            for (ClassNode node : symbols.values()) {
                ClassModel model = new NativeMethodCollector().collect(node, symbols);
                if (model != null)
                    models.add(model);
            }
            var result = new OwnedCounterLoopOptimizer().optimize(input, symbols, models);
            check(!result.classes().containsKey(driver + ".class"),
                "caller bypassed inaccessible kernel: private method=" + privateMethod);
            fixture.putAll(result.classes());
            Loader loader = new Loader(fixture, ClassLoader.getPlatformClassLoader(), null);
            Class<?> counter = loader.loadClass(PREFIX + "$Counter"),
                     sink = loader.loadClass(PREFIX + "$Sink");
            Object state = counter.getConstructor(int.class).newInstance(1);
            sink.getMethod("reset", int.class).invoke(null, 0);
            loader.loadClass(driver.replace('/', '.'))
                .getMethod("run", counter, int.class)
                .invoke(null, state, 5);
            long expected = 0;
            for (int x = 2; x <= 6; x++) expected = expected * 1000003 + x;
            check((int) counter.getMethod("value").invoke(state) == 6
                    && sink.getField("checksum").getLong(null) == expected,
                "inaccessible kernel fallback changed behavior");
        }
    }
    static int run() throws Exception {
        checks = 0;
        Map<String, byte[]> original = new TreeMap<>();
        collect(OwnedCounterCases.class, original);
        original.put(INTERNAL + "$ExternalEntry.class", guardedFixture(false));
        original.put(INTERNAL + "$MissingHierarchy.class", guardedFixture(true));
        Path directory = Files.createTempDirectory("j2c-owned-checks-");
        ClassLoader saved = Thread.currentThread().getContextClassLoader();
        try {
            Path input = directory.resolve("input.jar"), output = directory.resolve("output.jar");
            writeJar(input, original);
            Map<String, ClassNode> symbols = new HashMap<>();
            for (var source : new JarClassScanner().scan(input))
                symbols.put(source.internalName(), source.node());
            List<ClassModel> models = new ArrayList<>();
            for (ClassNode type : symbols.values()) {
                ClassModel model = new NativeMethodCollector().collect(type, symbols);
                if (model != null)
                    models.add(model);
            }
            Thread.currentThread().setContextClassLoader(
                new ClassLoader(ClassLoader.getPlatformClassLoader()) {
                    @Override
                    public Class<?> loadClass(String name) throws ClassNotFoundException {
                        throw new ClassNotFoundException("poisoned context: " + name);
                    }
                });
            var result = new OwnedCounterLoopOptimizer().optimize(input, symbols, models);
            check(result.loops() == 6, "incorrect eligible owned loops: " + result.loops());
            check(result.classes().keySet().equals(Set.of(
                      INTERNAL + "$Counter.class", INTERNAL + "$Loops.class", INTERNAL + "$SubLoops.class")),
                "unexpected modified owner/caller classes: " + result.classes().keySet());
            check(!result.classes().containsKey(INTERNAL + "$ExternalEntry.class"),
                "external loop entry was rewritten");
            check(!result.classes().containsKey(INTERNAL + "$MissingHierarchy.class"),
                "missing frame hierarchy was guessed");
            check(result.classes().keySet().stream().noneMatch(n -> n.contains("Negative")),
                "shared, volatile, synchronized or observing loop changed");
            JarTransformer transformer =
                new JarTransformer(new NativeClassRewriter(), new RuntimeClassProvider());
            transformer.transform(input, output, Map.of(), result.classes());
            Map<String, byte[]> optimized = readJar(output);
            for (String suffix : new String[] {"$Kernel", "$ColdKernel", "$Negative", "$Negative$Shared",
                     "$Negative$VolatileOwned", "$Negative$LockedOwned", "$OverrideCounter", "$ExternalEntry",
                     "$MissingHierarchy"})
                check(Arrays.equals(original.get(INTERNAL + suffix + ".class"),
                          optimized.get(INTERNAL + suffix + ".class")),
                    "unexpected fixture rewrite: " + suffix);
            String expected = OwnedCounterCases.Probe.verify();
            Loader loader = new Loader(optimized, ClassLoader.getPlatformClassLoader(), null);
            String actual = (String) loader.loadClass(PREFIX + "$Probe").getMethod("verify").invoke(null);
            check(actual.equals(expected), "owned loop results, exceptions or initialization order changed");
            loaderFallback(original, optimized);
            try (JarFile jar = new JarFile(output.toFile())) {
                check(jar.getJarEntry("META-INF/FIXTURE.SF") == null,
                    "caller-only rewrite kept stale signature");
                check(jar.getManifest().getEntries().isEmpty(), "caller-only rewrite kept stale digests");
            }
            byte[] previous = Files.readAllBytes(output);
            boolean rejected = false;
            try {
                transformer.transform(input, output, Map.of(), Map.of("missing.class", new byte[] {1}));
            } catch (IOException expectedFailure) {
                rejected = true;
            }
            check(rejected && Arrays.equals(previous, Files.readAllBytes(output)),
                "missing caller class damaged previous output");
            inaccessibleTargets(directory, original);
            return checks + Integer.parseInt(actual.substring(0, actual.indexOf(':')));
        } finally {
            Thread.currentThread().setContextClassLoader(saved);
            System.clearProperty("j2c.owned.childInitialized");
            Path root = directory.toRealPath(),
                 temporary = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
            if (!root.getParent().equals(temporary)
                || !root.getFileName().toString().startsWith("j2c-owned-checks-"))
                throw new IllegalStateException("Invalid cleanup path");
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
