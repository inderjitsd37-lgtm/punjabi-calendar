package com.punjabicalendar.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.Window;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

public class MainActivity extends Activity {
    private WebView webView;
    private static final String VERSION_JSON_URL = "https://inderjitsd37-lgtm.github.io/punjabi-calendar/version.json";
    private static final String GITHUB_RELEASE_API = "https://api.github.com/repos/inderjitsd37-lgtm/punjabi-calendar/releases/latest";

    private String httpGet(String urlStr) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr + (urlStr.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis());
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "PunjabiCalendar-Android");
            if (conn.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ---- Share-card image helpers (the WebView has no Web Share API and ignores blob downloads) ----

    private static String safeFileName(String name) {
        String clean = name == null ? "" : name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (clean.isEmpty() || clean.startsWith(".")) clean = "punjabi-calendar" + clean;
        if (!clean.toLowerCase(Locale.ROOT).endsWith(".png")) clean += ".png";
        return clean;
    }

    private File writeSharedPng(byte[] bytes, String fileName) throws IOException {
        File dir = new File(getCacheDir(), ShareProvider.DIR_NAME);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create share folder");
        File[] old = dir.listFiles();
        if (old != null) {
            for (File f : old) {
                //noinspection ResultOfMethodCallIgnored
                f.delete(); // keep only the newest poster in the cache
            }
        }
        File file = new File(dir, safeFileName(fileName));
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
        return file;
    }

    private void openShareSheet(Uri uri, String caption) {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("image/png");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        if (caption != null && !caption.isEmpty()) send.putExtra(Intent.EXTRA_TEXT, caption);
        send.setClipData(ClipData.newRawUri(null, uri));
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(send, "Share");
        chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(chooser);
        } catch (Exception ignored) {
        }
    }

    private void saveToGallery(byte[] bytes, String fileName) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PunjabiCalendar");
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        ContentResolver resolver = getContentResolver();
        Uri item = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (item == null) throw new IOException("Gallery insert failed");
        try (OutputStream out = resolver.openOutputStream(item)) {
            if (out == null) throw new IOException("No output stream");
            out.write(bytes);
        } catch (IOException e) {
            resolver.delete(item, null, null);
            throw e;
        }
        values.clear();
        values.put(MediaStore.Images.Media.IS_PENDING, 0);
        resolver.update(item, values, null, null);
    }

    public class AndroidBridge {
        @JavascriptInterface
        public boolean isAndroidApk() {
            return true;
        }

        @JavascriptInterface
        public void openUrl(String url) {
            if (url == null || (!url.startsWith("https://") && !url.startsWith("http://"))) return;
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(intent);
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public boolean sharePng(String base64Png, String fileName, String text) {
            try {
                byte[] bytes = Base64.decode(base64Png, Base64.DEFAULT);
                File file = writeSharedPng(bytes, fileName);
                final Uri uri = ShareProvider.uriFor(MainActivity.this, file.getName());
                final String caption = text;
                runOnUiThread(() -> openShareSheet(uri, caption));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** Returns "saved" (Gallery, Android 10+), "shared" (share sheet fallback) or "error". */
        @JavascriptInterface
        public String savePng(String base64Png, String fileName) {
            try {
                byte[] bytes = Base64.decode(base64Png, Base64.DEFAULT);
                String name = safeFileName(fileName);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    saveToGallery(bytes, name);
                    return "saved";
                }
                // Android 9 and older need a storage permission to write into the Gallery,
                // so offer the share sheet instead (Files, Drive, Gallery apps can save it).
                File file = writeSharedPng(bytes, name);
                final Uri uri = ShareProvider.uriFor(MainActivity.this, file.getName());
                runOnUiThread(() -> openShareSheet(uri, null));
                return "shared";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public void checkForUpdate(final boolean manual) {
            new Thread(() -> {
                String payload = httpGet(VERSION_JSON_URL);
                String source = "version_json";
                if (payload == null) {
                    payload = httpGet(GITHUB_RELEASE_API);
                    source = "github_api";
                }
                final String finalPayload = payload;
                final String finalSource = source;
                runOnUiThread(() -> {
                    if (webView == null) return;
                    String quotedPayload = finalPayload == null ? "null" : JSONObject.quote(finalPayload);
                    String js = "window.__onNativeUpdateResult && window.__onNativeUpdateResult(" + quotedPayload + ", " + JSONObject.quote(finalSource) + ", " + manual + ");";
                    webView.evaluateJavascript(js, null);
                });
            }).start();
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window window = getWindow();
        window.setStatusBarColor(Color.parseColor("#0F1A36"));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#FBF7F0"));

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setDefaultTextEncodingName("UTF-8");
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidApp");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                        return true;
                    } catch (Exception ignored) {
                    }
                }
                return false;
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimetype, long contentLength) {
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception ignored) {
                    }
                }
            }
        });

        webView.loadUrl("file:///android_asset/www/index.html");
        setContentView(webView);
    }

    @Override
    public void onBackPressed() {
        if (webView == null) {
            super.onBackPressed();
            return;
        }
        // Let the page close an open popup / return to the Calendar tab first;
        // only leave the app when there is nothing left to close.
        webView.evaluateJavascript(
            "(function(){try{return !!(window.__onAndroidBack && window.__onAndroidBack());}catch(e){return false;}})()",
            value -> {
                if ("true".equals(value)) return;
                if (webView != null && webView.canGoBack()) {
                    webView.goBack();
                } else {
                    super.onBackPressed();
                }
            });
    }
}
