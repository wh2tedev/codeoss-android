package dev.codeoss.android;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * File operations that the editor can ask for. Every path is a virtual absolute path ("/a/b")
 * that is confined to one root directory on the device.
 */
final class FileApi {

    static final class ApiException extends Exception {
        final int status;
        final String code;

        ApiException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    private final File root;
    private final String rootPath;
    private final boolean allFiles;

    FileApi(File root, boolean allFiles) throws IOException {
        this.root = root.getCanonicalFile();
        this.rootPath = this.root.getPath();
        this.allFiles = allFiles;
    }

    boolean hasAllFiles() {
        return allFiles;
    }

    String rootPath() {
        return rootPath;
    }

    // ---------------------------------------------------------------- paths

    File resolve(String vpath) throws ApiException {
        if (vpath == null || vpath.isEmpty() || vpath.charAt(0) != '/' || vpath.indexOf('\0') >= 0) {
            throw new ApiException(400, "EINVAL", "Invalid path");
        }
        File f = root;
        for (String seg : vpath.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) {
                continue;
            }
            if (seg.equals("..")) {
                throw new ApiException(400, "EINVAL", "Invalid path");
            }
            f = new File(f, seg);
        }
        ensureInside(f);
        return f;
    }

    private boolean isInside(String canonical) {
        String prefix = rootPath.endsWith(File.separator) ? rootPath : rootPath + File.separator;
        return canonical.equals(rootPath) || canonical.startsWith(prefix);
    }

    private void ensureInside(File f) throws ApiException {
        try {
            File probe = f;
            while (probe != null && !probe.exists() && !Files.isSymbolicLink(probe.toPath())) {
                probe = probe.getParentFile();
            }
            if (probe == null) {
                probe = root;
            }
            if (!isInside(probe.getCanonicalPath())) {
                throw new ApiException(403, "EACCES", "Path escapes the root");
            }
        } catch (IOException e) {
            throw map(e);
        }
    }

    // ----------------------------------------------------------- operations

    String stat(String vpath) throws ApiException {
        File f = resolve(vpath);
        try {
            BasicFileAttributes a = Files.readAttributes(f.toPath(), BasicFileAttributes.class);
            int type = a.isDirectory() ? 2 : 1;
            long size = a.isDirectory() ? 0 : a.size();
            long mtime = a.lastModifiedTime().toMillis();
            long ctime = a.creationTime().toMillis();
            return "{\"type\":" + type + ",\"ctime\":" + ctime + ",\"mtime\":" + mtime + ",\"size\":" + size + "}";
        } catch (IOException e) {
            String m = String.valueOf(e.getMessage());
            if (m.contains("Not a directory")) {
                throw new ApiException(404, "ENOENT", "No such file or directory");
            }
            throw map(e);
        }
    }

    String list(String vpath) throws ApiException {
        File d = resolve(vpath);
        if (!d.exists()) {
            throw new ApiException(404, "ENOENT", "No such file or directory");
        }
        if (!d.isDirectory()) {
            throw new ApiException(400, "ENOTDIR", "Not a directory");
        }
        String[] names = d.list();
        if (names == null) {
            throw new ApiException(403, "EACCES", "Permission denied");
        }
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (String n : names) {
            int type = new File(d, n).isDirectory() ? 2 : 1;
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('[').append(jsonString(n)).append(',').append(type).append(']');
        }
        return sb.append(']').toString();
    }

    File readableFile(String vpath) throws ApiException {
        File f = resolve(vpath);
        if (!f.exists()) {
            throw new ApiException(404, "ENOENT", "No such file or directory");
        }
        if (f.isDirectory()) {
            throw new ApiException(400, "EISDIR", "Is a directory");
        }
        if (!f.canRead()) {
            throw new ApiException(403, "EACCES", "Permission denied");
        }
        return f;
    }

    void write(String vpath, InputStream body, long length, boolean create, boolean overwrite) throws ApiException {
        File f = resolve(vpath);
        File parent = f.getParentFile();
        if (f.exists()) {
            if (f.isDirectory()) {
                throw new ApiException(400, "EISDIR", "Is a directory");
            }
            if (!overwrite) {
                throw new ApiException(409, "EEXIST", "File exists");
            }
        } else {
            if (!create) {
                throw new ApiException(404, "ENOENT", "No such file or directory");
            }
            if (parent == null || !parent.exists()) {
                throw new ApiException(404, "ENOENT", "Parent directory does not exist");
            }
            if (!parent.isDirectory()) {
                throw new ApiException(400, "ENOTDIR", "Not a directory");
            }
        }

        // Write to a temporary file first so that an interrupted upload never truncates the real file.
        File tmp = new File(parent, "." + f.getName() + "." + Long.toHexString(System.nanoTime()) + ".tmp");
        File target = tmp;
        OutputStream os;
        try {
            os = new FileOutputStream(tmp);
        } catch (IOException e) {
            // For example a name that is too long for a temporary sibling: write in place instead.
            target = f;
            try {
                os = new FileOutputStream(f);
            } catch (IOException e2) {
                throw map(e2);
            }
        }
        long copied = 0;
        try {
            try (OutputStream out = os) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = body.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    copied += n;
                }
            }
            if (copied != length) {
                if (target != f) {
                    target.delete();
                }
                throw new ApiException(400, "EIO", "Incomplete request body");
            }
            if (target != f) {
                try {
                    Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException moveError) {
                    copyFile(tmp, f);
                    tmp.delete();
                }
            }
        } catch (IOException e) {
            if (target != f) {
                target.delete();
            }
            throw map(e);
        }
    }

    void mkdir(String vpath) throws ApiException {
        File f = resolve(vpath);
        if (f.exists()) {
            throw new ApiException(409, "EEXIST", "File exists");
        }
        File parent = f.getParentFile();
        if (parent == null || !parent.exists()) {
            throw new ApiException(404, "ENOENT", "Parent directory does not exist");
        }
        if (!parent.isDirectory()) {
            throw new ApiException(400, "ENOTDIR", "Not a directory");
        }
        if (!f.mkdir()) {
            throw new ApiException(403, "EACCES", "Could not create directory");
        }
    }

    void delete(String vpath, boolean recursive) throws ApiException {
        File f = resolve(vpath);
        if (f.equals(root)) {
            throw new ApiException(403, "EACCES", "Cannot delete the root");
        }
        if (!Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new ApiException(404, "ENOENT", "No such file or directory");
        }
        boolean isDir = f.isDirectory() && !Files.isSymbolicLink(f.toPath());
        if (isDir && !recursive) {
            String[] children = f.list();
            if (children != null && children.length > 0) {
                throw new ApiException(409, "ENOTEMPTY", "Directory not empty");
            }
        }
        deleteTree(f);
    }

    private void deleteTree(File f) throws ApiException {
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteTree(c);
                }
            }
        }
        if (!f.delete() && Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new ApiException(403, "EACCES", "Could not delete " + f.getName());
        }
    }

    void rename(String from, String to, boolean overwrite) throws ApiException {
        File src = resolve(from);
        File dst = resolve(to);
        if (src.equals(root)) {
            throw new ApiException(403, "EACCES", "Cannot move the root");
        }
        if (!Files.exists(src.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new ApiException(404, "ENOENT", "No such file or directory");
        }
        File dstParent = dst.getParentFile();
        if (dstParent == null || !dstParent.exists()) {
            throw new ApiException(404, "ENOENT", "Parent directory does not exist");
        }
        try {
            String srcCanon = src.getCanonicalPath();
            String dstCanon = dst.getCanonicalPath();
            if (dstCanon.startsWith(srcCanon + File.separator)) {
                throw new ApiException(400, "EINVAL", "Cannot move a folder into itself");
            }
            boolean sameFile = dst.exists() && Files.isSameFile(src.toPath(), dst.toPath());
            if (dst.exists() && !sameFile) {
                if (!overwrite) {
                    throw new ApiException(409, "EEXIST", "File exists");
                }
                deleteTree(dst);
            }
            Files.move(src.toPath(), dst.toPath());
        } catch (IOException e) {
            throw map(e);
        }
    }

    // -------------------------------------------------------------- helpers

    private static void copyFile(File from, File to) throws IOException {
        Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    static ApiException map(IOException e) {
        String m = String.valueOf(e.getMessage());
        if (e instanceof NoSuchFileException) {
            return new ApiException(404, "ENOENT", "No such file or directory");
        }
        if (e instanceof java.nio.file.AccessDeniedException || m.contains("Permission denied") || m.contains("EACCES")) {
            return new ApiException(403, "EACCES", "Permission denied");
        }
        if (e instanceof java.nio.file.DirectoryNotEmptyException) {
            return new ApiException(409, "ENOTEMPTY", "Directory not empty");
        }
        if (m.contains("No space left")) {
            return new ApiException(507, "ENOSPC", "No space left on device");
        }
        if (m.contains("Read-only")) {
            return new ApiException(403, "EROFS", "Read-only file system");
        }
        if (e instanceof FileNotFoundException) {
            return new ApiException(404, "ENOENT", "No such file or directory");
        }
        return new ApiException(500, "EIO", m);
    }

    static String jsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.append('"').toString();
    }
}
