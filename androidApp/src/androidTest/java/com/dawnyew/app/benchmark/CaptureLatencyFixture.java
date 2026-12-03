package com.dawnyew.app.benchmark;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

/** A reproducible synthetic receipt in the test APK's own process, outside the target app's UID. */
public final class CaptureLatencyFixture extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView receipt = new TextView(this);
        receipt.setText("支付成功\n\n-1.98\n\n商品：测试餐饮\n\n交易时间：2026-10-25 19:32:15\n\n支付方式：余额");
        receipt.setTextSize(22);
        receipt.setGravity(Gravity.CENTER);
        receipt.setTextColor(Color.BLACK);
        receipt.setBackgroundColor(Color.WHITE);
        setContentView(receipt);
        if (getIntent().getBooleanExtra("stablePixels", false)) {
            receipt.post(() -> receipt.getWindowInsetsController().hide(android.view.WindowInsets.Type.systemBars()));
        }
    }
}
