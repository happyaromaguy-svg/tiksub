package com.changhyeon.tiksub;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {

    private static final int REQ_PERM = 1;
    private static final int REQ_PROJ = 2;

    static final String[] LABELS = {"영어 → 한국어", "일본어 → 한국어", "중국어 → 한국어"};
    static final String[] CODES = {"en", "ja", "zh"};

    private Spinner langSpinner;
    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(20);
        root.setPadding(p, p, p, p);

        TextView title = new TextView(this);
        title.setText("틱톡 실시간 번역 자막");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTextColor(Color.BLACK);
        root.addView(title);

        TextView langLabel = new TextView(this);
        langLabel.setText("\n영상 언어 고르기");
        langLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        root.addView(langLabel);

        langSpinner = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, LABELS);
        langSpinner.setAdapter(adapter);
        root.addView(langSpinner);

        Button start = new Button(this);
        start.setText("자막 켜기");
        start.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        start.setOnClickListener(v -> onStartClicked());
        root.addView(start);

        Button stop = new Button(this);
        stop.setText("자막 끄기");
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, CaptionService.class));
            status.setText("자막을 껐어요.");
        });
        root.addView(stop);

        status = new TextView(this);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        status.setGravity(Gravity.START);
        status.setText("\n사용법\n"
                + "1. 영상 언어를 고르고 '자막 켜기'를 눌러요.\n"
                + "2. 처음 한 번은 '다른 앱 위에 표시'와 마이크(녹음) 권한을 허용해요.\n"
                + "3. 화면 공유 창이 뜨면 '전체 화면'을 골라 시작을 눌러요.\n"
                + "4. 처음엔 음성 인식·번역 파일(약 80MB)을 받느라 1~2분 걸려요. 와이파이 추천!\n"
                + "5. 틱톡을 틀면 화면에 한글 자막이 떠요. 자막 상자는 손가락으로 위아래로 옮길 수 있어요.\n"
                + "6. 끄려면 알림창의 '끄기'나 여기 '자막 끄기'를 눌러요.");
        root.addView(status);

        setContentView(root);
    }

    private void onStartClicked() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "'다른 앱 위에 표시'를 허용한 뒤 다시 '자막 켜기'를 눌러 주세요",
                    Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        List<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERM);
            return;
        }
        askProjection();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERM) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            askProjection();
        } else {
            Toast.makeText(this, "소리를 받아 오려면 녹음 권한이 꼭 필요해요", Toast.LENGTH_LONG).show();
        }
    }

    private void askProjection() {
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PROJ) return;
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "화면 공유를 허용해야 자막을 켤 수 있어요", Toast.LENGTH_LONG).show();
            return;
        }
        Intent s = new Intent(this, CaptionService.class);
        s.putExtra("code", resultCode);
        s.putExtra("data", data);
        s.putExtra("lang", CODES[langSpinner.getSelectedItemPosition()]);
        startForegroundService(s);
        status.setText("자막을 켰어요. 이제 틱톡을 틀어 보세요.");
        openTikTok();
    }

    private void openTikTok() {
        String[] pkgs = {"com.ss.android.ugc.trill", "com.zhiliaoapp.musically"};
        for (String pkg : pkgs) {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i != null) {
                startActivity(i);
                return;
            }
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
