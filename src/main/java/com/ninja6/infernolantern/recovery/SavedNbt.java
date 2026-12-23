package com.ninja6.infernolantern.recovery;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Strict bounded decoder for the NBT inside pinned Paper save artifacts. */
public final class SavedNbt {
    public static final int END = 0, BYTE = 1, SHORT = 2, INT = 3, LONG = 4, FLOAT = 5, DOUBLE = 6,
            BYTES = 7, STRING = 8, LIST = 9, COMPOUND = 10, INTS = 11, LONGS = 12;
    private static final int MAX_TAGS = 65_536;
    private static final int MAX_DEPTH = 64;

    private SavedNbt() {}

    public static Nbt readRoot(byte[] bytes) throws IOException {
        try (var input = new NbtInput(bytes)) {
            if (input.readUnsignedByte() != COMPOUND || !input.readUTF().isEmpty())
                throw new IOException("Expected unnamed NBT compound");
            Nbt root = input.tag(COMPOUND, 0);
            if (input.read() != -1) throw new IOException("Extra save NBT");
            return root;
        }
    }

    public record NbtList(int type, List<Nbt> entries) {}
    public record Nbt(int type, Object value) {
        @SuppressWarnings("unchecked")
        public Map<String, Nbt> compound() { return (Map<String, Nbt>) value; }

        public void write(DataOutputStream output) throws IOException {
            switch (type) {
                case BYTE -> output.writeByte((Byte) value);
                case SHORT -> output.writeShort((Short) value);
                case INT, FLOAT -> output.writeInt((Integer) value);
                case LONG, DOUBLE -> output.writeLong((Long) value);
                case STRING -> output.writeUTF((String) value);
                case COMPOUND -> {
                    for (var field : compound().entrySet()) {
                        output.writeByte(field.getValue().type());
                        output.writeUTF(field.getKey());
                        field.getValue().write(output);
                    }
                    output.writeByte(END);
                }
                case LIST -> {
                    var list = (NbtList) value;
                    output.writeByte(list.type());
                    output.writeInt(list.entries().size());
                    for (var entry : list.entries()) entry.write(output);
                }
                case BYTES, INTS, LONGS -> {
                    ByteBuffer raw = ((ByteBuffer) value).asReadOnlyBuffer();
                    output.writeInt(raw.remaining() / width(type));
                    while (raw.hasRemaining()) output.writeByte(raw.get());
                }
                default -> throw new IOException("Unexpected NBT tag");
            }
        }
    }

    private static int width(int type) {
        return switch (type) {
            case BYTES -> Byte.BYTES;
            case INTS -> Integer.BYTES;
            case LONGS -> Long.BYTES;
            default -> throw new IllegalArgumentException("Unexpected NBT array type");
        };
    }

    private static final class NbtInput extends DataInputStream {
        private int remainingTags = MAX_TAGS;

        NbtInput(byte[] bytes) { super(new ByteArrayInputStream(bytes)); }

        Nbt tag(int type, int depth) throws IOException {
            if (depth > MAX_DEPTH || --remainingTags < 0) throw new IOException("Oversized NBT tree");
            Object value = switch (type) {
                case BYTE -> readByte();
                case SHORT -> readShort();
                case INT, FLOAT -> readInt();
                case LONG, DOUBLE -> readLong();
                case STRING -> readUTF();
                case COMPOUND -> compound(depth);
                case LIST -> list(depth);
                case BYTES, INTS, LONGS -> readArray(width(type));
                default -> throw new IOException("Unexpected NBT tag");
            };
            return new Nbt(type, value);
        }

        private Map<String, Nbt> compound(int depth) throws IOException {
            var fields = new LinkedHashMap<String, Nbt>();
            for (int type = readUnsignedByte(); type != END; type = readUnsignedByte()) {
                String key = readUTF();
                if (fields.putIfAbsent(key, tag(type, depth + 1)) != null) throw new IOException("Duplicate NBT key");
            }
            return fields;
        }

        private NbtList list(int depth) throws IOException {
            int type = readUnsignedByte();
            int count = readInt();
            if (type > LONGS || count < 0 || count > remainingTags || type == END && count != 0)
                throw new IOException("Invalid NBT list");
            var values = new ArrayList<Nbt>(count);
            for (int index = 0; index < count; index++) values.add(tag(type, depth + 1));
            return new NbtList(type, values);
        }

        private ByteBuffer readArray(int width) throws IOException {
            int count = readInt();
            if (count < 0 || count > available() / width) throw new IOException("Invalid NBT array");
            return ByteBuffer.wrap(readNBytes(count * width)).asReadOnlyBuffer();
        }
    }

}
