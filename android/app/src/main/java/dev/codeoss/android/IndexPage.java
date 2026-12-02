package dev.codeoss.android;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders the workbench page the same way the VS Code web server does: the template that ships
 * with the web build has {{PLACEHOLDERS}} that are filled in once per launch.
 */
final class IndexPage {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([^}]+)\\}\\}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private IndexPage() {
    }

    static String render(String template, int port, String secret) {
        byte[] nonceBytes = new byte[12];
        RANDOM.nextBytes(nonceBytes);
        StringBuilder nonce = new StringBuilder();
        for (byte b : nonceBytes) {
            nonce.append(String.format("%02x", b));
        }

        Map<String, String> values = new HashMap<>();
        values.put("WORKBENCH_WEB_CONFIGURATION", configuration(port, secret));
        values.put("WORKBENCH_AUTH_SESSION", "");
        values.put("WORKBENCH_WEB_BASE_URL", "/static");
        // Only English messages ship. Both tags point at the same module, which the browser runs once.
        values.put("WORKBENCH_NLS_URL", "/static/out/nls.messages.js");
        values.put("WORKBENCH_NLS_FALLBACK_URL", "/static/out/nls.messages.js");
        values.put("WORKBENCH_SCRIPT_NONCE", nonce.toString());

        // One pass over the template only, so that text inserted by a value (such as the
        // {{uuid}} of the webview endpoint) is never treated as a placeholder.
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuffer out = new StringBuffer(template.length() + 2048);
        while (m.find()) {
            String v = values.get(m.group(1));
            m.appendReplacement(out, Matcher.quoteReplacement(encodeAttribute(v == null ? "undefined" : v)));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** The placeholders only ever sit inside quoted attribute values, so attribute encoding is enough. */
    static String encodeAttribute(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 32);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&':
                    sb.append("&amp;");
                    break;
                case '"':
                    sb.append("&quot;");
                    break;
                case '\'':
                    sb.append("&#39;");
                    break;
                case '<':
                    sb.append("&lt;");
                    break;
                case '>':
                    sb.append("&gt;");
                    break;
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }

    static String configuration(int port, String secret) {
        String hostPort = "127.0.0.1:" + port;
        return "{"
            // The device's files appear as a virtual folder that the android-fs extension provides.
            + "\"folderUri\":{\"scheme\":\"androidfs\",\"authority\":\"\",\"path\":\"/\"},"
            + "\"additionalBuiltinExtensions\":[{\"scheme\":\"http\",\"authority\":\"" + hostPort
            + "\",\"path\":\"/x/" + secret + "/android-fs\"}],"
            // Each webview gets its own origin (<id>.localhost), which keeps extension webviews isolated.
            + "\"webviewEndpoint\":\"http://{{uuid}}.localhost:" + port
            + "/static/out/vs/workbench/contrib/webview/browser/pre/\","
            + "\"enableWorkspaceTrust\":false,"
            + "\"callbackRoute\":\"/callback\","
            + "\"configurationDefaults\":{"
            + "\"files.autoSave\":\"afterDelay\","
            + "\"files.autoSaveDelay\":1000,"
            + "\"files.simpleDialog.enable\":true,"
            + "\"editor.minimap.enabled\":false,"
            + "\"editor.wordWrap\":\"on\","
            + "\"editor.fontSize\":15,"
            + "\"telemetry.telemetryLevel\":\"off\","
            + "\"update.mode\":\"none\""
            + "},"
            + "\"productConfiguration\":{"
            // An empty template keeps the extension host in a same-origin iframe instead of a CDN one.
            + "\"webEndpointUrlTemplate\":\"\","
            + "\"webviewContentExternalBaseUrlTemplate\":\"\","
            + "\"extensionsGallery\":{"
            + "\"serviceUrl\":\"https://open-vsx.org/vscode/gallery\","
            + "\"itemUrl\":\"https://open-vsx.org/vscode/item\","
            + "\"resourceUrlTemplate\":\"https://open-vsx.org/vscode/unpkg/{publisher}/{name}/{version}/{path}\","
            + "\"controlUrl\":\"\","
            + "\"nlsBaseUrl\":\"\""
            + "}"
            + "}"
            + "}";
    }
}
