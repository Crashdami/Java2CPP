package ru.wudeno.j2cpp.generator;

import ru.wudeno.j2cpp.core.OutputLayout;
import ru.wudeno.j2cpp.model.ClassModel;
import ru.wudeno.j2cpp.model.MethodModel;
import ru.wudeno.j2cpp.template.Template;
import ru.wudeno.j2cpp.util.NameUtil;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import ru.wudeno.j2cpp.util.TypeMapper;
import org.objectweb.asm.tree.MethodNode;
import java.util.*;

public final class CppClassGenerator {
    public CppClassOutput generate(
        OutputLayout layout, ClassModel model, Template template, String runtimeFingerprint) {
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
            String desc = JavaBridgeRegistry.nativeDescriptor(
                method.desc(), (method.access() & Opcodes.ACC_STATIC) != 0);
            String validation = method.bootstrapChecks().isEmpty()
                ? ""
                : bridges.validateFactories(method.bootstrapChecks()).name();
            String leaf = "";
            if (LeafMethodAnalysis.eligible(method)) {
                leaf =
                    "j2cpp_leaf_" + NameUtil.digest(model.sourceKey() + runtimeFingerprint + output.code());
                bodies.append(leafWrapper(method, output.functionName(), leaf));
                bodies.append(bytecodeGetter(output.functionName(), LeafBytecodeEmitter.emit(method)));
            }
            bindings.add(new NativeBinding(NameUtil.nativeMethodName(method.name(), method.desc()),
                "(J" + desc.substring(1), output.functionName(), validation, leaf));
        }
        String registry = registry(model.internalName(), bindings, bridges.methods());
        String key = NameUtil.digest(model.sourceKey() + runtimeFingerprint + bodies + registry);
        String code =
            template.render(Map.of("METHODS", declarations + "\n" + bodies, "REGISTRATION", registry));
        return new CppClassOutput(model.internalName(),
            layout.classFile(model.internalName()).getFileName().toString(), key, code, bridges.methods(), "",
            List.copyOf(bindings));
    }

    private String leafWrapper(MethodModel method, String function, String symbol) {
        TypeMapper types = new TypeMapper();
        Type result = Type.getReturnType(method.desc());
        Type[] args = Type.getArgumentTypes(method.desc());
        StringBuilder text = new StringBuilder("extern \"C\" JNIEXPORT ")
                                 .append(types.toJniType(result))
                                 .append(" JNICALL ")
                                 .append(symbol)
                                 .append('(');
        for (int i = 0; i < args.length; i++) {
            if (i > 0)
                text.append(", ");
            text.append(types.toJniType(args[i])).append(" p").append(i);
        }
        text.append(") {\n    ");
        if (result.getSort() != Type.VOID)
            text.append("return ");
        text.append(function).append("(nullptr, nullptr, 0");
        for (int i = 0; i < args.length; i++) text.append(", p").append(i);
        return text.append(");\n}\n").toString();
    }

    private String bytecodeGetter(String function, byte[] code) {
        CodeWriter out = new CodeWriter();
        out.line("static jbyteArray JNICALL bytecode_" + function + "(JNIEnv* env, jclass) {");
        out.indent();
        out.line("static const unsigned char code[] = {");
        out.indent();
        for (int i = 0; i < code.length; i += 16) {
            StringBuilder row = new StringBuilder();
            for (int j = i; j < Math.min(i + 16, code.length); j++)
                row.append(String.format(java.util.Locale.ROOT, "0x%02x,", code[j] & 255));
            out.line(row.toString());
        }
        out.outdent();
        out.line("};");
        out.line("auto result = env->NewByteArray(static_cast<jsize>(sizeof(code)));");
        out.line("if (!result) return nullptr;");
        out.line("env->SetByteArrayRegion(result, 0, static_cast<jsize>(sizeof(code)), "
            + "reinterpret_cast<const jbyte*>(code));");
        out.line("if (env->ExceptionCheck()) { env->DeleteLocalRef(result); return nullptr; }");
        out.line("return result;");
        out.outdent();
        out.line("}");
        return out.toString();
    }

    private String registry(String owner, List<NativeBinding> bindings, List<MethodNode> bridges) {
        CodeWriter out = new CodeWriter();
        out.line("jlong " + NameUtil.registerFunctionName(owner) + "(JNIEnv* env, jclass clazz) {");
        out.indent();
        out.line("auto context = std::make_unique<j2cpp::runtime::ClassContext>();");
        out.line("context->bridges.resize(" + bridges.size() + ");");
        out.line("context->fields = std::make_unique<std::atomic<jfieldID>[]>(" + bridges.size() + ");");
        out.line(
            "context->constructors = std::make_unique<std::atomic<jmethodID>[]>(" + bridges.size() + ");");
        for (int i = 0; i < bridges.size(); i++) {
            MethodNode bridge = bridges.get(i);
            out.line("context->fields[" + i + "].store(nullptr, std::memory_order_relaxed);");
            out.line("context->constructors[" + i + "].store(nullptr, std::memory_order_relaxed);");
            out.line("context->bridges[" + i + "] = env->GetStaticMethodID(clazz, \"" + bridge.name + "\", \""
                + bridge.desc + "\");");
            out.line("if (!context->bridges[" + i + "] || env->ExceptionCheck()) return 0;");
        }
        out.line("static const JNINativeMethod methods[] = {");
        out.indent();
        for (NativeBinding b : bindings) {
            out.line("{const_cast<char*>(\"" + b.javaName() + "\"), const_cast<char*>(\"" + b.descriptor()
                + "\"), reinterpret_cast<void*>(&" + b.functionName() + ")},");
            if (!b.leafSymbol().isEmpty())
                out.line("{const_cast<char*>(\"" + b.javaName()
                    + "$bytecode\"), const_cast<char*>(\"()[B\"), reinterpret_cast<void*>(&bytecode_"
                    + b.functionName() + ")},");
        }
        out.outdent();
        out.line("};");
        out.line("if (env->RegisterNatives(clazz, methods, static_cast<jint>(sizeof(methods) / "
            + "sizeof(methods[0]))) != JNI_OK) return 0;");
        out.line("return j2cpp::runtime::retainContext(env, clazz, std::move(context));");
        out.outdent();
        out.line("}");
        return out.toString();
    }
}
