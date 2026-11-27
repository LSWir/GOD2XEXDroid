package io.github.god2xex;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private static final int PICK_SOURCE = 1;
    private static final int PICK_TARGET = 2;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences preferences;
    private Button source;
    private Button target;
    private Button action;
    private ProgressBar bar;
    private TextView status;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            update();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences("settings", MODE_PRIVATE);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);

        source = button(layout, v -> pick(PICK_SOURCE));
        target = button(layout, v -> pick(PICK_TARGET));
        action = button(layout, v -> toggle());
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        layout.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        status = new TextView(this);
        status.setTextSize(16);
        status.setTextIsSelectable(true);
        layout.addView(status);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(layout);
        setContentView(scroll);

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 0);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refresh);
        super.onPause();
    }

    private Button button(LinearLayout layout, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setOnClickListener(listener);
        layout.addView(b, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return b;
    }

    private void pick(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | (request == PICK_TARGET ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0));
        startActivityForResult(intent, request);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if (request == PICK_TARGET) flags |= Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        getContentResolver().takePersistableUriPermission(uri, flags);
        preferences.edit().putString(
                request == PICK_SOURCE ? ExtractService.SOURCE : ExtractService.TARGET,
                uri.toString()).apply();
        update();
    }

    private void toggle() {
        Intent intent = new Intent(this, ExtractService.class);
        if (ExtractService.running) {
            intent.setAction(ExtractService.CANCEL);
            startService(intent);
        } else {
            intent.putExtra(ExtractService.SOURCE,
                    preferences.getString(ExtractService.SOURCE, null));
            intent.putExtra(ExtractService.TARGET,
                    preferences.getString(ExtractService.TARGET, null));
            startForegroundService(intent);
        }
    }

    private void update() {
        boolean running = ExtractService.running;
        String from = preferences.getString(ExtractService.SOURCE, null);
        String to = preferences.getString(ExtractService.TARGET, null);
        source.setText("1. Папка с GOD\n" + describe(from));
        target.setText("2. Куда распаковать\n" + describe(to));
        source.setEnabled(!running);
        target.setEnabled(!running);
        action.setText(running ? "Отмена" : "3. Распаковать");
        action.setEnabled(running || (from != null && to != null));
        bar.setProgress(ExtractService.percent);
        status.setText(ExtractService.status);
    }

    private static String describe(String uri) {
        return uri == null ? "не выбрана" : Uri.parse(uri).getLastPathSegment();
    }
}
