package io.github.god2xex;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.Closeable;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Connects the extractor to folders chosen through the Android file picker. */
final class AndroidJob {

    private static final class Entry {
        final String name;
        final Uri uri;
        final boolean directory;

        Entry(String name, Uri uri, boolean directory) {
            this.name = name;
            this.uri = uri;
            this.directory = directory;
        }
    }

    private static final class Found {
        final Map<String, Entry> parent;
        final Entry data;

        Found(Map<String, Entry> parent, Entry data) {
            this.parent = parent;
            this.data = data;
        }
    }

    private final ContentResolver resolver;

    AndroidJob(Context context) {
        resolver = context.getContentResolver();
    }

    /** Extracts every package found in the source folder. Returns their count. */
    int run(Uri sourceTree, Uri targetTree, Extractor.Progress progress) throws IOException {
        Uri source = DocumentsContract.buildDocumentUriUsingTree(
                sourceTree, DocumentsContract.getTreeDocumentId(sourceTree));
        Uri target = DocumentsContract.buildDocumentUriUsingTree(
                targetTree, DocumentsContract.getTreeDocumentId(targetTree));

        List<Found> found = new ArrayList<>();
        Map<String, Entry> top = list(sourceTree, source);
        if (top.containsKey("data0000")) {
            found.add(new Found(null, new Entry(displayName(source), source, true)));
        } else {
            search(sourceTree, top, found, 0);
        }
        if (found.isEmpty()) {
            throw new IOException("В выбранной папке не найдено ни одного Data0000. "
                    + "Выберите папку игры или папку <ID>.data");
        }
        int index = 0;
        for (Found f : found) {
            index++;
            String prefix = found.size() > 1 ? "[" + index + "/" + found.size() + "] " : "";
            extractOne(sourceTree, targetTree, target, f,
                    (path, done, total) -> progress.update(prefix + path, done, total));
        }
        return found.size();
    }

    private void search(Uri tree, Map<String, Entry> folder, List<Found> found, int depth)
            throws IOException {
        for (Entry e : folder.values()) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Отменено");
            if (!e.directory) continue;
            Map<String, Entry> children = list(tree, e.uri);
            if (children.containsKey("data0000")) {
                found.add(new Found(folder, e));
            } else if (depth < 5) {
                search(tree, children, found, depth + 1);
            }
        }
    }

    private void extractOne(Uri sourceTree, Uri targetTree, Uri target, Found f,
                            Extractor.Progress progress) throws IOException {
        String name = f.data.name;
        if (name.toLowerCase(Locale.ROOT).endsWith(".data")) {
            name = name.substring(0, name.length() - 5);
        }
        List<Closeable> open = new ArrayList<>();
        try {
            Map<String, Entry> files = list(sourceTree, f.data.uri);
            List<FileChannel> parts = new ArrayList<>();
            for (int i = 0; ; i++) {
                Entry part = files.get("data" + GodPackage.number(i));
                if (part == null) break;
                parts.add(openChannel(part.uri, open));
            }
            // The header file is available only when the parent folder was chosen.
            byte[] hash = null;
            if (f.parent != null) {
                Entry header = f.parent.get(name.toLowerCase(Locale.ROOT));
                if (header != null && !header.directory) hash = headerHash(header.uri);
            }
            Extractor extractor = new Extractor(new GodPackage(parts, hash));

            // The provider adds "(1)" and so on if the folder already exists.
            Uri output = DocumentsContract.createDocument(
                    resolver, target, Document.MIME_TYPE_DIR, name);
            if (output == null) throw new IOException("Не удалось создать папку " + name);
            boolean complete = false;
            try {
                extractor.extract(output, sink(), progress);
                complete = true;
            } finally {
                // Remove only the folder created above.
                if (!complete) delete(output);
            }
        } finally {
            for (int i = open.size() - 1; i >= 0; i--) {
                try {
                    open.get(i).close();
                } catch (IOException ignored) {
                    // Read-only handles.
                }
            }
        }
    }

    private Extractor.Sink<Uri> sink() {
        return new Extractor.Sink<Uri>() {
            @Override
            public Uri createDirectory(Uri parent, String name) throws IOException {
                return create(parent, Document.MIME_TYPE_DIR, name);
            }

            @Override
            public OutputStream createFile(Uri parent, String name) throws IOException {
                Uri file = create(parent, "application/octet-stream", name);
                OutputStream out = resolver.openOutputStream(file, "w");
                if (out == null) throw new IOException("Не удалось открыть " + name);
                return out;
            }
        };
    }

    private Uri create(Uri parent, String type, String name) throws IOException {
        Uri uri = DocumentsContract.createDocument(resolver, parent, type, name);
        if (uri == null) throw new IOException("Не удалось создать " + name);
        String actual = displayName(uri);
        if (!name.equals(actual)) {
            throw new IOException("Хранилище изменило имя \"" + name + "\" на \"" + actual
                    + "\". Выберите папку во внутренней памяти");
        }
        return uri;
    }

    private void delete(Uri uri) {
        // Clear the cancel flag so that the cleanup call is not affected.
        boolean interrupted = Thread.interrupted();
        try {
            DocumentsContract.deleteDocument(resolver, uri);
        } catch (Exception ignored) {
            // The original error is more useful than this one.
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private FileChannel openChannel(Uri uri, List<Closeable> open) throws IOException {
        ParcelFileDescriptor descriptor = resolver.openFileDescriptor(uri, "r");
        if (descriptor == null) throw new IOException("Не удалось открыть файл пакета");
        open.add(descriptor);
        FileInputStream stream = new FileInputStream(descriptor.getFileDescriptor());
        open.add(stream);
        return stream.getChannel();
    }

    private byte[] headerHash(Uri uri) throws IOException {
        List<Closeable> open = new ArrayList<>();
        try {
            FileChannel channel = openChannel(uri, open);
            ByteBuffer b = ByteBuffer.allocate(0x37D + 20);
            while (b.hasRemaining()) {
                if (channel.read(b, b.position()) < 0) return null;
            }
            String magic = "" + (char) b.get(0) + (char) b.get(1) + (char) b.get(2)
                    + (char) b.get(3);
            if (!magic.equals("LIVE") && !magic.equals("PIRS") && !magic.equals("CON ")) {
                return null;
            }
            byte[] hash = new byte[20];
            b.position(0x37D);
            b.get(hash);
            return hash;
        } finally {
            for (int i = open.size() - 1; i >= 0; i--) open.get(i).close();
        }
    }

    /** Children of a folder, keyed by lower-case name. */
    private Map<String, Entry> list(Uri tree, Uri folder) throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, DocumentsContract.getDocumentId(folder));
        String[] columns = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE};
        Map<String, Entry> result = new HashMap<>();
        try (Cursor c = resolver.query(children, columns, null, null, null)) {
            if (c == null) throw new IOException("Не удалось прочитать папку");
            while (c.moveToNext()) {
                String name = c.getString(1);
                Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0));
                result.put(name.toLowerCase(Locale.ROOT),
                        new Entry(name, uri, Document.MIME_TYPE_DIR.equals(c.getString(2))));
            }
        }
        return result;
    }

    private String displayName(Uri uri) throws IOException {
        String[] columns = {Document.COLUMN_DISPLAY_NAME};
        try (Cursor c = resolver.query(uri, columns, null, null, null)) {
            if (c == null || !c.moveToFirst()) throw new IOException("Файл недоступен");
            return c.getString(0);
        }
    }
}
