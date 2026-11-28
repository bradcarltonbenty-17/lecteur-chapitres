package com.lecteur.chapitres;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

public class MainActivity extends Activity {
    private static final int PICK_PDF = 1;
    private WebView web;
    private TextToSpeech tts;
    private volatile boolean ready = false;
    private ValueCallback<Uri[]> fileCallback;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/pdf");
                try {
                    startActivityForResult(Intent.createChooser(i, "Choisir un livre PDF"), PICK_PDF);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        tts = new TextToSpeech(this, status -> {
            if (status != TextToSpeech.SUCCESS) return;
            tts.setLanguage(Locale.FRANCE);
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { callJs("__ttsStart", id); }
                @Override public void onDone(String id) { callJs("__ttsDone", id); }
                @Override public void onError(String id) { callJs("__ttsDone", id); }
            });
            ready = true;
            web.post(() -> web.evaluateJavascript("window.__ttsReady&&window.__ttsReady()", null));
        });

        web.addJavascriptInterface(new Bridge(), "AndroidTTS");
        web.loadUrl("file:///android_asset/index.html");
    }

    /* id = "generation:index" */
    private void callJs(String fn, String id) {
        if (id == null) return;
        String[] p = id.split(":");
        if (p.length != 2) return;
        final String js = "window." + fn + "&&window." + fn + "(" + Integer.parseInt(p[0]) + "," + Integer.parseInt(p[1]) + ")";
        web.post(() -> web.evaluateJavascript(js, null));
    }

    private class Bridge {
        @JavascriptInterface
        public String voices() {
            JSONArray arr = new JSONArray();
            if (!ready) return arr.toString();
            try {
                for (Voice v : tts.getVoices()) {
                    if (v.getFeatures() != null && v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                    JSONObject o = new JSONObject();
                    o.put("name", v.getName());
                    o.put("lang", v.getLocale().toLanguageTag());
                    o.put("q", v.getQuality());
                    o.put("net", v.isNetworkConnectionRequired());
                    arr.put(o);
                }
            } catch (Exception ignored) { }
            return arr.toString();
        }

        @JavascriptInterface
        public void speakList(int gen, String json, int start, String voiceName, float rate) {
            if (!ready) return;
            try {
                JSONArray list = new JSONArray(json);
                tts.stop();
                if (voiceName != null && !voiceName.isEmpty()) {
                    for (Voice v : tts.getVoices()) {
                        if (v.getName().equals(voiceName)) { tts.setVoice(v); break; }
                    }
                }
                tts.setSpeechRate(rate);
                for (int i = Math.max(0, start); i < list.length(); i++) {
                    tts.speak(list.getString(i), TextToSpeech.QUEUE_ADD, null, gen + ":" + i);
                }
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void stop() {
            if (ready) tts.stop();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == PICK_PDF && fileCallback != null) {
            Uri u = (res == RESULT_OK && data != null) ? data.getData() : null;
            fileCallback.onReceiveValue(u != null ? new Uri[]{u} : null);
            fileCallback = null;
            return;
        }
        super.onActivityResult(req, res, data);
    }

    @Override
    public void onBackPressed() {
        moveTaskToBack(true); /* la lecture continue en arrière-plan */
    }

    @Override
    protected void onDestroy() {
        if (tts != null) tts.shutdown();
        web.destroy();
        super.onDestroy();
    }
}
