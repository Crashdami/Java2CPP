package ru.nexusguard.protection.transpiler.util;

import org.objectweb.asm.Type;

public final class TypeMapper {
    public String toJniType(Type type) {
        return switch (type.getSort()) {
            case Type.VOID -> "void";
            case Type.BOOLEAN -> "jboolean";
            case Type.BYTE -> "jbyte";
            case Type.CHAR -> "jchar";
            case Type.SHORT -> "jshort";
            case Type.INT -> "jint";
            case Type.LONG -> "jlong";
            case Type.FLOAT -> "jfloat";
            case Type.DOUBLE -> "jdouble";
            case Type.ARRAY, Type.OBJECT -> "jobject";
            default -> throw new IllegalArgumentException("Not a JNI value type: " + type);
        };
    }
    public String callMethod(Type type, boolean isStatic) {
        String kind = switch (type.getSort()) {
            case Type.VOID -> "Void";
            case Type.BOOLEAN -> "Boolean";
            case Type.BYTE -> "Byte";
            case Type.CHAR -> "Char";
            case Type.SHORT -> "Short";
            case Type.INT -> "Int";
            case Type.LONG -> "Long";
            case Type.FLOAT -> "Float";
            case Type.DOUBLE -> "Double";
            case Type.ARRAY, Type.OBJECT -> "Object";
            default -> throw new IllegalArgumentException("Not a JNI return type: " + type);
        };
        return (isStatic ? "CallStatic" : "Call") + kind + "Method";
    }
}
