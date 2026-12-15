package com.livexp.qq;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayDeque;

/**
 * LiveXP 独立 App:与 QQ 设置页同款关于界面;「查看运行日志」切入日志视图。
 * 关键差异:这里要判断模块是否真的被 LSPosed 启用 —— 向 QQ 进程探活,
 * 模块收到后经 StatusProvider(失败退回广播)回报状态与实测 QQ 版本,超时没回就算未激活。
 * 荣耀等 ROM 会冻结跨进程广播、QQ 又因包可见性拿不到本 App 的 provider,
 * 所以额外读 QQ 目录下的 status.txt(模块每次心跳覆盖写),这条文件通道最可靠。
 */
public class StatusActivity extends Activity {

    /** 日志在 QQ 进程内写入 QQ 自己的数据目录;本 App 拿不到该路径时会给出提示。 */
    private static final File LOG_FILE = new File("/sdcard/Android/data/com.tencent.mobileqq/LiveXP/livexp.log");
    private static final String QQ_PKG = "com.tencent.mobileqq";
    /** 探活等待时长:模块进程响应通常在几十毫秒内,1.2s 足够覆盖冷启动。 */
    private static final long PING_WAIT_MS = 1200;
    /** 页面停留期间的复查间隔:刷新实测版本/阈值,QQ 后启动也能自己补上。 */
    private static final long REFRESH_MS = 5000;
    /** 读 status.txt 需要「所有文件访问权限」;没给时提示一次,避免用户以为模块没生效。 */
    private static final String KEY_ASKED_ALL_FILES = "asked_all_files";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout root;
    private WebView web;
    private boolean dark;
    private boolean resumed;
    private boolean pageLoaded;
    private long checkSeq;
    private boolean stateActive;
    private String stateVer = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        dark = ModuleAboutPage.isDark(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(dark ? Color.rgb(0x0D, 0x11, 0x17) : Color.rgb(0xF6, 0xF8, 0xFA));
        setContentView(root);
        showAbout();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        handler.postDelayed(this::checkActive, 200);
        askAllFilesOnce();
    }

    /**
     * 首次进入时引导授予「所有文件访问权限」:读不到 QQ 目录下的 status.txt 时,
     * 只要跨进程广播被 ROM 拦掉,激活状态就会永远显示未激活。
     * 已授权或用户拒绝过一次就不再打扰。
     */
    private void askAllFilesOnce() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 30) return;
            if (android.os.Environment.isExternalStorageManager()) return;
            SharedPreferences sp = getSharedPreferences(StatusReceiver.PREFS, MODE_PRIVATE);
            if (sp.getBoolean(KEY_ASKED_ALL_FILES, false)) return;
            sp.edit().putBoolean(KEY_ASKED_ALL_FILES, true).commit();
            new android.app.AlertDialog.Builder(this)
                    .setTitle("需要「所有文件访问权限」")
                    .setMessage("LiveXP 要读取 QQ 目录下的模块心跳文件来判断激活状态。"
                            + "没有这个权限时,部分系统(如荣耀)会一直显示未激活。\n\n"
                            + "请在下个页面找到 LiveXP 并打开「允许管理所有文件」。")
                    .setPositiveButton("去授权", (d, w) -> {
                        try {
                            Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                            i.setData(android.net.Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                        } catch (Throwable t) {
                            Log.i("open all-files settings failed: " + t);
                        }
                    })
                    .setNegativeButton("以后再说", null)
                    .show();
        } catch (Throwable t) {
            Log.i("ask all files failed: " + t);
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        // 日志视图时返回键回到关于页
        if (web == null) {
            showAbout();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (web != null) web.destroy();
        super.onDestroy();
    }

    private void showAbout() {
        if (web != null) {
            root.removeView(web);
            web.destroy();
            web = null;
        }
        root.removeAllViews();
        pageLoaded = false;

        SharedPreferences sp = getSharedPreferences(StatusReceiver.PREFS, MODE_PRIVATE);
        StatusFile.Snapshot snap = StatusFile.read();
        boolean cached = (snap != null && snap.ts > 0) || sp.getLong("ts", 0) > 0;
        String ver = cached ? activeVer(snap, sp) : idleVer(sp);
        stateActive = cached;
        stateVer = ver;

        WebView page = ModuleAboutPage.createWebView(this, new ModuleAboutPage.Actions() {
            @Override
            public void openLogs() {
                showLogs();
            }

            @Override
            public void openSupport() {
                ModuleAboutPage.showSupportDialog(StatusActivity.this);
            }
        }, () -> {
            pageLoaded = true;
            applyState(stateActive, stateVer);
        });
        root.addView(page, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        this.web = page;
        page.loadDataWithBaseURL(null, ModuleAboutPage.appHtml(this, dark, cached, ver),
                "text/html", "utf-8", null);
    }

    /** 发一次探活广播,等模块回状态;无论结果如何都排下一次复查。 */
    private void checkActive() {
        if (!resumed) return;
        final long seq = ++checkSeq;
        try {
            Intent ping = new Intent(StatusBridge.ACTION_PING);
            ping.setPackage(QQ_PKG);
            sendBroadcast(ping);
        } catch (Throwable ignored) {
        }
        handler.postDelayed(() -> {
            if (!resumed || seq != checkSeq) return;
            // 心跳来源有三个:SharedPreferences(provider/广播写入)、状态文件(模块覆盖写)、
            // 以及本机实测。文件通道在荣耀等 ROM 上最可靠,优先级最高。
            SharedPreferences sp = getSharedPreferences(StatusReceiver.PREFS, MODE_PRIVATE);
            StatusFile.Snapshot snap = StatusFile.read();
            long last = sp.getLong("ts", 0);
            boolean active = (snap != null && snap.ts > 0) || last > 0;
            String ver = active ? activeVer(snap, sp) : idleVer(sp);
            stateActive = active;
            stateVer = ver;
            applyState(active, ver);
            if (active) {
                applyThreshold(snap != null && snap.threshold > 0
                        ? snap.threshold : sp.getLong("threshold", -1));
                applyForwardSummary(snap != null && snap.forwardSummary != null
                        ? snap.forwardSummary : sp.getString("forwardSummary", null));
            }
            handler.postDelayed(this::checkActive, REFRESH_MS);
        }, PING_WAIT_MS);
    }

    /** 把状态推给页面:只改 DOM,不整页重载,避免闪烁。 */
    private void applyState(boolean active, String ver) {
        if (web == null || !pageLoaded) return;
        try {
            web.evaluateJavascript("livexpState(" + active + "," + JSONObject.quote(ver) + ")", null);
        } catch (Throwable ignored) {
        }
    }

    /** 把 QQ 进程回报的权威阈值推给滑块;顺带确认「已转发 QQ 进程保存」是否落盘。 */
    private void applyThreshold(long bytes) {
        if (web == null || !pageLoaded || bytes <= 0) return;
        try {
            web.evaluateJavascript("livexpThreshold(" + bytes + ")", null);
        } catch (Throwable ignored) {
        }
    }

    /** 同步 QQ 进程里的当前转发外显值,避免独立 App 页面显示旧值。 */
    private void applyForwardSummary(String summary) {
        if (web == null || !pageLoaded || summary == null) return;
        try {
            web.evaluateJavascript("livexpForwardSummary(" + JSONObject.quote(summary) + ")", null);
        } catch (Throwable ignored) {
        }
    }

    /** 激活时的副标题:框架名 + API 级别(LSPosed 版本号暂不探测,管理器 versionName 并不可靠)。 */
    private static String activeVer(StatusFile.Snapshot snap, SharedPreferences sp) {
        int api = snap != null && snap.api > 0 ? snap.api : sp.getInt("api", -1);
        return api > 0 ? "LSPosed API " + api : "LSPosed";
    }

    /** 未激活时的副标题:本机实际 QQ 版本,读不到就退回上次上报值。 */
    private String idleVer(SharedPreferences sp) {
        String qq = readQqVersion();
        if (qq == null) qq = sp.getString("qq", null);
        return qq == null ? "for QQ (NT)" : "for QQ " + qq + " (NT)";
    }

    private String readQqVersion() {
        try {
            return getPackageManager().getPackageInfo(QQ_PKG, 0).versionName;
        } catch (Throwable t) {
            return null;
        }
    }

    private void showLogs() {
        handler.removeCallbacksAndMessages(null);
        if (web != null) {
            root.removeView(web);
            web.destroy();
            web = null;
        }
        root.removeAllViews();

        int pad = dp(16);
        root.setPadding(pad, dp(28), pad, pad);

        TextView title = new TextView(this);
        title.setText("LiveXP v" + BuildConfig.VERSION_NAME + " · 运行日志");
        title.setTextColor(dark ? Color.WHITE : 0xFF1F2328);
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView subtitle = new TextView(this);
        subtitle.setText("日志由模块在 QQ 进程内写入:/sdcard/Android/data/com.tencent.mobileqq/LiveXP/livexp.log(末尾 200 行)");
        subtitle.setTextColor(dark ? 0xFF8A97A8 : 0xFF6E7781);
        subtitle.setTextSize(12);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.bottomMargin = dp(12);
        root.addView(subtitle, subLp);

        TextView logView = new TextView(this);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(dark ? 0xFFD7E3EE : 0xFF24292F);
        logView.setTextSize(11);
        String log = readLogTail(200);
        logView.setText(log != null ? log : "无法读取日志文件\n\n该目录只有 QQ 自己能读,本 App 拿不到。\n请打开 QQ → 设置 → LiveXP 模块 → 查看运行日志。");

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(logView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
    }

    private static String readLogTail(int maxLines) {
        try (BufferedReader br = new BufferedReader(new FileReader(LOG_FILE))) {
            ArrayDeque<String> lines = new ArrayDeque<>();
            String line;
            while ((line = br.readLine()) != null) {
                if (lines.size() == maxLines) lines.pollFirst();
                lines.offerLast(line);
            }
            if (lines.isEmpty()) return "(日志为空)";
            StringBuilder sb = new StringBuilder();
            for (String l : lines) {
                sb.append(l).append('\n');
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
