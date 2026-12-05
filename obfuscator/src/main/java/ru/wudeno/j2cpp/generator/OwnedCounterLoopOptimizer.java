package ru.wudeno.j2cpp.generator;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;
import ru.wudeno.j2cpp.model.ClassModel;
import ru.wudeno.j2cpp.annotations.ThreadOwned;
import ru.wudeno.j2cpp.annotations.NoStateAccess;
import ru.wudeno.j2cpp.core.NativeMethodCollector;
import ru.wudeno.j2cpp.util.NameUtil;

public final class OwnedCounterLoopOptimizer implements Opcodes {
    private OwnedCounterLoopOptimizer() {}
    record CounterMethod(
        String owner, String name, String desc, String field, int step, MethodInsnNode target) {
        String key() {
            return owner + "." + name + desc;
        }
        String getter() {
            return NameUtil.GENERATED_PREFIX + "owned$get$" + NameUtil.digest(owner + "." + field);
        }
        String setter() {
            return NameUtil.GENERATED_PREFIX + "owned$set$" + NameUtil.digest(owner + "." + field);
        }
    }
    private final Map<String, ClassNode> classes = new TreeMap<>();
    private final Map<String, Map<String, MethodNode>> updates = new TreeMap<>();
    private final Map<String, List<CounterMethod>> uses = new TreeMap<>();
    private final Set<String> pureKernels = new HashSet<>(), ownedTypes = new HashSet<>(),
                              observers = new HashSet<>(), generatedAccessors = new HashSet<>();
    private final Map<String, CounterMethod> counterMethods = new HashMap<>();

    private static ClassNode read(byte[] code) {
        ClassNode node = new ClassNode();
        new ClassReader(code).accept(node, ClassReader.SKIP_FRAMES);
        return node;
    }
    private static List<AbstractInsnNode> code(MethodNode method) {
        List<AbstractInsnNode> result = new ArrayList<>();
        for (AbstractInsnNode insn : method.instructions)
            if (insn.getOpcode() >= 0)
                result.add(insn);
        return result;
    }
    private static Integer constant(AbstractInsnNode node) {
        int op = node.getOpcode();
        if (op >= ICONST_M1 && op <= ICONST_5)
            return op - ICONST_0;
        if (node instanceof IntInsnNode value && (op == BIPUSH || op == SIPUSH))
            return value.operand;
        if (node instanceof LdcInsnNode value && value.cst instanceof Integer i)
            return i;
        return null;
    }
    private void findCounterMethods() {
        for (String name : ownedTypes) {
            ClassNode owner = classes.get(name);
            if (owner == null)
                throw new IllegalArgumentException("Missing explicitly owned class: " + name);
            if ((owner.access & ACC_PUBLIC) == 0)
                continue;
            for (MethodNode method : owner.methods) {
                if ((method.access & (ACC_STATIC | ACC_SYNCHRONIZED | ACC_NATIVE | ACC_ABSTRACT)) != 0
                    || !method.desc.equals("()I") || !method.tryCatchBlocks.isEmpty())
                    continue;
                List<AbstractInsnNode> instructions = code(method);
                if (instructions.size() != 9 || !(instructions.get(0) instanceof VarInsnNode a)
                    || a.getOpcode() != ALOAD || a.var != 0 || instructions.get(1).getOpcode() != DUP
                    || !(instructions.get(2) instanceof FieldInsnNode field) || field.getOpcode() != GETFIELD
                    || !field.owner.equals(owner.name) || !field.desc.equals("I")
                    || instructions.get(3).getOpcode() != DUP_X1 || constant(instructions.get(4)) == null
                    || instructions.get(5).getOpcode() != IADD
                    || !(instructions.get(6) instanceof FieldInsnNode store) || store.getOpcode() != PUTFIELD
                    || !store.owner.equals(field.owner) || !store.name.equals(field.name)
                    || !store.desc.equals("I") || !(instructions.get(7) instanceof MethodInsnNode target)
                    || target.getOpcode() != INVOKESTATIC
                    || !pureKernels.contains(target.owner + "." + target.name + target.desc)
                    || instructions.get(8).getOpcode() != IRETURN)
                    continue;
                FieldNode actual = owner.fields.stream()
                                       .filter(f -> f.name.equals(field.name) && f.desc.equals("I"))
                                       .findFirst()
                                       .orElseThrow();
                if ((actual.access & (ACC_PRIVATE | ACC_STATIC | ACC_VOLATILE | ACC_FINAL)) != ACC_PRIVATE)
                    continue;
                CounterMethod wrapper = new CounterMethod(
                    owner.name, method.name, method.desc, field.name, constant(instructions.get(4)), target);
                counterMethods.put(wrapper.key(), wrapper);
            }
        }
    }
    private String argumentClass(MethodNode method, int local) {
        int slot = (method.access & ACC_STATIC) == 0 ? 1 : 0;
        for (Type type : Type.getArgumentTypes(method.desc)) {
            if (slot == local)
                return type.getSort() == Type.OBJECT ? type.getInternalName() : null;
            slot += type.getSize();
        }
        return null;
    }
    private boolean resolvesTo(String exact, CounterMethod wrapper) {
        Set<String> seen = new HashSet<>();
        while (exact != null && seen.add(exact)) {
            ClassNode node = classes.get(exact);
            if (node == null)
                return false;
            for (MethodNode method : node.methods)
                if (method.name.equals(wrapper.name) && method.desc.equals(wrapper.desc))
                    return exact.equals(wrapper.owner);
            exact = node.superName;
        }
        return false;
    }
    private boolean inherits(String child, String parent) {
        Set<String> seen = new HashSet<>();
        while (child != null && seen.add(child)) {
            if (child.equals(parent))
                return true;
            ClassNode type = classes.get(child);
            if (type == null)
                return false;
            child = type.superName;
        }
        return false;
    }
    private CounterMethod counterMethodFor(MethodInsnNode call) {
        String owner = call.owner;
        Set<String> seen = new HashSet<>();
        while (owner != null && seen.add(owner)) {
            ClassNode type = classes.get(owner);
            if (type == null)
                return null;
            CounterMethod wrapper = counterMethods.get(owner + "." + call.name + call.desc);
            if (wrapper != null)
                return wrapper;
            if (type.methods.stream().anyMatch(m -> m.name.equals(call.name) && m.desc.equals(call.desc)))
                return null;
            owner = type.superName;
        }
        return null;
    }
    private static AbstractInsnNode previous(AbstractInsnNode node) {
        do {
            node = node.getPrevious();
        } while (node != null && node.getOpcode() < 0);
        return node;
    }
    private void addAccessors(CounterMethod counter) {
        if (!generatedAccessors.add(counter.owner + "." + counter.field))
            return;
        ClassNode owner = classes.get(counter.owner);
        if (owner.methods.stream().anyMatch(
                m -> m.name.equals(counter.getter()) || m.name.equals(counter.setter())))
            throw new IllegalArgumentException("Accessor collision");
        MethodNode get =
            new MethodNode(ASM9, ACC_PUBLIC | ACC_SYNTHETIC, counter.getter(), "()I", null, null);
        get.visitVarInsn(ALOAD, 0);
        get.visitFieldInsn(GETFIELD, counter.owner, counter.field, "I");
        get.visitInsn(IRETURN);
        get.visitMaxs(1, 1);
        MethodNode set =
            new MethodNode(ASM9, ACC_PUBLIC | ACC_SYNTHETIC, counter.setter(), "(I)V", null, null);
        set.visitVarInsn(ALOAD, 0);
        set.visitVarInsn(ILOAD, 1);
        set.visitFieldInsn(PUTFIELD, counter.owner, counter.field, "I");
        set.visitInsn(RETURN);
        set.visitMaxs(2, 2);
        owner.methods.add(get);
        owner.methods.add(set);
    }
    private static InsnList flush(CounterMethod counter, String exact, int state, int seed) {
        InsnList out = new InsnList();
        out.add(new VarInsnNode(ALOAD, state));
        out.add(new VarInsnNode(ILOAD, seed));
        out.add(new MethodInsnNode(INVOKEVIRTUAL, exact, counter.setter(), "(I)V", false));
        return out;
    }
    private List<String> receiverPath(String exact, CounterMethod wrapper) {
        List<String> path = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        while (exact != null && seen.add(exact)) {
            path.add(exact);
            if (exact.equals(wrapper.owner))
                return path;
            ClassNode type = classes.get(exact);
            if (type == null)
                return List.of();
            if (type.methods.stream().anyMatch(
                    m -> m.name.equals(wrapper.getter()) || m.name.equals(wrapper.setter())))
                return List.of();
            exact = type.superName;
        }
        return List.of();
    }
    private static void moduleCheck(InsnList out, String name, int module, LabelNode fallback) {
        out.add(new LdcInsnNode(Type.getObjectType(name)));
        out.add(
            new MethodInsnNode(INVOKEVIRTUAL, "java/lang/Class", "getModule", "()Ljava/lang/Module;", false));
        out.add(new VarInsnNode(ALOAD, module));
        out.add(new JumpInsnNode(IF_ACMPNE, fallback));
    }
    private static void resolutionGuard(InsnList out, String caller, List<String> path,
        Set<String> dependencies, int type, int module, LabelNode fallback) {
        out.add(new LdcInsnNode(Type.getObjectType(caller)));
        out.add(
            new MethodInsnNode(INVOKEVIRTUAL, "java/lang/Class", "getModule", "()Ljava/lang/Module;", false));
        out.add(new VarInsnNode(ASTORE, module));
        out.add(new LdcInsnNode(Type.getObjectType(path.get(0))));
        out.add(new VarInsnNode(ASTORE, type));
        for (int i = 0; i < path.size(); i++) {
            out.add(new VarInsnNode(ALOAD, type));
            out.add(new JumpInsnNode(IFNULL, fallback));
            out.add(new VarInsnNode(ALOAD, type));
            out.add(new MethodInsnNode(
                INVOKEVIRTUAL, "java/lang/Class", "getModule", "()Ljava/lang/Module;", false));
            out.add(new VarInsnNode(ALOAD, module));
            out.add(new JumpInsnNode(IF_ACMPNE, fallback));
            out.add(new VarInsnNode(ALOAD, type));
            out.add(new MethodInsnNode(
                INVOKEVIRTUAL, "java/lang/Class", "getName", "()Ljava/lang/String;", false));
            out.add(new LdcInsnNode(path.get(i).replace('/', '.')));
            out.add(new MethodInsnNode(
                INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false));
            out.add(new JumpInsnNode(IFEQ, fallback));
            if (i + 1 < path.size()) {
                out.add(new VarInsnNode(ALOAD, type));
                out.add(new MethodInsnNode(
                    INVOKEVIRTUAL, "java/lang/Class", "getSuperclass", "()Ljava/lang/Class;", false));
                out.add(new VarInsnNode(ASTORE, type));
            }
        }
        for (String dependency : dependencies) moduleCheck(out, dependency, module, fallback);
    }
    private static Map<LabelNode, LabelNode> labels(MethodNode method) {
        Map<LabelNode, LabelNode> result = new IdentityHashMap<>();
        for (AbstractInsnNode insn : method.instructions)
            if (insn instanceof LabelNode label)
                result.put(label, new LabelNode());
        return result;
    }
    private static InsnList body(MethodNode method, int first, int last, MethodInsnNode call,
        CounterMethod counter, int seed, Map<LabelNode, LabelNode> labels, boolean direct) {
        InsnList out = new InsnList();
        for (int i = first; i < last; i++) {
            AbstractInsnNode insn = method.instructions.get(i);
            if (insn == call && direct) {
                out.add(new InsnNode(POP));
                out.add(new VarInsnNode(ILOAD, seed));
                out.add(new VarInsnNode(ILOAD, seed));
                out.add(new LdcInsnNode(counter.step));
                out.add(new InsnNode(IADD));
                out.add(new VarInsnNode(ISTORE, seed));
                out.add(new MethodInsnNode(INVOKESTATIC, counter.target.owner, counter.target.name,
                    counter.target.desc, counter.target.itf));
            } else
                out.add(insn.clone(labels));
        }
        return out;
    }
    private void transform(ClassNode owner, MethodNode method) {
        if (!method.tryCatchBlocks.isEmpty() || NativeMethodCollector.selected(method)
            || (method.access & (ACC_ABSTRACT | ACC_NATIVE | ACC_SYNCHRONIZED)) != 0)
            return;
        List<JumpInsnNode> backedges = new ArrayList<>();
        for (AbstractInsnNode insn : method.instructions)
            if (insn instanceof JumpInsnNode jump
                && method.instructions.indexOf(jump.label) < method.instructions.indexOf(jump))
                backedges.add(jump);
        if (backedges.size() != 1 || backedges.get(0).getOpcode() == GOTO)
            return;
        JumpInsnNode edge = backedges.get(0);
        LabelNode start = edge.label;
        int first = method.instructions.indexOf(start), last = method.instructions.indexOf(edge);
        for (int i = 0; i < method.instructions.size(); i++)
            if (i < first || i > last) {
                AbstractInsnNode insn = method.instructions.get(i);
                List<LabelNode> targets = new ArrayList<>();
                if (insn instanceof JumpInsnNode jump)
                    targets.add(jump.label);
                if (insn instanceof TableSwitchInsnNode branch) {
                    targets.add(branch.dflt);
                    targets.addAll(branch.labels);
                }
                if (insn instanceof LookupSwitchInsnNode branch) {
                    targets.add(branch.dflt);
                    targets.addAll(branch.labels);
                }
                for (LabelNode target : targets) {
                    int index = method.instructions.indexOf(target);
                    if (index >= first && index <= last)
                        return;
                }
            }
        MethodInsnNode call = null;
        CounterMethod counter = null;
        int state = -1;
        for (int i = first; i <= last; i++) {
            AbstractInsnNode insn = method.instructions.get(i);
            int op = insn.getOpcode();
            if (insn instanceof JumpInsnNode jump && jump != edge || insn instanceof TableSwitchInsnNode
                || insn instanceof LookupSwitchInsnNode || op >= IRETURN && op <= RETURN || op == ATHROW
                || op == MONITORENTER || op == MONITOREXIT)
                return;
            if (insn instanceof MethodInsnNode invoke) {
                CounterMethod found = counterMethodFor(invoke);
                if (found != null && invoke.getOpcode() == INVOKEVIRTUAL) {
                    if (call != null || !(previous(invoke) instanceof VarInsnNode arg)
                        || arg.getOpcode() != ALOAD)
                        return;
                    call = invoke;
                    counter = found;
                    state = arg.var;
                } else if (!pureKernels.contains(invoke.owner + "." + invoke.name + invoke.desc)
                    && !observers.contains(invoke.owner + "." + invoke.name + invoke.desc))
                    return;
            } else if (insn instanceof InvokeDynamicInsnNode)
                return;
        }
        if (call == null)
            return;
        try {
            var frames = new Analyzer<>(new BasicInterpreter()).analyze(owner.name, method);
            if (frames[first] == null || frames[first].getStackSize() != 0)
                return;
        } catch (AnalyzerException unsupported) {
            return;
        }
        String exact = argumentClass(method, state);
        if (exact == null || !resolvesTo(exact, counter))
            return;
        List<String> path = receiverPath(exact, counter);
        if (path.isEmpty())
            return;
        Set<String> dependencies = new TreeSet<>();
        dependencies.add(counter.target.owner);
        for (int i = first; i <= last; i++) {
            AbstractInsnNode insn = method.instructions.get(i);
            if (insn instanceof VarInsnNode var && var.var == state && var.getOpcode() != ALOAD)
                return;
            if (insn instanceof FieldInsnNode field) {
                if (inherits(field.owner, counter.owner) || inherits(counter.owner, field.owner))
                    return;
                if ((field.getOpcode() == GETFIELD || field.getOpcode() == PUTFIELD)
                    && !classes.containsKey(field.owner) && !field.owner.startsWith("java/"))
                    return;
            }
            if (insn instanceof MethodInsnNode invoke && invoke != call)
                dependencies.add(invoke.owner);

            if (insn instanceof VarInsnNode var && var.var == state && var.getOpcode() == ALOAD
                && insn != previous(call))
                return;
        }
        if (method.maxLocals > 65530)
            return;
        int seed = method.maxLocals, exception = seed + 1, type = seed + 2, module = seed + 3;
        method.maxLocals = module + 1;
        Map<LabelNode, LabelNode> peeled = labels(method), fastLabels = labels(method);
        LabelNode choose = new LabelNode(), after = new LabelNode(), fastStart = fastLabels.get(start),
                  fastEnd = new LabelNode(), handler = new LabelNode();
        InsnList prefix = body(method, first, last, call, counter, seed, peeled, false);
        prefix.add(new JumpInsnNode(edge.getOpcode(), choose));
        prefix.add(new JumpInsnNode(GOTO, after));
        prefix.add(choose);
        prefix.add(new VarInsnNode(ALOAD, state));
        prefix.add(
            new MethodInsnNode(INVOKEVIRTUAL, "java/lang/Object", "getClass", "()Ljava/lang/Class;", false));
        prefix.add(new LdcInsnNode(Type.getObjectType(exact)));
        prefix.add(new JumpInsnNode(IF_ACMPNE, start));
        resolutionGuard(prefix, owner.name, path, dependencies, type, module, start);
        prefix.add(new VarInsnNode(ALOAD, state));
        prefix.add(new MethodInsnNode(INVOKEVIRTUAL, exact, counter.getter(), "()I", false));
        prefix.add(new VarInsnNode(ISTORE, seed));
        prefix.add(body(method, first, last, call, counter, seed, fastLabels, true));
        prefix.add(new JumpInsnNode(edge.getOpcode(), fastStart));
        prefix.add(fastEnd);
        prefix.add(flush(counter, exact, state, seed));
        prefix.add(new JumpInsnNode(GOTO, after));
        method.instructions.insertBefore(start, prefix);
        method.instructions.insert(edge, after);
        method.instructions.add(handler);
        method.instructions.add(new VarInsnNode(ASTORE, exception));
        method.instructions.add(flush(counter, exact, state, seed));
        method.instructions.add(new VarInsnNode(ALOAD, exception));
        method.instructions.add(new InsnNode(ATHROW));
        method.tryCatchBlocks.add(new TryCatchBlockNode(fastStart, fastEnd, handler, "java/lang/Throwable"));
        addAccessors(counter);
        updates.computeIfAbsent(owner.name, key -> new LinkedHashMap<>())
            .put(method.name + method.desc, method);
        uses.computeIfAbsent(owner.name, key -> new ArrayList<>()).add(counter);
    }
    public record Result(Map<String, byte[]> classes, int loops) {
        public Result {
            classes = Map.copyOf(classes);
        }
    }
    private static final String OWNED = Type.getDescriptor(ThreadOwned.class);
    private static final String NO_ACCESS = Type.getDescriptor(NoStateAccess.class);
    private static boolean annotated(List<AnnotationNode> annotations, String name) {
        return annotations != null && annotations.stream().anyMatch(a -> a.desc.equals(name));
    }
    private static boolean primitiveObserver(MethodNode method) {
        for (Type type : Type.getArgumentTypes(method.desc))
            if (type.getSort() >= Type.ARRAY)
                return false;
        return Type.getReturnType(method.desc).getSort() < Type.ARRAY;
    }
    public static Result optimize(Path jar, Map<String, ClassNode> symbols, List<ClassModel> models)
        throws IOException {
        if (models.isEmpty()
            || symbols.values().stream().noneMatch(
                c -> annotated(c.visibleAnnotations, OWNED) || annotated(c.invisibleAnnotations, OWNED)))
            return new Result(Map.of(), 0);
        OwnedCounterLoopOptimizer pass = new OwnedCounterLoopOptimizer();
        Map<String, byte[]> original = new TreeMap<>();
        try (JarFile input = new JarFile(jar.toFile())) {
            for (String name : symbols.keySet()) {
                JarEntry entry = input.getJarEntry(name + ".class");
                if (entry == null)
                    continue;
                byte[] bytes;
                try (InputStream stream = input.getInputStream(entry)) {
                    bytes = stream.readAllBytes();
                }
                original.put(name, bytes);
                ClassNode node = read(bytes);
                pass.classes.put(name, node);
                if (annotated(node.visibleAnnotations, OWNED) || annotated(node.invisibleAnnotations, OWNED))
                    pass.ownedTypes.add(name);
                for (MethodNode method : node.methods)
                    if ((annotated(method.visibleAnnotations, NO_ACCESS)
                            || annotated(method.invisibleAnnotations, NO_ACCESS))
                        && primitiveObserver(method)
                        && ((method.access & ACC_STATIC) != 0 || (node.access & ACC_FINAL) != 0))
                        pass.observers.add(name + "." + method.name + method.desc);
            }
        }
        for (ClassModel model : models)
            if (pass.classes.containsKey(model.internalName())
                && (pass.classes.get(model.internalName()).access & ACC_PUBLIC) != 0)
                for (var method : model.methods())

                    if (method.desc().equals("(I)I")
                        && (method.access() & (ACC_PUBLIC | ACC_SYNCHRONIZED)) == ACC_PUBLIC
                        && LeafMethodAnalysis.eligible(method))
                        pass.pureKernels.add(model.internalName() + "." + method.name() + method.desc());
        pass.findCounterMethods();
        for (ClassNode node : pass.classes.values())
            for (MethodNode method : new ArrayList<>(node.methods)) pass.transform(node, method);
        Map<String, byte[]> result = new TreeMap<>();
        Map<String, CounterMethod> required = new TreeMap<>();
        int loops = 0;
        BytecodeHierarchy hierarchy = new BytecodeHierarchy(symbols);
        for (var update : pass.updates.entrySet()) {
            String owner = update.getKey();
            ClassReader reader = new ClassReader(original.get(owner));
            ClassWriter writer =
                new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
                    @Override
                    protected String getCommonSuperClass(String a, String b) {
                        return hierarchy.commonSuperClass(a, b);
                    }
                };
            ClassVisitor visitor = new ClassVisitor(ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(
                    int access, String name, String desc, String signature, String[] exceptions) {
                    return update.getValue().containsKey(name + desc)
                        ? null
                        : super.visitMethod(access, name, desc, signature, exceptions);
                }
                @Override
                public void visitEnd() {
                    for (MethodNode method : update.getValue().values()) method.accept(writer);
                    super.visitEnd();
                }
            };
            try {
                reader.accept(visitor, 0);
                result.put(owner + ".class", writer.toByteArray());
            } catch (BytecodeHierarchy.UnresolvedType | MethodTooLargeException
                | ClassTooLargeException unsupported) {
                continue;
            }
            loops += pass.uses.get(owner).size();
            for (CounterMethod wrapper : pass.uses.get(owner))
                required.put(wrapper.owner + "." + wrapper.field, wrapper);
        }
        Map<String, List<MethodNode>> helpers = new TreeMap<>();
        for (CounterMethod wrapper : required.values()) {
            for (MethodNode method : pass.classes.get(wrapper.owner).methods)
                if (method.name.equals(wrapper.getter()) || method.name.equals(wrapper.setter()))
                    helpers.computeIfAbsent(wrapper.owner, key -> new ArrayList<>()).add(method);
        }
        for (var helper : helpers.entrySet()) {
            String name = helper.getKey(), entry = name + ".class";
            ClassReader reader = new ClassReader(result.getOrDefault(entry, original.get(name)));
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            reader.accept(new ClassVisitor(ASM9, writer) {
                @Override
                public void visitEnd() {
                    for (MethodNode method : helper.getValue()) method.accept(writer);
                    super.visitEnd();
                }
            }, 0);
            result.put(entry, writer.toByteArray());
        }
        return new Result(result, loops);
    }
}
