package com.trebledot.stone.clickcounter;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.view.Gravity;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class ClickCounterActivity extends Activity {
    public static final class CounterApplication extends Application {
        @Override protected void attachBaseContext(Context base) {
            super.attachBaseContext(base);
            String process = Application.getProcessName();
            if (!(base.getPackageName() + ":window").equals(process)) {
                throw new AssertionError("Unexpected launcher process: " + process);
            }
            WebView.setDataDirectorySuffix(process);
        }

        @Override public void onCreate() {
            super.onCreate();
            if (getApplicationContext() != this) throw new AssertionError("Wrong application context");
        }
    }

    private int clicks;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        content.setBackgroundColor(0xfff7f8fa);

        TextView count = new TextView(this);
        count.setTextSize(32);
        count.setTextColor(0xff19212d);
        count.setText("Clicks: 0");
        content.addView(count, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        Button button = new Button(this);
        button.setText("Add one");
        LinearLayout.LayoutParams buttonSize = new LinearLayout.LayoutParams(dp(160), dp(56));
        buttonSize.topMargin = dp(16);
        content.addView(button, buttonSize);
        button.setOnClickListener(view -> {
            count.setText("Clicks: " + ++clicks);
            System.out.println("ClickCounterActivity.onClick: " + clicks);
        });

        setContentView(content);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
