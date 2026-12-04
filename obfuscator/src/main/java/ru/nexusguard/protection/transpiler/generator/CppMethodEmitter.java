package ru.nexusguard.protection.transpiler.generator;

import ru.nexusguard.protection.transpiler.model.MethodModel;
import java.util.Map;

public final class CppMethodEmitter {
    public MethodOutput emit(MethodModel method, JavaBridgeRegistry bridges, Map<String, MethodModel> methods, Map<String, Integer> fields) {
        try {
            new org.objectweb.asm.tree.analysis.Analyzer<>(new org.objectweb.asm.tree.analysis.BasicVerifier())
                    .analyze(method.ownerInternalName(), method.node());
        } catch (org.objectweb.asm.tree.analysis.AnalyzerException e) {
            throw new IllegalArgumentException("Invalid bytecode in " + method.ownerInternalName() + "." + method.name() + method.desc(), e);
        }
        MethodOutput scalar = new ScalarMethodEmitter().tryEmit(method);
        return scalar != null ? scalar : new LinkedMethodEmitter().emit(method, bridges, methods, fields);
    }
}
