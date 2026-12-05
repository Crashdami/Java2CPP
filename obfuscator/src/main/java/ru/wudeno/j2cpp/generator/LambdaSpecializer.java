package ru.wudeno.j2cpp.generator;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;
import ru.wudeno.j2cpp.model.MethodModel;
import java.util.*;

public final class LambdaSpecializer implements Opcodes {
    private final ClassNode owner;
    private final Map<String, MethodNode> methods = new HashMap<>();
    private final Map<String, ClassNode> classes;
    public LambdaSpecializer(ClassNode owner) {
        this(owner, Map.of());
    }
    public LambdaSpecializer(ClassNode owner, Map<String, ClassNode> classes) {
        this.owner = owner;
        this.classes = classes;
        for (MethodNode m : owner.methods) methods.put(m.name + m.desc, m);
    }
    private record Factory(InvokeDynamicInsnNode instruction, MethodNode target, int[] captures, int tag) {}

    public MethodModel specialize(MethodNode original) {
        MethodModel unchanged = new MethodModel(owner.name, original);
        if (!original.tryCatchBlocks.isEmpty() || Type.getReturnType(original.desc).getSort() >= Type.ARRAY)
            return unchanged;
        MethodNode method = new MethodNode(ASM9, original.access, original.name, original.desc,
            original.signature, original.exceptions.toArray(String[] ::new));
        original.accept(method);
        Map<AbstractInsnNode, Factory> factories = new IdentityHashMap<>();
        boolean prefix = true;
        for (AbstractInsnNode insn : method.instructions.toArray()) {
            int op = insn.getOpcode();
            if (insn instanceof InvokeDynamicInsnNode dynamic) {
                MethodNode target = factoryTarget(dynamic);
                if (!prefix || target == null)
                    return unchanged;
                int[] captures = allocate(method, Type.getArgumentTypes(dynamic.desc));
                factories.put(insn, new Factory(dynamic, target, captures, factories.size()));
            } else if (op >= 0 && !prefixSafe(insn))
                prefix = false;
        }
        if (factories.isEmpty())
            return unchanged;
        int lastFactory =
            factories.keySet().stream().mapToInt(method.instructions::indexOf).max().orElseThrow();

        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof JumpInsnNode jump && method.instructions.indexOf(jump.label) <= lastFactory)
                return unchanged;
            if (insn instanceof TableSwitchInsnNode branch
                && (method.instructions.indexOf(branch.dflt) <= lastFactory
                    || branch.labels.stream().anyMatch(
                        label -> method.instructions.indexOf(label) <= lastFactory)))
                return unchanged;
            if (insn instanceof LookupSwitchInsnNode branch
                && (method.instructions.indexOf(branch.dflt) <= lastFactory
                    || branch.labels.stream().anyMatch(
                        label -> method.instructions.indexOf(label) <= lastFactory)))
                return unchanged;
        }
        for (Factory factory : factories.values()) {
            InsnList save = new InsnList();
            Type[] args = Type.getArgumentTypes(factory.instruction.desc);
            stores(save, args, factory.captures);
            loads(save, args, factory.captures);
            method.instructions.insertBefore(factory.instruction, save);
        }
        try {
            int expansions = 0;
            Set<AbstractInsnNode> dispatchBranches = Collections.newSetFromMap(new IdentityHashMap<>());
            while (true) {
                Frame<SourceValue>[] frames = analyze(method);
                AbstractInsnNode[] code = method.instructions.toArray();
                boolean changed = false;
                for (int i = 0; i < code.length; i++) {
                    if (frames[i] == null || !(code[i] instanceof MethodInsnNode call))
                        continue;
                    int count = Type.getArgumentTypes(call.desc).length;
                    Frame<SourceValue> frame = frames[i];
                    if (call.getOpcode() == INVOKEINTERFACE) {
                        SourceValue receiver = frame.getStack(frame.getStackSize() - count - 1);
                        List<Factory> targets = candidates(receiver, factories);
                        if (targets.isEmpty())
                            continue;
                        for (Factory factory : targets) {
                            Type sam = (Type) factory.instruction.bsmArgs[0];
                            if (!call.itf
                                || !call.owner.equals(
                                    Type.getReturnType(factory.instruction.desc).getInternalName())
                                || !call.name.equals(factory.instruction.name)
                                || !call.desc.equals(sam.getDescriptor())
                                || !declaresSam(call.owner, call.name, call.desc, new HashSet<>()))
                                return unchanged;
                        }
                        expansions += targets.size();
                        if (expansions > 32 || method.instructions.size() > 2048)
                            return unchanged;
                        Type[] args = Type.getArgumentTypes(call.desc);
                        int[] saved = allocate(method, args);
                        InsnList body = new InsnList();
                        stores(body, args, saved);
                        if (targets.size() == 1) {
                            body.add(new InsnNode(POP));
                            apply(method, targets.get(0), args, saved, body);
                        } else {
                            int tag = allocate(method, new Type[] {Type.INT_TYPE})[0];
                            body.add(new VarInsnNode(ISTORE, tag));
                            LabelNode end = new LabelNode();
                            for (int candidate = 0; candidate < targets.size(); candidate++) {
                                Factory factory = targets.get(candidate);
                                LabelNode next = new LabelNode();
                                if (candidate + 1 < targets.size()) {
                                    body.add(new VarInsnNode(ILOAD, tag));
                                    body.add(new LdcInsnNode(factory.tag));
                                    JumpInsnNode branch = new JumpInsnNode(IF_ICMPNE, next);
                                    body.add(branch);
                                    dispatchBranches.add(branch);
                                }
                                apply(method, factory, args, saved, body);
                                if (candidate + 1 < targets.size()) {
                                    body.add(new JumpInsnNode(GOTO, end));
                                    body.add(next);
                                }
                            }
                            body.add(end);
                            method.maxStack += 2;
                        }
                        method.instructions.insertBefore(call, body);
                        method.instructions.remove(call);
                        changed = true;
                        break;
                    } else if (call.getOpcode() == INVOKESTATIC && call.owner.equals(owner.name)) {
                        MethodNode target = methods.get(call.name + call.desc);
                        if (!inlineable(target))
                            continue;
                        if (++expansions > 32 || method.instructions.size() > 2048)
                            return unchanged;
                        InsnList body = new InsnList();
                        inline(method, target, body);
                        method.instructions.insertBefore(call, body);
                        method.instructions.remove(call);
                        changed = true;
                        break;
                    }
                }
                if (method.maxLocals > 256 || method.maxStack > 256)
                    return unchanged;
                if (!changed)
                    break;
            }
            Frame<SourceValue>[] frames = analyze(method);
            AbstractInsnNode[] code = method.instructions.toArray();
            for (int i = 0; i < code.length; i++) {
                if (frames[i] == null)
                    continue;
                if (code[i] instanceof VarInsnNode variable
                    && (variable.getOpcode() == ALOAD || variable.getOpcode() == ASTORE)) {
                    SourceValue source = variable.getOpcode() == ALOAD
                        ? frames[i].getLocal(variable.var)
                        : frames[i].getStack(frames[i].getStackSize() - 1);
                    if (containsFactory(source, factories)) {
                        if (candidates(source, factories).isEmpty())
                            return unchanged;
                        method.instructions.set(variable,
                            new VarInsnNode(variable.getOpcode() == ALOAD ? ILOAD : ISTORE, variable.var));
                    }
                }
                int used = consumed(code[i]);
                if (used < 0)
                    return unchanged;
                if (factories.containsKey(code[i]) || dispatchBranches.contains(code[i]))
                    continue;
                for (int a = 0; a < used; a++) {
                    if (containsFactory(frames[i].getStack(frames[i].getStackSize() - 1 - a), factories))
                        return unchanged;
                }
            }
            List<InvokeDynamicInsnNode> checks = new ArrayList<>();
            for (AbstractInsnNode insn : method.instructions.toArray()) {
                Factory factory = factories.get(insn);
                if (factory == null)
                    continue;
                InsnList discard = new InsnList();
                Type[] args = Type.getArgumentTypes(factory.instruction.desc);
                for (int i = args.length - 1; i >= 0; i--)
                    discard.add(new InsnNode(args[i].getSize() == 2 ? POP2 : POP));
                discard.add(new LdcInsnNode(factory.tag));
                method.instructions.insertBefore(insn, discard);
                method.instructions.remove(insn);
                checks.add(factory.instruction);
            }

            new Analyzer<>(new BasicVerifier()).analyze(owner.name, method);
            return new MethodModel(owner.name, method, List.copyOf(checks));
        } catch (AnalyzerException | IllegalArgumentException e) {
            return unchanged;
        }
    }

    private boolean declaresSam(String name, String method, String descriptor, Set<String> seen) {
        if (!seen.add(name))
            return false;
        ClassNode type = name.startsWith("java/") ? null : classes.get(name);
        if (type == null && name.startsWith("java/")) {
            try (var input = ClassLoader.getPlatformClassLoader().getResourceAsStream(name + ".class")) {
                if (input == null)
                    return false;
                type = new ClassNode();
                new ClassReader(input).accept(
                    type, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            } catch (java.io.IOException e) {
                return false;
            }
        }
        if (type == null || (type.access & ACC_INTERFACE) == 0)
            return false;
        for (MethodNode candidate : type.methods)
            if (candidate.name.equals(method) && candidate.desc.equals(descriptor)
                && (candidate.access & (ACC_PUBLIC | ACC_PRIVATE | ACC_STATIC)) == ACC_PUBLIC)
                return true;
        for (String parent : type.interfaces)
            if (declaresSam(parent, method, descriptor, seen))
                return true;
        return false;
    }

    private MethodNode factoryTarget(InvokeDynamicInsnNode node) {
        if (!node.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory")
            || !node.bsm.getName().equals("metafactory") || node.bsm.getTag() != H_INVOKESTATIC
            || node.bsmArgs.length != 3 || !(node.bsmArgs[0] instanceof Type sam)
            || !(node.bsmArgs[1] instanceof Handle target) || !(node.bsmArgs[2] instanceof Type instantiated)
            || !sam.equals(instantiated) || target.getTag() != H_INVOKESTATIC
            || !target.getOwner().equals(owner.name))
            return null;
        MethodNode method = methods.get(target.getName() + target.getDesc());
        if (!inlineable(method))
            return null;
        List<Type> arguments = new ArrayList<>(List.of(Type.getArgumentTypes(node.desc)));
        arguments.addAll(List.of(sam.getArgumentTypes()));
        if (!Arrays.equals(arguments.toArray(Type[] ::new), Type.getArgumentTypes(method.desc))
            || !sam.getReturnType().equals(Type.getReturnType(method.desc)))
            return null;
        return method;
    }
    private static boolean prefixSafe(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        return insn instanceof VarInsnNode || insn instanceof IincInsnNode
            || insn instanceof IntInsnNode && op != NEWARRAY
            || insn instanceof LdcInsnNode ldc && ldc.cst instanceof Number
            || op >= ACONST_NULL && op <= DCONST_1 || op >= POP && op <= SWAP || op >= IADD && op <= DMUL
            || op >= INEG && op <= DCMPG || op == NOP;
    }
    private boolean inlineable(MethodNode method) {
        if (method == null || (method.access & (ACC_PRIVATE | ACC_STATIC)) != (ACC_PRIVATE | ACC_STATIC)
            || (method.access & (ACC_NATIVE | ACC_ABSTRACT | ACC_SYNCHRONIZED)) != 0
            || !method.tryCatchBlocks.isEmpty() || Type.getReturnType(method.desc).getSort() >= Type.ARRAY)
            return false;
        for (AbstractInsnNode insn : method.instructions) {
            int op = insn.getOpcode();
            if (op < 0 || prefixSafe(insn) || op >= IRETURN && op <= RETURN && op != ARETURN
                || insn instanceof JumpInsnNode || insn instanceof TableSwitchInsnNode
                || insn instanceof LookupSwitchInsnNode || op >= IDIV && op <= DREM)
                continue;
            if (insn instanceof MethodInsnNode call
                && (call.getOpcode() == INVOKEINTERFACE
                    || call.getOpcode() == INVOKESTATIC && call.owner.equals(owner.name)))
                continue;
            return false;
        }
        return true;
    }
    private Frame<SourceValue>[] analyze(MethodNode method) throws AnalyzerException {
        return new Analyzer<>(new SourceInterpreter(ASM9) {
            @Override
            public SourceValue newParameterValue(boolean instance, int local, Type type) {
                return new SourceValue(type.getSize(), new VarInsnNode(type.getOpcode(ILOAD), local));
            }
            @Override
            public SourceValue copyOperation(AbstractInsnNode insn, SourceValue value) {
                return value;
            }
        }).analyze(owner.name, method);
    }
    private static List<Factory> candidates(SourceValue value, Map<AbstractInsnNode, Factory> factories) {
        if (value.insns.isEmpty())
            return List.of();
        List<Factory> targets = new ArrayList<>();
        for (AbstractInsnNode source : value.insns) {
            Factory factory = factories.get(source);
            if (factory == null)
                return List.of();
            targets.add(factory);
        }
        targets.sort(Comparator.comparingInt(Factory::tag));
        return targets;
    }
    private static void apply(
        MethodNode caller, Factory factory, Type[] arguments, int[] saved, InsnList body) {
        loads(body, Type.getArgumentTypes(factory.instruction.desc), factory.captures);
        loads(body, arguments, saved);
        inline(caller, factory.target, body);
    }
    private static boolean containsFactory(SourceValue value, Map<AbstractInsnNode, Factory> factories) {
        return value.insns.stream().anyMatch(factories::containsKey);
    }
    private static int[] allocate(MethodNode method, Type[] types) {
        int[] slots = new int[types.length];
        for (int i = 0; i < types.length; i++) {
            slots[i] = method.maxLocals;
            method.maxLocals += types[i].getSize();
        }
        return slots;
    }
    private static void stores(InsnList out, Type[] args, int[] slots) {
        for (int i = args.length - 1; i >= 0; i--)
            out.add(new VarInsnNode(args[i].getOpcode(ISTORE), slots[i]));
    }
    private static void loads(InsnList out, Type[] args, int[] slots) {
        for (int i = 0; i < args.length; i++) out.add(new VarInsnNode(args[i].getOpcode(ILOAD), slots[i]));
    }
    private static void inline(MethodNode caller, MethodNode target, InsnList out) {
        int base = caller.maxLocals;
        caller.maxLocals += target.maxLocals;
        caller.maxStack += target.maxStack;
        Type[] args = Type.getArgumentTypes(target.desc);
        int[] slots = new int[args.length];
        int slot = base;
        for (int i = 0; i < args.length; i++) {
            slots[i] = slot;
            slot += args[i].getSize();
        }
        stores(out, args, slots);
        Map<LabelNode, LabelNode> labels = new HashMap<>();
        for (AbstractInsnNode insn : target.instructions)
            if (insn instanceof LabelNode label)
                labels.put(label, new LabelNode());
        LabelNode end = new LabelNode();
        for (AbstractInsnNode insn : target.instructions) {
            if (insn instanceof FrameNode || insn instanceof LineNumberNode)
                continue;
            int op = insn.getOpcode();
            if (op >= IRETURN && op <= RETURN) {
                out.add(new JumpInsnNode(GOTO, end));
                continue;
            }
            AbstractInsnNode copy = insn.clone(labels);
            if (copy instanceof VarInsnNode var)
                var.var += base;
            if (copy instanceof IincInsnNode inc)
                inc.var += base;
            out.add(copy);
        }
        out.add(end);
    }
    private static int consumed(AbstractInsnNode insn) {
        int op = insn.getOpcode();

        if (op < 0 || insn instanceof VarInsnNode || insn instanceof IincInsnNode || op >= POP && op <= SWAP)
            return 0;
        if (insn instanceof MethodInsnNode call)
            return Type.getArgumentTypes(call.desc).length + (op == INVOKESTATIC ? 0 : 1);
        if (insn instanceof InvokeDynamicInsnNode call)
            return Type.getArgumentTypes(call.desc).length;
        if (insn instanceof FieldInsnNode)
            return op == GETSTATIC ? 0 : op == PUTFIELD ? 2 : 1;
        if (insn instanceof JumpInsnNode)
            return op == GOTO ? 0 : op >= IF_ICMPEQ && op <= IF_ACMPNE ? 2 : 1;
        if (insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode)
            return 1;
        if (insn instanceof MultiANewArrayInsnNode a)
            return a.dims;
        if (insn instanceof TypeInsnNode)
            return op == NEW ? 0 : 1;
        if (insn instanceof IntInsnNode)
            return op == NEWARRAY ? 1 : 0;
        if (insn instanceof LdcInsnNode || op >= ACONST_NULL && op <= DCONST_1 || op == NOP || op == RETURN)
            return 0;
        if (op >= IALOAD && op <= SALOAD || op >= IADD && op <= DREM || op >= ISHL && op <= LXOR
            || op >= LCMP && op <= DCMPG)
            return 2;
        if (op >= IASTORE && op <= SASTORE)
            return 3;
        if (op >= INEG && op <= DNEG || op >= I2L && op <= I2S || op >= IRETURN && op <= ARETURN
            || op == ARRAYLENGTH || op == ATHROW || op == MONITORENTER || op == MONITOREXIT)
            return 1;
        return -1;
    }
}
