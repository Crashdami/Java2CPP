package ru.nexusguard.protection.transpiler.core.runner;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.WeakHashMap;
import java.lang.invoke.*;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;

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

    public static void noOp() {}

    public static CallSite bootstrap(MethodHandles.Lookup lookup, String name, MethodType type,
                                     String key, String leaf, MethodHandle validation) throws Throwable {
        Class<?> owner = lookup.lookupClass();
        long context = call(key, owner);
        // Force original factory linkage before relying on its statically verified shape.
        validation.invokeExact();
        MethodType nativeType = type.insertParameterTypes(0, long.class);
        MethodHandle target = MethodHandles.insertArguments(lookup.findStatic(owner, name, nativeType), 0, context);
        String mode = System.getProperty("ng.leafMode", Boolean.getBoolean("ng.disableFfm") ? "jni" : "jit");
        if (!mode.equals("jit") && !mode.equals("ffm") && !mode.equals("jni"))
            throw new IllegalArgumentException("Unknown ng.leafMode: " + mode);
        String selected = "JNI constant call site";
        if (!leaf.isEmpty() && mode.equals("jit")) {
            MethodHandle getter = lookup.findStatic(owner, name + "$bytecode", MethodType.methodType(byte[].class));
            byte[] code = (byte[]) getter.invokeExact();
            MethodHandles.Lookup hidden = lookup.defineHiddenClass(relocateLeaf(code, owner), true);
            target = hidden.findStatic(hidden.lookupClass(), "invoke", type);
            selected = "JIT leaf from DLL";
        } else if (!leaf.isEmpty() && mode.equals("ffm") && Runtime.version().feature() >= 22) {
            target = linkLeaf(leaf, type);
            selected = "FFM critical";
        }
        if (Boolean.getBoolean("ng.traceLinkage"))
            System.err.println("[NexusGuard] " + owner.getName() + "." + name + type + " -> " + selected);
        return new ConstantCallSite(target);
    }

    private static byte[] relocateLeaf(byte[] code, Class<?> owner) throws IOException {
        var input = new java.io.DataInputStream(new java.io.ByteArrayInputStream(code));
        if (input.readInt() != 0xcafebabe) throw new IOException("Invalid leaf class file");
        input.skipNBytes(4);
        int count = input.readUnsignedShort();
        int[] starts = new int[count], ends = new int[count], classNames = new int[count];
        for (int i = 1; i < count; i++) {
            int tag = input.readUnsignedByte();
            switch (tag) {
                case 1 -> {
                    starts[i] = code.length - input.available();
                    int length = input.readUnsignedShort();
                    input.skipNBytes(length);
                    ends[i] = code.length - input.available();
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> input.skipNBytes(4);
                case 5, 6 -> { input.skipNBytes(8); i++; }
                case 7 -> classNames[i] = input.readUnsignedShort();
                case 8, 16, 19, 20 -> input.skipNBytes(2);
                case 15 -> input.skipNBytes(3);
                default -> throw new IOException("Unknown leaf constant pool tag: " + tag);
            }
        }
        input.readUnsignedShort(); // access flags
        int self = input.readUnsignedShort();
        if (self <= 0 || self >= count) throw new IOException("Invalid leaf class index");
        int name = classNames[self];
        if (name <= 0 || name >= count || starts[name] == 0) throw new IOException("Invalid leaf class name");
        String oldName = new java.io.DataInputStream(new java.io.ByteArrayInputStream(code, starts[name], ends[name] - starts[name])).readUTF();
        String prefix = owner.getPackageName().replace('.', '/');
        String newName = (prefix.isEmpty() ? "" : prefix + "/") + oldName.substring(oldName.lastIndexOf('/') + 1);
        if (oldName.equals(newName)) return code;
        var bytes = new java.io.ByteArrayOutputStream(code.length + newName.length());
        bytes.write(code, 0, starts[name]);
        new java.io.DataOutputStream(bytes).writeUTF(newName);
        bytes.write(code, ends[name], code.length - ends[name]);
        return bytes.toByteArray();
    }

    // Reflection occurs once at linkage; the hot target is a typed downcall MethodHandle.
    // Keeping FFM types out of this class's signatures preserves the JNI path on Java 17/21.
    private static MethodHandle linkLeaf(String name, MethodType type) throws Throwable {
        Class<?> layout = Class.forName("java.lang.foreign.MemoryLayout");
        Class<?> valueLayout = Class.forName("java.lang.foreign.ValueLayout");
        Class<?> segment = Class.forName("java.lang.foreign.MemorySegment");
        Class<?> descriptor = Class.forName("java.lang.foreign.FunctionDescriptor");
        Class<?> linker = Class.forName("java.lang.foreign.Linker");
        Class<?> option = Class.forName("java.lang.foreign.Linker$Option");
        Object arguments = Array.newInstance(layout, type.parameterCount());
        for (int i = 0; i < type.parameterCount(); i++)
            Array.set(arguments, i, primitiveLayout(valueLayout, type.parameterType(i)));
        Object function = type.returnType() == void.class
                ? descriptor.getMethod("ofVoid", arguments.getClass()).invoke(null, arguments)
                : descriptor.getMethod("of", layout, arguments.getClass()).invoke(null, primitiveLayout(valueLayout, type.returnType()), arguments);
        Object options = Array.newInstance(option, 1);
        Array.set(options, 0, option.getMethod("critical", boolean.class).invoke(null, false));
        Class<?> lookup = Class.forName("java.lang.foreign.SymbolLookup");
        Object symbols = lookup.getMethod("loaderLookup").invoke(null);
        // loaderLookup segments retain the DLL's defining loader through their automatic scope.
        java.util.Optional<?> found = (java.util.Optional<?>) lookup.getMethod("find", String.class).invoke(symbols, name);
        Object symbol = found.orElseThrow(() -> new UnsatisfiedLinkError("Missing native leaf: " + name));
        Object nativeLinker = linker.getMethod("nativeLinker").invoke(null);
        MethodHandle target;
        try {
            target = (MethodHandle) linker.getMethod("downcallHandle", segment, descriptor, options.getClass())
                    .invoke(nativeLinker, symbol, function, options);
        } catch (InvocationTargetException e) { throw e.getCause(); }
        return target.asType(type);
    }

    private static Object primitiveLayout(Class<?> layout, Class<?> type) throws ReflectiveOperationException {
        String name;
        if (type == boolean.class) name = "BOOLEAN";
        else if (type == byte.class) name = "BYTE";
        else if (type == char.class) name = "CHAR";
        else if (type == short.class) name = "SHORT";
        else if (type == int.class) name = "INT";
        else if (type == long.class) name = "LONG";
        else if (type == float.class) name = "FLOAT";
        else if (type == double.class) name = "DOUBLE";
        else throw new IllegalArgumentException("Not a primitive native leaf type: " + type);
        return layout.getField("JAVA_" + name).get(null);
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
