package io.sshkeeper.mobile;

import com.jcraft.jsch.*;
import java.io.*;
import java.util.*;
import java.util.function.LongConsumer;

final class RemoteFiles implements AutoCloseable {
    private final ChannelSftp channel;
    RemoteFiles(Session session) throws JSchException {
        channel = (ChannelSftp) session.openChannel("sftp");
        try { channel.connect(15000); }
        catch (JSchException e) { channel.disconnect(); throw e; }
    }
    public void close() { channel.disconnect(); }

    static final class Item {
        final String name;
        final boolean directory;
        final long size;
        Item(ChannelSftp.LsEntry entry) {
            name = entry.getFilename();
            directory = entry.getAttrs().isDir();
            size = entry.getAttrs().getSize();
        }
    }

    static String child(String folder, String name) {
        if (!folder.startsWith("/") || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.contains("/") || name.matches("(?s).*[\\p{Cntrl}].*"))
            throw new IllegalArgumentException("Invalid file name");
        return (folder.endsWith("/") ? folder : folder + "/") + name;
    }
    // JSch interprets paths as glob patterns. Only operate on literal names.
    private static String literal(String path) {
        return path.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?");
    }
    String home() throws SftpException { return channel.getHome(); }
    List<Item> list(String folder) throws SftpException {
        List<Item> items = new ArrayList<>();
        channel.ls(literal(folder), entry -> {
            if (entry.getAttrs().isDir() || entry.getAttrs().isReg()) {
                try {
                    child(folder, entry.getFilename());
                    items.add(new Item(entry));
                } catch (IllegalArgumentException ignored) {}
            }
            return ChannelSftp.LsEntrySelector.CONTINUE;
        });
        items.sort(Comparator.comparing((Item item) -> !item.directory)
            .thenComparing(item -> item.name, String.CASE_INSENSITIVE_ORDER));
        return items;
    }
    private static SftpProgressMonitor monitor(LongConsumer progress) {
        return new SftpProgressMonitor() {
            private long bytes;
            public void init(int op, String src, String dst, long total) { bytes = 0; }
            public boolean count(long delta) {
                bytes += delta;
                progress.accept(bytes);
                return true;
            }
            public void end() {}
        };
    }
    void download(String path, OutputStream output, LongConsumer progress) throws SftpException {
        channel.get(literal(path), output, monitor(progress));
    }
    void upload(String path, InputStream input, LongConsumer progress) throws SftpException, IOException {
        try {
            channel.lstat(literal(path));
            throw new IOException("File already exists. Choose another name.");
        } catch (SftpException e) {
            if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e;
        }
        String temp = literal(path + ".upload-" + UUID.randomUUID());
        try {
            channel.put(input, temp, monitor(progress));
            channel.rename(temp, literal(path));
        } catch (SftpException e) {
            try { channel.rm(temp); } catch (SftpException ignored) {}
            throw e;
        }
    }
}
