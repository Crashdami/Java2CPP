package ru.nexusguard.protection.transpiler.generator;

import org.objectweb.asm.tree.MethodNode;
import java.util.List;

public record CppClassOutput(String internalName, String fileName, String classKey,
                             String code, List<MethodNode> bridges, String runnerInternalName, List<NativeBinding> bindings) {}
