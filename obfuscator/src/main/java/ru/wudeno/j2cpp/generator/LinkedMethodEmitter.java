package ru.wudeno.j2cpp.generator;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;
import ru.wudeno.j2cpp.model.MethodModel;
import ru.wudeno.j2cpp.util.NameUtil;
import ru.wudeno.j2cpp.util.TypeMapper;
import java.util.Map;

public final class LinkedMethodEmitter implements Opcodes {
    private static final TypeMapper TYPES = new TypeMapper();
    private final ScalarMethodEmitter numeric = new ScalarMethodEmitter("goto exception;");

    public MethodOutput emit(MethodModel method, JavaBridgeRegistry bridges, Map<String, MethodModel> methods,
        Map<String, Integer> fields) {
        try {
            BasicInterpreter interpreter = new BasicInterpreter(ASM9) {
                @Override
                public BasicValue newValue(Type type) {
                    if (type != null && reference(type))
                        return new BasicValue(type);
                    return super.newValue(type);
                }
                @Override
                public BasicValue binaryOperation(AbstractInsnNode insn, BasicValue a, BasicValue b)
                    throws AnalyzerException {
                    if (insn.getOpcode() == AALOAD && a.getType() != null
                        && a.getType().getSort() == Type.ARRAY)
                        return newValue(Type.getType(a.getType().getDescriptor().substring(1)));
                    return super.binaryOperation(insn, a, b);
                }
            };
            return emit(method, bridges, methods, fields,
                new Analyzer<>(interpreter).analyze(method.ownerInternalName(), method.node()));
        } catch (AnalyzerException e) {
            throw new IllegalArgumentException(
                "Invalid bytecode in " + method.ownerInternalName() + "." + method.name() + method.desc(), e);
        }
    }

    private MethodOutput emit(MethodModel method, JavaBridgeRegistry bridges,
        Map<String, MethodModel> methods, Map<String, Integer> fields, Frame<BasicValue>[] frames) {
        Type result = Type.getReturnType(method.desc());
        Type[] args = Type.getArgumentTypes(method.desc());
        boolean isStatic = (method.access() & ACC_STATIC) != 0;
        String function =
            NameUtil.methodFunctionName(method.ownerInternalName(), method.name(), method.desc());
        StringBuilder signature = new StringBuilder("JNIEnv* env, jclass clazz, jlong metadata");
        if (!isStatic)
            signature.append(", jobject instance");
        for (int i = 0; i < args.length; i++)
            signature.append(", ").append(jni(args[i])).append(" p").append(i);
        CodeWriter out = new CodeWriter();
        out.line("static " + jni(result) + " JNICALL " + function + "(" + signature + ") {");
        out.indent();
        out.line("try {");
        out.indent();
        out.line("auto* context = "
            + "reinterpret_cast<j2cpp::runtime::ClassContext*>(static_cast<intptr_t>(metadata));");
        out.line("if (!context) { j2cpp::numeric::throwException(env, \"java/lang/UnsatisfiedLinkError\", "
            + "\"Missing native class context\"); " + defaultReturn(result) + " }");
        int referenceCapacity = method.maxLocals() + method.maxStack() + 8;
        if (referenceCapacity > 16) {
            out.line("if (env->EnsureLocalCapacity(" + referenceCapacity + ") != JNI_OK) {");
            out.indent();
            out.line("if (!env->ExceptionCheck()) j2cpp::numeric::throwException(env, "
                + "\"java/lang/OutOfMemoryError\", \"Native local reference capacity unavailable\");");
            out.line(defaultReturn(result));
            out.outdent();
            out.line("}");
        }
        out.line("j2cpp::runtime::RefArena<" + referenceCapacity + "> references(env);");
        out.line("int pc = -1;");
        for (int i = 0; i < method.maxLocals(); i++) declare(out, "l", i);
        for (int i = 0; i < method.maxStack(); i++) declare(out, "s", i);
        int slot = 0;
        if (!isStatic) {
            out.line("l0a = j2cpp::runtime::Ref::borrow(instance);");
            slot = 1;
        }
        for (int i = 0; i < args.length; i++) {
            out.line("l" + slot + suffix(args[i]) + " = "
                + (reference(args[i]) ? "j2cpp::runtime::Ref::borrow(p" + i + ")" : "p" + i) + ";");
            slot += args[i].getSize();
        }
        InsnList code = method.node().instructions;
        for (int i = 0; i < code.size(); i++) {
            AbstractInsnNode insn = code.get(i);
            Frame<BasicValue> frame = frames[i];
            if (frame == null)
                continue;
            if (insn instanceof LabelNode) {
                out.line("L" + i + ":;");
                continue;
            }
            if (insn.getOpcode() < 0)
                continue;
            out.line("{");
            out.indent();
            out.line("pc = " + i + ";");
            try {
                instruction(insn, frame, code, method, result, bridges, methods, fields, out);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(method.ownerInternalName() + "." + method.name()
                        + method.desc() + " at instruction " + i + ": " + ex.getMessage(),
                    ex);
            }
            out.outdent();
            out.line("}");
        }
        out.line(defaultReturn(result));
        out.line("exception:;");
        if (method.node().tryCatchBlocks.isEmpty()) {
            out.line(defaultReturn(result));
        } else {
            out.line("auto thrown = j2cpp::runtime::Ref::adopt(env, env->ExceptionOccurred());");
            out.line("env->ExceptionClear();");
            for (TryCatchBlockNode block : method.node().tryCatchBlocks) {
                out.line(
                    "if (pc >= " + code.indexOf(block.start) + " && pc < " + code.indexOf(block.end) + ") {");
                out.indent();
                if (block.type != null) {
                    JavaBridgeRegistry.Bridge bridge = bridges.classLiteral(block.type);
                    out.line("auto catchClass = j2cpp::runtime::Ref::adopt(env, "
                        + "env->CallStaticObjectMethodA(clazz, context->bridges[" + bridge.index()
                        + "], nullptr));");
                    out.line("if (env->ExceptionCheck()) " + defaultReturn(result));
                    out.line(
                        "if (env->IsInstanceOf(thrown.object, static_cast<jclass>(catchClass.object))) {");
                    out.indent();
                }
                for (int s = 0; s < method.maxStack(); s++) out.line("s" + s + "a = {};");
                out.line("s0a = thrown;");
                out.line("goto L" + code.indexOf(block.handler) + ";");
                if (block.type != null) {
                    out.outdent();
                    out.line("}");
                }
                out.outdent();
                out.line("}");
            }
            out.line("env->Throw(static_cast<jthrowable>(thrown.object));");
            out.line(defaultReturn(result));
        }
        out.outdent();
        out.line("} catch (const std::bad_alloc&) {");
        out.indent();
        out.line("if (!env->ExceptionCheck()) j2cpp::numeric::throwException(env, "
            + "\"java/lang/OutOfMemoryError\", \"Native reference allocation failed\");");
        out.line(defaultReturn(result));
        out.outdent();
        out.line("}");
        out.outdent();
        out.line("}");
        return new MethodOutput(function, out.toString());
    }

    private void instruction(AbstractInsnNode insn, Frame<BasicValue> frame, InsnList code,
        MethodModel method, Type result, JavaBridgeRegistry bridges, Map<String, MethodModel> methods,
        Map<String, Integer> fields, CodeWriter out) {
        int op = insn.getOpcode(), n = frame.getStackSize();

        if (insn instanceof FieldInsnNode field && (op == GETFIELD || op == PUTFIELD)
            && field.owner.equals(method.ownerInternalName())
            && fields.containsKey(field.name + ":" + field.desc)
            && (fields.get(field.name + ":" + field.desc)
                   & (ACC_VOLATILE | ACC_STATIC | (op == PUTFIELD ? ACC_FINAL : 0)))
                == 0) {
            field(field, n, bridges, out);
            return;
        }
        if (insn instanceof MethodInsnNode call && "<init>".equals(call.name)) {
            constructor(call, n, bridges, out);
            return;
        }
        if (insn instanceof MethodInsnNode call && direct(call, method, methods, n, out))
            return;
        if (insn instanceof TypeInsnNode type && op == NEW) {
            JavaBridgeRegistry.Bridge bridge = bridges.instruction(insn);
            out.line("auto type = j2cpp::runtime::Ref::adopt(env, env->CallStaticObjectMethodA(clazz, "
                + "context->bridges[" + bridge.index() + "], nullptr));");
            check(out);
            out.line("s" + n
                + ("a = j2cpp::runtime::Ref::adopt(env, "
                    + "env->AllocObject(static_cast<jclass>(type.object)));"));
            check(out);
            return;
        }
        if (op == MONITORENTER || op == MONITOREXIT) {
            String ref = "s" + (n - 1) + "a.object";
            out.line("if (!" + ref
                + (") { j2cpp::numeric::throwException(env, \"java/lang/NullPointerException\", \"null "
                    + "monitor\"); goto exception; }"));
            out.line("env->" + (op == MONITORENTER ? "MonitorEnter" : "MonitorExit") + "(" + ref + ");");
            check(out);
            return;
        }
        if (op == ARETURN) {
            out.line("return env->NewLocalRef(s" + (n - 1) + "a.object);");
            return;
        }
        if (op == ATHROW) {
            invoke(bridges.operation(new InsnNode(ATHROW), Type.VOID_TYPE, Type.getType(Throwable.class)), n,
                out);
            return;
        }
        if (op == ARRAYLENGTH || op >= IALOAD && op <= SALOAD || op >= IASTORE && op <= SASTORE) {
            invoke(bridges.arrayOperation(op), n, out);
            return;
        }
        if (insn instanceof MethodInsnNode || insn instanceof FieldInsnNode || insn instanceof TypeInsnNode
            || insn instanceof MultiANewArrayInsnNode || insn instanceof InvokeDynamicInsnNode
            || insn instanceof IntInsnNode && op == NEWARRAY
            || insn instanceof LdcInsnNode ldc && !(ldc.cst instanceof Number)) {
            Type receiver = null;
            if (insn instanceof MethodInsnNode call && op != INVOKESTATIC)
                receiver = frame.getStack(n - Type.getArgumentTypes(call.desc).length - 1).getType();
            else if (insn instanceof FieldInsnNode field && (op == GETFIELD || op == PUTFIELD))
                receiver = frame.getStack(n - (op == GETFIELD ? 1 : 2)).getType();
            invoke(bridges.instruction(insn, receiver), n, out);
            return;
        }
        numeric.emitInstruction(insn, frame, code, result, null, false, "L", out);
    }

    private void field(FieldInsnNode node, int depth, JavaBridgeRegistry bridges, CodeWriter out) {
        Type type = Type.getType(node.desc);
        boolean get = node.getOpcode() == GETFIELD;
        int receiver = depth - (get ? 1 : 2);
        JavaBridgeRegistry.Bridge bridge = bridges.reflectedField(node);
        out.line(
            "jfieldID field = j2cpp::runtime::resolveField(env, clazz, context, " + bridge.index() + ");");
        check(out);
        out.line("if (!field) { j2cpp::numeric::throwException(env, \"java/lang/NoSuchFieldError\", \"Native "
            + "field resolution failed\"); goto exception; }");
        out.line("if (!s" + receiver
            + ("a.object) { j2cpp::numeric::throwException(env, \"java/lang/NullPointerException\", \"null "
                + "field receiver\"); goto exception; }"));
        String kind = TYPES.callMethod(type, false).replace("Call", "").replace("Method", "");
        if (get) {
            String call = "env->Get" + kind + "Field(s" + receiver + "a.object, field)";
            if (reference(type))
                out.line("s" + receiver + "a = j2cpp::runtime::Ref::adopt(env, " + call + ");");
            else
                out.line("s" + receiver + suffix(type) + " = " + call + ";");
        } else {
            String value = value(depth - 1, type);
            if (type.getSort() == Type.BOOLEAN)
                value = "(" + value + " & 1)";
            out.line("env->Set" + kind + "Field(s" + receiver + "a.object, field, static_cast<" + jni(type)
                + ">(" + value + "));");
        }
        check(out);
    }

    private void invoke(JavaBridgeRegistry.Bridge bridge, int depth, CodeWriter out) {
        Type[] args = Type.getArgumentTypes(bridge.descriptor());
        Type result = Type.getReturnType(bridge.descriptor());
        int start = depth - args.length;
        arguments(args, start, out);
        String call = "env->" + TYPES.callMethod(result, true) + "A(clazz, context->bridges[" + bridge.index()
            + "], " + (args.length == 0 ? "nullptr" : "arguments") + ")";
        if (result.getSort() == Type.VOID)
            out.line(call + ";");
        else if (reference(result))
            out.line("s" + start + "a = j2cpp::runtime::Ref::adopt(env, " + call + ");");
        else
            out.line("s" + start + suffix(result) + " = " + call + ";");
        check(out);
    }

    private void constructor(MethodInsnNode call, int depth, JavaBridgeRegistry bridges, CodeWriter out) {
        Type[] args = Type.getArgumentTypes(call.desc);
        int receiver = depth - args.length - 1;
        arguments(args, receiver + 1, out);
        JavaBridgeRegistry.Bridge bridge = bridges.instruction(call);
        out.line(
            "auto type = j2cpp::runtime::Ref::adopt(env, env->GetObjectClass(s" + receiver + "a.object));");
        check(out);
        out.line("jmethodID init = j2cpp::runtime::resolveConstructor(env, clazz, "
            + "static_cast<jclass>(type.object), context, " + bridge.index() + ");");
        check(out);
        out.line("env->CallNonvirtualVoidMethodA(s" + receiver
            + "a.object, static_cast<jclass>(type.object), init, "
            + (args.length == 0 ? "nullptr" : "arguments") + ");");
        check(out);
    }

    private boolean direct(MethodInsnNode call, MethodModel caller, Map<String, MethodModel> methods,
        int depth, CodeWriter out) {
        if (call.getOpcode() != INVOKESTATIC || !call.owner.equals(caller.ownerInternalName()))
            return false;
        MethodModel target = methods.get(call.name + call.desc);
        if (target == null || (target.access() & ACC_SYNCHRONIZED) != 0
            || !target.bootstrapChecks().isEmpty())
            return false;

        if (new ScalarMethodEmitter().tryEmit(target) == null)
            return false;
        Type[] args = Type.getArgumentTypes(call.desc);
        Type result = Type.getReturnType(call.desc);
        int start = depth - args.length;
        StringBuilder invocation =
            new StringBuilder(NameUtil.methodFunctionName(call.owner, call.name, call.desc))
                .append("(env, clazz, metadata");
        for (int i = 0; i < args.length; i++) invocation.append(", ").append(value(start + i, args[i]));
        invocation.append(")");
        if (result.getSort() == Type.VOID)
            out.line(invocation + ";");
        else if (reference(result))
            out.line("s" + start + "a = j2cpp::runtime::Ref::adopt(env, " + invocation + ");");
        else
            out.line("s" + start + suffix(result) + " = " + invocation + ";");
        check(out);
        return true;
    }

    private void arguments(Type[] types, int start, CodeWriter out) {
        if (types.length == 0)
            return;
        out.line("jvalue arguments[" + types.length + "]{};");
        for (int i = 0; i < types.length; i++) {
            Type type = JavaBridgeRegistry.erase(types[i]);
            String field = reference(type) ? "l" : type.getDescriptor().toLowerCase();
            out.line("arguments[" + i + "]." + field + " = static_cast<" + jni(type) + ">("
                + value(start + i, type) + ");");
        }
    }

    private static String value(int slot, Type type) {
        return "s" + slot + suffix(type) + (reference(type) ? ".object" : "");
    }
    private static String suffix(Type type) {
        return switch (type.getSort()) {
            case Type.LONG -> "j";
            case Type.FLOAT -> "f";
            case Type.DOUBLE -> "d";
            case Type.ARRAY, Type.OBJECT -> "a";
            default -> "i";
        };
    }
    private static boolean reference(Type type) {
        return type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY;
    }
    private static String jni(Type type) {
        return TYPES.toJniType(JavaBridgeRegistry.erase(type));
    }
    private static void check(CodeWriter out) {
        out.line("if (env->ExceptionCheck()) goto exception;");
    }
    private static String defaultReturn(Type type) {
        return type.getSort() == Type.VOID ? "return;" : reference(type) ? "return nullptr;" : "return 0;";
    }
    private static void declare(CodeWriter out, String prefix, int i) {
        out.line("j2cpp::runtime::Ref " + prefix + i + "a;");
        out.line("jint " + prefix + i + "i = 0; jlong " + prefix + i + "j = 0; jfloat " + prefix + i
            + "f = 0; jdouble " + prefix + i + "d = 0;");
    }
}
