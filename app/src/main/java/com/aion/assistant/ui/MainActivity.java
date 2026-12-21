package com.aion.assistant.ui;

import android.os.Bundle;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;

import com.aion.assistant.R;
import com.aion.assistant.core.AdbController;

/**
 * 主界面（框架占位）。
 * 后续替换为 iOS 风格网格首页；此处先把 ADB 开关跑通，验证核心能力。
 */
public class MainActivity extends AppCompatActivity {

    private TextView tvStatus;
    private Button btnToggle;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvStatus = findViewById(R.id.tv_status);
        btnToggle = findViewById(R.id.btn_toggle);

        refreshStatus();

        btnToggle.setOnClickListener(v -> {
            int current = AdbController.readAdbEnabled(this);
            boolean ok = (current == 1)
                    ? AdbController.disableAdb(this)
                    : AdbController.enableAdb(this);
            Toast.makeText(this, ok ? "操作已写入，请读回确认" : "操作失败（权限不足？）", Toast.LENGTH_SHORT).show();
            refreshStatus();
        });
    }

    private void refreshStatus() {
        int adb = AdbController.readAdbEnabled(this);
        String port = AdbController.readTcpPort(this);
        tvStatus.setText("ADB 开关: " + (adb == 1 ? "开" : "关")
                + "\nTCP 端口: " + (port.isEmpty() ? "未设置" : port));
        btnToggle.setText(adb == 1 ? "关闭 ADB" : "打开 ADB");
    }
}
