package ru.wudeno.j2cpp.generator;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;
import ru.wudeno.j2cpp.model.MethodModel;
import java.util.*;

public final class ArrayBoundsAnalysis implements Opcodes {
    private final Map<AbstractInsnNode, String> guards = new IdentityHashMap<>();
    private final Map<String, String> declarations = new LinkedHashMap<>();
    public String guard(AbstractInsnNode insn) {
        return guards.get(insn);
    }
    public Map<String, String> declarations() {
        return Collections.unmodifiableMap(declarations);
    }

    public ArrayBoundsAnalysis(MethodModel model) {
        MethodNode method = model.node();
        InsnList code = method.instructions;
        int n = code.size();
        Set<Integer> arrays = new HashSet<>();
        int slot = (method.access & ACC_STATIC) != 0 ? 0 : 1;
        for (Type arg : Type.getArgumentTypes(method.desc)) {
            if (arg.getSort() == Type.ARRAY)
                arrays.add(slot);
            slot += arg.getSize();
        }
        if (arrays.isEmpty())
            return;
        for (AbstractInsnNode insn : code)
            if (insn instanceof VarInsnNode v && v.getOpcode() == ASTORE && arrays.contains(v.var))
                return;
        try {
            SourceInterpreter interpreter = new SourceInterpreter(ASM9) {
                @Override
                public SourceValue copyOperation(AbstractInsnNode insn, SourceValue value) {
                    return insn.getOpcode() >= DUP && insn.getOpcode() <= SWAP
                        ? value
                        : super.copyOperation(insn, value);
                }
            };
            Frame<SourceValue>[] frames =
                new Analyzer<>(interpreter).analyze(model.ownerInternalName(), method);
            int[][] edges = edges(code);
            for (int c = 0; c < n; c++) {
                if (!(code.get(c) instanceof JumpInsnNode condition) || condition.getOpcode() != IF_ICMPGE
                    || frames[c] == null)
                    continue;
                Frame<SourceValue> frame = frames[c];
                AbstractInsnNode left = source(frame.getStack(frame.getStackSize() - 2));
                AbstractInsnNode right = source(frame.getStack(frame.getStackSize() - 1));
                if (!(left instanceof VarInsnNode indexLoad) || indexLoad.getOpcode() != ILOAD
                    || !(right instanceof VarInsnNode boundLoad) || boundLoad.getOpcode() != ILOAD)
                    continue;
                int index = indexLoad.var, bound = boundLoad.var;
                VarInsnNode init = null, boundStore = null;
                IincInsnNode increment = null;
                boolean valid = true;
                for (AbstractInsnNode insn : code) {
                    if (insn instanceof VarInsnNode v && v.getOpcode() == ISTORE) {
                        if (v.var == index) {
                            if (init != null)
                                valid = false;
                            init = v;
                        }
                        if (v.var == bound) {
                            if (boundStore != null)
                                valid = false;
                            boundStore = v;
                        }
                    } else if (insn instanceof IincInsnNode inc) {
                        if (inc.var == bound)
                            valid = false;
                        if (inc.var == index) {
                            if (increment != null || inc.incr != 1)
                                valid = false;
                            increment = inc;
                        }
                    }
                }
                if (!valid || init == null || boundStore == null || increment == null)
                    continue;
                int initPos = code.indexOf(init), incPos = code.indexOf(increment),
                    boundPos = code.indexOf(boundStore);
                if (frames[initPos] == null || frames[boundPos] == null)
                    continue;
                if (source(top(frames[initPos], 0)) == null
                    || source(top(frames[initPos], 0)).getOpcode() != ICONST_0)
                    continue;
                AbstractInsnNode length = source(top(frames[boundPos], 0));
                if (length == null || length.getOpcode() != ARRAYLENGTH)
                    continue;
                int lengthPos = code.indexOf(length);
                AbstractInsnNode origin = source(top(frames[lengthPos], 0));
                if (!(origin instanceof VarInsnNode arrayLoad) || arrayLoad.getOpcode() != ALOAD
                    || !arrays.contains(arrayLoad.var))
                    continue;
                int falseEdge = code.indexOf(condition.label);

                if (reachable(0, c, initPos, edges) || reachable(0, c, boundPos, edges)
                    || reachable(0, incPos, c, edges) || reachable(falseEdge, incPos, c, edges)
                    || reachable(incPos + 1, incPos, c, edges))
                    continue;
                String guard = "range_safe_" + c;
                Set<Integer> used = new TreeSet<>();
                List<AbstractInsnNode> proven = new ArrayList<>();
                for (int a = 0; a < n; a++) {
                    int op = code.get(a).getOpcode();
                    boolean load = op >= IALOAD && op <= SALOAD && op != AALOAD;
                    boolean store = op >= IASTORE && op <= SASTORE && op != AASTORE;
                    if ((!load && !store) || frames[a] == null)
                        continue;
                    AbstractInsnNode idx = source(top(frames[a], load ? 0 : 1));
                    AbstractInsnNode arr = source(top(frames[a], load ? 1 : 2));
                    if (!(idx instanceof VarInsnNode iv) || iv.getOpcode() != ILOAD || iv.var != index
                        || !(arr instanceof VarInsnNode av) || av.getOpcode() != ALOAD
                        || !arrays.contains(av.var))
                        continue;

                    if (reachable(0, a, c, edges) || reachable(initPos + 1, a, c, edges)
                        || reachable(incPos + 1, a, c, edges) || reachable(falseEdge, a, c, edges))
                        continue;
                    used.add(av.var);
                    proven.add(code.get(a));
                }
                if (proven.isEmpty())
                    continue;
                String lengthExpr = "l" + arrayLoad.var + "a.length";
                StringBuilder expression = new StringBuilder(lengthExpr + " >= 0");
                for (int v : used)
                    if (v != arrayLoad.var)
                        expression.append(" && l").append(v).append("a.length >= ").append(lengthExpr);
                declarations.put(guard, expression.toString());
                for (AbstractInsnNode insn : proven) guards.put(insn, guard);
            }
        } catch (AnalyzerException e) {
            throw new IllegalArgumentException(
                "Cannot analyze array bounds in " + model.ownerInternalName() + "." + model.name(), e);
        }
    }

    private static SourceValue top(Frame<SourceValue> f, int offset) {
        return f.getStack(f.getStackSize() - offset - 1);
    }
    private static AbstractInsnNode source(SourceValue value) {
        return value.insns.size() == 1 ? value.insns.iterator().next() : null;
    }
    private static boolean reachable(int start, int target, int blocked, int[][] edges) {
        boolean[] seen = new boolean[edges.length];
        ArrayDeque<Integer> pending = new ArrayDeque<>();
        pending.add(start);
        while (!pending.isEmpty()) {
            int i = pending.removeLast();
            if (i < 0 || i >= edges.length || i == blocked || seen[i])
                continue;
            if (i == target)
                return true;
            seen[i] = true;
            for (int next : edges[i]) pending.add(next);
        }
        return false;
    }
    private static int[][] edges(InsnList code) {
        int[][] result = new int[code.size()][];
        for (int i = 0; i < code.size(); i++) {
            AbstractInsnNode insn = code.get(i);
            int op = insn.getOpcode();
            if (insn instanceof JumpInsnNode jump)
                result[i] = op == GOTO ? new int[] {code.indexOf(jump.label)}
                                       : new int[] {i + 1, code.indexOf(jump.label)};
            else if (insn instanceof TableSwitchInsnNode table) {
                result[i] = new int[table.labels.size() + 1];
                result[i][0] = code.indexOf(table.dflt);
                for (int j = 0; j < table.labels.size(); j++)
                    result[i][j + 1] = code.indexOf(table.labels.get(j));
            } else if (insn instanceof LookupSwitchInsnNode lookup) {
                result[i] = new int[lookup.labels.size() + 1];
                result[i][0] = code.indexOf(lookup.dflt);
                for (int j = 0; j < lookup.labels.size(); j++)
                    result[i][j + 1] = code.indexOf(lookup.labels.get(j));
            } else
                result[i] = op >= IRETURN && op <= RETURN || op == ATHROW ? new int[0] : new int[] {i + 1};
        }
        return result;
    }
}
