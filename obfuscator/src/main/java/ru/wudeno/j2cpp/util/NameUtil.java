package ru.wudeno.j2cpp.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class NameUtil {
    public static final String GENERATED_PREFIX = "$j2cpp$";
    private NameUtil() {}
    public static String digest(String value) {
        return digest(value.getBytes(StandardCharsets.UTF_8));
    }
    public static String digest(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
    public static String toIdentifier(String name) {
        return "c_" + digest(name);
    }
    public static String toFileName(String name) {
        return toIdentifier(name);
    }
    public static String methodFunctionName(String owner, String name, String desc) {
        return "m_" + digest(owner + "." + name + desc);
    }
    public static String nativeMethodName(String name, String desc) {
        return GENERATED_PREFIX + "native$" + digest(name + desc);
    }
    public static String registerFunctionName(String name) {
        return "register_" + digest(name);
    }
}
