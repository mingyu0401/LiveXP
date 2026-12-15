package com.livexp.qq;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;

/**
 * 转发图片时强制使用的外显文字。一行文本存放在模块自有目录,QQ 进程与独立 App 都读写;
 * 缺失、空值回退默认值,不抛异常。读取按 lastModified/length 限频 stat,改完即刻生效。
 */
public final class ForwardSummaryConfig {

    public static final String DEFAULT = "[图test]";
    private static final int MAX_LEN = 100;

    static final File FILE = new File(
            "/sdcard/Android/data/com.tencent.mobileqq/LiveXP/forward_summary.txt");

    private static final long STAT_INTERVAL_MS = 1000;
    private static final Object IO_LOCK = new Object();
    private static volatile String cached = DEFAULT;
    private static volatile long cachedMtime = Long.MIN_VALUE;
    private static volatile long cachedLength = -1;
    private static volatile long lastStatMs;
    private static volatile boolean loaded;

    private ForwardSummaryConfig() {}

    public static String get() {
        long now = System.currentTimeMillis();
        if (loaded && now - lastStatMs < STAT_INTERVAL_MS) return cached;
        synchronized (IO_LOCK) {
            if (loaded && System.currentTimeMillis() - lastStatMs < STAT_INTERVAL_MS) return cached;
            long m = FILE.lastModified();
            long len = FILE.length();
            lastStatMs = now;
            if (loaded && m == cachedMtime && len == cachedLength) return cached;
            cached = resolveValue();
            cachedMtime = m;
            cachedLength = len;
            loaded = true;
            return cached;
        }
    }

    private static String resolveValue() {
        String v = null;
        try (BufferedReader br = new BufferedReader(new FileReader(FILE))) {
            v = br.readLine();
        } catch (Throwable ignored) {
        }
        return sanitize(v);
    }

    static String sanitize(String line) {
        if (line == null) return DEFAULT;
        String s = line.replace('\r', ' ').replace('\n', ' ').trim();
        if (s.isEmpty()) return DEFAULT;
        if (s.length() > MAX_LEN) s = s.substring(0, MAX_LEN);
        return s;
    }

    public static boolean set(String value) {
        String v = sanitize(value);
        synchronized (IO_LOCK) {
            try {
                File dir = FILE.getParentFile();
                if (!dir.isDirectory() && !dir.mkdirs()) return false;
                File tmp = new File(dir, FILE.getName() + ".tmp");
                try (FileWriter w = new FileWriter(tmp, false)) {
                    w.write(v);
                }
                if (!tmp.renameTo(FILE)) {
                    try (FileWriter w = new FileWriter(FILE, false)) {
                        w.write(v);
                    }
                }
                cached = v;
                cachedMtime = FILE.lastModified();
                cachedLength = FILE.length();
                lastStatMs = System.currentTimeMillis();
                loaded = true;
                Log.i("forward summary config saved: " + v);
                return true;
            } catch (Throwable t) {
                Log.i("forward summary config save error: " + t);
                return false;
            }
        }
    }
}
