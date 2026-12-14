package com.gerf.badmintonscheduler;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.print.PrintAttributes;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.text.InputType;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.MimeTypeMap;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hosts the scheduler page (assets/index.html) in a WebView and fills in the
 * browser features WebView lacks: JS dialogs, file import, file export,
 * WhatsApp / external links, the share sheet, clipboard, wake lock and print.
 *
 * The page is served from https://appassets.androidplatform.net (a host
 * Android reserves for local content) so it runs as a secure https origin:
 * localStorage persists, and Google Apps Script calls behave as in Chrome.
 */
public class MainActivity extends Activity {
    private static final String TAG = "BadmintonScheduler";
    static final String APP_HOST = "appassets.androidplatform.net";
    private static final String APP_URL = "https://" + APP_HOST + "/index.html";
    private static final int REQ_FILE = 41;

    private FrameLayout root;
    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private byte[] indexHtml;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("app", MODE_PRIVATE);
        ShareProvider.cleanOld(this);

        root = new FrameLayout(this);
        setContentView(root);

        int night = isNight() ? 0xFF121212 : 0xFFFFFFFF;
        int status = prefs.getInt("statusBar", night);
        int nav = prefs.getInt("navBar", status);
        applyBars(status, nav, false);

        createWebView(status);
        web.loadUrl(APP_URL);
    }

    private boolean isNight() {
        return (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private void createWebView(int background) {
        web = new WebView(this);
        web.setBackgroundColor(background);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // localStorage: sessions, players, fees, leaderboard
        s.setDatabaseEnabled(true);            // IndexedDB / WebSQL if the page uses them
        s.setAllowFileAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);

        web.addJavascriptInterface(new Bridge(), "AndroidApp");
        web.setWebViewClient(new AppClient());
        web.setWebChromeClient(new AppChrome());
        web.setDownloadListener((url, ua, disposition, mime, length) -> {
            // Blob and data downloads are caught by the page shim; anything on the web goes to the browser.
            if (url != null && (url.startsWith("http:") || url.startsWith("https:"))
                    && !APP_HOST.equals(Uri.parse(url).getHost())) {
                openExternal(url);
            }
        });

        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ---------------------------------------------------------------- page serving

    private synchronized byte[] indexHtml() throws IOException {
        if (indexHtml != null) return indexHtml;
        String html = new String(readAsset("index.html"), StandardCharsets.UTF_8);
        String shim = new String(readAsset("android-shim.js"), StandardCharsets.UTF_8);
        String tag = "<script>" + shim + "</script>";

        // Run the shim before any of the page's own scripts.
        Matcher m = Pattern.compile("<head(\\s[^>]*)?>", Pattern.CASE_INSENSITIVE).matcher(html);
        if (m.find()) {
            html = html.substring(0, m.end()) + tag + html.substring(m.end());
        } else {
            Matcher h = Pattern.compile("<html(\\s[^>]*)?>", Pattern.CASE_INSENSITIVE).matcher(html);
            if (h.find()) html = html.substring(0, h.end()) + tag + html.substring(h.end());
            else html = tag + html;
        }
        indexHtml = html.getBytes(StandardCharsets.UTF_8);
        return indexHtml;
    }

    private byte[] readAsset(String path) throws IOException {
        try (InputStream in = getAssets().open(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static String mimeFor(String path) {
        String ext = MimeTypeMap.getFileExtensionFromUrl(path);
        if (ext == null || ext.isEmpty()) {
            int dot = path.lastIndexOf('.');
            ext = dot >= 0 ? path.substring(dot + 1) : "";
        }
        ext = ext.toLowerCase();
        switch (ext) {
            case "html": case "htm": return "text/html";
            case "js": case "mjs": return "text/javascript";
            case "css": return "text/css";
            case "json": case "webmanifest": return "application/json";
            case "svg": return "image/svg+xml";
            case "wasm": return "application/wasm";
        }
        String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return m != null ? m : "application/octet-stream";
    }

    private class AppClient extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (!APP_HOST.equals(u.getHost())) return null;   // real network (e.g. Apps Script) passes through
            String path = u.getPath();
            if (path == null || path.isEmpty() || path.equals("/")) path = "/index.html";
            path = path.substring(1);
            try {
                if (path.equals("index.html")) {
                    return new WebResourceResponse("text/html", "UTF-8", new ByteArrayInputStream(indexHtml()));
                }
                if (path.contains("..")) throw new IOException("bad path");
                String mime = mimeFor(path);
                return new WebResourceResponse(mime, mime.startsWith("text/") ? "UTF-8" : null,
                        getAssets().open(path));
            } catch (IOException e) {
                WebResourceResponse r = new WebResourceResponse("text/plain", "UTF-8",
                        new ByteArrayInputStream(new byte[0]));
                r.setStatusCodeAndReasonPhrase(404, "Not Found");
                return r;
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
            if (APP_HOST.equals(u.getHost())) return false;
            if (scheme.equals("about") || scheme.equals("javascript")
                    || scheme.equals("blob") || scheme.equals("data")) return false;
            if (!req.isForMainFrame() && (scheme.equals("http") || scheme.equals("https"))) return false;
            // wa.me, whatsapp://, Google Sheets, tel:, mailto:, sms:, any website → the right app
            openExternal(u.toString());
            return true;
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            // Rebuild the page instead of letting the whole app crash. Saved data is in localStorage.
            if (view == web) {
                root.removeView(web);
                web.destroy();
                createWebView(prefs.getInt("statusBar", 0xFFFFFFFF));
                web.loadUrl(APP_URL);
            }
            return true;
        }
    }

    // ---------------------------------------------------------------- dialogs + file import

    private class AppChrome extends WebChromeClient {
        @Override
        public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
            if (isFinishing()) { result.cancel(); return true; }
            new AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm())
                    .setOnCancelListener(d -> result.confirm())
                    .show();
            return true;
        }

        @Override
        public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
            if (isFinishing()) { result.cancel(); return true; }
            new AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm())
                    .setNegativeButton(android.R.string.cancel, (d, w) -> result.cancel())
                    .setOnCancelListener(d -> result.cancel())
                    .show();
            return true;
        }

        @Override
        public boolean onJsPrompt(WebView view, String url, String message, String defaultValue,
                                  JsPromptResult result) {
            if (isFinishing()) { result.cancel(); return true; }
            EditText input = new EditText(MainActivity.this);
            input.setInputType(InputType.TYPE_CLASS_TEXT);
            input.setSingleLine(true);
            if (defaultValue != null) {
                input.setText(defaultValue);
                input.setSelection(defaultValue.length());
            }
            FrameLayout box = new FrameLayout(MainActivity.this);
            int pad = Math.round(20 * getResources().getDisplayMetrics().density);
            box.setPadding(pad, pad / 2, pad, 0);
            box.addView(input);
            AlertDialog dialog = new AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setView(box)
                    .setPositiveButton(android.R.string.ok, (d, w) -> result.confirm(input.getText().toString()))
                    .setNegativeButton(android.R.string.cancel, (d, w) -> result.cancel())
                    .setOnCancelListener(d -> result.cancel())
                    .create();
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
            dialog.show();
            input.requestFocus();
            return true;
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                         FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;

            // "*/*" so backup .json/.csv files aren't greyed out by pickers that don't know those types.
            String type = "*/*";
            String[] accept = params.getAcceptTypes();
            boolean allImages = accept != null && accept.length > 0;
            if (accept != null) {
                for (String a : accept) {
                    if (a == null || !a.trim().toLowerCase().startsWith("image/")) { allImages = false; break; }
                }
            }
            if (allImages) type = "image/*";

            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(type);
            if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            try {
                startActivityForResult(Intent.createChooser(i, null), REQ_FILE);
            } catch (ActivityNotFoundException e) {
                fileCallback = null;
                callback.onReceiveValue(null);
            }
            return true;
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            Log.d(TAG, m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
            return true;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FILE || fileCallback == null) return;
        Uri[] result = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                ClipData clip = data.getClipData();
                result = new Uri[clip.getItemCount()];
                for (int k = 0; k < clip.getItemCount(); k++) result[k] = clip.getItemAt(k).getUri();
            } else if (data.getData() != null) {
                result = new Uri[]{data.getData()};
            }
        }
        fileCallback.onReceiveValue(result);
        fileCallback = null;
    }

    // ---------------------------------------------------------------- links, share, files

    void openExternal(String url) {
        try {
            if (url.startsWith("intent:")) {
                Intent i = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                i.addCategory(Intent.CATEGORY_BROWSABLE);
                i.setComponent(null);
                i.setSelector(null);
                try {
                    startActivity(i);
                } catch (ActivityNotFoundException e) {
                    String fallback = i.getStringExtra("browser_fallback_url");
                    if (fallback != null) startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(fallback)));
                    else toast("No app can open this link");
                }
                return;
            }
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            if (url.startsWith("whatsapp:")) toast("WhatsApp isn't installed");
            else toast("No app can open this link");
        }
    }

    private void shareText(String title, String text) {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TEXT, text);
        if (title != null && !title.isEmpty()) i.putExtra(Intent.EXTRA_SUBJECT, title);
        startChooser(i, title);
    }

    private void shareUris(ArrayList<Uri> uris, String mime, String title, String text) {
        Intent i;
        if (uris.size() == 1) {
            i = new Intent(Intent.ACTION_SEND);
            i.putExtra(Intent.EXTRA_STREAM, uris.get(0));
        } else {
            i = new Intent(Intent.ACTION_SEND_MULTIPLE);
            i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        }
        i.setType(mime);
        if (text != null && !text.isEmpty()) i.putExtra(Intent.EXTRA_TEXT, text);
        if (title != null && !title.isEmpty()) i.putExtra(Intent.EXTRA_SUBJECT, title);
        ClipData clip = ClipData.newRawUri("", uris.get(0));
        for (int k = 1; k < uris.size(); k++) clip.addItem(new ClipData.Item(uris.get(k)));
        i.setClipData(clip);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startChooser(i, title);
    }

    private void startChooser(Intent i, String title) {
        try {
            Intent chooser = Intent.createChooser(i, title == null || title.isEmpty() ? null : title);
            if (i.getClipData() != null) chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(chooser);
        } catch (Exception e) {
            toast("Nothing to share with");
        }
    }

    static String safeName(String name, String mime) {
        if (name == null) name = "";
        name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) name = "download";
        if (name.lastIndexOf('.') <= 0 && mime != null && !mime.isEmpty()) {
            String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime.split(";")[0].trim());
            if (ext == null && mime.startsWith("text/csv")) ext = "csv";
            if (ext == null && mime.startsWith("application/json")) ext = "json";
            if (ext != null) name = name + "." + ext;
        }
        return name;
    }

    private static String cleanMime(String mime, String name) {
        if (mime != null) mime = mime.split(";")[0].trim();
        if (mime == null || mime.isEmpty() || mime.equals("application/octet-stream")) {
            int dot = name.lastIndexOf('.');
            String guess = dot > 0 ? MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase()) : null;
            if (guess != null) return guess;
            return mime == null || mime.isEmpty() ? "application/octet-stream" : mime;
        }
        return mime;
    }

    /** Saves an exported file to Downloads, then offers to share it (e.g. to WhatsApp). */
    private void saveFile(String rawName, String rawMime, byte[] bytes) {
        String name = safeName(rawName, rawMime);
        String mime = cleanMime(rawMime, name);
        Uri saved = null;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                saved = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (saved != null) {
                    try (OutputStream os = getContentResolver().openOutputStream(saved)) {
                        if (os == null) throw new IOException("no stream");
                        os.write(bytes);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Downloads save failed", e);
            saved = null;
        }

        // Copy for the share sheet (also the only copy on Android 9 and older).
        Uri shareUri;
        try {
            File f = new File(ShareProvider.dir(this), name);
            try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(bytes); }
            shareUri = ShareProvider.uriFor(name);
        } catch (IOException e) {
            shareUri = saved;
        }

        final Uri toShare = shareUri;
        final String finalMime = mime;
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(saved != null ? "Saved to Downloads" : "File ready")
                .setMessage(name)
                .setNegativeButton(android.R.string.ok, null);
        if (toShare != null) {
            b.setPositiveButton("Share", (d, w) -> {
                ArrayList<Uri> list = new ArrayList<>();
                list.add(toShare);
                shareUris(list, finalMime, null, null);
            });
        }
        b.show();
    }

    private void shareFiles(String json, String title, String text) {
        try {
            JSONArray arr = new JSONArray(json);
            ArrayList<Uri> uris = new ArrayList<>();
            String common = null;
            for (int k = 0; k < arr.length(); k++) {
                JSONObject o = arr.getJSONObject(k);
                String name = safeName(o.optString("name"), o.optString("mime"));
                String mime = cleanMime(o.optString("mime"), name);
                byte[] bytes = Base64.decode(o.optString("data"), Base64.DEFAULT);
                File f = new File(ShareProvider.dir(this), name);
                try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(bytes); }
                uris.add(ShareProvider.uriFor(name));
                if (common == null) common = mime;
                else if (!common.equals(mime)) {
                    String a = common.split("/")[0], c = mime.split("/")[0];
                    common = a.equals(c) ? a + "/*" : "*/*";
                }
            }
            if (uris.isEmpty()) { shareText(title, text); return; }
            shareUris(uris, common, title, text);
        } catch (Exception e) {
            Log.w(TAG, "shareFiles failed", e);
            toast("Couldn't share the file");
        }
    }

    private void print(String title) {
        PrintManager pm = (PrintManager) getSystemService(PRINT_SERVICE);
        if (pm == null) return;
        String job = title == null || title.isEmpty() ? getString(R.string.app_name) : title;
        pm.print(job, web.createPrintDocumentAdapter(job), new PrintAttributes.Builder().build());
    }

    void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ---------------------------------------------------------------- system bars

    /** Parses the rgb()/rgba() strings the page shim reports. */
    static Integer parseCssColor(String c) {
        if (c == null) return null;
        c = c.trim().toLowerCase();
        try {
            if (c.startsWith("#")) {
                String h = c.substring(1);
                if (h.length() == 3 || h.length() == 4) {
                    StringBuilder sb = new StringBuilder();
                    for (char ch : h.toCharArray()) sb.append(ch).append(ch);
                    h = sb.toString();
                }
                if (h.length() == 8) {
                    if (Integer.parseInt(h.substring(6), 16) < 128) return null;
                    h = h.substring(0, 6);
                }
                if (h.length() != 6) return null;
                return 0xFF000000 | Integer.parseInt(h, 16);
            }
            if (c.startsWith("rgb")) {
                String inner = c.substring(c.indexOf('(') + 1, c.lastIndexOf(')'));
                String[] p = inner.trim().split("[\\s,/]+");
                if (p.length < 3) return null;
                int r = channel(p[0]), g = channel(p[1]), b = channel(p[2]);
                if (p.length > 3) {
                    float a = p[3].endsWith("%") ? Float.parseFloat(p[3].replace("%", "")) / 100f
                            : Float.parseFloat(p[3]);
                    if (a < 0.5f) return null;
                }
                return Color.rgb(r, g, b);
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static int channel(String s) {
        float v = s.endsWith("%") ? Float.parseFloat(s.replace("%", "")) * 2.55f : Float.parseFloat(s);
        return Math.max(0, Math.min(255, Math.round(v)));
    }

    private static boolean isLight(int color) {
        double lum = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color);
        return lum > 160;
    }

    private void applyBars(int status, int nav, boolean save) {
        Window w = getWindow();
        w.setStatusBarColor(status);
        w.setNavigationBarColor(nav);
        w.setBackgroundDrawable(new ColorDrawable(status));
        View decor = w.getDecorView();
        int flags = decor.getSystemUiVisibility();
        flags = isLight(status) ? flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                : flags & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= 26) {
            flags = isLight(nav) ? flags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                    : flags & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        decor.setSystemUiVisibility(flags);
        if (save) prefs.edit().putInt("statusBar", status).putInt("navBar", nav).apply();
    }

    // ---------------------------------------------------------------- JS bridge

    /** Called by assets/android-shim.js. Runs on a WebView thread, so UI work hops to the main thread. */
    private class Bridge {
        @JavascriptInterface
        public void openExternal(String url) {
            runOnUiThread(() -> MainActivity.this.openExternal(url));
        }

        @JavascriptInterface
        public void shareText(String title, String text) {
            runOnUiThread(() -> MainActivity.this.shareText(title, text));
        }

        @JavascriptInterface
        public void shareFiles(String json, String title, String text) {
            runOnUiThread(() -> MainActivity.this.shareFiles(json, title, text));
        }

        @JavascriptInterface
        public void copyText(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("text", text));
            });
        }

        @JavascriptInterface
        public void saveFile(String name, String mime, String base64) {
            byte[] bytes;
            try {
                bytes = Base64.decode(base64 == null ? "" : base64, Base64.DEFAULT);
            } catch (IllegalArgumentException e) {
                runOnUiThread(() -> toast("Couldn't read the file"));
                return;
            }
            runOnUiThread(() -> MainActivity.this.saveFile(name, mime, bytes));
        }

        @JavascriptInterface
        public void keepScreenOn(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface
        public void print(String title) {
            runOnUiThread(() -> MainActivity.this.print(title));
        }

        @JavascriptInterface
        public void setBarColors(String statusCss, String navCss) {
            Integer s = parseCssColor(statusCss);
            Integer n = parseCssColor(navCss);
            if (s == null && n == null) return;
            runOnUiThread(() -> {
                int status = s != null ? s : prefs.getInt("statusBar", 0xFFFFFFFF);
                int nav = n != null ? n : status;
                applyBars(status, nav, true);
            });
        }

        @JavascriptInterface
        public void toast(String msg) {
            runOnUiThread(() -> MainActivity.this.toast(msg));
        }
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onBackPressed() {
        if (web == null) {
            super.onBackPressed();
            return;
        }
        // Let the page handle Back first (e.g. close the Share view), see android-shim.js.
        web.evaluateJavascript(
                "(function(){try{return !!(window.__androidBack&&window.__androidBack());}catch(e){return false;}})()",
                handled -> {
                    if ("true".equals(handled)) return;
                    if (web != null && web.canGoBack()) {
                        web.goBack();
                    } else {
                        // Keep the page alive in the background rather than closing it mid-session.
                        moveTaskToBack(true);
                    }
                });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
    }

    @Override
    protected void onPause() {
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            root.removeView(web);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
