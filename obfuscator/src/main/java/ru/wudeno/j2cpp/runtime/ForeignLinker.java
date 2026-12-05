package ru.wudeno.j2cpp.runtime;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.util.Optional;

final class ForeignLinker {
    private ForeignLinker() {}

    static MethodHandle link(String name, MethodType type) throws Throwable {
        Class<?> layout = Class.forName("java.lang.foreign.MemoryLayout");
        Class<?> valueLayout = Class.forName("java.lang.foreign.ValueLayout");
        Class<?> segment = Class.forName("java.lang.foreign.MemorySegment");
        Class<?> descriptor = Class.forName("java.lang.foreign.FunctionDescriptor");
        Class<?> linker = Class.forName("java.lang.foreign.Linker");
        Class<?> option = Class.forName("java.lang.foreign.Linker$Option");
        Object arguments = Array.newInstance(layout, type.parameterCount());
        for (int i = 0; i < type.parameterCount(); i++)
            Array.set(arguments, i, primitiveLayout(valueLayout, type.parameterType(i)));
        Object function =
            type.returnType() == void.class ? descriptor.getMethod("ofVoid", arguments.getClass())
                                                  .invoke(null, arguments)
                                            : descriptor.getMethod("of", layout, arguments.getClass())
                                                  .invoke(null,
                                                      primitiveLayout(valueLayout, type.returnType()),
                                                      arguments);
        Object options = Array.newInstance(option, 1);
        Array.set(options, 0, option.getMethod("critical", boolean.class).invoke(null, false));
        Class<?> lookup = Class.forName("java.lang.foreign.SymbolLookup");
        Object symbols = lookup.getMethod("loaderLookup").invoke(null);

        Optional<?> found = (Optional<?>) lookup.getMethod("find", String.class).invoke(symbols, name);
        Object symbol = found.orElseThrow(() -> new UnsatisfiedLinkError("Missing native leaf: " + name));
        Object nativeLinker = linker.getMethod("nativeLinker").invoke(null);
        MethodHandle target;
        try {
            target =
                (MethodHandle) linker.getMethod("downcallHandle", segment, descriptor, options.getClass())
                    .invoke(nativeLinker, symbol, function, options);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
        return target.asType(type);
    }

    private static Object primitiveLayout(Class<?> layout, Class<?> type)
        throws ReflectiveOperationException {
        String name;
        if (type == boolean.class)
            name = "BOOLEAN";
        else if (type == byte.class)
            name = "BYTE";
        else if (type == char.class)
            name = "CHAR";
        else if (type == short.class)
            name = "SHORT";
        else if (type == int.class)
            name = "INT";
        else if (type == long.class)
            name = "LONG";
        else if (type == float.class)
            name = "FLOAT";
        else if (type == double.class)
            name = "DOUBLE";
        else
            throw new IllegalArgumentException("Not a primitive native leaf type: " + type);
        return layout.getField("JAVA_" + name).get(null);
    }
}
