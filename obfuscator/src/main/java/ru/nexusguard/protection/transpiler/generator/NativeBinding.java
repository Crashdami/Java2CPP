package ru.nexusguard.protection.transpiler.generator;

public record NativeBinding(String javaName, String descriptor, String functionName,
                            String validationMethod, String leafSymbol) {}
