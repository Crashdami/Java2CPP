package ru.wudeno.j2cpp.generator;

public record NativeBinding(
    String javaName, String descriptor, String functionName, String validationMethod, String leafSymbol) {}
