package io.github.checklink.guard;

import android.Manifest;
import android.app.Activity;
import android.app.role.RoleManager;
import android.os.Build;
import android.provider.Settings;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.util.Patterns;
import android.widget.FrameLayout;
import android.widget.Toast;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.io.FileInputStream;
import java.util.regex.Matcher;
import android.net.Uri;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.webkit.*;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_MIC = 1, REQ_FILE = 2, REQ_ROLE = 3;
    // الملف اللي في assets بيتعرض من العنوان الداخلي ده
    private static final String HOST = "appassets.androidplatform.net";
    private static final String HOME = "https://" + HOST + "/index.html";
    // الصفحة الحقيقية على الموقع: التطبيق بيحمّلها من هنا كل مرة، ولو النت مقطوع بيستخدم آخر نسخة محفوظة أو النسخة اللي جوه التطبيق
    private static final String REMOTE = "https://zeroxslam.github.io/check-link-Ai/index.html";
    private static final String DOWNLOAD_PAGE = "https://zeroxslam.github.io/check-link-Ai/download.html";

    private WebView web;
    private TextToSpeech tts;
    private boolean ttsReady;
    private SpeechRecognizer stt;
    private String pendingLang;
    private ValueCallback<Uri[]> fileCallback;
    private String pendingAudioJs;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF030713);
        root.addView(web);
        // عشان المحتوى ما يدخلش تحت شريط الحالة أو الكيبورد
        root.setOnApplyWindowInsetsListener((v, in) -> {
            v.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(),
                    in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            return in;
        });
        setContentView(root);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "CheckLinkNative");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (!HOST.equals(u.getHost())) return null;
                if (!"/index.html".equals(u.getPath()))
                    return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null);
                return pageResponse();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (HOST.equals(u.getHost())) {
                    // لينك صفحة التحميل جوه الصفحة نسبي، فنفتحه من الموقع الحقيقي في المتصفح
                    if ("/download.html".equals(u.getPath())) { openInBrowser(Uri.parse(DOWNLOAD_PAGE)); return true; }
                    return false;
                }
                if ("about:blank".equals(u.toString())) { finish(); return true; } // زرار "ارجع للأمان"
                // أي رابط خارجي يتفتح في متصفح تاني، وما يتحملش جوه التطبيق
                openInBrowser(u);
                if (isGate(v.getUrl())) finish();
                return true;
            }

            @Override
            public void onPageStarted(WebView v, String url, Bitmap icon) {
                if ("about:blank".equals(url)) finish();
            }
        });

        // ده اللي بيخلي زرار رفع الملفات وصورة الـ QR يفتحوا
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                try {
                    startActivityForResult(p.createIntent(), REQ_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        tts = new TextToSpeech(this, status -> {
            ttsReady = status == TextToSpeech.SUCCESS;
            if (!ttsReady) return;
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) {}
                @Override public void onDone(String id) { if (id.equals("last")) js("__nTtsDone()"); }
                @Override public void onError(String id) { js("__nTtsDone()"); }
            });
        });

        handle(getIntent());
        if (b == null && Intent.ACTION_MAIN.equals(getIntent().getAction())) askDefaultBrowser();
    }

    // الصفحة: من الموقع أولًا، وبعدين آخر نسخة محفوظة، وبعدين النسخة اللي جوه التطبيق
    private WebResourceResponse pageResponse() {
        byte[] data = fetchRemote();
        if (data != null) saveCache(data);
        else data = readCache();
        if (data == null) {
            try {
                return new WebResourceResponse("text/html", "utf-8", getAssets().open("index.html"));
            } catch (IOException e) {
                return null;
            }
        }
        return new WebResourceResponse("text/html", "utf-8", new ByteArrayInputStream(data));
    }

    private byte[] fetchRemote() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(REMOTE + "?t=" + System.currentTimeMillis()).openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            c.setRequestProperty("Cache-Control", "no-cache");
            if (c.getResponseCode() != 200) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            byte[] d = out.toByteArray();
            // نتأكد إنها صفحة CheckLink كاملة مش صفحة خطأ، وإلا ما نحفظهاش
            if (d.length < 100000) return null;
            String text = new String(d, StandardCharsets.UTF_8);
            if (!text.contains("<html") || !text.contains("CheckLinkNative")) return null;
            return d;
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void saveCache(byte[] d) {
        try {
            File tmp = new File(getFilesDir(), "page-cache.tmp");
            FileOutputStream o = new FileOutputStream(tmp);
            o.write(d);
            o.close();
            File dst = new File(getFilesDir(), "page-cache.html");
            if (!tmp.renameTo(dst)) tmp.delete();
        } catch (Exception ignored) {}
    }

    private byte[] readCache() {
        try {
            File f = new File(getFilesDir(), "page-cache.html");
            if (!f.exists()) return null;
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    // أول مرة بس: نطلب من المستخدم يخلي التطبيق هو المتصفح الافتراضي عشان كل لينك يتفحص
    private void askDefaultBrowser() {
        if (getPreferences(MODE_PRIVATE).getBoolean("asked", false)) return;
        getPreferences(MODE_PRIVATE).edit().putBoolean("asked", true).apply();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                RoleManager rm = getSystemService(RoleManager.class);
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_BROWSER) && !rm.isRoleHeld(RoleManager.ROLE_BROWSER))
                    startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_BROWSER), REQ_ROLE);
            } else {
                Toast.makeText(this, "اختار CheckLink AI كتطبيق المتصفح", Toast.LENGTH_LONG).show();
                startActivity(new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS));
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handle(intent);
    }

    // لو جاي رابط (ضغطة أو مشاركة) نفحصه، غير كده نفتح الصفحة الرئيسية
    private void handle(Intent i) {
        // مشاركة رسالة صوتية من واتساب أو أي تطبيق تاني: نشيل الملف ونبعته للكارد
        if (Intent.ACTION_SEND.equals(i.getAction()) && i.getType() != null && i.getType().startsWith("audio/")) {
            Uri au = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (au != null && feedAudio(au)) return;
            Toast.makeText(this, "مش قادر أقرأ الملف الصوتي ده", Toast.LENGTH_LONG).show();
            return;
        }
        String link = null;
        if (Intent.ACTION_VIEW.equals(i.getAction())) {
            link = i.getDataString();
        } else if (Intent.ACTION_SEND.equals(i.getAction())) {
            String text = i.getStringExtra(Intent.EXTRA_TEXT);
            if (text != null) {
                Matcher m = Patterns.WEB_URL.matcher(text);
                if (m.find()) {
                    link = m.group();
                    if (!link.regionMatches(true, 0, "http", 0, 4)) link = "https://" + link;
                }
            }
            if (link == null) Toast.makeText(this, "مفيش رابط في النص ده", Toast.LENGTH_LONG).show();
        }
        if (link == null) web.loadUrl(HOME);
        else web.loadUrl(HOME + "?ext=1&url=" + Uri.encode(link));
    }

    private boolean isGate(String url) {
        return url != null && "1".equals(Uri.parse(url).getQueryParameter("ext"));
    }

    // لازم نحدد متصفح تاني بالاسم، وإلا لو التطبيق هو الافتراضي هيفتح نفسه
    private void openInBrowser(Uri u) {
        Intent view = new Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE);
        String scheme = u.getScheme();
        if ("http".equals(scheme) || "https".equals(scheme)) {
            Intent probe = new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
                    .addCategory(Intent.CATEGORY_BROWSABLE);
            String chosen = null;
            for (ResolveInfo r : getPackageManager().queryIntentActivities(probe, PackageManager.MATCH_ALL)) {
                String p = r.activityInfo.packageName;
                if (p.equals(getPackageName())) continue;
                if (chosen == null || p.equals("com.android.chrome")) chosen = p;
            }
            if (chosen == null) {
                Toast.makeText(this, "مفيش متصفح تاني على الموبايل", Toast.LENGTH_LONG).show();
                return;
            }
            view.setPackage(chosen);
        }
        try {
            startActivity(view);
        } catch (Exception e) {
            if ("mailto".equals(scheme))
                Toast.makeText(this, "مفيش تطبيق إيميل على الموبايل. ابعت على teamchecklinkai@gmail.com", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onBackPressed() {
        if (!isGate(web.getUrl()) && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE && fileCallback != null) {
            fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            fileCallback = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        if (req != REQ_MIC || pendingLang == null) return;
        String lang = pendingLang;
        pendingLang = null;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startListening(lang);
        else sttError("den");
    }


    // بيقرا الصوت اللي جاي من الشير، يحوّله base64، ويبعته للصفحة لما تكون جاهزة
    private boolean feedAudio(Uri u) {
        try {
            InputStream in = getContentResolver().openInputStream(u);
            if (in == null) return false;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 8 * 1024 * 1024) { in.close(); return false; }
                bo.write(buf, 0, n);
            }
            in.close();
            String b64 = android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP);
            String type = getContentResolver().getType(u);
            if (type == null || !type.startsWith("audio/")) type = "audio/ogg";
            pendingAudioJs = "__vnFromNative(" + JSONObject.quote(b64) + "," + JSONObject.quote(type) + "," + JSONObject.quote("shared-voice") + ")";
            web.loadUrl(HOME);
            web.postDelayed(this::flushAudio, 1200);
            web.postDelayed(this::flushAudio, 3500);
            web.postDelayed(this::flushAudio, 7000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void flushAudio() {
        final String call = pendingAudioJs;
        if (call == null) return;
        runOnUiThread(() -> web.evaluateJavascript(
                "(window.__vnFromNative?(" + call + "):'wait')",
                v -> { if (v != null && v.contains("ok")) pendingAudioJs = null; }));
    }

    private void js(String call) {
        runOnUiThread(() -> web.evaluateJavascript("window." + call, null));
    }

    private void sttError(String code) {
        js("__nSttErr('" + code + "')");
        js("__nSttEnd()");
    }

    private void stopListening() {
        if (stt != null) { stt.destroy(); stt = null; }
    }

    private void startListening(String lang) {
        stopListening();
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { sttError("svc"); return; }
        stt = SpeechRecognizer.createSpeechRecognizer(this);
        stt.setRecognitionListener(new RecognitionListener() {
            private void result(Bundle b, boolean fin) {
                ArrayList<String> l = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (l != null && !l.isEmpty())
                    js("__nSttRes(" + JSONObject.quote(l.get(0)) + "," + fin + ")");
            }
            @Override public void onResults(Bundle b) { result(b, true); js("__nSttEnd()"); }
            @Override public void onPartialResults(Bundle b) { result(b, false); }
            @Override public void onError(int e) {
                if (e == SpeechRecognizer.ERROR_NO_MATCH || e == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) js("__nSttEnd()");
                else if (e == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) sttError("den");
                else if (e == SpeechRecognizer.ERROR_AUDIO) sttError("nom");
                else if (e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) sttError("busy");
                else sttError("svc");
            }
            @Override public void onReadyForSpeech(Bundle b) {}
            @Override public void onBeginningOfSpeech() {}
            @Override public void onRmsChanged(float v) {}
            @Override public void onBufferReceived(byte[] b) {}
            @Override public void onEndOfSpeech() {}
            @Override public void onEvent(int t, Bundle b) {}
        });
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        stt.startListening(i);
    }

    private class Bridge {
        @JavascriptInterface
        public void sttStart(String lang) {
            runOnUiThread(() -> {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    startListening(lang);
                } else {
                    pendingLang = lang;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                }
            });
        }

        @JavascriptInterface
        public void sttStop() {
            runOnUiThread(() -> { pendingLang = null; stopListening(); });
        }

        @JavascriptInterface
        public void ttsSpeak(String text, String lang) {
            runOnUiThread(() -> {
                if (!ttsReady || tts.setLanguage(Locale.forLanguageTag(lang)) < 0) { js("__nTtsDone()"); return; }
                int max = TextToSpeech.getMaxSpeechInputLength() - 1;
                tts.stop();
                for (int i = 0; i < text.length(); i += max) {
                    int end = Math.min(text.length(), i + max);
                    tts.speak(text.substring(i, end), i == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD,
                            null, end == text.length() ? "last" : "part");
                }
            });
        }

        @JavascriptInterface
        public void ttsStop() {
            runOnUiThread(() -> tts.stop());
        }
    }

    @Override
    protected void onDestroy() {
        stopListening();
        if (tts != null) tts.shutdown();
        super.onDestroy();
    }
}
