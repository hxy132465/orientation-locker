package com.example.overlaytest;

import android.app.Activity;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity implements View.OnClickListener {
    private View ghost;
    private TextView status;
    private WindowManager wm;
    private static final int ID_ADD = 1, ID_REMOVE = 2, ID_LAUNCH = 3;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xFFF6F7FB);

        status = new TextView(this);
        status.setText("Overlay 未在顶部");
        status.setTextSize(20);
        status.setPadding(24, 40, 24, 40);
        root.addView(status);

        Button addBtn = new Button(this);
        addBtn.setId(ID_ADD);
        addBtn.setText("加横屏 overlay (LANDSCAPE)");
        addBtn.setOnClickListener(this);
        root.addView(addBtn);

        Button removeBtn = new Button(this);
        removeBtn.setId(ID_REMOVE);
        removeBtn.setText("移除 overlay");
        removeBtn.setOnClickListener(this);
        root.addView(removeBtn);

        Button launchBtn = new Button(this);
        launchBtn.setId(ID_LAUNCH);
        launchBtn.setText("启动 LetterboxProbe");
        launchBtn.setOnClickListener(this);
        root.addView(launchBtn);

        setContentView(root);
    }

    public void onClick(View v) {
        int id = v.getId();
        if (id == ID_ADD) {
            addOverlay();
        } else if (id == ID_REMOVE) {
            removeOverlay();
        } else if (id == ID_LAUNCH) {
            android.content.Intent i = new android.content.Intent();
            i.setClassName("com.example.portraitprobe", "com.example.portraitprobe.MainActivity");
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            try { startActivity(i); } catch (Exception e) { status.setText("启动失败: " + e.getMessage()); }
        }
    }

    private void addOverlay() {
        if (ghost != null) { status.setText("Overlay 已存在"); return; }
        try {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    1, 1,
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            : WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.screenOrientation = 0;
            ghost = new View(this);
            ghost.setBackgroundColor(0x00000000);
            wm.addView(ghost, lp);
            status.setText("Overlay 已加 (LANDSCAPE)");
        } catch (Exception e) {
            status.setText("加失败: " + e.getMessage());
        }
    }

    private void removeOverlay() {
        if (ghost == null) { status.setText("无 overlay"); return; }
        try { wm.removeView(ghost); } catch (Exception ignored) {}
        ghost = null;
        status.setText("Overlay 已移除");
    }
}
