package ru.wudeno.j2cpp;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import ru.wudeno.j2cpp.annotations.Native;
import ru.wudeno.j2cpp.core.*;
import ru.wudeno.j2cpp.generator.*;
import ru.wudeno.j2cpp.model.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

public final class GeneratorChecks {
    public static final class Cases {
        @Native
        public static int increment(int x) {
            return x + 1;
        }
        @Native
        public static int commuted(int x) {
            return 5 + x + 49;
        }
        @Native
        public static long commutedWide(long x) {
            return 5L + x + 49L;
        }
        @Native
        public static double orderedFp(double x) {
            return 5.0 + x + 49.0;
        }
        @Native
        public static int captured(int n) {
            IntUnaryOperator f = x -> x + n;
            return f.applyAsInt(5);
        }
        @Native
        public static int callCaptured(int n) {
            return captured(n);
        }
        @Native
        public static int nested(int n) {
            IntUnaryOperator f = x -> x + n;
            IntSupplier g = () -> f.applyAsInt(5);
            return g.getAsInt();
        }
        @Native
        public static int selected(int n, int kind) {
            IntUnaryOperator a = x -> x + n, b = x -> x - n, c = x -> x ^ n;
            IntUnaryOperator f = kind == 0 ? a : kind == 1 ? b : c;
            return f.applyAsInt(31);
        }
        @Native
        public static long selectedWide(long n, int kind) {
            LongUnaryOperator a = x -> x + n, b = x -> x - n, c = x -> x ^ n;
            LongUnaryOperator f = kind == 0 ? a : kind == 1 ? b : c;
            return f.applyAsLong(31);
        }
        @Native
        public static int nullable(int n, int kind) {
            IntUnaryOperator a = x -> x + n;
            IntUnaryOperator f = kind == 0 ? a : null;
            return f.applyAsInt(31);
        }
        @Native
        public static int externalMerge(int n, int kind, IntUnaryOperator supplied) {
            IntUnaryOperator a = x -> x + n;
            IntUnaryOperator f = kind == 0 ? a : supplied;
            return f.applyAsInt(31);
        }
        @Native
        public static int recaptured() {
            IntUnaryOperator previous = x -> x;
            int i = 0, sum = 0;
            do {
                int captured = i;
                IntUnaryOperator current = x -> x + captured;
                sum += previous.applyAsInt(1);
                previous = current;
            } while (++i < 4);
            return sum;
        }
        @Native
        public static IntUnaryOperator escaped(int n) {
            return x -> x + n;
        }
        @Native
        public static boolean observed(int n) {
            IntUnaryOperator f = x -> x + n;
            return f != null;
        }
        @Native
        public static int conditional(int n) {
            if (n == 0)
                return 7;
            IntUnaryOperator f = x -> x + n;
            return f.applyAsInt(5);
        }
        @Native
        public static int adapted(int n) {
            Function<Integer, Integer> f = x -> x + n;
            return f.apply(5);
        }
        @Native
        public static int synchronizedTarget(int n) {
            IntUnaryOperator f = Cases::locked;
            return f.applyAsInt(n);
        }
        @Native
        public static int recursiveTarget(int n) {
            IntUnaryOperator f = Cases::recursive;
            return f.applyAsInt(n);
        }
        @Native
        public static int loop(int n) {
            int sum = 0;
            for (int i = 0; i < n; i++) sum += i;
            return sum;
        }
        @Native
        public static int divide(int a, int b) {
            return a / b;
        }
        @Native
        public static int array(int[] values) {
            return values[0];
        }
        private static synchronized int locked(int n) {
            return n;
        }
        private static int recursive(int n) {
            return n == 0 ? 0 : recursive(n - 1) + 1;
        }
    }
    private static int checks;
    private static void check(boolean value, String message) {
        checks++;
        if (!value)
            throw new AssertionError(message);
    }
    public static void main(String[] args) throws Throwable {
        byte[] bytes;
        try (var input = Cases.class.getResourceAsStream("GeneratorChecks$Cases.class")) {
            bytes = input.readAllBytes();
        }
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        ClassModel model = new NativeMethodCollector().collect(node);
        Map<String, MethodModel> methods = new HashMap<>();
        for (MethodModel method : model.methods()) methods.put(method.name(), method);
        check(methods.get("captured").bootstrapChecks().size() == 1, "capture was not specialized");
        check(methods.get("nested").bootstrapChecks().size() == 2, "nested capture was not specialized");
        for (String name : List.of("escaped", "observed", "conditional", "adapted", "synchronizedTarget",
                 "recursiveTarget", "nullable", "externalMerge", "recaptured"))
            check(methods.get(name).bootstrapChecks().isEmpty(), "unsafe lambda specialization: " + name);
        for (String name : List.of("increment", "captured", "nested", "selected", "selectedWide", "commuted",
                 "commutedWide", "orderedFp"))
            check(LeafMethodAnalysis.eligible(methods.get(name)), "missing bounded leaf: " + name);
        for (String name : List.of("selected", "selectedWide"))
            check(methods.get(name).bootstrapChecks().size() == 3,
                "polymorphic local lambda was not specialized: " + name);
        for (String name : List.of("loop", "divide", "array", "escaped", "recursiveTarget"))
            check(!LeafMethodAnalysis.eligible(methods.get(name)), "unsafe critical downcall: " + name);

        InvokeDynamicInsnNode factory = methods.get("captured").bootstrapChecks().get(0);
        JavaBridgeRegistry bridges = new JavaBridgeRegistry(node.name, false);
        var validation = bridges.validateFactories(List.of(factory));
        MethodNode bridge = bridges.methods().get(validation.index());
        boolean originalBootstrap = false;
        for (AbstractInsnNode insn : bridge.instructions)
            if (insn instanceof InvokeDynamicInsnNode dynamic)
                originalBootstrap |=
                    dynamic.bsm.equals(factory.bsm) && Arrays.equals(dynamic.bsmArgs, factory.bsmArgs);
        check(originalBootstrap, "factory linkage validation was lost");
        MethodNode source =
            node.methods.stream().filter(m -> m.name.equals("captured")).findFirst().orElseThrow();
        MethodNode invalid = new MethodNode(Opcodes.ASM9, source.access, source.name, source.desc,
            source.signature, source.exceptions.toArray(String[] ::new));
        source.accept(invalid);
        for (AbstractInsnNode insn : invalid.instructions) {
            if (insn instanceof InvokeDynamicInsnNode dynamic)
                dynamic.name = "missingSam";
            if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEINTERFACE)
                call.name = "missingSam";
        }
        check(new LambdaSpecializer(node).specialize(invalid).bootstrapChecks().isEmpty(),
            "nonexistent interface member was optimized away");
        ClassNode spoofed = new ClassNode();
        spoofed.name = "java/util/function/IntUnaryOperator";
        spoofed.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT;
        spoofed.methods.add(
            new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "missingSam", "(I)I", null, null));
        check(new LambdaSpecializer(node, Map.of(spoofed.name, spoofed))
                  .specialize(invalid)
                  .bootstrapChecks()
                  .isEmpty(),
            "jar metadata shadowed the platform interface");
        check(!new ScalarMethodEmitter().tryEmit(methods.get("increment")).code().contains("ArrayScope"),
            "array scope in a primitive leaf");
        Map<String, MethodModel> signatures = new HashMap<>();
        for (MethodModel method : model.methods()) signatures.put(method.name() + method.desc(), method);
        String callerCode = new CppMethodEmitter()
                                .emit(methods.get("callCaptured"), new JavaBridgeRegistry(node.name, false),
                                    signatures, model.fields())
                                .code();
        check(callerCode.contains("CallStaticIntMethodA"),
            "direct native call bypassed factory linkage validation");
        for (String name : List.of("increment", "captured", "nested")) {
            byte[] payload = LeafBytecodeEmitter.emit(methods.get(name));
            var hidden = java.lang.invoke.MethodHandles
                             .privateLookupIn(Cases.class, java.lang.invoke.MethodHandles.lookup())
                             .defineHiddenClass(payload, true);
            check(hidden.lookupClass().isHidden(), "leaf carrier is not hidden");
            var target = hidden.findStatic(
                hidden.lookupClass(), "invoke", java.lang.invoke.MethodType.methodType(int.class, int.class));
            check((int) target.invokeExact(-13) == (name.equals("increment") ? -12 : -8),
                "incorrect hidden leaf: " + name);
        }
        var relocate = Class.forName("ru.wudeno.j2cpp.runtime.LeafClassFile")
                           .getDeclaredMethod("relocate", byte[].class, Class.class);
        relocate.setAccessible(true);
        byte[] moved = (byte[]) relocate.invoke(null, LeafBytecodeEmitter.emit(methods.get("nested")),
            ru.wudeno.j2cpp.checks.RelocationHost.class);
        var movedLookup = ru.wudeno.j2cpp.checks.RelocationHost.lookup().defineHiddenClass(moved, true);
        check(movedLookup.lookupClass().getPackageName().equals("ru.wudeno.j2cpp.checks"),
            "leaf package was not relocated");
        check((int) movedLookup
                    .findStatic(movedLookup.lookupClass(), "invoke",
                        java.lang.invoke.MethodType.methodType(int.class, int.class))
                    .invokeExact(8)
                == 13,
            "relocated leaf changed behavior");
        ClassNode compact = new ClassNode();
        for (String name : List.of("commuted", "commutedWide", "orderedFp")) {
            byte[] payload = LeafBytecodeEmitter.emit(methods.get(name));
            var hidden = java.lang.invoke.MethodHandles
                             .privateLookupIn(Cases.class, java.lang.invoke.MethodHandles.lookup())
                             .defineHiddenClass(payload, true);
            ClassNode body = new ClassNode();
            new ClassReader(payload).accept(body, 0);
            if (!name.equals("orderedFp"))
                check(body.methods.get(0).instructions.size() == 4,
                    "left constant blocked integer reassociation");
            if (name.equals("commuted")) {
                var target = hidden.findStatic(hidden.lookupClass(), "invoke",
                    java.lang.invoke.MethodType.methodType(int.class, int.class));
                for (int value : new int[] {Integer.MIN_VALUE, Integer.MAX_VALUE, -1, 0, 1})
                    check((int) target.invokeExact(value) == Cases.commuted(value),
                        "commuted int overflow changed");
            } else if (name.equals("commutedWide")) {
                var target = hidden.findStatic(hidden.lookupClass(), "invoke",
                    java.lang.invoke.MethodType.methodType(long.class, long.class));
                for (long value : new long[] {Long.MIN_VALUE, Long.MAX_VALUE, -1, 0, 1})
                    check((long) target.invokeExact(value) == Cases.commutedWide(value),
                        "commuted long overflow changed");
            } else {
                var target = hidden.findStatic(hidden.lookupClass(), "invoke",
                    java.lang.invoke.MethodType.methodType(double.class, double.class));
                for (double value :
                    new double[] {0.0, -0.0, 0x1.0p54, -0x1.0p54, Double.NaN, Double.POSITIVE_INFINITY})
                    check(Double.doubleToLongBits((double) target.invokeExact(value))
                            == Double.doubleToLongBits(Cases.orderedFp(value)),
                        "FP addition was reassociated");
            }
        }
        for (String name : List.of("selected", "selectedWide")) {
            var selected = java.lang.invoke.MethodHandles
                               .privateLookupIn(Cases.class, java.lang.invoke.MethodHandles.lookup())
                               .defineHiddenClass(LeafBytecodeEmitter.emit(methods.get(name)), true);
            boolean wide = name.equals("selectedWide");
            var target = selected.findStatic(selected.lookupClass(), "invoke",
                java.lang.invoke.MethodType.methodType(
                    wide ? long.class : int.class, wide ? long.class : int.class, int.class));
            for (int kind : new int[] {Integer.MIN_VALUE, -1, 0, 1, 2, Integer.MAX_VALUE}) {
                if (wide) {
                    for (long n : new long[] {Long.MIN_VALUE, -1, 0, 1, Long.MAX_VALUE})
                        check((long) target.invokeExact(n, kind) == Cases.selectedWide(n, kind),
                            "wide dispatch changed capture/overflow");
                } else {
                    for (int n : new int[] {Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE})
                        check((int) target.invokeExact(n, kind) == Cases.selected(n, kind),
                            "dispatch changed capture/overflow");
                }
            }
        }
        new ClassReader(LeafBytecodeEmitter.emit(methods.get("nested"))).accept(compact, 0);
        check(compact.methods.get(0).instructions.size() == 4,
            "scalarized lambda still contains temporary locals");
        MethodNode dag = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "dag", "(I)I", null, null);
        dag.instructions.add(new VarInsnNode(Opcodes.ILOAD, 0));
        for (int i = 0; i < 40; i++) {
            dag.instructions.add(new InsnNode(Opcodes.DUP));
            dag.instructions.add(new InsnNode(Opcodes.IADD));
        }
        dag.instructions.add(new InsnNode(Opcodes.IRETURN));
        dag.maxLocals = 1;
        dag.maxStack = 2;
        MethodModel dagModel = new MethodModel(node.name, dag);
        check(PrimitiveLeafOptimizer.optimize(dagModel) == null, "expression expansion must stay bounded");
        var dagLookup = java.lang.invoke.MethodHandles
                            .privateLookupIn(Cases.class, java.lang.invoke.MethodHandles.lookup())
                            .defineHiddenClass(LeafBytecodeEmitter.emit(dagModel), true);
        check((int) dagLookup
                    .findStatic(dagLookup.lookupClass(), "invoke",
                        java.lang.invoke.MethodType.methodType(int.class, int.class))
                    .invokeExact(13)
                == 0,
            "DAG fallback changed integer overflow");
        Path output = Files.createTempDirectory("j2cpp-generator-checks-");
        try {
            var plans = new CppProjectGenerator().generate(new OutputLayout(output), List.of(model));
            var plan = plans.get(node.name);
            check(plan.bindings().stream().filter(b -> !b.leafSymbol().isEmpty()).count() == 8,
                "incorrect critical leaf exports");
            check(plan.code().contains("0xca,0xfe,0xba,0xbe,"),
                "hidden class payload is missing from native source");
            byte[] rewritten = new NativeClassRewriter().rewrite(bytes, plan).bytecode();
            ClassNode transformed = new ClassNode();
            new ClassReader(rewritten).accept(transformed, 0);
            check(transformed.methods.stream()
                        .filter(m
                            -> m.name.endsWith("$bytecode") && (m.access & Opcodes.ACC_NATIVE) != 0
                                && m.instructions.size() == 0)
                        .count()
                    == 8,
                "payload getters must remain native declarations in the jar");
            Set<String> names = new HashSet<>();
            for (MethodNode m : transformed.methods)
                check(names.add(m.name + m.desc), "duplicate generated method");
            for (MethodNode m : transformed.methods)
                if (m.name.equals("captured")) {
                    int sites = 0;
                    for (AbstractInsnNode insn : m.instructions) {
                        check(!(insn instanceof FieldInsnNode f && f.name.equals("$j2cpp$context")),
                            "volatile metadata on hot path");
                        if (insn instanceof InvokeDynamicInsnNode call) {
                            sites++;
                            check(call.bsm.getName().equals("bootstrap"), "wrong native bootstrap");
                        }
                    }
                    check(sites == 1, "native entry must have one constant call site");
                }
            verifyDuplicateNativeClass(bytes, node.name, output);
        } finally {
            Path cleanup = output.toRealPath();
            Path temporaryRoot = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
            if (!cleanup.getParent().equals(temporaryRoot)
                || !cleanup.getFileName().toString().startsWith("j2cpp-generator-checks-"))
                throw new IllegalStateException(
                    "Refusing cleanup outside the generated temporary directory: " + cleanup);
            try (var paths = Files.walk(cleanup)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        verifyRuntimeBundle(LeafBytecodeEmitter.emit(methods.get("nested")));
        checks += OwnedCounterChecks.run();
        System.out.println("PASS: " + checks + " generator/linkage/escape-analysis/owned-counter checks");
    }
    private static void verifyDuplicateNativeClass(byte[] bytes, String name, Path directory)
        throws Exception {
        Path input = directory.resolve("duplicate.jar"), destination = directory.resolve("duplicate-out");
        try (var jar = new java.util.jar.JarOutputStream(Files.newOutputStream(input))) {
            for (String entry : List.of(name + ".class", "META-INF/versions/17/" + name + ".class")) {
                jar.putNextEntry(new java.util.jar.JarEntry(entry));
                jar.write(bytes);
                jar.closeEntry();
            }
        }
        boolean rejected = false;
        try {
            new TranspilerApp().run(new ru.wudeno.j2cpp.cli.Arguments(input, destination, false));
        } catch (IllegalArgumentException expected) {
            rejected = expected.getMessage().startsWith("Multi-release/");
        }
        check(rejected, "duplicate native definitions reached code generation");
        check(!Files.exists(destination), "rejected compilation created output artifacts");
    }

    private static void verifyRuntimeBundle(byte[] leaf) throws Throwable {
        Map<String, byte[]> bundle = new RuntimeClassProvider().loadAll("probe/runtime/Runner");
        check(bundle.keySet().equals(Set.of("probe/runtime/Runner.class", "probe/runtime/NativeLibrary.class",
                  "probe/runtime/LeafClassFile.class", "probe/runtime/ForeignLinker.class")),
            "incomplete relocated runtime bundle");
        ClassLoader loader = new ClassLoader(ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] bytes = bundle.get(name.replace('.', '/') + ".class");
                if (bytes == null)
                    throw new ClassNotFoundException(name);
                return defineClass(name, bytes, 0, bytes.length);
            }
        };
        for (String name : bundle.keySet())
            check(loader.loadClass(name.substring(0, name.length() - 6).replace('/', '.')).getClassLoader()
                    == loader,
                "runtime helper escaped its defining loader");
        check(loader.loadClass("probe.runtime.Runner").getMethod("noOp").invoke(null) == null,
            "relocated runner failed to initialize");
        var relocate = loader.loadClass("probe.runtime.LeafClassFile")
                           .getDeclaredMethod("relocate", byte[].class, Class.class);
        relocate.setAccessible(true);
        byte[] code = (byte[]) relocate.invoke(null, leaf, ru.wudeno.j2cpp.checks.RelocationHost.class);
        var lookup = ru.wudeno.j2cpp.checks.RelocationHost.lookup().defineHiddenClass(code, true);
        check((int) lookup
                    .findStatic(lookup.lookupClass(), "invoke",
                        java.lang.invoke.MethodType.methodType(int.class, int.class))
                    .invokeExact(8)
                == 13,
            "bundled leaf relocation changed execution");
    }
}
