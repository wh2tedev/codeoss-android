package dev.codeoss.android;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

/** Runs the real LocalServer against an in-memory asset map and a temp folder. */
public final class ServerSmokeTest {

    static int failures = 0;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) {
            failures++;
        }
    }

    static final class Res {
        int code;
        String body;
        Map<String, java.util.List<String>> headers;
    }

    static Res call(String method, String url, String host, byte[] body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        if (host != null) {
            // HttpURLConnection restricts Host by default; the property below lifts that.
            c.setRequestProperty("Host", host);
        }
        if (body != null) {
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body);
            }
        }
        Res r = new Res();
        r.code = c.getResponseCode();
        InputStream is = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
        r.body = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
        r.headers = c.getHeaderFields();
        return r;
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("sun.net.http.allowRestrictedHeaders", "true");
        File root = Files.createTempDirectory("codeoss-root").toFile();
        File outside = new File(root.getParentFile(), root.getName() + "-outside");
        outside.mkdirs();
        Files.writeString(new File(outside, "secret.txt").toPath(), "top secret");
        Files.createSymbolicLink(new File(root, "escape").toPath(), outside.toPath());

        Map<String, String> files = new HashMap<>();
        files.put("web/out/vs/code/browser/workbench/workbench.html",
            "<html><meta id=\"c\" data-settings=\"{{WORKBENCH_WEB_CONFIGURATION}}\"><meta data-n=\"{{WORKBENCH_SCRIPT_NONCE}}\" data-b=\"{{WORKBENCH_WEB_BASE_URL}}\"></html>");
        files.put("web/out/hello.js", "console.log('hi')");
        files.put("web/out/space name.js", "x");
        files.put("ext/android-fs/package.json", "{\"name\":\"android-fs\"}");
        AssetSource src = path -> {
            String v = files.get(path);
            if (v == null) {
                throw new FileNotFoundException(path);
            }
            return new ByteArrayInputStream(v.getBytes(StandardCharsets.UTF_8));
        };

        String secret = "abc123SECRET";
        LocalServer server = new LocalServer(src, new FileApi(root, true), secret, "build1", () -> { });
        int port = server.start(0);
        String base = "http://127.0.0.1:" + port;
        String api = base + "/api/" + secret;

        Res r = call("GET", base + "/", null, null);
        check("index without secret is 403", r.code == 403);
        r = call("GET", base + "/?s=wrong", null, null);
        check("index with wrong secret is 403", r.code == 403);
        r = call("GET", base + "/?s=" + secret, null, null);
        check("index with secret is 200", r.code == 200);
        check("index has the folderUri for androidfs", r.body.contains("androidfs"));
        check("index has no raw placeholder left", !r.body.contains("{{WORKBENCH"));
        check("index keeps {{uuid}} for the webview endpoint", r.body.contains("{{uuid}}"));
        check("index sets an HttpOnly cookie", String.valueOf(r.headers.get("Set-Cookie")).contains("HttpOnly"));

        r = call("GET", base + "/static/out/hello.js", null, null);
        check("static file served", r.code == 200 && r.body.contains("console.log"));
        r = call("GET", base + "/static/out/space%20name.js", null, null);
        check("percent-encoded static path", r.code == 200);
        r = call("GET", base + "/static/out/%2e%2e/secret", null, null);
        check("encoded dot-dot rejected", r.code == 400);
        r = call("GET", base + "/static/out/missing.js", null, null);
        check("missing static is 404", r.code == 404);

        r = call("GET", base + "/x/wrong/android-fs/package.json", null, null);
        check("extension files need the secret", r.code == 403);
        r = call("GET", base + "/x/" + secret + "/android-fs/package.json", null, null);
        check("extension files served with secret", r.code == 200 && r.body.contains("android-fs"));

        r = call("GET", base + "/api/nope/stat?path=/", null, null);
        check("api needs the secret", r.code == 403);
        r = call("GET", api + "/stat?path=/", null, null);
        check("stat of root is a directory", r.code == 200 && r.body.contains("\"type\":2"));

        r = call("PUT", api + "/write?path=/a.txt", null, "hello".getBytes(StandardCharsets.UTF_8));
        check("write creates a file", r.code == 200);
        check("file is on disk", new String(Files.readAllBytes(new File(root, "a.txt").toPath())).equals("hello"));
        r = call("GET", api + "/read?path=/a.txt", null, null);
        check("read returns content", r.code == 200 && r.body.equals("hello"));
        r = call("PUT", api + "/write?path=/a.txt&overwrite=0", null, "x".getBytes(StandardCharsets.UTF_8));
        check("overwrite=0 conflicts", r.code == 409);
        r = call("PUT", api + "/write?path=/nodir/b.txt", null, "x".getBytes(StandardCharsets.UTF_8));
        check("write into missing folder is 404", r.code == 404);

        r = call("POST", api + "/mkdir?path=/dir", null, new byte[0]);
        check("mkdir", r.code == 200 && new File(root, "dir").isDirectory());
        r = call("GET", api + "/list?path=/", null, null);
        check("list shows file and dir", r.body.contains("[\"a.txt\",1]") && r.body.contains("[\"dir\",2]"));
        r = call("POST", api + "/rename?from=/a.txt&to=/dir/c.txt", null, new byte[0]);
        check("rename moves the file", r.code == 200 && new File(root, "dir/c.txt").isFile());
        r = call("DELETE", api + "/delete?path=/dir", null, null);
        check("non-recursive delete of non-empty dir conflicts", r.code == 409);
        r = call("DELETE", api + "/delete?path=/dir&recursive=1", null, null);
        check("recursive delete", r.code == 200 && !new File(root, "dir").exists());

        r = call("GET", api + "/read?path=/../x", null, null);
        check("dot-dot in api path rejected", r.code == 400);
        r = call("GET", api + "/read?path=/escape/secret.txt", null, null);
        check("symlink escape rejected", r.code == 403);
        r = call("PUT", api + "/write?path=/escape/new.txt", null, "x".getBytes(StandardCharsets.UTF_8));
        check("write through symlink rejected", r.code == 403 && !new File(outside, "new.txt").exists());

        r = call("GET", api + "/info", "evil.example.com", null);
        check("foreign Host header rejected (DNS rebinding)", r.code == 421);
        r = call("GET", api + "/info", "abc.localhost:" + port, null);
        check("api on a webview subdomain rejected", r.code == 403);
        r = call("GET", base + "/static/out/hello.js", "abc.localhost:" + port, null);
        check("static files allowed on a webview subdomain", r.code == 200);

        server.stop();
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
