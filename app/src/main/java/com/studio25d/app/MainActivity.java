package com.studio25d.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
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

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Hosts the 2.5D Studio web app from app assets.
 *
 * Assets are served over https://appassets.androidplatform.net/ rather than
 * file:// so the page runs in a secure context — WebAssembly, ES modules and
 * IndexedDB all behave the way they do in a real browser.
 */
public class MainActivity extends AppCompatActivity {

    private FrameLayout container;
    private WebView web;
    private WebViewAssetLoader assetLoader;
    private ValueCallback<Uri[]> filePathCallback;
    private Uri pendingCameraUri;

    private ActivityResultLauncher<Intent> fileChooserLauncher;
    private ActivityResultLauncher<String> cameraPermissionLauncher;

    /** Extension -> MIME. The default asset loader guesses these poorly, and a
     *  wrong type silently breaks module imports and WebAssembly streaming. */
    private static final Map<String, String> MIME = new HashMap<>();
    static {
        MIME.put("html", "text/html");
        MIME.put("js",   "text/javascript");
        MIME.put("mjs",  "text/javascript");
        MIME.put("json", "application/json");
        MIME.put("wasm", "application/wasm");
        MIME.put("onnx", "application/octet-stream");
        MIME.put("png",  "image/png");
        MIME.put("jpg",  "image/jpeg");
        MIME.put("jpeg", "image/jpeg");
        MIME.put("svg",  "image/svg+xml");
        MIME.put("css",  "text/css");
        MIME.put("woff2","font/woff2");
        MIME.put("woff", "font/woff");
        MIME.put("txt",  "text/plain");
    }

    private static String mimeFor(String path) {
        int dot = path.lastIndexOf('.');
        if (dot < 0) return "application/octet-stream";
        String ext = path.substring(dot + 1).toLowerCase();
        String m = MIME.get(ext);
        return m != null ? m : "application/octet-stream";
    }

    /** Serves files from assets/www with the correct Content-Type. */
    private class WwwHandler implements WebViewAssetLoader.PathHandler {
        @Override
        public WebResourceResponse handle(String path) {
            try {
                if (path.isEmpty() || path.endsWith("/")) path = path + "index.html";
                InputStream in = getAssets().open("www/" + path);
                String mime = mimeFor(path);
                WebResourceResponse res = new WebResourceResponse(mime, null, in);
                Map<String, String> headers = new HashMap<>();
                // Same-origin isolation would allow multithreaded wasm; harmless here.
                headers.put("Cache-Control", "no-cache");
                res.setResponseHeaders(headers);
                return res;
            } catch (IOException e) {
                return null;   // 404 -> let the WebView handle it
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTheme(R.style.AppTheme);

        registerLaunchers();

        assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/", new WwwHandler())
                .build();

        container = new FrameLayout(this);
        setContentView(container);
        createWebView();
    }

    /**
     * Builds (or rebuilds) the WebView. Kept separate from onCreate because the
     * renderer process can be killed by the system while we are in the
     * background, and the only sane recovery is to construct a fresh one.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private void createWebView() {
        if (web != null) {
            container.removeView(web);
            web.destroy();
            web = null;
        }

        web = new WebView(this);
        container.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // IndexedDB / localStorage
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);           // not needed: we serve from assets
        s.setAllowContentAccess(true);   // needed to read content:// files from the picker
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);

        web.setBackgroundColor(0xFF0D1018);
        WebView.setWebContentsDebuggingEnabled(true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                injectBridges();
            }

            /**
             * THE IMPORTANT ONE. Android kills the WebView renderer process on
             * its own when memory is tight — typically while a heavy app like
             * Google Photos is in the foreground. If this is not handled and
             * true returned, the framework kills the ENTIRE APP. That is what
             * made the app vanish while the picker was open, so the photo
             * selection had nowhere to come back to.
             */
            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                boolean crashed = detail != null && detail.didCrash();
                android.util.Log.w("25D", "WebView renderer gone (didCrash=" + crashed + ") — rebuilding");
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                }
                runOnUiThread(() -> {
                    createWebView();
                    toast("Reloaded after running low on memory");
                });
                return true;   // returning true keeps the app alive
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb,
                                             FileChooserParams params) {
                // A previous callback that was never answered leaves the WebView
                // believing a file dialog is still open, after which it ignores
                // every later result — the Done button then appears dead. Always
                // close out the old one before taking a new.
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                }
                filePathCallback = cb;
                boolean ok = openChooser(params);
                if (!ok && filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);   // never leave it hanging
                    filePathCallback = null;
                }
                return ok;
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }

            /*
             * A WebView provides NO implementation of alert/confirm/prompt.
             * Left unhandled, confirm() silently returns false and prompt()
             * returns null — which made "Batch convert" cancel itself the
             * instant it ran its storage check, and broke rename and delete
             * the same way. These three overrides give the page real dialogs.
             */
            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("OK", (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("OK", (d, w) -> result.confirm())
                        .setNegativeButton("Cancel", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message,
                                      String defaultValue, JsPromptResult result) {
                final EditText input = new EditText(MainActivity.this);
                input.setSingleLine(true);
                if (defaultValue != null) {
                    input.setText(defaultValue);
                    input.setSelection(defaultValue.length());
                }
                int pad = (int) (16 * getResources().getDisplayMetrics().density);
                FrameLayout box = new FrameLayout(MainActivity.this);
                box.setPadding(pad, pad / 2, pad, 0);
                box.addView(input);
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setView(box)
                        .setPositiveButton("OK", (d, w) -> result.confirm(input.getText().toString()))
                        .setNegativeButton("Cancel", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                android.util.Log.d("25D", cm.message() + " @" + cm.lineNumber());
                return true;
            }
        });

        web.addJavascriptInterface(new DownloadBridge(), "AndroidDL");
        web.loadUrl("https://appassets.androidplatform.net/index.html");
    }

    private void registerLaunchers() {
        fileChooserLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                (ActivityResult result) -> {
                    if (filePathCallback == null) {
                        // The activity was destroyed while the picker was open
                        // (Android reclaiming memory), so the WebView callback
                        // is gone and the selection cannot be delivered.
                        if (result.getResultCode() == Activity.RESULT_OK) {
                            toast("Selection was lost — please try again");
                        }
                        return;
                    }
                    // Pull the URIs out by hand. FileChooserParams.parseResult()
                    // was returning null here even though the picker reported
                    // success (RESULT_OK / -1), so read every shape a picker can
                    // use: ClipData for multi-select, getData() for one file, and
                    // EXTRA_STREAM as a last resort.
                    Uri[] uris = null;
                    String diag;
                    if (result.getResultCode() != Activity.RESULT_OK) {
                        diag = "cancelled (" + result.getResultCode() + ")";
                    } else {
                        Intent data = result.getData();
                        List<Uri> found = new ArrayList<>();
                        if (data != null) {
                            ClipData clip = data.getClipData();
                            if (clip != null) {
                                for (int i = 0; i < clip.getItemCount(); i++) {
                                    Uri u = clip.getItemAt(i).getUri();
                                    if (u != null) found.add(u);
                                }
                            }
                            if (found.isEmpty() && data.getData() != null) {
                                found.add(data.getData());
                            }
                            if (found.isEmpty()) {
                                try {
                                    Object extra = data.getParcelableExtra(Intent.EXTRA_STREAM);
                                    if (extra instanceof Uri) found.add((Uri) extra);
                                } catch (Exception ignored) {}
                            }
                        }
                        // camera capture reports success with no data at all
                        if (found.isEmpty() && pendingCameraUri != null) {
                            found.add(pendingCameraUri);
                        }
                        if (!found.isEmpty()) uris = found.toArray(new Uri[0]);
                        diag = "ok, " + found.size() + " uri(s)";
                    }
                    android.util.Log.d("25D", "chooser result: " + diag);
                    if (uris == null) toast("No files came back (" + diag + ")");
                    filePathCallback.onReceiveValue(uris);
                    filePathCallback = null;
                    pendingCameraUri = null;
                });

        cameraPermissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> { /* chooser already shown; nothing to do */ });
    }

    /** Builds a picker suited to what the page asked for. */
    private boolean openChooser(WebChromeClient.FileChooserParams params) {
        String[] accept = params.getAcceptTypes();
        StringBuilder sb = new StringBuilder();
        if (accept != null) for (String a : accept) if (a != null) sb.append(a).append(',');
        String joined = sb.toString().toLowerCase();

        // "image/*" only -> the user wants photos, so use ACTION_GET_CONTENT,
        // which surfaces Gallery/Photos apps. ACTION_OPEN_DOCUMENT would open
        // the Files/Documents browser instead, which is the wrong place to
        // look for pictures.
        boolean imagesOnly = joined.contains("image/")
                && !joined.contains("json") && !joined.contains("zip");

        boolean multiple = params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE;

        Intent content;
        if (imagesOnly) {
            content = new Intent(Intent.ACTION_GET_CONTENT);
            content.addCategory(Intent.CATEGORY_OPENABLE);
            content.setType("image/*");
        } else {
            // diorama .json / .zip -> the document browser is the right tool
            content = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            content.addCategory(Intent.CATEGORY_OPENABLE);
            content.setType("*/*");
        }
        if (multiple) content.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);

        Intent launch;
        if (params.isCaptureEnabled() && imagesOnly) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA);
            }
            Intent cam = buildCameraIntent();
            launch = Intent.createChooser(content, "Take or choose a photo");
            if (cam != null) launch.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{cam});
        } else {
            // No createChooser wrapper here: it can drop EXTRA_ALLOW_MULTIPLE,
            // which is exactly what breaks selecting several photos for a batch.
            launch = content;
        }

        try {
            // Google Photos is memory-hungry; giving some back first makes it
            // less likely Android kills us while it is in the foreground.
            try { web.clearCache(false); } catch (Exception ignored) {}
            fileChooserLauncher.launch(launch);
            return true;
        } catch (Exception e) {
            if (filePathCallback != null) { filePathCallback.onReceiveValue(null); filePathCallback = null; }
            return false;
        }
    }

    private Intent buildCameraIntent() {
        try {
            File dir = new File(getCacheDir(), "captures");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File f = new File(dir, "cap_" + System.currentTimeMillis() + ".jpg");
            pendingCameraUri = FileProvider.getUriForFile(
                    this, getPackageName() + ".fileprovider", f);
            Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            cam.putExtra(MediaStore.EXTRA_OUTPUT, pendingCameraUri);
            cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if (cam.resolveActivity(getPackageManager()) == null) return null;
            return cam;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The web app saves files by clicking an <a download> pointing at a blob:
     * or data: URL. A WebView will not download those on its own, so this
     * intercepts the click, hands the bytes to Java, and writes them to the
     * public Downloads folder. Also polyfills the Wake Lock API, which some
     * WebView builds do not expose — without it long batches stall when the
     * screen sleeps.
     */
    private void injectBridges() {
        String js =
        "(function(){\n" +
        "  if(window.__androidBridge) return; window.__androidBridge=1;\n" +
        "  document.addEventListener('click', function(e){\n" +
        "    var a = e.target && e.target.closest ? e.target.closest('a[download]') : null;\n" +
        "    if(!a) return;\n" +
        "    var href = a.getAttribute('href') || '';\n" +
        "    if(href.indexOf('blob:') !== 0 && href.indexOf('data:') !== 0) return;\n" +
        "    e.preventDefault(); e.stopPropagation();\n" +
        "    var name = a.getAttribute('download') || 'file';\n" +
        "    fetch(href).then(function(r){ return r.blob(); }).then(function(b){\n" +
        "      var fr = new FileReader();\n" +
        "      fr.onload = function(){\n" +
        "        var s = fr.result, i = s.indexOf(',');\n" +
        "        var mime = s.substring(5, s.indexOf(';')) || 'application/octet-stream';\n" +
        "        AndroidDL.save(name, s.substring(i+1), mime);\n" +
        "      };\n" +
        "      fr.readAsDataURL(b);\n" +
        "    }).catch(function(err){ console.log('download failed ' + err); });\n" +
        "  }, true);\n" +
        "  if(window.AndroidDL && AndroidDL.share){\n" +
        "    navigator.canShare = function(d){ return !!(d && d.files && d.files.length); };\n" +
        "    navigator.share = function(d){\n" +
        "      if(!d || !d.files || !d.files.length) return Promise.reject(new Error('no files'));\n" +
        "      var f = d.files[0];\n" +
        "      return new Promise(function(res, rej){\n" +
        "        var fr = new FileReader();\n" +
        "        fr.onload = function(){\n" +
        "          var s = fr.result, i = s.indexOf(',');\n" +
        "          AndroidDL.share(f.name || 'share', s.substring(i+1), f.type || 'application/octet-stream');\n" +
        "          res();\n" +
        "        };\n" +
        "        fr.onerror = function(){ rej(new Error('read failed')); };\n" +
        "        fr.readAsDataURL(f);\n" +
        "      });\n" +
        "    };\n" +
        "  }\n" +
        "  if(!navigator.wakeLock && window.AndroidDL){\n" +
        "    navigator.wakeLock = { request: function(){\n" +
        "      AndroidDL.keepAwake(true);\n" +
        "      return Promise.resolve({ release: function(){ AndroidDL.keepAwake(false); return Promise.resolve(); },\n" +
        "                               addEventListener: function(){} });\n" +
        "    }};\n" +
        "  }\n" +
        "})();";
        web.evaluateJavascript(js, null);
    }

    /** Exposed to JS as AndroidDL. */
    public class DownloadBridge {
        @JavascriptInterface
        public void save(final String filename, final String base64, final String mime) {
            new Thread(() -> {
                try {
                    byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, safeName(filename));
                    cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        cv.put(MediaStore.Downloads.IS_PENDING, 1);
                    }
                    Uri uri = getContentResolver().insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) throw new IOException("no download uri");
                    OutputStream out = getContentResolver().openOutputStream(uri);
                    if (out == null) throw new IOException("no stream");
                    out.write(bytes);
                    out.close();
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        cv.clear();
                        cv.put(MediaStore.Downloads.IS_PENDING, 0);
                        getContentResolver().update(uri, cv, null, null);
                    }
                    toast("Saved to Downloads: " + safeName(filename));
                } catch (Exception e) {
                    toast("Couldn't save file");
                    android.util.Log.e("25D", "save failed", e);
                }
            }).start();
        }

        /** Writes the bytes to a cache file and opens the system share sheet. */
        @JavascriptInterface
        public void share(final String filename, final String base64, final String mime) {
            new Thread(() -> {
                try {
                    byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                    File dir = new File(getCacheDir(), "share");
                    if (!dir.exists() && !dir.mkdirs()) throw new IOException("no share dir");
                    // one file at a time keeps the cache tidy
                    File[] old = dir.listFiles();
                    if (old != null) for (File f : old) f.delete();
                    File out = new File(dir, safeName(filename));
                    java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
                    fos.write(bytes);
                    fos.close();
                    Uri uri = FileProvider.getUriForFile(
                            MainActivity.this, getPackageName() + ".fileprovider", out);
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType(mime == null || mime.isEmpty() ? "*/*" : mime);
                    send.putExtra(Intent.EXTRA_STREAM, uri);
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    Intent chooser = Intent.createChooser(send, "Share");
                    chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    runOnUiThread(() -> startActivity(chooser));
                } catch (Exception e) {
                    toast("Couldn't share that file");
                    android.util.Log.e("25D", "share failed", e);
                }
            }).start();
        }

        @JavascriptInterface
        public void keepAwake(final boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }
    }

    private static String safeName(String n) {
        String s = n.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return s.isEmpty() ? "download" : s;
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);   // don't leave the page hanging
            filePathCallback = null;
        }
        if (web != null) {
            web.removeJavascriptInterface("AndroidDL");
            if (container != null) container.removeView(web);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
