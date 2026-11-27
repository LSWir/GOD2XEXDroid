package io.github.god2xex;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;

/**
 * Data volume of a Games on Demand package (Data0000, Data0001, ...).
 * Each part is: one master hash block, then up to 203 groups of
 * (one hash block + 204 data blocks). Every block read is checked by SHA-1.
 * Not thread safe. Does not depend on Android.
 */
public final class GodPackage {
    static final int BLOCK = 0x1000;
    static final int PER_GROUP = 0xCC;
    static final int GROUPS = 0xCB;
    static final int PER_PART = PER_GROUP * GROUPS;

    private final List<FileChannel> parts;
    private final byte[][] masters;
    private final MessageDigest sha1;

    private final byte[] table = new byte[BLOCK];
    private long tableGroup = -1;
    private final byte[] data = new byte[BLOCK];
    private long dataBlock = -1;
    private int dataLength;

    /**
     * @param parts      channels of Data0000, Data0001, ... in order
     * @param headerHash 20 bytes at offset 0x37D of the package header, or null
     */
    public GodPackage(List<FileChannel> parts, byte[] headerHash) throws IOException {
        if (parts.isEmpty()) throw new IOException("Нет файлов Data####");
        try {
            sha1 = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        this.parts = parts;
        masters = new byte[parts.size()][BLOCK];
        for (int i = 0; i < parts.size(); i++) {
            readFully(parts.get(i), 0, masters[i], BLOCK);
        }
        if (headerHash != null && !matches(masters[0], BLOCK, headerHash, 0)) {
            throw new IOException("Заголовок не соответствует Data0000: файлы повреждены "
                    + "или относятся к разным пакетам");
        }
        // Every part except the last one stores the hash of the next master block.
        for (int i = 0; i + 1 < parts.size(); i++) {
            if (!matches(masters[i + 1], BLOCK, masters[i], GROUPS * 20)) {
                throw new IOException("Нарушена цепочка хешей между частями " + i + " и "
                        + (i + 1) + ": часть повреждена, пропущена или скопирована не полностью");
            }
        }
        // A non-zero entry here means that more parts should follow.
        byte[] last = masters[parts.size() - 1];
        for (int i = GROUPS * 20; i < (GROUPS + 1) * 20; i++) {
            if (last[i] != 0) throw new IOException("Не хватает последних файлов Data####");
        }
    }

    /** Reads from the logical data volume. */
    public void read(long position, byte[] out, int offset, int length) throws IOException {
        while (length > 0) {
            long block = position / BLOCK;
            int inside = (int) (position % BLOCK);
            load(block);
            int n = Math.min(length, dataLength - inside);
            if (n <= 0) throw new EOFException("Данные пакета закончились раньше времени");
            System.arraycopy(data, inside, out, offset, n);
            position += n;
            offset += n;
            length -= n;
        }
    }

    private void load(long block) throws IOException {
        if (block == dataBlock) return;
        long partIndex = block / PER_PART;
        if (block < 0 || partIndex >= parts.size()) {
            throw new EOFException("Обращение за пределы пакета: не хватает файлов Data####");
        }
        int part = (int) partIndex;
        int group = (int) (block % PER_PART) / PER_GROUP;
        int index = (int) (block % PER_GROUP);
        FileChannel channel = parts.get(part);
        long tablePosition = (1L + (long) group * (PER_GROUP + 1)) * BLOCK;

        long groupId = block / PER_GROUP;
        if (groupId != tableGroup) {
            tableGroup = -1;
            readFully(channel, tablePosition, table, BLOCK);
            if (!matches(table, BLOCK, masters[part], group * 20)) {
                throw new IOException("Повреждена таблица хешей: Data" + number(part)
                        + ", группа " + group);
            }
            tableGroup = groupId;
        }

        dataBlock = -1;
        long position = tablePosition + (1L + index) * BLOCK;
        // The very last block of a trimmed package may be shorter than 4 KiB.
        int size = (int) Math.max(0, Math.min(BLOCK, channel.size() - position));
        if (size == 0) throw new EOFException("Файл Data" + number(part) + " обрезан");
        readFully(channel, position, data, size);
        if (!matches(data, size, table, index * 20)) {
            throw new IOException("Повреждён блок данных: Data" + number(part)
                    + ", позиция " + position);
        }
        dataLength = size;
        dataBlock = block;
    }

    private boolean matches(byte[] bytes, int length, byte[] expected, int at) {
        sha1.update(bytes, 0, length);
        return Arrays.equals(sha1.digest(), Arrays.copyOfRange(expected, at, at + 20));
    }

    private static void readFully(FileChannel channel, long position, byte[] out, int length)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(out, 0, length);
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer, position + buffer.position());
            if (n < 0) throw new EOFException("Файл части пакета обрезан");
        }
    }

    static String number(int part) {
        String s = Integer.toString(part);
        return "0000".substring(Math.min(4, s.length())) + s;
    }
}
