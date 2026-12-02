package com.punjabicalendar.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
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
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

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

    private String sanitizeFileName(String raw) {
        String clean = (raw == null ? "punjabi-calendar-card.png" : raw).replaceAll("[^a-zA-Z0-9._-]", "_");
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
        public void shareImageToWhatsApp(final String base64Png, final String fileName, final String caption) {
            new Thread(() -> {
                try {
                    String pure = base64Png != null && base64Png.contains(",")
                            ? base64Png.substring(base64Png.indexOf(",") + 1)
                            : base64Png;
                    byte[] bytes = Base64.decode(pure, Base64.DEFAULT);
                    File dir = new File(getCacheDir(), "shared_cards");
                    if (!dir.exists()) dir.mkdirs();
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
                boolean ok = false;
                try {
                    String pure = base64Png != null && base64Png.contains(",")
                            ? base64Png.substring(base64Png.indexOf(",") + 1)
                            : base64Png;
                    byte[] bytes = Base64.decode(pure, Base64.DEFAULT);
                    String safeName = sanitizeFileName(fileName);

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ContentValues cv = new ContentValues();
                        cv.put(MediaStore.Images.Media.DISPLAY_NAME, safeName);
                        cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                        cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PunjabiCalendar");
                        ContentResolver cr = getContentResolver();
                        Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                        if (uri != null) {
                            try (OutputStream os = cr.openOutputStream(uri)) {
                                if (os != null) {
                                    os.write(bytes);
                                    os.flush();
                                    ok = true;
                                }
                            }
                        }
                    } else {
                        File picDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "PunjabiCalendar");
                        if (!picDir.exists()) picDir.mkdirs();
                        File f = new File(picDir, safeName);
                        try (FileOutputStream fos = new FileOutputStream(f)) {
                            fos.write(bytes);
                            fos.flush();
                            ok = true;
                        }
                    }
                } catch (Exception ignored) {
                }
                final boolean saved = ok;
                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript("window.__onNativeSaveResult && window.__onNativeSaveResult(" + saved + ");", null);
                    }
                });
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
