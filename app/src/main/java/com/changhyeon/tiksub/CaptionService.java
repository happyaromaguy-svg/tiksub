package com.changhyeon.tiksub;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class CaptionService extends Service {

    private static final String CH = "tiksub";
    private static final int SAMPLE_RATE = 16000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger seq = new AtomicInteger(0);
    private int latestShown = 0; // 메인 스레드에서만 사용

    private MediaProjection projection;
    private volatile boolean running = false;
    private volatile boolean destroyed = false;
    private Translator translator;
    private String lang = "en";

    private WindowManager wm;
    private LinearLayout overlay;
    private WindowManager.LayoutParams lp;
    private TextView koText;
    private TextView srcText;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "STOP".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (projection != null) {
            return START_NOT_STICKY; // 이미 켜져 있음
        }
        startForegroundNow();

        int code = intent.getIntExtra("code", 0);
        Intent data = intent.getParcelableExtra("data");
        String l = intent.getStringExtra("lang");
        if (l != null) lang = l;

        try {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            projection = mpm.getMediaProjection(code, data);
        } catch (Exception e) {
            projection = null;
        }
        if (projection == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                main.post(() -> stopSelf());
            }
        }, main);

        showOverlay();
        setStatus("준비 중…");
        new Thread(this::prepareAndRun, "tiksub-worker").start();
        return START_NOT_STICKY;
    }

    // ---------------- 알림 ----------------

    private void startForegroundNow() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH, "번역 자막", NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, CaptionService.class).setAction("STOP");
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("틱톡 번역 자막 켜짐")
                .setContentText("끄려면 '끄기'를 누르세요")
                .addAction(new Notification.Action.Builder((Icon) null, "끄기", stopPi).build())
                .setOngoing(true)
                .build();
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
    }

    // ---------------- 화면 위 자막 상자 ----------------

    private void showOverlay() {
        if (!Settings.canDrawOverlays(this)) return;
        wm = getSystemService(WindowManager.class);

        overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xB3000000);
        bg.setCornerRadius(dp(12));
        overlay.setBackground(bg);
        overlay.setPadding(dp(14), dp(10), dp(14), dp(10));

        koText = new TextView(this);
        koText.setTextColor(Color.WHITE);
        koText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        koText.setGravity(Gravity.CENTER);
        overlay.addView(koText);

        srcText = new TextView(this);
        srcText.setTextColor(0xFFBBBBBB);
        srcText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        srcText.setGravity(Gravity.CENTER);
        overlay.addView(srcText);

        lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 0;
        lp.y = getResources().getDisplayMetrics().heightPixels * 55 / 100;

        // 손가락으로 위아래 옮기기
        overlay.setOnTouchListener(new android.view.View.OnTouchListener() {
            float downRaw;
            int startY;

            @Override
            public boolean onTouch(android.view.View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        downRaw = e.getRawY();
                        startY = lp.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        lp.y = Math.max(0, startY + (int) (e.getRawY() - downRaw));
                        try { wm.updateViewLayout(overlay, lp); } catch (Exception ignored) { }
                        return true;
                    default:
                        return true;
                }
            }
        });

        try {
            wm.addView(overlay, lp);
        } catch (Exception e) {
            overlay = null;
        }
    }

    private void setStatus(String s) {
        main.post(() -> {
            if (koText != null) koText.setText(s);
        });
    }

    private void showSource(String s) {
        main.post(() -> {
            if (srcText != null) srcText.setText(s);
        });
    }

    // ---------------- 준비 + 인식 ----------------

    private void prepareAndRun() {
        Model model = null;
        Recognizer rec = null;
        AudioRecord record = null;
        try {
            File dir = ensureModel();
            if (destroyed) return;
            setStatus("음성 인식 준비 중…");
            model = new Model(dir.getAbsolutePath());

            setupTranslator();
            if (destroyed) return;

            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                setStatus("녹음 권한이 없어요. 앱에서 다시 켜 주세요.");
                return;
            }

            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();
            int min = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            record = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(min, SAMPLE_RATE * 2))
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();

            rec = new Recognizer(model, (float) SAMPLE_RATE);
            record.startRecording();
            running = true;
            setStatus("듣는 중… 영상을 틀어 보세요");

            byte[] buf = new byte[3200]; // 0.1초
            String lastPartial = "";
            long lastPartialTr = 0;

            while (running && !destroyed) {
                int n = record.read(buf, 0, buf.length);
                if (n <= 0) {
                    SystemClock.sleep(20);
                    continue;
                }
                if (rec.acceptWaveForm(buf, n)) {
                    String t = field(rec.getResult(), "text");
                    if (!t.isEmpty()) onFinal(t);
                    lastPartial = "";
                } else {
                    String p = field(rec.getPartialResult(), "partial");
                    if (p.equals(lastPartial)) continue;
                    lastPartial = p;
                    if (tooLong(p)) {
                        // 배경음악 때문에 문장이 안 끊길 때 강제로 끊기
                        String t = field(rec.getFinalResult(), "text");
                        if (!t.isEmpty()) onFinal(t);
                        lastPartial = "";
                    } else if (!p.isEmpty()) {
                        showSource(p);
                        long now = SystemClock.uptimeMillis();
                        if (now - lastPartialTr > 800) {
                            lastPartialTr = now;
                            translate(p);
                        }
                    }
                }
            }
        } catch (Exception e) {
            setStatus("오류: " + e.getMessage());
        } finally {
            running = false;
            try { if (record != null) { record.stop(); record.release(); } } catch (Exception ignored) { }
            try { if (rec != null) rec.close(); } catch (Exception ignored) { }
            try { if (model != null) model.close(); } catch (Exception ignored) { }
        }
    }

    private boolean tooLong(String p) {
        if (p.isEmpty()) return false;
        int words = p.split("\\s+").length;
        return words >= 14 || p.length() > 60;
    }

    private void onFinal(String t) {
        showSource(t);
        translate(t);
    }

    private void translate(String s) {
        final int my = seq.incrementAndGet();
        translator.translate(s).addOnSuccessListener(ko -> {
            if (my < latestShown || koText == null) return;
            latestShown = my;
            koText.setText(ko);
        });
    }

    private static String field(String json, String key) {
        try {
            return new JSONObject(json).optString(key, "").trim();
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------- 파일 내려받기 ----------------

    private File ensureModel() throws Exception {
        String name;
        switch (lang) {
            case "ja": name = "vosk-model-small-ja-0.22"; break;
            case "zh": name = "vosk-model-small-cn-0.22"; break;
            default: name = "vosk-model-small-en-us-0.15"; break;
        }
        File root = new File(getFilesDir(), "models");
        File dir = new File(root, name);
        File done = new File(root, name + ".ok");
        if (done.exists() && dir.exists()) return dir;

        root.mkdirs();
        setStatus("음성 인식 파일 받는 중… (처음 한 번만, 1~2분)");
        URL url = new URL("https://alphacephei.com/vosk/models/" + name + ".zip");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        String rootPath = root.getCanonicalPath();
        try (ZipInputStream z = new ZipInputStream(new BufferedInputStream(c.getInputStream()))) {
            ZipEntry e;
            byte[] buf = new byte[65536];
            while ((e = z.getNextEntry()) != null) {
                File out = new File(root, e.getName());
                if (!out.getCanonicalPath().startsWith(rootPath)) continue;
                if (e.isDirectory()) {
                    out.mkdirs();
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                try (FileOutputStream fo = new FileOutputStream(out)) {
                    int n;
                    while ((n = z.read(buf)) > 0) fo.write(buf, 0, n);
                }
            }
        } finally {
            c.disconnect();
        }
        if (!dir.exists()) throw new Exception("음성 인식 파일 압축 풀기 실패");
        done.createNewFile();
        return dir;
    }

    private void setupTranslator() throws Exception {
        String src;
        switch (lang) {
            case "ja": src = TranslateLanguage.JAPANESE; break;
            case "zh": src = TranslateLanguage.CHINESE; break;
            default: src = TranslateLanguage.ENGLISH; break;
        }
        translator = Translation.getClient(new TranslatorOptions.Builder()
                .setSourceLanguage(src)
                .setTargetLanguage(TranslateLanguage.KOREAN)
                .build());
        setStatus("번역 파일 받는 중… (처음 한 번만)");
        Tasks.await(translator.downloadModelIfNeeded(new DownloadConditions.Builder().build()));
    }

    // ---------------- 끄기 ----------------

    @Override
    public void onDestroy() {
        destroyed = true;
        running = false;
        try { if (projection != null) projection.stop(); } catch (Exception ignored) { }
        try { if (overlay != null && wm != null) wm.removeView(overlay); } catch (Exception ignored) { }
        overlay = null;
        koText = null;
        srcText = null;
        // 번역기는 인식 스레드가 끝난 뒤 닫기
        final Translator t = translator;
        if (t != null) main.postDelayed(() -> { try { t.close(); } catch (Exception ignored) { } }, 1500);
        super.onDestroy();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
