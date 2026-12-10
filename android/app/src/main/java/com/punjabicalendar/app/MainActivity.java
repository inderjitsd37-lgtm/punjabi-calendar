package com.punjabicalendar.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.MediaScannerConnection;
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
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends Activity {
    private WebView webView;
    private static final String VERSION_JSON_URL = "https://inderjitsd37-lgtm.github.io/punjabi-calendar/version.json";
    private static final String GITHUB_RELEASE_API = "https://api.github.com/repos/inderjitsd37-lgtm/punjabi-calendar/releases/latest";
    private static final int MAX_HTTP_CHARS = 65536;
    private static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final byte[] PNG_MAGIC = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
    private static final int REQ_WRITE_STORAGE = 4201;

    // Poster waiting for the storage permission answer (Android 6-9 only)
    private byte[] pendingSaveBytes;
    private String pendingSaveName;

    private byte[] decodeValidPng(String base64Png) {
        if (base64Png == null || base64Png.length() > (MAX_IMAGE_BYTES * 4 / 3) + 256) {
            throw new IllegalArgumentException("Image too large");
        }
        String pure = base64Png.contains(",")
                ? base64Png.substring(base64Png.indexOf(",") + 1)
                : base64Png;
        byte[] bytes = Base64.decode(pure, Base64.DEFAULT);
        if (!isValidPngBytes(bytes)) {
            throw new IllegalArgumentException("Invalid PNG data");
        }
        return bytes;
    }

    private void notifySaveResult(final boolean ok, final String reason) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("window.__onNativeSaveResult && window.__onNativeSaveResult("
                        + ok + ", " + JSONObject.quote(reason == null ? "" : reason) + ");", null);
            }
        });
    }

    @SuppressWarnings("deprecation")
    private boolean writePngToGallery(byte[] bytes, String safeName) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.DISPLAY_NAME, safeName);
                cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PunjabiCalendar");
                ContentResolver cr = getContentResolver();
                Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return false;
                try (OutputStream os = cr.openOutputStream(uri)) {
                    if (os == null) throw new java.io.IOException("No output stream");
                    os.write(bytes);
                    os.flush();
                    return true;
                } catch (Exception e) {
                    try {
                        cr.delete(uri, null, null);
                    } catch (Exception ignored) {
                    }
                    return false;
                }
            } else {
                File picDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "PunjabiCalendar");
                if (!picDir.exists() && !picDir.mkdirs()) return false;
                File f = new File(picDir, safeName);
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    fos.write(bytes);
                    fos.flush();
                }
                // Make the poster show up in the Gallery right away on older Android
                MediaScannerConnection.scanFile(getApplicationContext(),
                        new String[]{f.getAbsolutePath()}, new String[]{"image/png"}, null);
                return true;
            }
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isTrustedHttpsUrl(String rawUrl) {
        if (rawUrl == null || !rawUrl.startsWith("https://")) return false;
        try {
            Uri uri = Uri.parse(rawUrl);
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            String host = uri.getHost();
            String path = uri.getPath();
            if (host == null) return false;
            if ("github.com".equalsIgnoreCase(host)) {
                return path != null && (path.equals("/inderjitsd37-lgtm/punjabi-calendar")
                        || path.startsWith("/inderjitsd37-lgtm/punjabi-calendar/"));
            }
            if ("inderjitsd37-lgtm.github.io".equalsIgnoreCase(host)) {
                return path != null && (path.equals("/punjabi-calendar")
                        || path.startsWith("/punjabi-calendar/"));
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isValidPngBytes(byte[] bytes) {
        if (bytes == null || bytes.length < PNG_MAGIC.length || bytes.length > MAX_IMAGE_BYTES) return false;
        for (int i = 0; i < PNG_MAGIC.length; i++) {
            if (bytes[i] != PNG_MAGIC[i]) return false;
        }
        return true;
    }

    private void cleanupOldSharedCards(File dir) {
        try {
            File[] files = dir.listFiles();
            if (files == null) return;
            long cutoff = System.currentTimeMillis() - (10L * 60L * 1000L);
            for (File f : files) {
                if (f.isFile() && f.lastModified() < cutoff) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private String httpGet(String urlStr) {
        if (urlStr == null || !urlStr.startsWith("https://")) return null;
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr + (urlStr.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis());
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "PunjabiCalendar-Android");
            if (conn.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[2048];
            int n;
            while ((n = br.read(buf)) != -1) {
                if (sb.length() + n > MAX_HTTP_CHARS) {
                    br.close();
                    return null;
                }
                sb.append(buf, 0, n);
            }
            br.close();
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String sanitizeFileName(String raw) {
        String clean = (raw == null ? "punjabi-calendar-card.png" : raw)
                .replaceAll("[^a-zA-Z0-9._-]", "_")
                .replaceAll("\\.{2,}", "_")
                .replaceAll("^\\.+", "");
        if (clean.isEmpty() || clean.equals(".png")) clean = "punjabi-calendar-card.png";
        if (!clean.endsWith(".png")) clean += ".png";
        return clean;
    }

    public class AndroidBridge {
        @JavascriptInterface
        public boolean isAndroidApk() {
            return true;
        }

        @JavascriptInterface
        public void setStatusBarColor(final String hex) {
            if (hex == null || !hex.startsWith("#")) return;
            runOnUiThread(() -> {
                try {
                    int col = Color.parseColor(hex);
                    Window w = getWindow();
                    w.setStatusBarColor(col);
                    boolean isLight = (Color.red(col) * 299 + Color.green(col) * 587 + Color.blue(col) * 114) / 1000 > 180;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        android.view.WindowInsetsController ctrl = w.getInsetsController();
                        if (ctrl != null) {
                            ctrl.setSystemBarsAppearance(
                                isLight ? android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS : 0,
                                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            );
                        }
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        int flags = w.getDecorView().getSystemUiVisibility();
                        if (isLight) flags |= android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        else flags &= ~android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        w.getDecorView().setSystemUiVisibility(flags);
                    }
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void openUrl(String url) {
            if (!isTrustedHttpsUrl(url)) return;
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(intent);
                } catch (Exception ignored) {
                }
            });
        }

        @JavascriptInterface
        public void shareImageToWhatsApp(final String base64Png, final String fileName, final String caption) {
            new Thread(() -> {
                try {
                    byte[] bytes = decodeValidPng(base64Png);
                    File dir = new File(getCacheDir(), "shared_cards");
                    if (!dir.exists()) dir.mkdirs();
                    cleanupOldSharedCards(dir);
                    String safeName = sanitizeFileName(fileName);
                    File outFile = new File(dir, safeName);
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                        fos.flush();
                    }

                    final Uri contentUri = Uri.parse("content://" + getPackageName() + ".shareprovider/" + safeName);
                    runOnUiThread(() -> {
                        Intent intent = new Intent(Intent.ACTION_SEND);
                        intent.setType("image/png");
                        intent.putExtra(Intent.EXTRA_STREAM, contentUri);
                        if (caption != null && !caption.isEmpty()) {
                            intent.putExtra(Intent.EXTRA_TEXT, caption);
                        }
                        intent.setClipData(ClipData.newRawUri("", contentUri));
                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

                        // Try direct WhatsApp first, then WhatsApp Business, then system chooser
                        boolean launched = false;
                        for (String pkg : new String[]{"com.whatsapp", "com.whatsapp.w4b"}) {
                            try {
                                intent.setPackage(pkg);
                                grantUriPermission(pkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                startActivity(intent);
                                launched = true;
                                break;
                            } catch (ActivityNotFoundException ignored) {
                            } catch (Exception ignored) {
                            }
                        }
                        if (!launched) {
                            try {
                                intent.setPackage(null);
                                startActivity(Intent.createChooser(intent, "Share Punjabi Calendar Card"));
                                launched = true;
                            } catch (Exception ignored) {
                            }
                        }
                        if (webView != null) {
                            webView.evaluateJavascript("window.__onNativeShareResult && window.__onNativeShareResult(" + launched + ");", null);
                        }
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        if (webView != null) {
                            webView.evaluateJavascript("window.__onNativeShareResult && window.__onNativeShareResult(false);", null);
                        }
                    });
                }
            }).start();
        }

        @JavascriptInterface
        public void saveImagePng(final String base64Png, final String fileName) {
            new Thread(() -> {
                final byte[] bytes;
                final String safeName;
                try {
                    bytes = decodeValidPng(base64Png);
                    safeName = sanitizeFileName(fileName);
                } catch (Exception e) {
                    notifySaveResult(false, "invalid");
                    return;
                }

                // Android 6-9 need the storage permission at runtime before writing to Pictures/
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                        && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
                    synchronized (MainActivity.this) {
                        pendingSaveBytes = bytes;
                        pendingSaveName = safeName;
                    }
                    runOnUiThread(() -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE_STORAGE);
                        }
                    });
                    return;
                }

                notifySaveResult(writePngToGallery(bytes, safeName), null);
            }).start();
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

    @SuppressWarnings("deprecation")
    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window window = getWindow();
        window.setStatusBarColor(Color.parseColor("#0B0720"));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0B0720"));

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setAllowContentAccess(false);
        settings.setGeolocationEnabled(false);
        settings.setSaveFormData(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setDefaultTextEncodingName("UTF-8");
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidApp");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String urlStr = uri != null ? uri.toString() : "";
                if (urlStr.startsWith("file:///android_asset/www/")) {
                    return false;
                }
                if (isTrustedHttpsUrl(urlStr)) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Exception ignored) {
                    }
                }
                return true;
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimetype, long contentLength) {
                if (isTrustedHttpsUrl(url)) {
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
    protected void onResume() {
        super.onResume();
        // Let the calendar move "today" forward if the app was left open past midnight
        if (webView != null) {
            webView.evaluateJavascript("window.__onAppResume && window.__onAppResume();", null);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_WRITE_STORAGE) return;
        final byte[] bytes;
        final String name;
        synchronized (this) {
            bytes = pendingSaveBytes;
            name = pendingSaveName;
            pendingSaveBytes = null;
            pendingSaveName = null;
        }
        if (bytes == null || name == null) return;
        boolean granted = grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (!granted) {
            notifySaveResult(false, "permission");
            return;
        }
        new Thread(() -> notifySaveResult(writePngToGallery(bytes, name), null)).start();
    }

    @Override
    public void onBackPressed() {
        if (webView != null) {
            webView.evaluateJavascript("window.__handleAndroidBack ? window.__handleAndroidBack() : false", value -> {
                if (!"true".equals(value)) {
                    runOnUiThread(() -> MainActivity.super.onBackPressed());
                }
            });
        } else {
            super.onBackPressed();
        }
    }
}
