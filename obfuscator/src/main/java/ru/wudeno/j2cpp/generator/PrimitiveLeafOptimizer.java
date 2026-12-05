package ru.wudeno.j2cpp.generator;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;
import ru.wudeno.j2cpp.model.MethodModel;
import java.util.*;

public final class PrimitiveLeafOptimizer implements Opcodes {
    private record Expr(int opcode, Object value, Expr left, Expr right, int cost) {}
    private final MethodModel model;
    private final Map<AbstractInsnNode, Expr> arguments = new IdentityHashMap<>();
    private final Map<AbstractInsnNode, Expr> expressions = new IdentityHashMap<>();
    private Frame<SourceValue>[] frames;
    private PrimitiveLeafOptimizer(MethodModel model) {
        this.model = model;
    }
    public static InsnList optimize(MethodModel model) {
        return new PrimitiveLeafOptimizer(model).run();
    }
    private InsnList run() {
        if (!LeafMethodAnalysis.eligible(model))
            return null;
        for (AbstractInsnNode insn : model.node().instructions) {
            if (insn instanceof JumpInsnNode jump && jump.getOpcode() != GOTO
                || insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode)
                return null;
        }
        try {
            frames = new Analyzer<>(new SourceInterpreter(ASM9) {
                @Override
                public SourceValue newParameterValue(boolean instance, int local, Type type) {
                    VarInsnNode argument = new VarInsnNode(type.getOpcode(ILOAD), local);
                    arguments.put(argument, new Expr(argument.getOpcode(), local, null, null, 1));
                    return new SourceValue(type.getSize(), argument);
                }
                @Override
                public SourceValue copyOperation(AbstractInsnNode insn, SourceValue value) {
                    return value;
                }
            }).analyze(model.ownerInternalName(), model.node());
            InsnList output = new InsnList();
            Expr result = null;
            int returnOpcode = -1;
            for (int i = 0; i < model.node().instructions.size(); i++) {
                int opcode = model.node().instructions.get(i).getOpcode();
                if (frames[i] == null || opcode < IRETURN || opcode > RETURN)
                    continue;
                if (returnOpcode != -1)
                    return null;
                returnOpcode = opcode;
                if (opcode != RETURN)
                    result = expression(frames[i].getStack(frames[i].getStackSize() - 1));
            }
            if (returnOpcode == -1 || returnOpcode != RETURN && (result == null || result.cost > 128))
                return null;
            if (result != null)
                emit(result, output);
            output.add(new InsnNode(returnOpcode));
            return output;
        } catch (AnalyzerException | IllegalArgumentException e) {
            return null;
        }
    }
    private Expr expression(SourceValue source) {
        if (source.insns.size() != 1)
            return null;
        AbstractInsnNode insn = source.insns.iterator().next();
        if (arguments.containsKey(insn))
            return arguments.get(insn);
        if (expressions.containsKey(insn))
            return expressions.get(insn);
        int index = model.node().instructions.indexOf(insn), op = insn.getOpcode();
        if (index < 0 || frames[index] == null)
            return null;
        Frame<SourceValue> frame = frames[index];
        int depth = frame.getStackSize();
        Expr result;
        if (insn instanceof LdcInsnNode constant && constant.cst instanceof Number)
            result = constant(constant.cst);
        else if (insn instanceof IntInsnNode constant && (op == BIPUSH || op == SIPUSH))
            result = constant(constant.operand);
        else if (op >= ICONST_M1 && op <= ICONST_5)
            result = constant(op - ICONST_0);
        else if (op >= LCONST_0 && op <= LCONST_1)
            result = constant((long) (op - LCONST_0));
        else if (op >= FCONST_0 && op <= FCONST_2)
            result = constant((float) (op - FCONST_0));
        else if (op >= DCONST_0 && op <= DCONST_1)
            result = constant((double) (op - DCONST_0));
        else if (insn instanceof IincInsnNode increment)
            result = binary(IADD, expression(frame.getLocal(increment.var)), constant(increment.incr));
        else if (op >= IADD && op <= DREM || op >= ISHL && op <= LXOR || op >= LCMP && op <= DCMPG)
            result = binary(op, expression(frame.getStack(depth - 2)), expression(frame.getStack(depth - 1)));
        else if (op >= INEG && op <= DNEG || op >= I2L && op <= I2S) {
            Expr child = expression(frame.getStack(depth - 1));
            result = child == null ? null : new Expr(op, null, child, null, Math.min(257, child.cost + 1));
        } else
            result = null;
        expressions.put(insn, result);
        return result;
    }
    private static Expr constant(Object value) {
        return new Expr(LDC, value, null, null, 1);
    }
    private static Expr binary(int op, Expr left, Expr right) {
        if (left == null || right == null)
            return null;
        if (left.opcode == LDC && right.opcode == LDC) {
            Object a = left.value, b = right.value;
            if (a instanceof Integer x && b instanceof Integer y) {
                Integer value = switch (op) {
                    case IADD -> x + y;
                    case ISUB -> x - y;
                    case IMUL -> x* y;
                    case ISHL -> x << y;
                    case ISHR -> x >> y;
                    case IUSHR -> x >>> y;
                    case IAND -> x & y;
                    case IOR -> x | y;
                    case IXOR -> x ^ y;
                    default -> null;
                };
                if (value != null)
                    return constant(value);
            } else if (a instanceof Long x && b instanceof Long y) {
                Long value = switch (op) {
                    case LADD -> x + y;
                    case LSUB -> x - y;
                    case LMUL -> x* y;
                    case LAND -> x & y;
                    case LOR -> x | y;
                    case LXOR -> x ^ y;
                    default -> null;
                };
                if (value != null)
                    return constant(value);
            } else if (a instanceof Long x && b instanceof Integer y) {
                Long value = switch (op) {
                    case LSHL -> x << y;
                    case LSHR -> x >> y;
                    case LUSHR -> x >>> y;
                    default -> null;
                };
                if (value != null)
                    return constant(value);
            }
        }
        if ((op == IADD && left.value instanceof Integer || op == LADD && left.value instanceof Long)
            && left.opcode == LDC && right.opcode != LDC) {
            Expr temporary = left;
            left = right;
            right = temporary;
        }

        if ((op == IADD || op == LADD) && right.opcode == LDC && left.opcode == op && left.right != null
            && left.right.opcode == LDC
            && (op == IADD && right.value instanceof Integer && left.right.value instanceof Integer
                || op == LADD && right.value instanceof Long && left.right.value instanceof Long))
            return binary(op, left.left, binary(op, left.right, right));
        if (op == IADD && right.opcode == LDC && Integer.valueOf(0).equals(right.value)
            || op == LADD && right.opcode == LDC && Long.valueOf(0).equals(right.value))
            return left;
        return new Expr(op, null, left, right, Math.min(257, left.cost + right.cost + 1));
    }
    private static void emit(Expr expression, InsnList output) {
        if (expression.opcode >= ILOAD && expression.opcode <= DLOAD) {
            output.add(new VarInsnNode(expression.opcode, (Integer) expression.value));
            return;
        }
        if (expression.opcode == LDC) {
            Object value = expression.value;
            if (value instanceof Integer n) {
                if (n >= -1 && n <= 5)
                    output.add(new InsnNode(ICONST_0 + n));
                else if (n >= Byte.MIN_VALUE && n <= Byte.MAX_VALUE)
                    output.add(new IntInsnNode(BIPUSH, n));
                else if (n >= Short.MIN_VALUE && n <= Short.MAX_VALUE)
                    output.add(new IntInsnNode(SIPUSH, n));
                else
                    output.add(new LdcInsnNode(n));
            } else if (value instanceof Long n && (n == 0 || n == 1))
                output.add(new InsnNode(LCONST_0 + n.intValue()));
            else
                output.add(new LdcInsnNode(value));
            return;
        }
        emit(expression.left, output);
        if (expression.right != null)
            emit(expression.right, output);
        output.add(new InsnNode(expression.opcode));
    }
}
