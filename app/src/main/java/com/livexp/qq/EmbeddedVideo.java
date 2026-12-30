package com.livexp.qq;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class EmbeddedVideo {
    private static final Object CACHE_PUBLISH_LOCK = new Object();

    private EmbeddedVideo() {}

    /**
     * 从动态照片 JPEG 里定位内嵌视频并拷到缓存:
     * 1) 旧版 XMP MicroVideoOffset(视频在文件尾,起点=文件大小-offset)
     * 2) 新版 XMP Container:Directory 中声明的视频长度
     * 3) 三星尾部 MotionPhoto_Data 标记
     * 4) 扫描文件内合法的 ftyp box
     */
    static File extract(File in, File cacheDir) throws IOException {
        in = in.getCanonicalFile();
        long modified = in.lastModified();
        long size = in.length();
        if (size < 1024) throw new IOException("source missing");
        long start = -1;
        try (RandomAccessFile raf = new RandomAccessFile(in, "r")) {
            int headLen = (int) Math.min(size, 128 * 1024);
            byte[] head = new byte[headLen];
            raf.readFully(head);
            String headStr = new String(head, StandardCharsets.ISO_8859_1);
            // 1) 旧版 XMP MicroVideoOffset:视频在文件尾,起点=文件大小-offset
            Matcher m = Pattern.compile("MicroVideoOffset=\"(\\d+)\"").matcher(headStr);
            if (m.find()) {
                long candidate = size - parseLength(m.group(1));
                if (isMp4BoxStart(raf, candidate, size)) {
                    start = candidate;
                } else if (isMp4BoxStart(raf, candidate - 8, size)) {
                    start = candidate - 8;
                }
            }
            // 2) 新版 XMP Container:Directory:video/mp4 条目声明视频长度(OPPO/Google 风格),
            //    起点=文件大小-Length。JPEG 数据里可能恰好出现假 ftyp 字样,优先按声明精确定位
            if (start <= 0) {
                Matcher item = Pattern.compile("<Container:Item\\b[^>]*>").matcher(headStr);
                while (item.find()) {
                    String tag = item.group();
                    if (!tag.contains("video/mp4")) continue;
                    Matcher len = Pattern.compile("Item:Length=\"(\\d+)\"").matcher(tag);
                    if (!len.find()) continue;
                    long vlen = parseLength(len.group(1));
                    long cand = size - vlen;
                    if (vlen > 1024 && cand > 0 && isMp4BoxStart(raf, cand, size)) {
                        start = cand;
                        break;
                    }
                }
            }
            // 3) 三星尾部 MotionPhoto_Data 标记
            if (start <= 0) {
                long tailLen = Math.min(size, 4096);
                byte[] tail = new byte[(int) tailLen];
                raf.seek(size - tailLen);
                raf.readFully(tail);
                int idx = indexOf(tail, "MotionPhoto_Data".getBytes(StandardCharsets.ISO_8859_1));
                if (idx >= 0) {
                    start = size - tailLen + idx + "MotionPhoto_Data".length();
                    if (!isMp4BoxStart(raf, start, size) && isMp4BoxStart(raf, start - 8, size)) {
                        start -= 8;
                    }
                }
            }
        }
        if (start <= 0 || start >= size - 64) start = findFtypStart(in, size);
        if (start <= 0 || start >= size - 64) throw new IOException("no embedded video");
        if (!cacheDir.isDirectory() && !cacheDir.mkdirs() && !cacheDir.isDirectory()) {
            throw new IOException("cache dir failed");
        }
        long videoLength = size - start;
        String sourceVersion = in.getPath() + '\0' + size + ':' + modified + ':' + start;
        UUID cacheKey = UUID.nameUUIDFromBytes(sourceVersion.getBytes(StandardCharsets.UTF_8));
        File out = new File(cacheDir, cacheKey + ".mp4");
        if (out.isFile() && out.length() == videoLength) return out;

        File temporary = File.createTempFile("extract-", ".tmp", cacheDir);
        try {
            try (RandomAccessFile raf = new RandomAccessFile(in, "r");
                 FileOutputStream stream = new FileOutputStream(temporary)) {
                raf.seek(start);
                byte[] buffer = new byte[256 * 1024];
                long remaining = videoLength;
                while (remaining > 0) {
                    int count = (int) Math.min(buffer.length, remaining);
                    raf.readFully(buffer, 0, count);
                    stream.write(buffer, 0, count);
                    remaining -= count;
                }
            }
            if (in.length() != size || in.lastModified() != modified) {
                throw new IOException("source changed during extraction");
            }
            // 同目录原子移动，播放和发送只能看到完整的缓存文件。
            synchronized (CACHE_PUBLISH_LOCK) {
                if (!out.isFile() || out.length() != videoLength) {
                    try {
                        Files.move(temporary.toPath(), out.toPath(),
                                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException e) {
                        // QQ 的另一进程可能已经完成了同一份提取。
                        if (!out.isFile() || out.length() != videoLength) throw e;
                    }
                }
            }
            return out;
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    private static long parseLength(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /**
     * 找第一个合法的 ftyp box(前 4 字节是 box size 且不越界),返回 box 起始偏移。
     * 跨 1MB 块扫描时 buf 前部是上一块尾部,返回偏移必须按 buf[0] 的真实文件位置换算,
     * 旧实现按本轮 seek 位置算,命中在后续块时会偏大 8 字节(靠 -8 校准兜回,但不可靠)。
     * JPEG 数据里可能存在假 ftyp 字样,除 box size 校验外还要求下一层 box 头也合法。
     */
    static long findFtypStart(File in, long size) throws IOException {
        long chunk = 1024 * 1024;
        byte[] buf = new byte[(int) chunk];
        // base = buf[0] 对应的文件偏移
        long base = 0;
        int filled = 0;
        try (RandomAccessFile raf = new RandomAccessFile(in, "r")) {
            while (base + filled < size) {
                raf.seek(base + filled);
                int n = raf.read(buf, filled, (int) chunk - filled);
                if (n <= 0) break;
                int total = filled + n;
                for (int i = 4; i + 4 <= total; i++) {
                    if (buf[i] != 'f' || buf[i + 1] != 't' || buf[i + 2] != 'y' || buf[i + 3] != 'p') continue;
                    int boxStart = i - 4;
                    long bs = ((buf[boxStart] & 0xFFL) << 24) | ((buf[boxStart + 1] & 0xFFL) << 16)
                            | ((buf[boxStart + 2] & 0xFFL) << 8) | (buf[boxStart + 3] & 0xFFL);
                    long fileBox = base + boxStart;
                    if (bs < 16 || bs > size - fileBox - 8) continue;
                    if (!isPlausibleBoxAt(raf, fileBox + bs, size)) continue;
                    return fileBox;
                }
                int carry = Math.min(16, total);
                System.arraycopy(buf, total - carry, buf, 0, carry);
                base = base + total - carry;
                filled = carry;
            }
        }
        return -1;
    }

    /** pos 处是否是 [size][ftyp] 的 MP4 box 头(给 XMP 声明长度定位用)。 */
    private static boolean isMp4BoxStart(RandomAccessFile raf, long pos, long size) {
        if (pos <= 0 || pos > size - 24) return false;
        try {
            byte[] b = new byte[8];
            raf.seek(pos);
            raf.readFully(b);
            long bs = ((b[0] & 0xFFL) << 24) | ((b[1] & 0xFFL) << 16) | ((b[2] & 0xFFL) << 8) | (b[3] & 0xFFL);
            return bs >= 16 && bs <= size - pos - 8
                    && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p'
                    && isPlausibleBoxAt(raf, pos + bs, size);
        } catch (IOException t) {
            return false;
        }
    }

    /** pos 处的 box 头(size 合法且类型是可打印 ASCII),用于排除 ftyp 假命中。 */
    private static boolean isPlausibleBoxAt(RandomAccessFile raf, long pos, long fileSize) {
        try {
            byte[] b = new byte[8];
            raf.seek(pos);
            raf.readFully(b);
            long bs = ((b[0] & 0xFFL) << 24) | ((b[1] & 0xFFL) << 16) | ((b[2] & 0xFFL) << 8) | (b[3] & 0xFFL);
            if (bs == 1) {
                bs = raf.readLong();
                if (bs < 16) return false;
            }
            if (bs != 0 && (bs < 8 || bs > fileSize - pos)) return false;
            for (int i = 4; i < 8; i++) {
                if (b[i] < 0x20 || b[i] > 0x7E) return false;
            }
            return true;
        } catch (IOException t) {
            return false;
        }
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
