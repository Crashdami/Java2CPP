package ru.nexusguard.protection.transpiler.generator;

import ru.nexusguard.protection.transpiler.core.OutputLayout;
import ru.nexusguard.protection.transpiler.model.ClassModel;
import ru.nexusguard.protection.transpiler.model.MethodModel;
import ru.nexusguard.protection.transpiler.template.Template;
import ru.nexusguard.protection.transpiler.util.NameUtil;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodNode;
import java.util.*;

public final class CppClassGenerator {
    public CppClassOutput generate(OutputLayout layout, ClassModel model, Template template, String runtimeFingerprint) {
        JavaBridgeRegistry bridges = new JavaBridgeRegistry(model.internalName(), false);
        Map<String, MethodModel> methods = new LinkedHashMap<>();
        for (MethodModel method : model.methods()) methods.put(method.name() + method.desc(), method);
        StringBuilder declarations = new StringBuilder(), bodies = new StringBuilder();
        List<NativeBinding> bindings = new ArrayList<>();
        CppMethodEmitter emitter = new CppMethodEmitter();
        for (MethodModel method : model.methods()) {
            MethodOutput output = emitter.emit(method, bridges, methods, model.fields());
            declarations.append(output.code(), 0, output.code().indexOf('{')).append(";\n");
            bodies.append(output.code()).append('\n');
            String desc = JavaBridgeRegistry.nativeDescriptor(method.desc(), (method.access() & Opcodes.ACC_STATIC) != 0);
            bindings.add(new NativeBinding(NameUtil.nativeMethodName(method.name(), method.desc()), "(J" + desc.substring(1), output.functionName()));
        }
        String registry = registry(model.internalName(), bindings, bridges.methods());
        String key = NameUtil.digest(model.sourceKey() + runtimeFingerprint + bodies + registry);
        String code = template.render(Map.of("METHODS", declarations + "\n" + bodies, "REGISTRATION", registry));
        return new CppClassOutput(model.internalName(), layout.classFile(model.internalName()).getFileName().toString(), key, code, bridges.methods(), "");
    }

    private String registry(String owner, List<NativeBinding> bindings, List<MethodNode> bridges) {
        CodeWriter out = new CodeWriter();
        out.line("jlong " + NameUtil.registerFunctionName(owner) + "(JNIEnv* env, jclass clazz) {"); out.indent();
        out.line("auto context = std::make_unique<ng::runtime::ClassContext>();");
        out.line("context->bridges.resize(" + bridges.size() + ");");
        out.line("context->fields = std::make_unique<std::atomic<jfieldID>[]>(" + bridges.size() + ");");
        out.line("context->constructors = std::make_unique<std::atomic<jmethodID>[]>(" + bridges.size() + ");");
        for (int i = 0; i < bridges.size(); i++) {
            MethodNode bridge = bridges.get(i);
            out.line("context->fields[" + i + "].store(nullptr, std::memory_order_relaxed);");
            out.line("context->constructors[" + i + "].store(nullptr, std::memory_order_relaxed);");
            out.line("context->bridges[" + i + "] = env->GetStaticMethodID(clazz, \"" + bridge.name + "\", \"" + bridge.desc + "\");");
            out.line("if (!context->bridges[" + i + "] || env->ExceptionCheck()) return 0;");
        }
        out.line("static const JNINativeMethod methods[] = {"); out.indent();
        for (NativeBinding b : bindings) out.line("{const_cast<char*>(\"" + b.javaName() + "\"), const_cast<char*>(\"" + b.descriptor() + "\"), reinterpret_cast<void*>(&" + b.functionName() + ")},");
        out.outdent(); out.line("};");
        out.line("if (env->RegisterNatives(clazz, methods, static_cast<jint>(sizeof(methods) / sizeof(methods[0]))) != JNI_OK) return 0;");
        out.line("return ng::runtime::retainContext(env, clazz, std::move(context));");
        out.outdent(); out.line("}");
        return out.toString();
    }
}
