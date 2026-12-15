package com.livexp.qq;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;

/**
 * 心跳文件:模块在 QQ 进程里把状态写进 QQ 自己的外部数据目录,独立 App 直接读这份。
 *
 * 为什么不只靠 provider/广播:荣耀 MagicOS 会冻结独立 App 的广播投递(PGManager 代理后丢弃),
 * 而 QQ 侧因为包可见性拿不到 App 的 provider 权限(Unknown authority),两条通道都可能静默失败。
 * 文件是两边都能碰到的唯一稳定介质(App 需要「所有文件访问权限」才能读他包 Android/data)。
 *
 * 内容为若干 "key=value" 行,读写失败一律静默降级,不影响任何功能。
 */
final class StatusFile {

    static final File FILE = new File(
            "/sdcard/Android/data/com.tencent.mobileqq/LiveXP/status.txt");

    private StatusFile() {}

    /** 模块侧(QQ 进程):每次回报状态都覆盖写一次。 */
    static void write(long ts, String lsposed, int api, String qq, long threshold, String forwardSummary) {
        try {
            File dir = FILE.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return;
            try (FileWriter w = new FileWriter(FILE, false)) {
                w.write("ts=" + ts + "\n");
                w.write("lsposed=" + safe(lsposed) + "\n");
                w.write("api=" + api + "\n");
                w.write("qq=" + safe(qq) + "\n");
                w.write("threshold=" + threshold + "\n");
                w.write("forwardSummary=" + safe(forwardSummary) + "\n");
            }
        } catch (Throwable t) {
            Log.i("status file write failed: " + t);
        }
    }

    /** 独立 App 侧:读不到/内容非法返回 null。 */
    static Snapshot read() {
        if (!FILE.isFile()) return null;
        Snapshot s = new Snapshot();
        try (BufferedReader br = new BufferedReader(new FileReader(FILE))) {
            String line;
            while ((line = br.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                switch (k) {
                    case "ts":
                        s.ts = parseLong(v, 0);
                        break;
                    case "api":
                        s.api = (int) parseLong(v, -1);
                        break;
                    case "threshold":
                        s.threshold = parseLong(v, -1);
                        break;
                    case "lsposed":
                        s.lsposed = v.isEmpty() ? null : v;
                        break;
                    case "qq":
                        s.qq = v.isEmpty() ? null : v;
                        break;
                    case "forwardSummary":
                        s.forwardSummary = v.isEmpty() ? null : v;
                        break;
                    default:
                        break;
                }
            }
        } catch (Throwable t) {
            return null;
        }
        return s.ts > 0 ? s : null;
    }

    private static String safe(String s) {
        return s == null ? "" : s.replace('\n', ' ').replace('\r', ' ');
    }

    private static long parseLong(String v, long def) {
        try {
            return Long.parseLong(v);
        } catch (Throwable t) {
            return def;
        }
    }

    static final class Snapshot {
        long ts;
        int api = -1;
        long threshold = -1;
        String lsposed;
        String qq;
        String forwardSummary;
    }
}
