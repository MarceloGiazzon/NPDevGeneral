package com.npdev.validator.portable;

import org.teavm.runtime.fs.VirtualFile;
import org.teavm.runtime.fs.VirtualFileAccessor;
import org.teavm.runtime.fs.VirtualFileSystem;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.HashMap;
import java.util.Map;

/**
 * The disk as the converted validator sees it: only what the host (Node, a browser page, Python) has handed over. Asking for
 * a path the host has not answered yet stops the run with {@link Needed}; the host answers and runs again. That keeps every
 * host free to read files in its own way, and the reading rules themselves stay in the dsl's Java.
 */
final class HostFiles implements VirtualFileSystem {

    /** An Error on purpose: the dsl turns exceptions into findings, and this must pass through. */
    static final class Needed extends Error {
        final String path;

        Needed(String path) {
            super(path);
            this.path = path;
        }
    }

    private static final class Entry implements VirtualFile {
        private final String path;
        private final byte[] content;
        private final String[] children;
        private final String realPath;

        Entry(String path, byte[] content, String[] children, String realPath) {
            this.path = path;
            this.content = content;
            this.children = children;
            this.realPath = realPath;
        }

        @Override
        public String getName() {
            return path.substring(path.lastIndexOf('/') + 1);
        }

        @Override
        public boolean isDirectory() {
            return children != null;
        }

        @Override
        public boolean isFile() {
            return content != null;
        }

        @Override
        public boolean exists() {
            return isFile() || isDirectory();
        }

        @Override
        public String[] listFiles() {
            return children;
        }

        @Override
        public VirtualFileAccessor createAccessor(boolean readable, boolean writable, boolean append) {
            return content == null || writable ? null : new Reader(content);
        }

        @Override
        public boolean createFile(String fileName) {
            return false;
        }

        @Override
        public boolean createDirectory(String fileName) {
            return false;
        }

        @Override
        public boolean delete() {
            return false;
        }

        @Override
        public boolean adopt(VirtualFile file, String fileName) {
            return false;
        }

        @Override
        public boolean canRead() {
            return exists();
        }

        @Override
        public boolean canWrite() {
            return false;
        }

        @Override
        public long lastModified() {
            return 0;
        }

        @Override
        public boolean setLastModified(long lastModified) {
            return false;
        }

        @Override
        public boolean setReadOnly(boolean readOnly) {
            return false;
        }

        @Override
        public int length() {
            return content == null ? 0 : content.length;
        }
    }

    private static final class Reader implements VirtualFileAccessor {
        private final byte[] content;
        private int position;

        Reader(byte[] content) {
            this.content = content;
        }

        @Override
        public int read(byte[] buffer, int offset, int limit) {
            int count = Math.min(limit, content.length - position);
            if (count <= 0) {
                return -1;
            }
            System.arraycopy(content, position, buffer, offset, count);
            position += count;
            return count;
        }

        @Override
        public void write(byte[] buffer, int offset, int limit) throws IOException {
            throw new IOException("read only");
        }

        @Override
        public int tell() {
            return position;
        }

        @Override
        public void seek(int target) {
            position = target;
        }

        @Override
        public void skip(int amount) {
            position += amount;
        }

        @Override
        public int size() {
            return content.length;
        }

        @Override
        public void resize(int size) throws IOException {
            throw new IOException("read only");
        }

        @Override
        public void close() {
        }

        @Override
        public void flush() {
        }
    }

    private final Map<String, Entry> entries = new HashMap<>();

    void clear() {
        entries.clear();
    }

    void put(String path, byte[] content, String[] children, String realPath) {
        entries.put(path, new Entry(path, content, children, realPath));
    }

    private Entry entry(String path) {
        Entry entry = entries.get(path);
        if (entry == null) {
            throw new Needed(path);
        }
        return entry;
    }

    @Override
    public String getUserDir() {
        return "/";
    }

    @Override
    public VirtualFile getFile(String path) {
        return entry(path);
    }

    @Override
    public boolean isWindows() {
        return false;
    }

    /** Only {@code Path.toRealPath} calls this, and that refuses a path that does not exist. */
    @Override
    public String canonicalize(String path) {
        Entry entry = entry(path);
        if (!entry.exists()) {
            HostFiles.<RuntimeException>raise(new NoSuchFileException(path));
        }
        return entry.realPath;
    }

    @Override
    public String[] getRoots() {
        return new String[] {"/"};
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void raise(Throwable throwable) throws T {
        throw (T) throwable;
    }
}
