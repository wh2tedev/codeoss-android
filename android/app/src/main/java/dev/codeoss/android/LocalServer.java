package dev.codeoss.android;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * A small HTTP/1.1 server that only listens on the loopback interface. It serves the bundled
 * VS Code web files, renders the workbench page and offers the file API of the android-fs extension.
 *
 * <p>Other apps on the phone can reach loopback ports too, so everything that is not a public
 * static file needs the per-launch secret.
 */
final class LocalServer {

    /** Things the server cannot do by itself. */
    interface Host {
        void requestStorageAccess();
    }

    private static final String COOKIE_NAME = "codeoss_s";

    private final AssetSource assets;
    private final FileApi fileApi;
    private final String secret;
    private final String etag;
    private final Host host;

    private ServerSocket serverSocket;
    private ExecutorService pool;
    private volatile boolean running;
    private int port;

    LocalServer(AssetSource assets, FileApi fileApi, String secret, String buildId, Host host) {
        this.assets = assets;
        this.fileApi = fileApi;
        this.secret = secret;
        this.etag = "\"" + buildId + "\"";
        this.host = host;
    }

    /** Starts listening, on the preferred port if it is free (a stable port keeps the editor's saved state). */
    synchronized int start(int preferredPort) throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        try {
            ss.bind(new InetSocketAddress(loopback, preferredPort), 128);
        } catch (BindException e) {
            ss.close();
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(loopback, 0), 128);
        }
        serverSocket = ss;
        port = ss.getLocalPort();
        running = true;
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "codeoss-http");
            t.setDaemon(true);
            return t;
        });
        Thread accept = new Thread(this::acceptLoop, "codeoss-accept");
        accept.setDaemon(true);
        accept.start();
        return port;
    }

    synchronized void stop() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
            // nothing to do
        }
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    int port() {
        return port;
    }

    // ------------------------------------------------------------ plumbing

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                pool.execute(() -> handle(s));
            } catch (IOException e) {
                if (!running) {
                    break;
                }
            } catch (RejectedExecutionException e) {
                break;
            }
        }
    }

    private static final class Request {
        String method;
        String path = "/";
        String query = "";
        boolean http10;
        long contentLength = -1;
        final Map<String, String> headers = new HashMap<>();
    }

    private static final class Response {
        final int status;
        final Map<String, String> headers = new LinkedHashMap<>();
        byte[] bytes;
        File file;
        long length;

        Response(int status) {
            this.status = status;
        }

        Response header(String k, String v) {
            headers.put(k, v);
            return this;
        }

        Response body(byte[] b) {
            bytes = b;
            length = b.length;
            return this;
        }
    }

    /** Request body that counts what is left, so that a half-read body closes the connection. */
    private static final class BodyStream extends InputStream {
        private final InputStream in;
        long remaining;

        BodyStream(InputStream in, long length) {
            this.in = in;
            this.remaining = Math.max(length, 0);
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int b = in.read();
            if (b >= 0) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int n = in.read(buf, off, (int) Math.min(len, remaining));
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(60_000);
            s.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(s.getInputStream(), 16 * 1024);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 16 * 1024);
            while (running) {
                Request req;
                try {
                    req = readRequest(in);
                } catch (ProtocolException e) {
                    writeResponse(out, text(400, "Bad Request"), false, false);
                    out.flush();
                    return;
                }
                if (req == null) {
                    return;
                }
                BodyStream body = new BodyStream(in, req.contentLength);
                Response resp;
                try {
                    resp = route(req, body);
                } catch (IOException e) {
                    resp = text(500, "Internal Server Error");
                }
                boolean keep = !req.http10 && !"close".equalsIgnoreCase(req.headers.get("connection")) && body.remaining == 0;
                writeResponse(out, resp, req.method.equals("HEAD"), keep);
                out.flush();
                if (!keep) {
                    return;
                }
            }
        } catch (IOException ignored) {
            // timeouts and resets are normal for keep-alive connections
        }
    }

    private static String readLine(InputStream in, int[] budget) throws IOException {
        StringBuilder sb = new StringBuilder();
        boolean any = false;
        int c;
        while ((c = in.read()) != -1) {
            any = true;
            if (--budget[0] < 0) {
                throw new ProtocolException("header too large");
            }
            if (c == '\n') {
                int len = sb.length();
                if (len > 0 && sb.charAt(len - 1) == '\r') {
                    sb.setLength(len - 1);
                }
                return sb.toString();
            }
            sb.append((char) c);
        }
        return any ? sb.toString() : null;
    }

    private Request readRequest(InputStream in) throws IOException {
        int[] budget = {32 * 1024};
        String line = readLine(in, budget);
        while (line != null && line.isEmpty()) {
            line = readLine(in, budget);
        }
        if (line == null) {
            return null;
        }
        String[] parts = line.split(" ");
        if (parts.length != 3 || !parts[2].startsWith("HTTP/1.")) {
            throw new ProtocolException("bad request line");
        }
        Request req = new Request();
        req.method = parts[0].toUpperCase(Locale.ROOT);
        req.http10 = parts[2].equals("HTTP/1.0");
        String target = parts[1];
        if (!target.startsWith("/")) {
            throw new ProtocolException("only origin-form targets are supported");
        }
        int hash = target.indexOf('#');
        if (hash >= 0) {
            target = target.substring(0, hash);
        }
        int q = target.indexOf('?');
        if (q >= 0) {
            req.path = target.substring(0, q);
            req.query = target.substring(q + 1);
        } else {
            req.path = target;
        }
        for (int i = 0; i < 100; i++) {
            String h = readLine(in, budget);
            if (h == null) {
                throw new ProtocolException("unexpected end of headers");
            }
            if (h.isEmpty()) {
                break;
            }
            int colon = h.indexOf(':');
            if (colon <= 0) {
                throw new ProtocolException("bad header");
            }
            req.headers.put(h.substring(0, colon).trim().toLowerCase(Locale.ROOT), h.substring(colon + 1).trim());
        }
        if (req.headers.containsKey("transfer-encoding")) {
            throw new ProtocolException("chunked bodies are not supported");
        }
        String cl = req.headers.get("content-length");
        if (cl != null) {
            try {
                req.contentLength = Long.parseLong(cl);
            } catch (NumberFormatException e) {
                throw new ProtocolException("bad content-length");
            }
            if (req.contentLength < 0) {
                throw new ProtocolException("bad content-length");
            }
        }
        return req;
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 204: return "No Content";
            case 206: return "Partial Content";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 411: return "Length Required";
            case 416: return "Range Not Satisfiable";
            case 421: return "Misdirected Request";
            case 507: return "Insufficient Storage";
            default: return status >= 500 ? "Internal Server Error" : "Error";
        }
    }

    private void writeResponse(OutputStream out, Response r, boolean head, boolean keep) throws IOException {
        boolean noBody = r.status == 204 || r.status == 304;
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n");
        if (!noBody) {
            sb.append("Content-Length: ").append(r.length).append("\r\n");
        }
        sb.append("X-Content-Type-Options: nosniff\r\n");
        for (Map.Entry<String, String> e : r.headers.entrySet()) {
            sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        sb.append("Connection: ").append(keep ? "keep-alive" : "close").append("\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (head || noBody) {
            return;
        }
        if (r.bytes != null) {
            out.write(r.bytes);
        } else if (r.file != null) {
            try (InputStream fi = new FileInputStream(r.file)) {
                byte[] buf = new byte[64 * 1024];
                long left = r.length;
                while (left > 0) {
                    int n = fi.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) {
                        break;
                    }
                    out.write(buf, 0, n);
                    left -= n;
                }
            }
        }
    }

    // -------------------------------------------------------------- routes

    private Response route(Request req, BodyStream body) throws IOException {
        String h = req.headers.get("host");
        boolean main = isMainHost(h);
        boolean sub = isSubHost(h);
        if (!main && !sub) {
            return text(421, "Misdirected Request");
        }
        boolean read = req.method.equals("GET") || req.method.equals("HEAD");
        String path = req.path;

        if (path.equals("/")) {
            if (!main) {
                return text(403, "Forbidden");
            }
            return read ? index(req) : text(405, "Method Not Allowed");
        }
        if (path.startsWith("/static/")) {
            return read ? asset(req, path.substring("/static/".length()), "web/", true) : text(405, "Method Not Allowed");
        }
        if (path.startsWith("/x/")) {
            if (!main) {
                return text(403, "Forbidden");
            }
            if (!read) {
                return text(405, "Method Not Allowed");
            }
            String rest = path.substring(3);
            int slash = rest.indexOf('/');
            if (slash < 0) {
                return text(404, "Not Found");
            }
            if (!secretEquals(percentDecode(rest.substring(0, slash)))) {
                return text(403, "Forbidden");
            }
            return asset(req, rest.substring(slash + 1), "ext/", false);
        }
        if (path.startsWith("/api/")) {
            return main ? api(req, body) : text(403, "Forbidden");
        }
        return text(404, "Not Found");
    }

    private boolean isMainHost(String h) {
        if (h == null) {
            return false;
        }
        h = h.toLowerCase(Locale.ROOT);
        return h.equals("127.0.0.1:" + port) || h.equals("localhost:" + port);
    }

    private boolean isSubHost(String h) {
        if (h == null) {
            return false;
        }
        h = h.toLowerCase(Locale.ROOT);
        String suffix = ".localhost:" + port;
        if (!h.endsWith(suffix) || h.length() == suffix.length()) {
            return false;
        }
        for (int i = 0; i < h.length() - suffix.length(); i++) {
            char c = h.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '.')) {
                return false;
            }
        }
        return true;
    }

    private boolean secretEquals(String candidate) {
        return candidate != null
            && MessageDigest.isEqual(candidate.getBytes(StandardCharsets.UTF_8), secret.getBytes(StandardCharsets.UTF_8));
    }

    private Response index(Request req) throws IOException {
        String given = parseQuery(req.query).get("s");
        if (given == null) {
            given = cookie(req, COOKIE_NAME);
        }
        if (!secretEquals(given)) {
            return text(403, "Forbidden");
        }
        byte[] template;
        try (InputStream is = assets.open("web/out/vs/code/browser/workbench/workbench.html")) {
            template = readAll(is);
        } catch (FileNotFoundException e) {
            return text(500, "The VS Code web bundle is missing from this build");
        }
        String html = IndexPage.render(new String(template, StandardCharsets.UTF_8), port, secret);
        return new Response(200)
            .header("Content-Type", "text/html; charset=utf-8")
            .header("Cache-Control", "no-store")
            .header("Referrer-Policy", "same-origin")
            .header("Set-Cookie", COOKIE_NAME + "=" + secret + "; Path=/; HttpOnly; SameSite=Strict")
            .body(html.getBytes(StandardCharsets.UTF_8));
    }

    private Response asset(Request req, String rawRel, String prefix, boolean isPublic) throws IOException {
        String rel = percentDecode(rawRel);
        if (rel == null || rel.isEmpty() || rel.indexOf('\0') >= 0 || rel.indexOf('\\') >= 0) {
            return text(400, "Bad path");
        }
        for (String seg : rel.split("/", -1)) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                return text(400, "Bad path");
            }
        }
        if (isPublic) {
            String inm = req.headers.get("if-none-match");
            if (inm != null && inm.contains(etag)) {
                return new Response(304).header("ETag", etag).header("Cache-Control", "no-cache");
            }
        }
        byte[] data;
        try (InputStream is = assets.open(prefix + rel)) {
            data = readAll(is);
        } catch (FileNotFoundException e) {
            return text(404, "Not Found");
        }
        String mime = mimeFor(rel);
        Response r;
        String range = req.headers.get("range");
        long[] span = range != null && range.startsWith("bytes=") ? parseRange(range, data.length) : null;
        if (span != null && span[0] < 0) {
            return new Response(416).header("Content-Range", "bytes */" + data.length).body(new byte[0]);
        } else if (span != null) {
            int start = (int) span[0];
            int end = (int) span[1];
            byte[] slice = new byte[end - start + 1];
            System.arraycopy(data, start, slice, 0, slice.length);
            r = new Response(206).header("Content-Range", "bytes " + start + "-" + end + "/" + data.length).body(slice);
        } else {
            r = new Response(200).body(data);
        }
        r.header("Content-Type", mime).header("Accept-Ranges", "bytes");
        if (isPublic) {
            r.header("ETag", etag)
                .header("Cache-Control", "no-cache")
                .header("Access-Control-Allow-Origin", "*")
                .header("Cross-Origin-Resource-Policy", "cross-origin");
        } else {
            r.header("Cache-Control", "no-store");
        }
        return r;
    }

    private static long[] parseRange(String header, int length) {
        String spec = header.substring(6).trim();
        if (spec.indexOf(',') >= 0) {
            return null; // several ranges: just send everything
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        String a = spec.substring(0, dash).trim();
        String b = spec.substring(dash + 1).trim();
        try {
            long start;
            long end;
            if (a.isEmpty()) {
                long suffix = Long.parseLong(b);
                if (suffix <= 0) {
                    return new long[] {-1, -1};
                }
                start = Math.max(0, length - suffix);
                end = length - 1;
            } else {
                start = Long.parseLong(a);
                end = b.isEmpty() ? length - 1 : Math.min(Long.parseLong(b), length - 1);
            }
            if (start > end || start >= length) {
                return new long[] {-1, -1};
            }
            return new long[] {start, end};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ------------------------------------------------------------- file API

    private Response api(Request req, BodyStream body) {
        String rest = req.path.substring("/api/".length());
        int slash = rest.indexOf('/');
        if (slash < 0) {
            return text(404, "Not Found");
        }
        if (!secretEquals(percentDecode(rest.substring(0, slash)))) {
            return text(403, "Forbidden");
        }
        String op = rest.substring(slash + 1);
        Map<String, String> q = parseQuery(req.query);
        String m = req.method;
        try {
            switch (op) {
                case "info":
                    if (!m.equals("GET")) {
                        return text(405, "Method Not Allowed");
                    }
                    return json("{\"root\":" + FileApi.jsonString(fileApi.rootPath()) + ",\"allFiles\":" + fileApi.hasAllFiles() + "}");
                case "request-storage":
                    if (!m.equals("POST")) {
                        return text(405, "Method Not Allowed");
                    }
                    host.requestStorageAccess();
                    return json("{\"ok\":true}");
                case "stat":
                    if (!m.equals("GET")) {
                        return text(405, "Method Not Allowed");
                    }
                    return json(fileApi.stat(q.get("path")));
                case "list":
                    if (!m.equals("GET")) {
                        return text(405, "Method Not Allowed");
                    }
                    return json(fileApi.list(q.get("path")));
                case "read": {
                    if (!m.equals("GET") && !m.equals("HEAD")) {
                        return text(405, "Method Not Allowed");
                    }
                    File f = fileApi.readableFile(q.get("path"));
                    Response r = new Response(200)
                        .header("Content-Type", "application/octet-stream")
                        .header("Cache-Control", "no-store");
                    r.file = f;
                    r.length = f.length();
                    return r;
                }
                case "write":
                    if (!m.equals("PUT")) {
                        return text(405, "Method Not Allowed");
                    }
                    if (req.contentLength < 0) {
                        return text(411, "Length Required");
                    }
                    fileApi.write(q.get("path"), body, req.contentLength,
                        !"0".equals(q.get("create")), !"0".equals(q.get("overwrite")));
                    return json("{\"ok\":true}");
                case "mkdir":
                    if (!m.equals("POST")) {
                        return text(405, "Method Not Allowed");
                    }
                    fileApi.mkdir(q.get("path"));
                    return json("{\"ok\":true}");
                case "delete":
                    if (!m.equals("DELETE") && !m.equals("POST")) {
                        return text(405, "Method Not Allowed");
                    }
                    fileApi.delete(q.get("path"), "1".equals(q.get("recursive")));
                    return json("{\"ok\":true}");
                case "rename":
                    if (!m.equals("POST")) {
                        return text(405, "Method Not Allowed");
                    }
                    fileApi.rename(q.get("from"), q.get("to"), "1".equals(q.get("overwrite")));
                    return json("{\"ok\":true}");
                default:
                    return text(404, "Not Found");
            }
        } catch (FileApi.ApiException e) {
            return new Response(e.status)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Cache-Control", "no-store")
                .body(("{\"error\":" + FileApi.jsonString(e.code) + ",\"message\":" + FileApi.jsonString(String.valueOf(e.getMessage())) + "}")
                    .getBytes(StandardCharsets.UTF_8));
        }
    }

    // -------------------------------------------------------------- helpers

    private static Response text(int status, String message) {
        return new Response(status)
            .header("Content-Type", "text/plain; charset=utf-8")
            .header("Cache-Control", "no-store")
            .body(message.getBytes(StandardCharsets.UTF_8));
    }

    private static Response json(String body) {
        return new Response(200)
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Cache-Control", "no-store")
            .body(body.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(in.available(), 8192));
        byte[] buf = new byte[32 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) {
            return map;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            try {
                map.put(URLDecoder.decode(k, "UTF-8"), URLDecoder.decode(v, "UTF-8"));
            } catch (Exception e) {
                // ignore malformed pairs
            }
        }
        return map;
    }

    private static String cookie(Request req, String name) {
        String header = req.headers.get("cookie");
        if (header == null) {
            return null;
        }
        for (String part : header.split(";")) {
            String p = part.trim();
            if (p.startsWith(name + "=")) {
                return p.substring(name.length() + 1);
            }
        }
        return null;
    }

    /** Percent-decoding for URL paths ('+' stays a plus sign). Returns null if it is malformed. */
    static String percentDecode(String s) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= s.length()) {
                    return null;
                }
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    return null;
                }
                bos.write((hi << 4) | lo);
                i += 2;
            } else if (c < 0x80) {
                bos.write(c);
            } else {
                byte[] enc = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                bos.write(enc, 0, enc.length);
            }
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String mimeFor(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        switch (ext) {
            case "html": case "htm": return "text/html; charset=utf-8";
            case "js": case "mjs": case "cjs": return "text/javascript; charset=utf-8";
            case "css": return "text/css; charset=utf-8";
            case "json": case "map": return "application/json; charset=utf-8";
            case "wasm": return "application/wasm";
            case "svg": return "image/svg+xml";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "ico": return "image/x-icon";
            case "ttf": return "font/ttf";
            case "otf": return "font/otf";
            case "woff": return "font/woff";
            case "woff2": return "font/woff2";
            case "mp3": return "audio/mpeg";
            case "ogg": return "audio/ogg";
            case "wav": return "audio/wav";
            case "xml": return "application/xml; charset=utf-8";
            case "txt": case "md": case "yml": case "yaml": return "text/plain; charset=utf-8";
            default: return "application/octet-stream";
        }
    }
}
