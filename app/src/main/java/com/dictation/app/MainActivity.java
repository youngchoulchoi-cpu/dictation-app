package com.dictation.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_MIC = 7;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView web;
    private SpeechRecognizer rec;
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean wantListening = false;
    private MeetingEngine meet;
    private boolean pendingMeet = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.parseColor("#F6F5F1"));
        getWindow().setNavigationBarColor(Color.WHITE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
        if (SpeechRecognizer.isRecognitionAvailable(this)) ensureRecognizer(false);
        meet = new MeetingEngine(this, (t, x) -> { js("__meet", t, x); if (!"level".equals(t) && !"time".equals(t) && !"progress".equals(t)) ui.post(() -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)); return kotlin.Unit.INSTANCE; });

        tts = new TextToSpeech(this, st -> {
            if (st == TextToSpeech.SUCCESS) {
                tts.setLanguage(Locale.KOREAN);
                ttsReady = true;
            }
        });
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { js("__tts", "start"); }
            @Override public void onDone(String id) { js("__tts", "done"); }
            @Override public void onError(String id) { js("__tts", "error"); }
            @Override public void onStop(String id, boolean interrupted) { js("__tts", "viewer_stopped"); }
        });
    }

    private void js(String fn, String type) { js(fn, type, null); }

    private void js(String fn, String type, String text) {
        String arg = text == null ? "" : "," + JSONObject.quote(text);
        String code = "window." + fn + "&&window." + fn + "(" + JSONObject.quote(type) + arg + ")";
        ui.post(() -> web.evaluateJavascript(code, null));
    }

    private boolean segmented = Build.VERSION.SDK_INT >= 33;
    private String pendingPartial = "";
    private int failCount = 0;
    private long sessionStart = 0;

    private void ensureRecognizer(boolean fresh) {
        if (fresh && rec != null) { rec.destroy(); rec = null; }
        if (rec == null) {
            rec = SpeechRecognizer.createSpeechRecognizer(this);
            rec.setRecognitionListener(listener);
        }
    }

    private void startRec() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { js("__dict", "denied"); return; }
        wantListening = true;
        failCount = 0;
        pendingPartial = "";
        ensureRecognizer(false);
        js("__dict", "state", "listening");
        listenOnce();
    }

    private void listenOnce() {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR");
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR");
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        // 문장 사이 짧은 쉼에서 끊기지 않도록 여유를 둔다
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L);
        if (Build.VERSION.SDK_INT >= 33) {
            i.putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY);
            if (segmented) {
                // 한 번 켜면 재시작 없이 계속 듣는 세션 (재시작 틈에 말이 빠지는 문제 방지)
                i.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS);
                i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 10 * 60 * 1000L);
            }
        }
        sessionStart = System.currentTimeMillis();
        try {
            rec.startListening(i);
        } catch (Exception e) {
            ensureRecognizer(true);
            rec.startListening(i);
        }
    }

    private void stopRec() {
        wantListening = false;
        if (rec != null) rec.stopListening();
        flushPartial();
        js("__dict", "state", "idle");
    }

    private void flushPartial() {
        if (!pendingPartial.isEmpty()) {
            js("__dict", "final", pendingPartial);
            pendingPartial = "";
        }
    }

    private void deliver(Bundle r) {
        ArrayList<String> l = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        String t = (l != null && !l.isEmpty()) ? l.get(0).trim() : "";
        if (t.isEmpty()) t = pendingPartial;   // 결과가 비면 마지막 중간 결과라도 살린다
        pendingPartial = "";
        if (!t.isEmpty()) { js("__dict", "final", t); failCount = 0; }
    }

    private final RecognitionListener listener = new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle p) {}
        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float v) {}
        @Override public void onBufferReceived(byte[] b) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onEvent(int t, Bundle p) {}

        @Override public void onPartialResults(Bundle r) {
            ArrayList<String> l = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (l != null && !l.isEmpty() && !l.get(0).trim().isEmpty()) {
                pendingPartial = l.get(0).trim();
                js("__dict", "partial", pendingPartial);
            }
        }

        @Override public void onSegmentResults(Bundle r) { deliver(r); }

        @Override public void onEndOfSegmentedSession() {
            flushPartial();
            if (wantListening) listenOnce(); else js("__dict", "state", "idle");
        }

        @Override public void onResults(Bundle r) {
            deliver(r);
            if (wantListening) listenOnce(); else js("__dict", "state", "idle");
        }

        @Override public void onError(int e) {
            flushPartial();
            if (e == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                wantListening = false;
                js("__dict", "denied");
                return;
            }
            if (!wantListening) { js("__dict", "state", "idle"); return; }
            // 분할 세션을 지원하지 않는 기기면 곧바로 오류가 난다 → 일반 방식으로 전환
            if (segmented && System.currentTimeMillis() - sessionStart < 1500
                    && e != SpeechRecognizer.ERROR_NO_MATCH && e != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                segmented = false;
                ensureRecognizer(true);
                listenOnce();
                return;
            }
            if (e == SpeechRecognizer.ERROR_NO_MATCH || e == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                listenOnce();
                return;
            }
            // 네트워크·서버·바쁨 오류는 인식기를 새로 만들어 다시 시도
            if (++failCount > 5) {
                wantListening = false;
                js("__dict", "error", "retry");
                js("__dict", "state", "idle");
                return;
            }
            long wait = Math.min(2000, 200L * failCount);
            ui.postDelayed(() -> {
                if (!wantListening) return;
                ensureRecognizer(true);
                listenOnce();
            }, wait);
        }
    };

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] g) {
        if (code != REQ_MIC) return;
        boolean ok = g.length > 0 && g[0] == PackageManager.PERMISSION_GRANTED;
        if (pendingMeet) { pendingMeet = false; if (ok) startMeet(); else js("__meet", "error", "마이크 권한이 필요해요"); return; }
        if (ok) startRec(); else js("__dict", "denied");
    }

    private void startMeet() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingMeet = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        if (wantListening) stopRec();
        if (meet.start()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            js("__meet", "started");
        } else js("__meet", "error", "녹음을 시작하지 못했어요");
    }

    private class Bridge {
        @JavascriptInterface public void meetStart() { ui.post(MainActivity.this::startMeet); }
        @JavascriptInterface public void meetStop(int speakers) { meet.stop(speakers); }
        @JavascriptInterface public void meetCancel() { meet.cancel(); ui.post(() -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)); }
        @JavascriptInterface public boolean meetAvailable() { return true; }
        @JavascriptInterface public void startListening() { ui.post(MainActivity.this::startRec); }
        @JavascriptInterface public void stopListening() { ui.post(MainActivity.this::stopRec); }

        @JavascriptInterface public void speak(String text, float rate) {
            if (!ttsReady) { js("__tts", "error"); return; }
            tts.setSpeechRate(rate);
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u" + System.nanoTime());
        }

        @JavascriptInterface public void stopSpeaking() { tts.stop(); js("__tts", "viewer_stopped"); }

        @JavascriptInterface public void copy(String text) {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("받아쓰기", text));
        }

        @JavascriptInterface public void share(String text) {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, text);
            ui.post(() -> startActivity(Intent.createChooser(i, "공유하기")));
        }

        @JavascriptInterface public void haptic() {
            ui.post(() -> web.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY));
        }
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (wantListening) stopRec();
        if (tts != null) tts.stop();
    }

    @Override
    protected void onDestroy() {
        if (rec != null) rec.destroy();
        if (tts != null) tts.shutdown();
        if (meet != null) meet.release();
        super.onDestroy();
    }
}
