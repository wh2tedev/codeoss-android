package dev.codeoss.android;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * Hosts the VS Code web workbench in a WebView. A tiny HTTP server bound to 127.0.0.1 serves the
 * bundled web files and gives the editor access to the device's files.
 */
public class MainActivity extends Activity implements LocalServer.Host {

    private static final String TAG = "CodeOSS";
    private static final String PREFS = "codeoss";
    private static final String PREF_PORT = "port";
    /** A stable port keeps the editor's saved state (settings, open tabs), which is tied to the origin. */
    private static final int DEFAULT_PORT = 18789;
    private static final int REQUEST_STORAGE = 1;

    private WebView webView;
    private LocalServer server;
    private String secret;
    private boolean serverHasAllFiles;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        secret = newSecret();

        if (!startServer()) {
            return;
        }

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF1F1F1F);
        webView.setOverScrollMode(WebView.OVER_SCROLL_NEVER);
        setContentView(webView);
        configureWebView(webView);
        webView.loadUrl(pageUrl());
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Coming back from the system settings screen: if the access level changed, serve the new root.
        if (server != null && webView != null && hasAllFilesAccess() != serverHasAllFiles) {
            server.stop();
            if (startServer()) {
                webView.loadUrl(pageUrl());
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (server != null) {
            server.stop();
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // The editor uses the back gesture for nothing, and closing it by accident loses the session.
        moveTaskToBack(true);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        // onResume runs next and applies the new access level.
    }

    // ------------------------------------------------------------ server

    private boolean startServer() {
        boolean allFiles = hasAllFilesAccess();
        File root = allFiles ? Environment.getExternalStorageDirectory() : privateRoot();
        try {
            FileApi api = new FileApi(root, allFiles);
            LocalServer s = new LocalServer(
                path -> getAssets().open(path), api, secret, BuildConfig.BUILD_ID, this);
            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            int port = s.start(prefs.getInt(PREF_PORT, DEFAULT_PORT));
            prefs.edit().putInt(PREF_PORT, port).apply();
            server = s;
            serverHasAllFiles = allFiles;
            return true;
        } catch (IOException e) {
            Log.e(TAG, "Could not start the local server", e);
            TextView t = new TextView(this);
            t.setText(getString(R.string.error_server) + "\n" + e.getMessage());
            t.setTextColor(0xFFCCCCCC);
            t.setGravity(Gravity.CENTER);
            t.setPadding(48, 48, 48, 48);
            setContentView(t);
            return false;
        }
    }

    private String pageUrl() {
        return "http://127.0.0.1:" + server.port() + "/?s=" + secret;
    }

    private static String newSecret() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ storage

    private File privateRoot() {
        File dir = getExternalFilesDir(null);
        if (dir == null) {
            dir = getFilesDir();
        }
        File workspace = new File(dir, "workspace");
        if (!workspace.isDirectory() && !workspace.mkdirs()) {
            return dir;
        }
        return workspace;
    }

    private boolean hasAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    /** Called from the server when the android-fs extension asks for broader access. */
    @Override
    public void requestStorageAccess() {
        runOnUiThread(() -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
                } catch (RuntimeException e) {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                }
            } else {
                requestPermissions(new String[] {
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, REQUEST_STORAGE);
            }
        });
    }

    // ------------------------------------------------------------ web view

    private void configureWebView(WebView view) {
        WebSettings s = view.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(false);
        s.setTextZoom(100);
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);

        view.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (isLocalUri(uri)) {
                    return false;
                }
                // Links to the outside world open in the browser instead of replacing the editor.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (RuntimeException e) {
                    Log.w(TAG, "No app can open " + uri);
                }
                return true;
            }

            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
                Log.e(TAG, "WebView renderer gone (crashed=" + detail.didCrash() + ")");
                runOnUiThread(MainActivity.this::recreate);
                return true;
            }
        });

        view.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.d(TAG, m.sourceId() + ":" + m.lineNumber() + " " + m.message());
                return true;
            }
        });
    }

    private boolean isLocalUri(Uri uri) {
        String host = uri.getHost();
        if (host == null || server == null || uri.getPort() != server.port()) {
            return false;
        }
        return host.equals("127.0.0.1") || host.equals("localhost") || host.endsWith(".localhost");
    }
}
