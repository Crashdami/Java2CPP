package ru.wudeno.j2cpp.runtime;

import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Map;
import java.util.WeakHashMap;

public final class NativeRunner {
    private static final Map<Class<?>, Long> CONTEXTS = new WeakHashMap<>();
    private NativeRunner() {}

    public static synchronized long call(String key, Class<?> owner) {
        NativeLibrary.load();
        Long existing = CONTEXTS.get(owner);
        if (existing != null)
            return existing;
        long context = registerClass(key, owner);
        if (context == 0)
            throw new UnsatisfiedLinkError("Native class registration failed: " + owner.getName());
        CONTEXTS.put(owner, context);
        return context;
    }

    public static void noOp() {}

    public static CallSite bootstrap(MethodHandles.Lookup lookup, String name, MethodType type, String key,
        String leaf, MethodHandle validation) throws Throwable {
        Class<?> owner = lookup.lookupClass();
        long context = call(key, owner);

        validation.invokeExact();
        MethodType nativeType = type.insertParameterTypes(0, long.class);
        MethodHandle target =
            MethodHandles.insertArguments(lookup.findStatic(owner, name, nativeType), 0, context);
        String mode =
            System.getProperty("j2cpp.leafMode", Boolean.getBoolean("j2cpp.disableFfm") ? "jni" : "jit");
        if (!mode.equals("jit") && !mode.equals("ffm") && !mode.equals("jni"))
            throw new IllegalArgumentException("Unknown j2cpp.leafMode: " + mode);
        String selected = "JNI constant call site";
        if (!leaf.isEmpty() && mode.equals("jit")) {
            MethodHandle getter =
                lookup.findStatic(owner, name + "$bytecode", MethodType.methodType(byte[].class));
            byte[] code = (byte[]) getter.invokeExact();
            MethodHandles.Lookup hidden = lookup.defineHiddenClass(LeafClassFile.relocate(code, owner), true);
            target = hidden.findStatic(hidden.lookupClass(), "invoke", type);
            selected = "JIT leaf from DLL";
        } else if (!leaf.isEmpty() && mode.equals("ffm") && Runtime.version().feature() >= 22) {
            target = ForeignLinker.link(leaf, type);
            selected = "FFM critical";
        }
        if (Boolean.getBoolean("j2cpp.traceLinkage"))
            System.err.println("[J2CPP] " + owner.getName() + "." + name + type + " -> " + selected);
        return new ConstantCallSite(target);
    }

    private static native long registerClass(String key, Class<?> owner);
}
