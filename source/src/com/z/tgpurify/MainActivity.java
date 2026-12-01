package com.z.tgpurify;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 模块界面：只做自检与说明，零配置（装上即用，和主流加速模块一样没有开关地狱）。
 */
public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(56, 88, 56, 56);

        TextView title = new TextView(this);
        title.setTextSize(21f);
        title.setText(getString(R.string.app_name));
        root.addView(title);

        TextView body = new TextView(this);
        body.setTextSize(15f);
        body.setTextIsSelectable(true);
        body.setPadding(0, 26, 0, 0);
        body.setGravity(Gravity.START);
        body.setText(report());
        root.addView(body);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
    }

    private String report() {
        StringBuilder sb = new StringBuilder();
        sb.append("当前版本只做一件事：Telegram 下载加速。\n\n");

        sb.append("【做了什么】\n");
        sb.append("· 分片 128KB → 1MB\n");
        sb.append("· 下载连接池 2 → 8\n");
        sb.append("· 在途请求 16\n");
        sb.append("· 关闭本地下载字节预算\n\n");

        sb.append("【为什么有效】\n");
        sb.append("Telegram 免费账号在客户端侧只给 2 条下载连接，\n");
        sb.append("并且把下载预算卡在 2MB（会员 16MB）。\n");
        sb.append("配合 128KB 的小分片，高延迟线路上往返次数极多。\n");
        sb.append("这三项一起改，才吃得满带宽。\n\n");

        sb.append("【它做不到】\n");
        sb.append("改不了服务端限速和你的带宽上限。\n");
        sb.append("如果 DC 在限速，或者你的网络已经跑满，提升会很有限。\n\n");

        sb.append("【怎么验证】\n");
        sb.append("1. LSPosed 里勾选 Telegram 本体\n");
        sb.append("2. 强行停止 Telegram 再打开\n");
        sb.append("3. adb logcat -s 电报净化\n");
        sb.append("   看到「加速生效」即已接管\n\n");

        sb.append("【适配版本】\n");
        sb.append("Telegram 13.4.0 (versionCode 73719)\n");
        sb.append("Telegram 更新后需要重新映射混淆类名。\n\n");

        sb.append("设备: ").append(android.os.Build.MANUFACTURER).append(' ')
          .append(android.os.Build.MODEL).append('\n');
        sb.append("Android: ").append(android.os.Build.VERSION.RELEASE)
          .append(" (API ").append(android.os.Build.VERSION.SDK_INT).append(')');
        return sb.toString();
    }
}
