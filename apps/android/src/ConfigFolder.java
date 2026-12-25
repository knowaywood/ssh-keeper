package io.sshkeeper.mobile;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.*;
import java.util.*;

/** The picker grants temporary read access. Only open config and matched Include files. */
final class ConfigFolder {
    private final ContentResolver resolver;
    private final Uri root;
    private final Map<String, Uri> index = new TreeMap<>();
    private int bytes;

    ConfigFolder(ContentResolver resolver, Uri root) { this.resolver = resolver; this.root = root; }

    private void index(String folder, String prefix, int depth) throws IOException {
        if (depth > 16) throw new IOException("Too many nested directories");
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(root, folder);
        String[] fields = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE};
        try (Cursor cursor = resolver.query(children, fields, null, null, null)) {
            if (cursor == null) throw new IOException("Cannot read SSH directory");
            while (cursor.moveToNext()) {
                String id = cursor.getString(0), name = cursor.getString(1);
                if (name == null || name.contains("/") || name.equals("..") || name.equals(".")) continue;
                if (++count > 4096) throw new IOException("Choose only the SSH config directory");
                if (Document.MIME_TYPE_DIR.equals(cursor.getString(2))) index(id, prefix + name + "/", depth + 1);
                else index.put(prefix + name, DocumentsContract.buildDocumentUriUsingTree(root, id));
            }
        }
    }
    private int count;

    private String read(String name) {
        Uri file = index.get(name);
        if (file == null) throw new IllegalArgumentException("Select a directory containing config");
        try (InputStream in = resolver.openInputStream(file)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] block = new byte[8192];
            int n;
            while ((n = in.read(block)) != -1) {
                if ((bytes += n) > 1024 * 1024) throw new IOException();
                buffer.write(block, 0, n);
            }
            String content = buffer.toString("UTF-8");
            if (content.contains("PRIVATE KEY-----")) throw new IOException();
            return content;
        } catch (IOException e) { throw new IllegalArgumentException("Check Include files and the 1 MiB limit"); }
    }

    SshConfig parse() throws IOException {
        index(DocumentsContract.getTreeDocumentId(root), "", 0);
        return new SshConfig(read("config"), index.keySet(), this::read);
    }
}
