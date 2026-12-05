package ru.wudeno.j2cpp.model;

import java.util.List;
import java.util.Map;

public record ClassModel(
    String internalName, String sourceKey, List<MethodModel> methods, Map<String, Integer> fields) {}
