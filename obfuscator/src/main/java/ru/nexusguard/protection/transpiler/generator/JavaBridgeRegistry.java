package ru.nexusguard.protection.transpiler.generator;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import java.util.ArrayList;
import java.util.List;

/** Keeps symbolic Java linkage in bytecode so remappers and the defining loader see it. */
public final class JavaBridgeRegistry implements Opcodes {
    private static final Type OBJECT = Type.getType(Object.class);
    private final String owner;
    private final boolean ownerInterface;
    private final List<MethodNode> methods = new ArrayList<>();

    public JavaBridgeRegistry(String owner, boolean ownerInterface) {
        this.owner = owner;
        this.ownerInterface = ownerInterface;
    }

    public record Bridge(int index, String name, String descriptor) {}
    public List<MethodNode> methods() { return List.copyOf(methods); }

    public static Type erase(Type type) {
        return type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY ? OBJECT : type;
    }

    public static String nativeDescriptor(String desc, boolean isStatic) {
        List<Type> args = new ArrayList<>();
        if (!isStatic) args.add(OBJECT);
        for (Type arg : Type.getArgumentTypes(desc)) args.add(erase(arg));
        return Type.getMethodDescriptor(erase(Type.getReturnType(desc)), args.toArray(Type[]::new));
    }

    public Bridge instruction(AbstractInsnNode insn) { return instruction(insn, null); }

    public Bridge instruction(AbstractInsnNode insn, Type receiverType) {
        if (insn instanceof MethodInsnNode call) {
            if ("<init>".equals(call.name)) return constructor(call);
            List<Type> args = new ArrayList<>();
            if (call.getOpcode() != INVOKESTATIC) {
                args.add(Type.getObjectType(call.getOpcode() == INVOKESPECIAL || isThisType(receiverType) ? owner : call.owner));
            }
            args.addAll(List.of(Type.getArgumentTypes(call.desc)));
            return operation(insn, Type.getReturnType(call.desc), args.toArray(Type[]::new));
        }
        if (insn instanceof FieldInsnNode field) {
            Type type = Type.getType(field.desc);
            Type receiver = Type.getObjectType(isThisType(receiverType) ? owner : field.owner);
            return switch (field.getOpcode()) {
                case GETSTATIC -> operation(insn, type);
                case PUTSTATIC -> operation(insn, Type.VOID_TYPE, type);
                case GETFIELD -> operation(insn, type, receiver);
                case PUTFIELD -> operation(insn, Type.VOID_TYPE, receiver, type);
                default -> throw new IllegalArgumentException("Invalid field opcode");
            };
        }
        if (insn instanceof InvokeDynamicInsnNode dynamic) {
            return operation(insn, Type.getReturnType(dynamic.desc), Type.getArgumentTypes(dynamic.desc));
        }
        if (insn instanceof LdcInsnNode constant) {
            Object value = constant.cst;
            Type type = value instanceof Integer ? Type.INT_TYPE
                    : value instanceof Long ? Type.LONG_TYPE
                    : value instanceof Float ? Type.FLOAT_TYPE
                    : value instanceof Double ? Type.DOUBLE_TYPE
                    : value instanceof org.objectweb.asm.ConstantDynamic dynamic ? Type.getType(dynamic.getDescriptor())
                    : OBJECT;
            return operation(insn, type);
        }
        if (insn instanceof TypeInsnNode type) {
            return switch (type.getOpcode()) {
                case NEW -> classLiteral(type.desc);
                case ANEWARRAY -> operation(insn, OBJECT, Type.INT_TYPE);
                case CHECKCAST -> operation(insn, OBJECT, OBJECT);
                case INSTANCEOF -> operation(insn, Type.INT_TYPE, OBJECT);
                default -> throw new IllegalArgumentException("Invalid type opcode");
            };
        }
        if (insn instanceof MultiANewArrayInsnNode array) {
            Type[] dims = new Type[array.dims];
            java.util.Arrays.fill(dims, Type.INT_TYPE);
            return operation(insn, OBJECT, dims);
        }
        if (insn instanceof IntInsnNode && insn.getOpcode() == NEWARRAY) {
            return operation(insn, OBJECT, Type.INT_TYPE);
        }
        throw new IllegalArgumentException("No bridge for opcode " + insn.getOpcode());
    }

    public Bridge validateFactories(java.util.List<InvokeDynamicInsnNode> factories) {
        MethodNode method = create("()V");
        for (InvokeDynamicInsnNode factory : factories) {
            for (Type argument : Type.getArgumentTypes(factory.desc)) {
                int opcode = switch (argument.getSort()) {
                    case Type.LONG -> LCONST_0;
                    case Type.FLOAT -> FCONST_0;
                    case Type.DOUBLE -> DCONST_0;
                    case Type.ARRAY, Type.OBJECT -> ACONST_NULL;
                    default -> ICONST_0;
                };
                method.visitInsn(opcode);
            }
            factory.accept(method);
            method.visitInsn(POP);
        }
        method.visitInsn(RETURN);
        return new Bridge(methods.indexOf(method), method.name, method.desc);
    }

    public Bridge classLiteral(String internalName) {
        return operation(new LdcInsnNode(Type.getObjectType(internalName)), OBJECT);
    }

    public Bridge operation(AbstractInsnNode instruction, Type result, Type... args) {
        Type[] erased = java.util.Arrays.stream(args).map(JavaBridgeRegistry::erase).toArray(Type[]::new);
        MethodNode method = create(Type.getMethodDescriptor(erase(result), erased));
        int slot = 0;
        for (Type arg : args) {
            method.visitVarInsn(arg.getOpcode(ILOAD), slot);
            if ((arg.getSort() == Type.OBJECT || arg.getSort() == Type.ARRAY) && !arg.equals(OBJECT)) {
                method.visitTypeInsn(CHECKCAST, arg.getInternalName());
            }
            slot += arg.getSize();
        }
        instruction.accept(method);
        if (instruction.getOpcode() != ATHROW) method.visitInsn(result.getOpcode(IRETURN));
        return new Bridge(methods.indexOf(method), method.name, method.desc);
    }

    private Bridge constructor(MethodInsnNode call) {
        MethodNode method = create("()Ljava/lang/Object;");
        // The JVM resolves access and remaps the constructor handle. The resulting
        // descriptor describes the runtime types, without resolving unrelated constructors.
        method.visitLdcInsn(new org.objectweb.asm.Handle(H_NEWINVOKESPECIAL, call.owner, "<init>", call.desc, call.itf));
        method.visitMethodInsn(INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "type", "()Ljava/lang/invoke/MethodType;", false);
        method.visitFieldInsn(GETSTATIC, "java/lang/Void", "TYPE", "Ljava/lang/Class;");
        method.visitMethodInsn(INVOKEVIRTUAL, "java/lang/invoke/MethodType", "changeReturnType", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", false);
        method.visitMethodInsn(INVOKEVIRTUAL, "java/lang/invoke/MethodType", "toMethodDescriptorString", "()Ljava/lang/String;", false);
        method.visitInsn(ARETURN);
        return new Bridge(methods.indexOf(method), method.name, method.desc);
    }

    public Bridge reflectedField(FieldInsnNode field) {
        MethodNode method = create("()Ljava/lang/Object;");
        method.visitLdcInsn(Type.getType(java.lang.reflect.Field.class));
        method.visitLdcInsn(new org.objectweb.asm.Handle(H_GETFIELD, field.owner, field.name, field.desc, false));
        method.visitMethodInsn(INVOKESTATIC, "java/lang/invoke/MethodHandles", "reflectAs",
                "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;)Ljava/lang/reflect/Member;", false);
        method.visitInsn(ARETURN);
        return new Bridge(methods.indexOf(method), method.name, method.desc);
    }

    private boolean isThisType(Type type) {
        return type != null && type.getSort() == Type.OBJECT && owner.equals(type.getInternalName());
    }

    public Bridge arrayOperation(int opcode) {
        if (opcode == ARRAYLENGTH) {
            return operation(new MethodInsnNode(INVOKESTATIC, "java/lang/reflect/Array", "getLength", "(Ljava/lang/Object;)I", false), Type.INT_TYPE, OBJECT);
        }
        boolean load = opcode <= SALOAD;
        int kind = opcode - (load ? IALOAD : IASTORE);
        Type[] elements = {Type.INT_TYPE, Type.LONG_TYPE, Type.FLOAT_TYPE, Type.DOUBLE_TYPE,
                OBJECT, Type.BYTE_TYPE, Type.CHAR_TYPE, Type.SHORT_TYPE};
        if (kind == 5) return byteOrBooleanArray(load);
        Type element = elements[kind];
        Type array = Type.getType("[" + element.getDescriptor());
        return load ? operation(new InsnNode(opcode), element, array, Type.INT_TYPE)
                : operation(new InsnNode(opcode), Type.VOID_TYPE, array, Type.INT_TYPE, element);
    }

    private Bridge byteOrBooleanArray(boolean load) {
        MethodNode method = create(load ? "(Ljava/lang/Object;I)I" : "(Ljava/lang/Object;II)V");
        org.objectweb.asm.Label bytes = new org.objectweb.asm.Label();
        method.visitVarInsn(ALOAD, 0);
        method.visitTypeInsn(INSTANCEOF, "[Z");
        method.visitJumpInsn(IFEQ, bytes);
        emitByteArrayBody(method, "[Z", load);
        method.visitLabel(bytes);
        method.visitFrame(F_SAME, 0, null, 0, null);
        emitByteArrayBody(method, "[B", load);
        return new Bridge(methods.indexOf(method), method.name, method.desc);
    }

    private void emitByteArrayBody(MethodNode method, String type, boolean load) {
        method.visitVarInsn(ALOAD, 0);
        method.visitTypeInsn(CHECKCAST, type);
        method.visitVarInsn(ILOAD, 1);
        if (!load) method.visitVarInsn(ILOAD, 2);
        method.visitInsn(load ? BALOAD : BASTORE);
        method.visitInsn(load ? IRETURN : RETURN);
    }

    private MethodNode create(String desc) {
        String name = "$ng$bridge$" + methods.size();
        MethodNode method = new MethodNode(ASM9, (ownerInterface ? ACC_PUBLIC : ACC_PRIVATE)
                | ACC_STATIC | ACC_SYNTHETIC, name, desc, null, null);
        methods.add(method);
        return method;
    }
}
