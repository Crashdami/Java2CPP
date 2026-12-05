package ru.wudeno.j2cpp.runtime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

final class LeafClassFile {
    private LeafClassFile() {}

    static byte[] relocate(byte[] code, Class<?> owner) throws IOException {
        var input = new DataInputStream(new ByteArrayInputStream(code));
        if (input.readInt() != 0xcafebabe)
            throw new IOException("Invalid leaf class file");
        input.skipNBytes(4);
        int count = input.readUnsignedShort();
        int[] starts = new int[count], ends = new int[count], classNames = new int[count];
        for (int i = 1; i < count; i++) {
            int tag = input.readUnsignedByte();
            switch (tag) {
                case 1 -> {
                    starts[i] = code.length - input.available();
                    int length = input.readUnsignedShort();
                    input.skipNBytes(length);
                    ends[i] = code.length - input.available();
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> input.skipNBytes(4);
                case 5, 6 -> {
                    input.skipNBytes(8);
                    i++;
                }
                case 7 -> classNames[i] = input.readUnsignedShort();
                case 8, 16, 19, 20 -> input.skipNBytes(2);
                case 15 -> input.skipNBytes(3);
                default -> throw new IOException("Unknown leaf constant pool tag: " + tag);
            }
        }
        input.readUnsignedShort();
        int self = input.readUnsignedShort();
        if (self <= 0 || self >= count)
            throw new IOException("Invalid leaf class index");
        int name = classNames[self];
        if (name <= 0 || name >= count || starts[name] == 0)
            throw new IOException("Invalid leaf class name");
        String oldName =
            new DataInputStream(new ByteArrayInputStream(code, starts[name], ends[name] - starts[name]))
                .readUTF();
        String prefix = owner.getPackageName().replace('.', '/');
        String newName =
            (prefix.isEmpty() ? "" : prefix + "/") + oldName.substring(oldName.lastIndexOf('/') + 1);
        if (oldName.equals(newName))
            return code;
        var bytes = new ByteArrayOutputStream(code.length + newName.length());
        bytes.write(code, 0, starts[name]);
        new DataOutputStream(bytes).writeUTF(newName);
        bytes.write(code, ends[name], code.length - ends[name]);
        return bytes.toByteArray();
    }
}
