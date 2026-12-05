package ru.wudeno.j2cpp.generator;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;
import ru.wudeno.j2cpp.model.MethodModel;
import ru.wudeno.j2cpp.util.NameUtil;
import ru.wudeno.j2cpp.util.TypeMapper;

public final class ScalarMethodEmitter implements Opcodes {
    private static final TypeMapper TYPES = new TypeMapper();
    private final String failureExit;
    public ScalarMethodEmitter() {
        this(null);
    }
    ScalarMethodEmitter(String failureExit) {
        this.failureExit = failureExit;
    }

    public MethodOutput tryEmit(MethodModel method) {
        if (!method.node().tryCatchBlocks.isEmpty())
            return null;
        if (reference(Type.getReturnType(method.desc())))
            return null;
        for (Type arg : Type.getArgumentTypes(method.desc())) {
            if (reference(arg)
                && !(arg.getSort() == Type.ARRAY && arg.getDimensions() == 1
                    && !reference(arg.getElementType())))
                return null;
        }
        if ((method.access() & ACC_STATIC) == 0) {
            for (AbstractInsnNode insn : method.node().instructions) {
                if (insn instanceof VarInsnNode var && var.getOpcode() == ALOAD && var.var == 0)
                    return null;
            }
        }
        for (AbstractInsnNode insn : method.node().instructions)
            if (!supported(insn))
                return null;
        try {
            return emit(method,
                new Analyzer<>(new BasicInterpreter()).analyze(method.ownerInternalName(), method.node()));
        } catch (AnalyzerException e) {
            throw new IllegalArgumentException(
                "Invalid bytecode in " + method.ownerInternalName() + "." + method.name() + method.desc(), e);
        }
    }

    private boolean supported(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op < 0)
            return true;
        if (insn instanceof LdcInsnNode ldc)
            return ldc.cst instanceof Number;
        if (insn instanceof IincInsnNode)
            return true;
        if (insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode)
            return true;
        if (insn instanceof VarInsnNode)
            return op >= ILOAD && op <= ALOAD || op >= ISTORE && op <= ASTORE;
        if (insn instanceof JumpInsnNode)
            return op >= IFEQ && op <= IF_ACMPNE || op == GOTO || op == IFNULL || op == IFNONNULL;
        if (insn instanceof IntInsnNode)
            return op == BIPUSH || op == SIPUSH;
        return op == NOP || op == ACONST_NULL || op == ARRAYLENGTH
            || op >= IALOAD && op <= SALOAD && op != AALOAD || op >= IASTORE && op <= SASTORE && op != AASTORE
            || op >= ICONST_M1 && op <= DCONST_1 || op >= POP && op <= SWAP || op >= IADD && op <= DCMPG
            || op >= IRETURN && op <= DRETURN || op == RETURN;
    }

    private MethodOutput emit(MethodModel method, Frame<BasicValue>[] frames) {
        String function =
            NameUtil.methodFunctionName(method.ownerInternalName(), method.name(), method.desc());
        Type result = Type.getReturnType(method.desc());
        Type[] args = Type.getArgumentTypes(method.desc());
        boolean isStatic = (method.access() & ACC_STATIC) != 0;
        StringBuilder signature = new StringBuilder("JNIEnv* env, jclass clazz, jlong metadata")
                                      .append(isStatic ? "" : ", jobject instance");
        for (int i = 0; i < args.length; i++)
            signature.append(", ").append(TYPES.toJniType(args[i])).append(" p").append(i);
        CodeWriter out = new CodeWriter();
        out.line("static " + TYPES.toJniType(result) + " JNICALL " + function + "(" + signature + ") {");
        out.indent();
        for (int i = 0; i < method.maxLocals(); i++) declare(out, "l", i);
        for (int i = 0; i < method.maxStack(); i++) declare(out, "s", i);
        long arrayCount = java.util.Arrays.stream(args).filter(type -> type.getSort() == Type.ARRAY).count();
        if (arrayCount != 0)
            out.line("j2cpp::numeric::ArrayScope<" + arrayCount + "> arrays(env);");
        int slot = isStatic ? 0 : 1;
        for (int i = 0; i < args.length; i++) {
            if (args[i].getSort() == Type.ARRAY) {
                out.line(local(slot, args[i]) + " = arrays.acquire(static_cast<jarray>(p" + i + "), '"
                    + args[i].getElementType().getDescriptor() + "');");
                out.line("if (env->ExceptionCheck()) "
                    + (result.getSort() == Type.VOID ? "return;" : "return 0;"));
            } else
                out.line(local(slot, args[i]) + " = p" + i + ";");
            slot += args[i].getSize();
        }
        ArrayBoundsAnalysis bounds = new ArrayBoundsAnalysis(method);
        bounds.declarations().forEach(
            (name, expression) -> out.line("const bool " + name + " = " + expression + ";"));
        if (bounds.declarations().isEmpty()) {
            emitBody(method, frames, bounds, false, "L", result, out);
        } else {
            out.line("if (" + String.join(" && ", bounds.declarations().keySet()) + ") {");
            out.indent();
            emitBody(method, frames, bounds, true, "F", result, out);
            out.outdent();
            out.line("} else {");
            out.indent();
            emitBody(method, frames, bounds, false, "S", result, out);
            out.outdent();
            out.line("}");
        }
        out.line(result.getSort() == Type.VOID ? "return;" : "return 0;");
        out.outdent();
        out.line("}");
        return new MethodOutput(function, out.toString());
    }

    private void emitBody(MethodModel method, Frame<BasicValue>[] frames, ArrayBoundsAnalysis bounds,
        boolean fast, String prefix, Type result, CodeWriter out) {
        InsnList insns = method.node().instructions;
        for (int i = 0; i < insns.size(); i++) {
            AbstractInsnNode insn = insns.get(i);
            if (frames[i] == null)
                continue;
            if (insn instanceof LabelNode) {
                out.line(prefix + i + ":;");
                continue;
            }
            if (insn.getOpcode() < 0)
                continue;
            out.line("{");
            out.indent();
            emitInstruction(insn, frames[i], insns, result, bounds, fast, prefix, out);
            out.outdent();
            out.line("}");
        }
    }

    private void declare(CodeWriter out, String prefix, int i) {
        out.line("j2cpp::numeric::ArrayView " + prefix + i + "a{};");
        out.line("jint " + prefix + i + "i = 0; jlong " + prefix + i + "j = 0; jfloat " + prefix + i
            + "f = 0; jdouble " + prefix + i + "d = 0;");
    }

    void emitInstruction(AbstractInsnNode insn, Frame<BasicValue> frame, InsnList insns, Type result,
        ArrayBoundsAnalysis bounds, boolean fast, String prefix, CodeWriter out) {
        int op = insn.getOpcode(), n = frame.getStackSize();
        if (insn instanceof VarInsnNode var) {
            boolean load = op <= ALOAD;
            Type type = new Type[] {Type.INT_TYPE, Type.LONG_TYPE, Type.FLOAT_TYPE, Type.DOUBLE_TYPE,
                Type.getType(Object.class)}[op - (load ? ILOAD : ISTORE)];
            out.line((load ? stack(n, type) : local(var.var, type)) + " = "
                + (load ? local(var.var, type) : stack(n - 1, type)) + ";");
        } else if (insn instanceof IincInsnNode inc) {
            out.line("l" + inc.var + "i = j2cpp::numeric::add(l" + inc.var + "i, static_cast<jint>("
                + inc.incr + "));");
        } else if (insn instanceof IntInsnNode number) {
            out.line(stack(n, Type.INT_TYPE) + " = " + number.operand + ";");
        } else if (insn instanceof LdcInsnNode ldc) {
            Object value = ldc.cst;
            Type type = value instanceof Integer ? Type.INT_TYPE
                : value instanceof Long          ? Type.LONG_TYPE
                : value instanceof Float         ? Type.FLOAT_TYPE
                                                 : Type.DOUBLE_TYPE;
            String literal;
            if (value instanceof Float f)
                literal = "j2cpp::numeric::fromBits<jfloat>(UINT32_C("
                    + Integer.toUnsignedString(Float.floatToRawIntBits(f)) + "))";
            else if (value instanceof Double d)
                literal = "j2cpp::numeric::fromBits<jdouble>(UINT64_C("
                    + Long.toUnsignedString(Double.doubleToRawLongBits(d)) + "))";
            else if (value instanceof Long l)
                literal = "j2cpp::numeric::fromBits<jlong>(UINT64_C(" + Long.toUnsignedString(l) + "))";
            else
                literal = value.toString();
            out.line(stack(n, type) + " = " + literal + ";");
        } else if (insn instanceof JumpInsnNode jump) {
            String label = prefix + insns.indexOf(jump.label);
            if (op == IFNULL || op == IFNONNULL)
                out.line("if (s" + (n - 1) + "a.object " + (op == IFNULL ? "==" : "!=") + " nullptr) goto "
                    + label + ";");
            else if (op == IF_ACMPEQ || op == IF_ACMPNE)
                out.line("if (env->IsSameObject(s" + (n - 2) + "a.object, s" + (n - 1) + "a.object) "
                    + (op == IF_ACMPEQ ? "==" : "!=") + " JNI_TRUE) goto " + label + ";");
            else if (op == GOTO)
                out.line("goto " + label + ";");
            else {
                String[] cmp = {"==", "!=", "<", ">=", ">", "<="};
                boolean binary = op >= IF_ICMPEQ;
                out.line("if (s" + (n - (binary ? 2 : 1)) + "i " + cmp[op - (binary ? IF_ICMPEQ : IFEQ)] + " "
                    + (binary ? "s" + (n - 1) + "i" : "0") + ") goto " + label + ";");
            }
        } else if (insn instanceof TableSwitchInsnNode table) {
            out.line("switch (s" + (n - 1) + "i) {");
            for (int i = 0; i < table.labels.size(); i++)
                out.line("case " + (table.min + i) + ": goto " + prefix + insns.indexOf(table.labels.get(i))
                    + ";");
            out.line("default: goto " + prefix + insns.indexOf(table.dflt) + "; }");
        } else if (insn instanceof LookupSwitchInsnNode lookup) {
            out.line("switch (s" + (n - 1) + "i) {");
            for (int i = 0; i < lookup.labels.size(); i++)
                out.line("case " + lookup.keys.get(i) + ": goto " + prefix
                    + insns.indexOf(lookup.labels.get(i)) + ";");
            out.line("default: goto " + prefix + insns.indexOf(lookup.dflt) + "; }");
        } else if (op == ACONST_NULL)
            out.line("s" + n + "a = {};");
        else if (op == ARRAYLENGTH) {
            String array = "s" + (n - 1) + "a";
            out.line("if (!" + array + ".notNull(env)) "
                + (result.getSort() == Type.VOID ? "return;" : "return 0;"));
            out.line("s" + (n - 1) + "i = " + array + ".length;");
        } else if (op >= IALOAD && op <= SALOAD || op >= IASTORE && op <= SASTORE)
            array(op, n, result, fast && bounds.guard(insn) != null, out);
        else if (op >= ICONST_M1 && op <= ICONST_5)
            out.line("s" + n + "i = " + (op - ICONST_0) + ";");
        else if (op >= LCONST_0 && op <= LCONST_1)
            out.line("s" + n + "j = " + (op - LCONST_0) + ";");
        else if (op >= FCONST_0 && op <= FCONST_2)
            out.line("s" + n + "f = " + (op - FCONST_0) + ".0f;");
        else if (op >= DCONST_0 && op <= DCONST_1)
            out.line("s" + n + "d = " + (op - DCONST_0) + ".0;");
        else if (op >= POP && op <= SWAP)
            shuffle(op, frame, out);
        else if (op >= IADD && op <= DREM)
            binary(op, n, result, out);
        else if (op >= INEG && op <= DNEG) {
            Type t = numericType(op - INEG);
            String s = stack(n - 1, t);
            out.line(s + " = " + (op <= LNEG ? "j2cpp::numeric::neg(" + s + ")" : "-" + s) + ";");
        } else if (op >= ISHL && op <= LXOR)
            bits(op, n, out);
        else if (op >= I2L && op <= I2S)
            convert(op, n, out);
        else if (op >= LCMP && op <= DCMPG) {
            Type type = op == LCMP ? Type.LONG_TYPE : op <= FCMPG ? Type.FLOAT_TYPE : Type.DOUBLE_TYPE;
            String a = stack(n - 2, type), b = stack(n - 1, type);
            int nan = op == FCMPG || op == DCMPG ? 1 : -1;
            out.line("s" + (n - 2) + "i = (" + a + " > " + b + ") ? 1 : (" + a + " == " + b + ") ? 0 : (" + a
                + " < " + b + ") ? -1 : " + nan + ";");
        } else if (op >= IRETURN && op <= DRETURN)
            out.line("return " + stack(n - 1, numericType(op - IRETURN)) + ";");
        else if (op == RETURN)
            out.line("return;");
        else if (op != NOP)
            throw new IllegalArgumentException("Unsupported scalar opcode: " + op);
    }

    private void array(int op, int n, Type result, boolean unchecked, CodeWriter out) {
        boolean load = op <= SALOAD;
        int kind = op - (load ? IALOAD : IASTORE);
        Type type = new Type[] {Type.INT_TYPE, Type.LONG_TYPE, Type.FLOAT_TYPE, Type.DOUBLE_TYPE,
            Type.getType(Object.class), Type.BYTE_TYPE, Type.CHAR_TYPE, Type.SHORT_TYPE}[kind];
        String array = "s" + (n - (load ? 2 : 3)) + "a";
        String index = "s" + (n - (load ? 1 : 2)) + "i";
        if (!unchecked)
            out.line("if (!" + array + ".check(env, " + index + ")) "
                + (result.getSort() == Type.VOID ? "return;" : "return 0;"));
        String elem = "static_cast<" + TYPES.toJniType(type) + "*>(" + array + ".data)[" + index + "]";
        if (load)
            out.line(
                stack(n - 2, type) + " = " + (kind == 5 ? array + ".loadByte(" + index + ")" : elem) + ";");
        else if (kind == 5)
            out.line(array + ".storeByte(" + index + ", s" + (n - 1) + "i);");
        else
            out.line(elem + " = "
                + (type == Type.SHORT_TYPE
                        ? "j2cpp::numeric::narrow<jshort>(" + stack(n - 1, type) + ")"
                        : "static_cast<" + TYPES.toJniType(type) + ">(" + stack(n - 1, type) + ")")
                + ";");
    }

    private void binary(int op, int n, Type result, CodeWriter out) {
        int group = (op - IADD) / 4;
        Type type = numericType((op - IADD) % 4);
        String a = stack(n - 2, type), b = stack(n - 1, type);
        boolean integer = type.getSort() == Type.INT || type.getSort() == Type.LONG;
        if (integer && group >= 3) {
            out.line("if (" + b + " == 0) { j2cpp::numeric::divideByZero(env); "
                + (failureExit != null                  ? failureExit
                        : result.getSort() == Type.VOID ? "return;"
                                                        : "return 0;")
                + " }");
        }
        String expression;
        if (integer)
            expression = "j2cpp::numeric::" + new String[] {"add", "sub", "mul", "div", "rem"}[group] + "("
                + a + ", " + b + ")";
        else if (group == 4)
            expression = "std::fmod(" + a + ", " + b + ")";
        else
            expression = a + " " + new String[] {"+", "-", "*", "/"}[group] + " " + b;
        out.line(a + " = " + expression + ";");
    }

    private void bits(int op, int n, CodeWriter out) {
        boolean wide = (op - ISHL) % 2 == 1;
        Type type = wide ? Type.LONG_TYPE : Type.INT_TYPE;
        String a = stack(n - 2, type);
        if (op <= LUSHR) {
            String fn = new String[] {"shl", "shr", "ushr"}[(op - ISHL) / 2];
            out.line(a + " = j2cpp::numeric::" + fn + "(" + a + ", s" + (n - 1) + "i);");
        } else
            out.line(a + " = " + a + " " + new String[] {"&", "|", "^"}[(op - IAND) / 2] + " "
                + stack(n - 1, type) + ";");
    }

    private void convert(int op, int n, CodeWriter out) {
        Type from, to;
        if (op <= I2D) {
            from = Type.INT_TYPE;
            to = numericType(op - I2L + 1);
        } else if (op <= L2D) {
            from = Type.LONG_TYPE;
            to = new Type[] {Type.INT_TYPE, Type.FLOAT_TYPE, Type.DOUBLE_TYPE}[op - L2I];
        } else if (op <= F2D) {
            from = Type.FLOAT_TYPE;
            to = new Type[] {Type.INT_TYPE, Type.LONG_TYPE, Type.DOUBLE_TYPE}[op - F2I];
        } else if (op <= D2F) {
            from = Type.DOUBLE_TYPE;
            to = numericType(op - D2I);
        } else {
            from = Type.INT_TYPE;
            to = new Type[] {Type.BYTE_TYPE, Type.CHAR_TYPE, Type.SHORT_TYPE}[op - I2B];
        }
        String source = stack(n - 1, from), expr;
        if ((from == Type.FLOAT_TYPE || from == Type.DOUBLE_TYPE)
            && (to == Type.INT_TYPE || to == Type.LONG_TYPE))
            expr = "j2cpp::numeric::fpToInt<" + TYPES.toJniType(to) + ">(" + source + ")";
        else if (from == Type.LONG_TYPE && to == Type.INT_TYPE)
            expr = "j2cpp::numeric::narrow<jint>(" + source + ")";
        else if (to == Type.BYTE_TYPE || to == Type.SHORT_TYPE)
            expr = "j2cpp::numeric::narrow<" + TYPES.toJniType(to) + ">(" + source + ")";
        else
            expr = "static_cast<" + TYPES.toJniType(to) + ">(" + source + ")";
        out.line(stack(n - 1, to) + " = " + expr + ";");
    }

    private void shuffle(int op, Frame<BasicValue> f, CodeWriter out) {
        int n = f.getStackSize();
        if (op == POP || op == POP2)
            return;
        int count, below;
        if (op == SWAP) {
            count = 1;
            below = 1;
        } else {
            boolean two = op >= DUP2;
            count = two && f.getStack(n - 1).getSize() == 1 ? 2 : 1;
            int slots = switch (op) {
                case DUP_X1, DUP2_X1 -> 1;
                case DUP_X2, DUP2_X2 -> 2;
                default -> 0;
            };
            below = 0;
            while (slots > 0) slots -= f.getStack(n - count - ++below).getSize();
        }
        int start = n - count - below;
        for (int i = start; i < n; i++)
            out.line("auto v" + i + " = " + stack(i, f.getStack(i).getType()) + ";");
        int dest = start;
        for (int i = n - count; i < n; i++)
            out.line(stack(dest++, f.getStack(i).getType()) + " = v" + i + ";");
        for (int i = start; i < n - count; i++)
            out.line(stack(dest++, f.getStack(i).getType()) + " = v" + i + ";");
        if (op != SWAP)
            for (int i = n - count; i < n; i++)
                out.line(stack(dest++, f.getStack(i).getType()) + " = v" + i + ";");
    }

    private static Type numericType(int index) {
        return new Type[] {Type.INT_TYPE, Type.LONG_TYPE, Type.FLOAT_TYPE, Type.DOUBLE_TYPE}[index];
    }
    private static boolean reference(Type t) {
        return t.getSort() == Type.OBJECT || t.getSort() == Type.ARRAY;
    }
    private static String suffix(Type t) {
        return switch (t.getSort()) {
            case Type.LONG -> "j";
            case Type.FLOAT -> "f";
            case Type.DOUBLE -> "d";
            case Type.ARRAY, Type.OBJECT -> "a";
            default -> "i";
        };
    }
    private static String stack(int i, Type type) {
        return "s" + i + suffix(type);
    }
    private static String local(int i, Type type) {
        return "l" + i + suffix(type);
    }
}
