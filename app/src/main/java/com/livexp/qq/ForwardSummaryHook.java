package com.livexp.qq;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 转发图片时把图片外显（PicElement.summary）强制设为自定义值。
 * 参考 QAuxiliary 的 ImageCustomSummary：在发送入口改写 summary。
 * QQ 单条转发走 IKernelMsgService.forwardMsg(msgIds...)，元素由 native 从库里复制，
 * Java 层拿不到外显字段；这里拦下转发，按 msgIds 取回元素、改写 summary 后走 sendMsg 发出。
 * 非图片消息或取不到元素时原样放行 native 转发。
 */
public final class ForwardSummaryHook {

    private static final String CPPROXY =
            "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService$CppProxy";
    private static final String IMSG_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback";
    private static final String IOP_CB =
            "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback";
    /** 等上一条 sendMsg 完成回调的时限:图片上传慢时要留够时间。 */
    private static final long SEND_WAIT_MS = 30_000L;
    private static final String CHATRAW_DIR =
            "/storage/emulated/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ/chatpic/chatraw";
    private static final String RICH_MEDIA_INFO =
            "com.tencent.qqnt.kernel.nativeinterface.RichMediaFilePathInfo";

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "LiveXP-forward");
        t.setDaemon(true);
        return t;
    });
    /** 重放原生 forwardMsg 时绕开自己的拦截。 */
    private static final ThreadLocal<Boolean> BYPASS = new ThreadLocal<>();
    private static volatile ClassLoader hostCl;

    private ForwardSummaryHook() {}

    public static void install(ClassLoader cl) {
        hostCl = cl;
        Class<?> proxy = XposedHelpers.findClassIfExists(CPPROXY, cl);
        if (proxy == null && HookEntry.baseCl != null) {
            proxy = XposedHelpers.findClassIfExists(CPPROXY, HookEntry.baseCl);
            if (proxy != null) hostCl = HookEntry.baseCl;
        }
        if (proxy == null) {
            Log.i("forward summary: 找不到 " + CPPROXY);
            return;
        }
        int n = 0;
        for (Method m : proxy.getDeclaredMethods()) {
            if (!"forwardMsg".equals(m.getName()) || Modifier.isNative(m.getModifiers())) continue;
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(BYPASS.get())) return;
                        if (!LiveSettings.forwardSummaryEnabled(HookEntry.appCtx)) {
                            Log.i("forward summary: 开关关闭,放行 QQ 原生转发");
                            return;
                        }
                        try {
                            Object[] args = param.args == null ? new Object[0] : param.args.clone();
                            Method orig = param.method instanceof Method ? (Method) param.method : null;
                            Object service = param.thisObject;
                            param.setResult(null);
                            WORKER.execute(() -> handleForward(service, orig, args));
                        } catch (Throwable t) {
                            Log.i("forward summary intercept error: " + t);
                        }
                    }
                });
                n++;
                Log.i("forward summary: hooked " + m);
            } catch (Throwable t) {
                Log.i("forward summary: hook failed: " + t);
            }
        }
        Log.i("forward summary hooks=" + n);
    }

    @SuppressWarnings("unchecked")
    private static void handleForward(Object service, Method orig, Object[] args) {
        try {
            if (args.length < 5) {
                Log.i("forward summary: forwardMsg args unexpected len=" + args.length);
                fallback(service, orig, args);
                return;
            }
            ArrayList<Long> msgIds = (ArrayList<Long>) args[0];
            Object srcContact = args[1];
            ArrayList<Object> dstContacts = (ArrayList<Object>) args[2];
            HashMap<Integer, Object> attrMap = (HashMap<Integer, Object>) args[3];
            Object callback = args[4];

            List<Object> records = fetchRecords(service, srcContact, msgIds);
            if (records == null || records.isEmpty()) {
                Log.i("forward summary: fetch failed, fallback forwardMsg");
                fallback(service, orig, args);
                return;
            }
            String summary = ForwardSummaryConfig.get();
            boolean hasPic = false;
            List<List<Object>> elementLists = new ArrayList<>();
            for (Object rec : records) {
                List<Object> elements = elementsOf(rec);
                if (elements == null || elements.isEmpty()) continue;
                for (Object el : elements) {
                    Object pic = fieldOrGetter(el, "picElement");
                    if (pic != null) {
                        hasPic = true;
                        setField(pic, "summary", summary);
                        Log.i("forward summary: pic md5=" + safeField(pic, "md5HexStr")
                                + " subType=" + safeField(pic, "picSubType")
                                + " summary -> " + summary);
                    }
                }
                elementLists.add(elements);
            }
            if (!hasPic) {
                Log.i("forward summary: no pic element, fallback forwardMsg");
                fallback(service, orig, args);
                return;
            }
            Log.i("forward summary: resend records=" + records.size()
                    + " elements=" + elementLists.size() + " dst=" + dstContacts.size());
            // Native sendMsg rejects fetched PicElements whose sourcePath is absent. Resolve every
            // image before sending anything; if QQ's local cache cannot provide one, let QQ's
            // original forwardMsg path handle the remote media instead of creating a failed bubble.
            List<List<Object>> preparedTemplates = new ArrayList<>();
            for (List<Object> elements : elementLists) {
                List<Object> prepared = copyElements(elements);
                if (!preparePics(service, prepared)) {
                    Log.i("forward summary: missing local pic source, fallback forwardMsg");
                    fallback(service, orig, args);
                    return;
                }
                preparedTemplates.add(prepared);
            }
            boolean anySent = false;
            boolean allOk = true;
            for (Object dst : dstContacts) {
                int chatType = 0;
                try {
                    chatType = XposedHelpers.getIntField(dst, "chatType");
                } catch (Throwable ignored) {
                }
                for (List<Object> elements : preparedTemplates) {
                    long uniqueId = genUniqueId(service, chatType);
                    CountDownLatch sendDone = new CountDownLatch(1);
                    Object opCb = opCallback(sendDone);
                    List<Object> list = copyElements(elements);
                    try {
                        XposedHelpers.callMethod(service, "sendMsg", uniqueId, dst,
                                list, new HashMap<>(attrMap), opCb);
                        anySent = true;
                        Log.i("forward summary: sendMsg called uniqueId=" + uniqueId
                                + " chatType=" + chatType);
                    } catch (Throwable t) {
                        Log.i("forward summary: sendMsg call failed: " + t);
                        allOk = false;
                    }
                    // 同一条图片并发发往多个目标时 native 只会完成第一条,其余永远卡在上传;
                    // 这里等上一条 sendMsg 回调后再发下一条,并给每条独立的元素副本。
                    try {
                        boolean done = sendDone.await(SEND_WAIT_MS, TimeUnit.MILLISECONDS);
                        if (!done) {
                            Log.i("forward summary: sendMsg 等待回调超时 uniqueId=" + uniqueId);
                            allOk = false;
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        allOk = false;
                    }
                }
            }
            if (!anySent || !allOk) {
                // 不再回退原生 forwardMsg: sendMsg 已经产生失败占位时再转发一次,
                // 会在会话里留下一条感叹号消息和一条成功消息。
                notifyForwardCallback(callback, -1, "forward summary failed");
                return;
            }
            // 通知转发调用方成功，空结果 map 足够让调用方收尾
            notifyForwardCallback(callback, 0, "");
        } catch (Throwable t) {
            Log.i("forward summary: handleForward error: " + t);
            if (args.length >= 5) {
                notifyForwardCallback(args[4], -1, "forward summary error");
            } else {
                fallback(service, orig, args);
            }
        }
    }

    private static void notifyForwardCallback(Object callback, int code, String msg) {
        if (callback == null) return;
        try {
            XposedHelpers.callMethod(callback, "onResult", code, msg, new HashMap<>());
        } catch (Throwable t) {
            Log.i("forward summary: callback onResult failed: " + t);
        }
    }

    private static boolean preparePics(Object service, List<Object> elements) {
        boolean ready = true;
        for (Object el : elements) {
            Object pic = fieldOrGetter(el, "picElement");
            if (pic != null && !preparePic(service, pic)) ready = false;
        }
        return ready;
    }

    /**
     * forwardMsg 取回的 PicElement 没有本地原图路径,直接送 sendMsg 会被 native 拒绝
     * (rich media transfer failed)。先从消息原图缓存/chatraw 按 md5+size 反查,
     * 再按 QQ 的移动端发送路径契约放置原图;发送过程会写上传状态,所以每个目标使用独立副本。
     */
    private static boolean preparePic(Object service, Object pic) {
        String md5 = text(safeField(pic, "md5HexStr")).trim().toLowerCase(java.util.Locale.US);
        long size = longValue(safeField(pic, "fileSize"));
        String source = text(safeField(pic, "sourcePath"));
        String fileName = text(safeField(pic, "fileName"));
        if (source.isEmpty() || !new File(source).isFile()) {
            String found = null;
            if (md5.length() == 32) {
                found = LivePhotoDetector.findOriginalBySizeMd5(size, md5);
                if (found == null) found = findInChatRaw(size, md5);
            }
            if (found != null) {
                setField(pic, "sourcePath", found);
                source = found;
            }
        }
        if (md5.length() == 32 && !source.isEmpty() && new File(source).isFile()) {
            String sendPath = prepareSendPath(service, md5, fileName);
            if (sendPath != null) {
                copyFile(source, sendPath);
                setField(pic, "sourcePath", sendPath);
                source = sendPath;
            }
        }
        // QQ 版本间 sendMsg 对远端图片的支持不一致;缺失本地源时 caller 会放行原生转发。
        Log.i("forward summary: prepared pic source=" + source + " exists="
                + (!source.isEmpty() && new File(source).isFile()));
        return !source.isEmpty() && new File(source).isFile();
    }

    private static String prepareSendPath(Object service, String md5, String fileName) {
        try {
            Class<?> infoCl = loadClass(RICH_MEDIA_INFO);
            if (infoCl == null) {
                Log.i("forward summary: " + RICH_MEDIA_INFO + " not found");
                return null;
            }
            Object info = infoCl.getDeclaredConstructor().newInstance();
            XposedHelpers.setIntField(info, "elementType", 2);
            XposedHelpers.setIntField(info, "elementSubType", 0);
            XposedHelpers.setObjectField(info, "md5HexStr", md5);
            XposedHelpers.setObjectField(info, "fileName", fileName);
            XposedHelpers.setIntField(info, "downloadType", 1);
            XposedHelpers.setIntField(info, "thumbSize", 0);
            XposedHelpers.setObjectField(info, "fileUuid", "");
            XposedHelpers.setBooleanField(info, "needCreate", true);
            Object r = XposedHelpers.callMethod(service, "getRichMediaFilePathForMobileQQSend", info);
            return r instanceof String && !((String) r).isEmpty() ? resolveMediaPath((String) r) : null;
        } catch (Throwable t) {
            Log.i("forward summary: prepare send path failed: " + t);
            return null;
        }
    }

    private static String resolveMediaPath(String path) {
        File f = new File(path);
        if (f.isAbsolute()) return path;
        String[] roots = new String[]{
                "/storage/emulated/0/Android/data/com.tencent.mobileqq",
                "/sdcard/Android/data/com.tencent.mobileqq",
                "/data/user/0/com.tencent.mobileqq"
        };
        for (String root : roots) {
            File candidate = new File(root, path);
            if (candidate.isFile() || candidate.getParentFile().isDirectory()) return candidate.getAbsolutePath();
        }
        return path;
    }

    private static void copyFile(String from, String to) {
        try {
            File dst = new File(to);
            if (dst.getAbsoluteFile().equals(new File(from).getAbsoluteFile())
                    || (dst.isFile() && dst.length() == new File(from).length())) {
                return;
            }
            File parent = dst.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            try (InputStream in = new FileInputStream(from);
                 OutputStream out = new FileOutputStream(dst, false)) {
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        } catch (Throwable t) {
            Log.i("forward summary: copy pic failed: " + t);
        }
    }

    private static String findInChatRaw(long size, String md5) {
        if (size <= 0 || md5 == null || md5.length() != 32) return null;
        File[] roots = new File[]{
                new File(CHATRAW_DIR),
                new File(CHATRAW_DIR.replace("/chatraw", "/chatimg"))
        };
        for (File root : roots) {
            File[] dirs = root.listFiles();
            if (dirs == null) continue;
            for (File dir : dirs) {
                if (!dir.isDirectory()) continue;
                File[] files = dir.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    if (f.isFile() && f.length() == size
                            && md5.equalsIgnoreCase(LivePhotoDetector.md5OfFile(f.getAbsolutePath()))) {
                        return f.getAbsolutePath();
                    }
                }
            }
        }
        return null;
    }

    private static String text(Object v) {
        return v instanceof String ? (String) v : "";
    }

    private static long longValue(Object v) {
        return v instanceof Number ? ((Number) v).longValue() : -1L;
    }

    private static void fallback(Object service, Method orig, Object[] args) {
        if (orig == null) return;
        try {
            BYPASS.set(Boolean.TRUE);
            orig.setAccessible(true);
            orig.invoke(service, args);
            Log.i("forward summary: original forwardMsg resumed");
        } catch (Throwable t) {
            Log.i("forward summary: fallback failed: " + t);
        } finally {
            BYPASS.remove();
        }
    }

    private static List<Object> fetchRecords(Object service, Object srcContact, ArrayList<Long> msgIds) {
        try {
            Class<?> cbIf = loadClass(IMSG_CB);
            if (cbIf == null) {
                Log.i("forward summary: IMsgOperateCallback not found");
                return null;
            }
            final CountDownLatch latch = new CountDownLatch(1);
            final Object[] result = new Object[3];
            Object cb = Proxy.newProxyInstance(cbIf.getClassLoader(), new Class<?>[]{cbIf},
                    (proxy, method, a) -> {
                        if ("onResult".equals(method.getName()) && a != null && a.length >= 3) {
                            result[0] = a[0];
                            result[1] = a[1];
                            result[2] = a[2];
                            latch.countDown();
                        }
                        return null;
                    });
            Method get = service.getClass().getMethod("getMsgsByMsgId",
                    srcContact.getClass(), ArrayList.class, cbIf);
            get.invoke(service, srcContact, msgIds, cb);
            if (!latch.await(5, TimeUnit.SECONDS)) {
                Log.i("forward summary: getMsgsByMsgId timeout");
                return null;
            }
            Log.i("forward summary: getMsgsByMsgId result=" + result[0] + " err=" + result[1]
                    + " count=" + (result[2] instanceof List ? ((List<?>) result[2]).size() : "?"));
            if (!(result[2] instanceof List)) return null;
            @SuppressWarnings("unchecked")
            List<Object> list = (List<Object>) result[2];
            return list;
        } catch (Throwable t) {
            Log.i("forward summary: fetchRecords error: " + t);
            return null;
        }
    }

    private static List<Object> elementsOf(Object record) {
        Object v = fieldOrGetter(record, "elements");
        if (v instanceof List) {
            @SuppressWarnings("unchecked")
            List<Object> l = (List<Object>) v;
            return l;
        }
        return null;
    }

    private static long genUniqueId(Object service, int chatType) {
        try {
            Object r = XposedHelpers.callMethod(service, "generateMsgUniqueId",
                    chatType, System.currentTimeMillis());
            if (r instanceof Number) return ((Number) r).longValue();
        } catch (Throwable t) {
            Log.i("forward summary: generateMsgUniqueId failed: " + t);
        }
        return 0L;
    }

    private static Object opCallback(CountDownLatch done) throws Exception {
        Class<?> cbIf = loadClass(IOP_CB);
        if (cbIf == null) throw new IllegalStateException("IOperateCallback not found");
        return Proxy.newProxyInstance(cbIf.getClassLoader(), new Class<?>[]{cbIf},
                (proxy, method, a) -> {
                    if ("onResult".equals(method.getName()) && a != null && a.length >= 2) {
                        int code = a[0] instanceof Number ? ((Number) a[0]).intValue() : -1;
                        Log.i("forward summary: sendMsg result=" + code + " msg=" + a[1]);
                        if (done != null) done.countDown();
                    }
                    return null;
                });
    }

    /**
     * 给每个目标/每条记录一份独立的 MsgElement 副本:native 发送过程会改写元素上的状态字段,
     * 共用同一份对象并发发往多个目标时会互相踩踏。
     */
    private static List<Object> copyElements(List<Object> src) {
        try {
            List<Object> out = new ArrayList<>(src.size());
            for (Object el : src) out.add(deepCopy(el));
            return out;
        } catch (Throwable t) {
            Log.i("forward summary: copy elements failed, use originals: " + t);
            return new ArrayList<>(src);
        }
    }

    private static Object deepCopy(Object o) throws Exception {
        Class<?> c = o.getClass();
        java.lang.reflect.Constructor<?> ctor = c.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object copy = ctor.newInstance();
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                Object v = f.get(o);
                if (v != null && v.getClass().getName().startsWith("com.tencent.qqnt.kernel")) {
                    v = deepCopy(v);
                }
                f.set(copy, v);
            }
        }
        return copy;
    }

    private static Class<?> loadClass(String name) {
        Class<?> c = null;
        if (hostCl != null) c = XposedHelpers.findClassIfExists(name, hostCl);
        if (c == null && HookEntry.baseCl != null) {
            c = XposedHelpers.findClassIfExists(name, HookEntry.baseCl);
        }
        if (c == null) {
            try {
                c = Class.forName(name);
            } catch (Throwable ignored) {
            }
        }
        return c;
    }

    private static Object fieldOrGetter(Object o, String name) {
        if (o == null) return null;
        try {
            return XposedHelpers.getObjectField(o, name);
        } catch (Throwable ignored) {
        }
        try {
            String cap = Character.toUpperCase(name.charAt(0)) + name.substring(1);
            return XposedHelpers.callMethod(o, "get" + cap);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object safeField(Object o, String name) {
        try {
            return XposedHelpers.getObjectField(o, name);
        } catch (Throwable t) {
            return "?";
        }
    }

    private static void setField(Object o, String name, Object value) {
        try {
            Field f = o.getClass().getField(name);
            f.set(o, value);
        } catch (Throwable t) {
            try {
                XposedHelpers.setObjectField(o, name, value);
            } catch (Throwable t2) {
                Log.i("forward summary: set " + name + " failed: " + t2);
            }
        }
    }
}
