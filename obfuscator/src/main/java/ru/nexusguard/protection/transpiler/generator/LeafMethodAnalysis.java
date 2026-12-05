package ru.nexusguard.protection.transpiler.generator;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import ru.nexusguard.protection.transpiler.model.MethodModel;

/** Critical downcalls must be bounded and unable to enter JNI or Java. */
public final class LeafMethodAnalysis implements Opcodes {
    private LeafMethodAnalysis() {}
    public static boolean eligible(MethodModel method) {
        if ((method.access() & ACC_STATIC) == 0 || !method.node().tryCatchBlocks.isEmpty()
                || Type.getReturnType(method.desc()).getSort() >= Type.ARRAY) return false;
        for (Type arg : Type.getArgumentTypes(method.desc())) if (arg.getSort() >= Type.ARRAY) return false;
        int count = 0;
        for (AbstractInsnNode insn : method.node().instructions) {
            int op = insn.getOpcode();
            if (op < 0) continue;
            if (++count > 128 || insn instanceof MethodInsnNode || insn instanceof InvokeDynamicInsnNode
                    || insn instanceof FieldInsnNode || insn instanceof TypeInsnNode || insn instanceof MultiANewArrayInsnNode
                    || op == ARRAYLENGTH || op >= IALOAD && op <= SALOAD || op >= IASTORE && op <= SASTORE
                    || op == IDIV || op == LDIV || op == IREM || op == LREM || op == FREM || op == DREM
                    || op == IF_ACMPEQ || op == IF_ACMPNE || op == ATHROW || op == MONITORENTER || op == MONITOREXIT
                    || insn instanceof IntInsnNode && op == NEWARRAY || insn instanceof LdcInsnNode ldc && !(ldc.cst instanceof Number)) return false;
            if (insn instanceof JumpInsnNode jump && method.node().instructions.indexOf(jump.label) <= method.node().instructions.indexOf(insn)) return false;
            if (insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode) return false;
        }
        return new ScalarMethodEmitter().tryEmit(method) != null;
    }
}
