package ru.nexusguard.protection.transpiler.model;

import java.util.List;
import java.util.Map;

public record ClassModel(String internalName, String sourceKey, List<MethodModel> methods, Map<String, Integer> fields) {}
