package io.github.god2xex;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Reads the XDVDFS file system inside a package and writes it out as files. */
public final class Extractor {

    /** Destination. D is a directory handle. */
    public interface Sink<D> {
        D createDirectory(D parent, String name) throws IOException;
        OutputStream createFile(D parent, String name) throws IOException;
    }

    public interface Progress {
        void update(String path, long done, long total) throws IOException;
    }

    public static final class Node {
        final String name;
        final String path;
        final long sector;
        final long size;
        final boolean directory;
        final List<Node> children = new ArrayList<>();

        Node(String name, String path, long sector, long size, boolean directory) {
            this.name = name;
            this.path = path;
            this.sector = sector;
            this.size = size;
            this.directory = directory;
        }
    }

    private static final int SECTOR = 0x800;
    private static final long DESCRIPTOR = 0x20L * SECTOR;
    private static final int MAX_DEPTH = 32;
    private static final int MAX_ENTRIES = 200_000;
    private static final int MAX_TABLE = 16 * 1024 * 1024;

    private final GodPackage god;
    private final Node root;
    private int entries;
    private long totalBytes;
    private long doneBytes;

    public Extractor(GodPackage god) throws IOException {
        this.god = god;
        byte[] d = new byte[28];
        god.read(DESCRIPTOR, d, 0, d.length);
        if (!"MICROSOFT*XBOX*MEDIA".equals(new String(d, 0, 20, StandardCharsets.US_ASCII))) {
            throw new IOException("Файловая система Xbox не найдена. Такой вариант GOD "
                    + "пока не поддерживается");
        }
        ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        long sector = b.getInt(20) & 0xffffffffL;
        long size = b.getInt(24) & 0xffffffffL;
        root = new Node("", "", sector, size, true);
        readDirectory(root, new HashSet<>(), 0);
    }

    public long totalBytes() {
        return totalBytes;
    }

    private void readDirectory(Node dir, Set<Long> ancestors, int depth) throws IOException {
        if (dir.size == 0) return;
        if (depth > MAX_DEPTH || dir.size > MAX_TABLE || !ancestors.add(dir.sector)) {
            throw new IOException("Повреждена структура каталогов: " + dir.path);
        }
        byte[] t = new byte[(int) dir.size];
        god.read(dir.sector * SECTOR, t, 0, t.length);
        ByteBuffer b = ByteBuffer.wrap(t).order(ByteOrder.LITTLE_ENDIAN);

        Set<String> names = new HashSet<>();
        Set<Integer> visited = new HashSet<>();
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        queue.add(0);
        while (!queue.isEmpty()) {
            int at = queue.poll();
            if (at + 14 > t.length || !visited.add(at)) {
                throw new IOException("Повреждена таблица каталога: /" + dir.path);
            }
            int left = b.getShort(at) & 0xffff;
            int right = b.getShort(at + 2) & 0xffff;
            long sector = b.getInt(at + 4) & 0xffffffffL;
            long size = b.getInt(at + 8) & 0xffffffffL;
            int attributes = t[at + 12] & 0xff;
            int length = t[at + 13] & 0xff;
            // A table filled with 0xFF is an empty directory.
            if (at == 0 && left == 0xffff && right == 0xffff && size == 0xffffffffL) return;
            if (length == 0 || at + 14 + length > t.length) {
                throw new IOException("Повреждена запись каталога: /" + dir.path);
            }
            String name = new String(t, at + 14, length, StandardCharsets.ISO_8859_1);
            checkName(name);
            if (!names.add(name.toLowerCase(Locale.ROOT))) {
                throw new IOException("Повторяющееся имя в образе: " + name);
            }
            if (++entries > MAX_ENTRIES) throw new IOException("Слишком много файлов в образе");

            boolean isDirectory = (attributes & 0x10) != 0;
            String path = dir.path.isEmpty() ? name : dir.path + "/" + name;
            Node node = new Node(name, path, sector, size, isDirectory);
            dir.children.add(node);
            if (isDirectory) {
                readDirectory(node, ancestors, depth + 1);
            } else {
                totalBytes += size;
            }
            // Child offsets are counted in 4-byte units; 0 and 0xFFFF mean "none".
            if (left != 0 && left != 0xffff) queue.add(left * 4);
            if (right != 0 && right != 0xffff) queue.add(right * 4);
        }
        ancestors.remove(dir.sector);
    }

    private static void checkName(String name) throws IOException {
        if (name.equals(".") || name.equals("..")) {
            throw new IOException("Недопустимое имя в образе: " + name);
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 32 || c == '/' || c == '\\') {
                throw new IOException("Недопустимое имя в образе");
            }
        }
    }

    public <D> void extract(D destination, Sink<D> sink, Progress progress) throws IOException {
        doneBytes = 0;
        write(root, destination, sink, progress, new byte[256 * 1024]);
    }

    private <D> void write(Node dir, D target, Sink<D> sink, Progress progress, byte[] buffer)
            throws IOException {
        for (Node node : dir.children) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Отменено");
            }
            if (node.directory) {
                write(node, sink.createDirectory(target, node.name), sink, progress, buffer);
                continue;
            }
            try (OutputStream out = sink.createFile(target, node.name)) {
                long position = node.sector * SECTOR;
                long left = node.size;
                while (left > 0) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedIOException("Отменено");
                    }
                    int n = (int) Math.min(buffer.length, left);
                    god.read(position, buffer, 0, n);
                    out.write(buffer, 0, n);
                    position += n;
                    left -= n;
                    doneBytes += n;
                    progress.update(node.path, doneBytes, totalBytes);
                }
            }
        }
    }
}
