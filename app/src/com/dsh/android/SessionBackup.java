package com.dsh.android;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 会话导出 / 导入（设备本地 tar.gz），不依赖 Android API，方便在 JVM 上单测。
 *
 * 归档布局（dsh-sessions-v2）：
 *   manifest.json                         元数据 {format, exportedAt, sessions, attachments, ...}
 *   sessions/&lt;project-slug&gt;/session-&lt;id&gt;/...   会话目录（跳过 session.lock / session.lock.d）
 *   storages/workspace.json               归档 / 置顶 / 顺序（如存在）
 *   attachments/v1/objects/&lt;2hex&gt;/&lt;64hex&gt;      图片对象
 *   attachments/v1/file-objects/&lt;2hex&gt;/&lt;64hex&gt;  文件对象
 *   attachments/v1/files/&lt;2hex&gt;/&lt;64hex&gt;/&lt;name&gt; 文件别名（导出时按内容写成普通文件）
 *
 * 导入同时接受 dsh-sessions-v1（无附件）与扁平旧布局 `&lt;slug&gt;/session-&lt;id&gt;/...`
 * （slug 以 `--` 开头，如 `--storage-emulated-0--/session-xxx/`），自动映射到 `sessions/` 下。
 * 附件条目按内容哈希校验，合并时只补缺失文件，不覆盖已有附件。
 *
 * 安全：只接受普通文件与目录；拒绝绝对路径、`..`、符号链接/硬链接和任何
 * 未识别的条目；先解到临时目录并校验完毕，再合并进 sessions/，合并失败回滚。
 */
final class SessionBackup {

    static final String ARCHIVE_FORMAT = "dsh-sessions-v2";
    private static final String LEGACY_ARCHIVE_FORMAT = "dsh-sessions-v1";
    static final String DEFAULT_EXPORT_DIR = "/sdcard/DSH/exports";

    private static final int BLOCK = 512;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    /** 单个导入归档解压后的总字节上限；附件也会一并导入，故放宽到 16GB。 */
    private static final long MAX_IMPORT_TOTAL_BYTES = 16L * 1024 * 1024 * 1024;
    private static final int MAX_IMPORT_ENTRIES = 200000;

    private SessionBackup() {
    }

    /** 归档内容/格式错误（调用方按 400 返回）。 */
    static final class ArchiveException extends IOException {
        ArchiveException(String message) {
            super(message);
        }
    }

    static final class ExportResult {
        String path;
        long bytes;
        int sessions;
        int files;
        int attachments;
        long attachmentBytes;
        String exportedAt;
    }

    static final class ImportResult {
        int imported;
        int skipped;
        int total;
        int attachmentsTotal;
        int attachmentsImported;
        int attachmentsSkipped;
        long attachmentBytes;
        String path;
        boolean overwrite;
        boolean workspaceRestored;
        boolean restartRequired;
        String note;
        final List<String> importedSessions = new ArrayList<String>();
        final List<String> skippedSessions = new ArrayList<String>();
    }

    /** 归档里的一个附件条目（内容寻址对象、文件对象或 files/ 别名）。 */
    private static final class AttachmentArchiveEntry {
        final String name;
        final File source;
        final boolean dir;
        final long size;

        AttachmentArchiveEntry(String name, File source, boolean dir, long size) {
            this.name = name;
            this.source = source;
            this.dir = dir;
            this.size = size;
        }
    }

    // ------------------------------------------------------------------ export

    /**
     * 把 dshHome/sessions 下的所有会话目录 + storages/workspace.json 打成 tar.gz。
     */
    static ExportResult exportSessions(File dshHome, File exportDir, String note,
                                       String appVersion, String dshVersion) throws IOException {
        if (dshHome == null || !dshHome.isDirectory()) {
            throw new IOException("DSH_HOME not found: " + dshHome);
        }
        if (exportDir == null) {
            exportDir = new File(DEFAULT_EXPORT_DIR);
        }
        if (!exportDir.isDirectory() && !exportDir.mkdirs() && !exportDir.isDirectory()) {
            throw new IOException("cannot create export dir: " + exportDir);
        }
        Date now = new Date();
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now);
        String exportedAt = iso(now);
        File out = new File(exportDir, "dsh-sessions-" + stamp + ".tar.gz");
        if (out.exists()) {
            out = new File(exportDir, "dsh-sessions-" + stamp + "-"
                    + (System.currentTimeMillis() % 1000) + ".tar.gz");
        }
        File tmp = new File(exportDir, out.getName() + ".tmp-" + Long.toHexString(System.nanoTime()));

        List<File> sessionDirs = listSessionDirs(dshHome);
        File workspace = new File(new File(dshHome, "storages"), "workspace.json");
        List<AttachmentArchiveEntry> attachments = new ArrayList<AttachmentArchiveEntry>();
        collectAttachmentEntries(dshHome, attachments);
        int attachmentCount = 0;
        long attachmentBytes = 0;
        for (AttachmentArchiveEntry attachment : attachments) {
            if (!attachment.dir) {
                attachmentCount++;
                attachmentBytes += attachment.size;
            }
        }

        int files = 0;
        try {
            OutputStream raw = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16);
            GZIPOutputStream gz = new GZIPOutputStream(raw, 1 << 16);
            try {
                String manifest = "{\n"
                        + "  \"format\": \"" + ARCHIVE_FORMAT + "\",\n"
                        + "  \"exportedAt\": \"" + json(exportedAt) + "\",\n"
                        + "  \"sessions\": " + sessionDirs.size() + ",\n"
                        + "  \"attachments\": " + attachmentCount + ",\n"
                        + "  \"attachmentBytes\": " + attachmentBytes + ",\n"
                        + "  \"appVersion\": \"" + json(appVersion == null ? "" : appVersion) + "\",\n"
                        + "  \"dshVersion\": \"" + json(dshVersion == null ? "" : dshVersion) + "\",\n"
                        + "  \"note\": \"" + json(note == null ? "" : note) + "\"\n"
                        + "}\n";
                byte[] manifestBytes = manifest.getBytes(UTF8);
                writeEntry(gz, "manifest.json", manifestBytes, now.getTime() / 1000L, '0', 0600);
                files++;

                if (workspace.isFile()) {
                    writeFileEntry(gz, "storages/workspace.json", workspace);
                    files++;
                }
                byte[] empty = new byte[0];
                writeEntry(gz, "sessions/", empty, now.getTime() / 1000L, '5', 0700);
                File sessionsRoot = new File(dshHome, "sessions");
                File[] projects = sessionsRoot.listFiles();
                if (projects != null) {
                    Arrays.sort(projects, NAME_ORDER);
                    for (File project : projects) {
                        if (!project.isDirectory() || project.getName().startsWith(".")) {
                            continue;
                        }
                        writeEntry(gz, "sessions/" + project.getName() + "/", empty,
                                now.getTime() / 1000L, '5', 0700);
                    }
                }
                for (File session : sessionDirs) {
                    String slug = session.getParentFile().getName();
                    String prefix = "sessions/" + slug + "/" + session.getName() + "/";
                    writeEntry(gz, prefix, empty, session.lastModified() / 1000L, '5', 0700);
                    int[] counts = new int[2];
                    writeSessionTree(gz, session, prefix, counts, 0);
                    files += counts[0];
                }
                for (AttachmentArchiveEntry attachment : attachments) {
                    if (attachment.dir) {
                        writeEntry(gz, attachment.name, empty, now.getTime() / 1000L, '5', 0700);
                    } else {
                        // Exported objects must still match their content hash; otherwise the
                        // archive would succeed here and then fail every import as a whole.
                        writeFileEntry(gz, attachment.name, attachment.source,
                                expectedAttachmentDigest(attachment.name));
                        files++;
                    }
                }
                // tar 结束：两个 512 字节全零块
                byte[] zero = new byte[BLOCK];
                gz.write(zero);
                gz.write(zero);
                gz.finish();
                gz.flush();
            } finally {
                try {
                    gz.close();
                } catch (Throwable ignored) {
                }
            }
            if (!tmp.renameTo(out)) {
                copyFile(tmp, out);
                tmp.delete();
            }
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
        ExportResult result = new ExportResult();
        result.path = out.getAbsolutePath();
        result.bytes = out.length();
        result.sessions = sessionDirs.size();
        result.files = files;
        result.attachments = attachmentCount;
        result.attachmentBytes = attachmentBytes;
        result.exportedAt = exportedAt;
        return result;
    }

    private static List<File> listSessionDirs(File dshHome) {
        List<File> out = new ArrayList<File>();
        File root = new File(dshHome, "sessions");
        File[] projects = root.listFiles();
        if (projects == null) {
            return out;
        }
        Arrays.sort(projects, NAME_ORDER);
        for (File project : projects) {
            if (!project.isDirectory() || project.getName().startsWith(".")) {
                continue;
            }
            File[] sessions = project.listFiles();
            if (sessions == null) {
                continue;
            }
            Arrays.sort(sessions, NAME_ORDER);
            for (File session : sessions) {
                if (session.isDirectory() && isSessionDirName(session.getName())) {
                    out.add(session);
                }
            }
            // 注：主会话目录是 session-<uuid>，子代理会话（origin=subagent）目录是裸 <uuid>，
            // isSessionDirName 两种都接受，避免导出时漏掉子代理会话。
        }
        return out;
    }

    private static final java.util.Comparator<File> NAME_ORDER = new java.util.Comparator<File>() {
        @Override
        public int compare(File a, File b) {
            return a.getName().compareTo(b.getName());
        }
    };

    private static void writeSessionTree(OutputStream out, File dir, String prefix,
                                         int[] counts, int depth) throws IOException {
        if (depth > 12) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        Arrays.sort(children, NAME_ORDER);
        for (File child : children) {
            String name = child.getName();
            // 租约锁属于导出时正在运行的进程，不能带进归档：导入后会被误判为"仍被持有"。
            if (name.equals("session.lock") || name.equals("session.lock.d")) {
                continue;
            }
            if (child.isDirectory()) {
                String childPrefix = prefix + name + "/";
                writeEntry(out, childPrefix, new byte[0], child.lastModified() / 1000L, '5', 0700);
                writeSessionTree(out, child, childPrefix, counts, depth + 1);
            } else if (child.isFile()) {
                writeFileEntry(out, prefix + name, child);
                counts[0]++;
                counts[1] += child.length();
            }
        }
    }

    /**
     * 收集附件库（attachments/v1 下的 objects / file-objects / files）中需要写入归档的条目。
     *
     * 内容寻址对象全部带上，不做“只看被会话引用的”筛选（那需要解压 zstd；代价和复杂度都更高）。
     * files/&lt;hash&gt;/&lt;name&gt; 别名在磁盘上可能是相对符号链接（P38），归档里按普通文件内容写出；
     * files 别名的文件符号链接只跟随指向附件库内部的目标，库外或损坏的跳过。
     * 附件根、objects/file-objects/files 以及哈希目录必须是真实目录，目录符号链接一律跳过。
     *
     * 不用 java.nio.file.Files：App minSdk 是 24，而 Files/Path 到 API 26 才可用。
     * 目录和文件都用 canonical path 判断是否仍在库内。
     */
    private static void collectAttachmentEntries(File dshHome, List<AttachmentArchiveEntry> out)
            throws IOException {
        String homeCanonical = dshHome.getCanonicalPath();
        String expectedRoot = new File(homeCanonical, "attachments/v1").getAbsolutePath();
        File root = new File(new File(dshHome, "attachments"), "v1");
        if (!root.isDirectory()) {
            return;
        }
        String rootCanonical = root.getCanonicalPath();
        if (!rootCanonical.equals(expectedRoot)) {
            // attachments/ 或 attachments/v1 是指向别处的符号链接，不能把 home 外的文件打进备份。
            return;
        }
        root = new File(expectedRoot);
        out.add(new AttachmentArchiveEntry("attachments/", null, true, 0));
        out.add(new AttachmentArchiveEntry("attachments/v1/", null, true, 0));
        String[] kinds = new String[]{"objects", "file-objects", "files"};
        for (String kind : kinds) {
            File kindDir = new File(root, kind);
            if (!isDirectoryInside(rootCanonical, kindDir)) {
                continue;
            }
            String kindPrefix = "attachments/v1/" + kind + "/";
            out.add(new AttachmentArchiveEntry(kindPrefix, null, true, 0));
            File[] prefixes = kindDir.listFiles();
            if (prefixes == null) {
                continue;
            }
            Arrays.sort(prefixes, NAME_ORDER);
            for (File prefix : prefixes) {
                String prefixName = prefix.getName();
                if (!isHex2(prefixName) || !isDirectoryInside(rootCanonical, prefix)) {
                    continue;
                }
                String prefixPath = kindPrefix + prefixName + "/";
                out.add(new AttachmentArchiveEntry(prefixPath, null, true, 0));
                if (kind.equals("files")) {
                    File[] hashes = prefix.listFiles();
                    if (hashes == null) {
                        continue;
                    }
                    Arrays.sort(hashes, NAME_ORDER);
                    for (File hashDir : hashes) {
                        String hash = hashDir.getName();
                        if (!isHex64(hash) || !prefixName.equals(hash.substring(0, 2))
                                || !isDirectoryInside(rootCanonical, hashDir)) {
                            continue;
                        }
                        String hashPath = prefixPath + hash + "/";
                        out.add(new AttachmentArchiveEntry(hashPath, null, true, 0));
                        File[] aliases = hashDir.listFiles();
                        if (aliases == null) {
                            continue;
                        }
                        Arrays.sort(aliases, NAME_ORDER);
                        for (File alias : aliases) {
                            String name = alias.getName();
                            if (!alias.isFile() || !isSafeAttachmentName(name)
                                    || !isInside(rootCanonical, alias)) {
                                continue;
                            }
                            out.add(new AttachmentArchiveEntry(hashPath + name, alias, false,
                                    alias.length()));
                        }
                    }
                } else {
                    File[] objects = prefix.listFiles();
                    if (objects == null) {
                        continue;
                    }
                    Arrays.sort(objects, NAME_ORDER);
                    for (File object : objects) {
                        String hash = object.getName();
                        if (!object.isFile() || !isHex64(hash)
                                || !prefixName.equals(hash.substring(0, 2))
                                || !isInside(rootCanonical, object)) {
                            continue;
                        }
                        out.add(new AttachmentArchiveEntry(prefixPath + hash, object, false,
                                object.length()));
                    }
                }
            }
        }
        if (out.size() == 2) {
            // 附件库为空：没有必要往归档里塞两个空目录。
            out.clear();
        }
    }

    private static boolean isHex2(String value) {
        return value != null && value.length() == 2
                && isLowerHex(value.charAt(0)) && isLowerHex(value.charAt(1));
    }

    private static boolean isHex64(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            if (!isLowerHex(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isLowerHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
    }

    private static boolean isSafeAttachmentName(String name) {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")) {
            return false;
        }
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            return false;
        }
        return name.getBytes(UTF8).length <= 255;
    }

    /** 符号链接解析后必须仍在附件库内，避免把库外文件随会话导出。 */
    private static boolean isInside(String rootCanonical, File file) {
        try {
            String path = file.getCanonicalPath();
            return path.startsWith(rootCanonical + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    /** 目录必须是 root 下的真实目录（不经过任何目录符号链接）；不用 API 26 的 Files。 */
    private static boolean isDirectoryInside(String rootCanonical, File dir) {
        if (!dir.isDirectory()) {
            return false;
        }
        try {
            String canonical = dir.getCanonicalPath();
            return canonical.equals(dir.getAbsolutePath())
                    && canonical.startsWith(rootCanonical + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private static void writeFileEntry(OutputStream out, String name, File file) throws IOException {
        writeFileEntry(out, name, file, null);
    }

    private static void writeFileEntry(OutputStream out, String name, File file, String expectedSha256)
            throws IOException {
        long size = file.length();
        long mtime = file.lastModified() / 1000L;
        byte[] header = header(name, size, mtime, '0', 0600);
        out.write(header);
        MessageDigest digest = expectedSha256 == null ? null : newSha256();
        InputStream in = new BufferedInputStream(new FileInputStream(file), 1 << 16);
        try {
            byte[] buf = new byte[1 << 16];
            long written = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (digest != null) {
                    digest.update(buf, 0, n);
                }
                written += n;
            }
            if (written != size) {
                throw new IOException("file changed while exporting: " + file);
            }
        } finally {
            in.close();
        }
        if (digest != null) {
            String actual = hexLower(digest.digest());
            if (!expectedSha256.equals(actual)) {
                throw new IOException("attachment content does not match its hash while exporting: "
                        + name);
            }
        }
        int pad = (int) ((BLOCK - (size % BLOCK)) % BLOCK);
        if (pad > 0) {
            out.write(new byte[pad]);
        }
    }

    private static MessageDigest newSha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static void writeEntry(OutputStream out, String name, byte[] data,
                                   long mtime, char type, int mode) throws IOException {
        out.write(header(name, data.length, mtime, type, mode));
        if (data.length > 0) {
            out.write(data);
            int pad = (BLOCK - (data.length % BLOCK)) % BLOCK;
            if (pad > 0) {
                out.write(new byte[pad]);
            }
        }
    }

    private static byte[] header(String name, long size, long mtime, char type, int mode)
            throws IOException {
        byte[] nameBytes = name.getBytes(UTF8);
        if (nameBytes.length <= 100) {
            return buildHeader(nameBytes, size, mtime, type, mode);
        }
        // GNU LongLink：长名字放在前一个 'L' 条目里，真实头里写截断名。
        byte[] longData = new byte[nameBytes.length + 1];
        System.arraycopy(nameBytes, 0, longData, 0, nameBytes.length);
        longData[nameBytes.length] = 0;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeSimpleTarEntry(out, "././@LongLink", longData, 0L, 'L', 0644);
        byte[] shortName = new byte[100];
        System.arraycopy(nameBytes, 0, shortName, 0, 100);
        out.write(buildHeader(shortName, size, mtime, type, mode));
        return out.toByteArray();
    }

    private static void writeSimpleTarEntry(ByteArrayOutputStream out, String name, byte[] data,
                                            long mtime, char type, int mode) throws IOException {
        byte[] h = buildHeader(name.getBytes(UTF8), data.length, mtime, type, mode);
        out.write(h);
        out.write(data);
        int pad = (BLOCK - (data.length % BLOCK)) % BLOCK;
        if (pad > 0) {
            out.write(new byte[pad]);
        }
    }

    private static byte[] buildHeader(byte[] nameBytes, long size, long mtime,
                                      char type, int mode) throws IOException {
        byte[] h = new byte[BLOCK];
        System.arraycopy(nameBytes, 0, h, 0, Math.min(100, nameBytes.length));
        putOctal(h, 100, 8, mode & 07777);
        putOctal(h, 108, 8, 0);
        putOctal(h, 116, 8, 0);
        putNumber(h, 124, 12, size);
        putNumber(h, 136, 12, Math.max(0L, mtime));
        Arrays.fill(h, 148, 156, (byte) ' ');
        h[156] = (byte) type;
        // linkname 空
        h[257] = 'u'; h[258] = 's'; h[259] = 't'; h[260] = 'a'; h[261] = 'r'; h[262] = 0;
        h[263] = '0'; h[264] = '0';
        // uname/gname 留空
        putOctal(h, 329, 8, 0);
        putOctal(h, 337, 8, 0);
        int sum = 0;
        for (int i = 0; i < BLOCK; i++) {
            sum += h[i] & 0xFF;
        }
        putOctal(h, 148, 7, sum);
        h[155] = ' ';
        return h;
    }

    private static void putOctal(byte[] buf, int off, int len, long value) {
        String s = Long.toOctalString(Math.max(0L, value));
        int digits = len - 1;
        for (int i = 0; i < digits; i++) {
            buf[off + i] = (byte) '0';
        }
        for (int i = 0; i < s.length() && i < digits; i++) {
            buf[off + digits - s.length() + i] = (byte) s.charAt(i);
        }
        buf[off + len - 1] = 0;
    }

    /** tar 数字字段：能放进八进制就写八进制，超过 8GiB 时写 GNU base-256。 */
    private static void putNumber(byte[] buf, int off, int len, long value) {
        long maxOctal = (1L << (3 * (len - 1))) - 1;
        if (value >= 0 && value <= maxOctal) {
            putOctal(buf, off, len, value);
            return;
        }
        for (int i = 0; i < len; i++) {
            buf[off + i] = 0;
        }
        buf[off] = (byte) 0x80;
        long v = value;
        for (int i = len - 1; i > 0; i--) {
            buf[off + i] = (byte) (v & 0xFF);
            v >>>= 8;
        }
    }

    // ------------------------------------------------------------------ import

    static File latestExport(File exportDir) {
        if (exportDir == null || !exportDir.isDirectory()) {
            return null;
        }
        File[] files = exportDir.listFiles();
        if (files == null) {
            return null;
        }
        File newest = null;
        for (File f : files) {
            String n = f.getName();
            if (!f.isFile() || !(n.startsWith("dsh-sessions-") && n.endsWith(".tar.gz"))) {
                continue;
            }
            if (newest == null || f.lastModified() > newest.lastModified()) {
                newest = f;
            }
        }
        return newest;
    }

    static ImportResult importSessions(File dshHome, String archivePath, boolean overwrite)
            throws IOException {
        if (dshHome == null || !dshHome.isDirectory()) {
            throw new IOException("DSH_HOME not found: " + dshHome);
        }
        File archive = null;
        if (archivePath == null || archivePath.trim().isEmpty()) {
            archive = latestExport(new File(DEFAULT_EXPORT_DIR));
            if (archive == null) {
                throw new ArchiveException("missing 'path' and no export found in " + DEFAULT_EXPORT_DIR);
            }
        } else {
            archive = new File(archivePath);
        }
        if (!archive.isAbsolute()) {
            throw new ArchiveException("'path' must be absolute: " + archivePath);
        }
        if (!archive.isFile()) {
            throw new ArchiveException("archive not found: " + archive.getAbsolutePath());
        }
        String lower = archive.getName().toLowerCase(Locale.US);
        if (!lower.endsWith(".tar.gz") && !lower.endsWith(".tgz")) {
            throw new ArchiveException("unsupported archive type (expected .tar.gz / .tgz): "
                    + archive.getName());
        }

        File tempRoot = new File(new File(dshHome, "tmp"),
                "session-import-" + Long.toHexString(System.nanoTime()) + "-" + System.currentTimeMillis());
        File staging = new File(tempRoot, "stage");
        File rollback = new File(tempRoot, "rollback");
        if (!staging.mkdirs() && !staging.isDirectory()) {
            throw new IOException("cannot create staging dir: " + staging);
        }
        if (!rollback.mkdirs() && !rollback.isDirectory()) {
            throw new IOException("cannot create rollback dir: " + rollback);
        }

        ImportResult result = new ImportResult();
        result.path = archive.getAbsolutePath();
        result.overwrite = overwrite;

        boolean workspaceChanged = false;
        File workspaceDest = new File(new File(dshHome, "storages"), "workspace.json");
        byte[] oldWorkspace = null;
        boolean oldWorkspaceExisted = false;
        List<File[]> movedOld = new ArrayList<File[]>();
        List<File> added = new ArrayList<File>();
        List<File> addedAttachments = new ArrayList<File>();

        try {
            extractAndValidate(archive, staging);

            File manifest = new File(staging, "manifest.json");
            if (manifest.isFile()) {
                String text = new String(readSmall(manifest, 1 << 20), UTF8);
                if (!text.contains(ARCHIVE_FORMAT) && !text.contains(LEGACY_ARCHIVE_FORMAT)) {
                    throw new ArchiveException("unsupported manifest (expected format "
                            + ARCHIVE_FORMAT + " or " + LEGACY_ARCHIVE_FORMAT + ")");
                }
            }

            List<File> stagedSessions = new ArrayList<File>();
            File stagedSessionsRoot = new File(staging, "sessions");
            File[] slugs = stagedSessionsRoot.listFiles();
            if (slugs != null) {
                Arrays.sort(slugs, NAME_ORDER);
                for (File slugDir : slugs) {
                    if (!slugDir.isDirectory() || !isValidSlug(slugDir.getName())) {
                        continue;
                    }
                    File[] sessions = slugDir.listFiles();
                    if (sessions == null) {
                        continue;
                    }
                    Arrays.sort(sessions, NAME_ORDER);
                    for (File s : sessions) {
                        if (s.isDirectory() && isSessionDirName(s.getName())) {
                            stagedSessions.add(s);
                        }
                    }
                }
            }
            result.total = stagedSessions.size();
            List<File> stagedAttachments = new ArrayList<File>();
            collectStagedAttachmentFiles(new File(staging, "attachments/v1"), stagedAttachments);
            result.attachmentsTotal = stagedAttachments.size();
            File wsStaged = new File(new File(staging, "storages"), "workspace.json");
            boolean hasWorkspace = wsStaged.isFile();
            if (result.total == 0 && !hasWorkspace && stagedAttachments.isEmpty()) {
                throw new ArchiveException("archive contains no sessions, attachments or workspace.json");
            }

            File targetSessions = new File(dshHome, "sessions");
            if (!targetSessions.isDirectory() && !targetSessions.mkdirs()
                    && !targetSessions.isDirectory()) {
                throw new IOException("cannot create sessions dir: " + targetSessions);
            }

            for (File staged : stagedSessions) {
                File slugDir = staged.getParentFile();
                String slug = slugDir.getName();
                String name = staged.getName();
                String label = slug + "/" + name;
                File destParent = new File(targetSessions, slug);
                File dest = new File(destParent, name);
                if (dest.exists()) {
                    if (!overwrite) {
                        result.skipped++;
                        result.skippedSessions.add(label);
                        continue;
                    }
                    File rb = new File(rollback, label.replace("/", "__"));
                    rb.getParentFile().mkdirs();
                    moveTree(dest, rb);
                    movedOld.add(new File[]{dest, rb});
                }
                if (!destParent.isDirectory() && !destParent.mkdirs()
                        && !destParent.isDirectory()) {
                    throw new IOException("cannot create " + destParent);
                }
                moveTree(staged, dest);
                added.add(dest);
                fixPermissions(dest);
                result.imported++;
                result.importedSessions.add(label);
            }

            if (hasWorkspace) {
                byte[] wsBytes = readSmall(wsStaged, 64 << 20);
                validateWorkspaceJson(wsBytes);
                oldWorkspaceExisted = workspaceDest.isFile();
                if (oldWorkspaceExisted) {
                    oldWorkspace = readSmall(workspaceDest, 64 << 20);
                }
                writeAtomic(workspaceDest, wsBytes);
                workspaceChanged = true;
                result.workspaceRestored = true;
            }

            // 附件是内容寻址的。只补缺失文件，不覆盖已有文件，因此回滚时只需删掉本次新增的文件。
            mergeStagedAttachments(dshHome, staging, stagedAttachments, result, addedAttachments);
        } catch (Throwable failure) {
            // 回滚：删新导入的、把覆盖前的旧目录挪回去、还原 workspace.json
            for (File dir : added) {
                deleteRecursive(dir);
            }
            for (File file : addedAttachments) {
                deleteRecursive(file);
            }
            for (File[] pair : movedOld) {
                try {
                    if (!pair[0].exists()) {
                        pair[0].getParentFile().mkdirs();
                        moveTree(pair[1], pair[0]);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (workspaceChanged) {
                try {
                    if (oldWorkspaceExisted) {
                        writeAtomic(workspaceDest, oldWorkspace);
                    } else {
                        workspaceDest.delete();
                    }
                } catch (Throwable ignored) {
                }
            }
            deleteRecursive(tempRoot);
            if (failure instanceof IOException) {
                throw (IOException) failure;
            }
            throw new IOException("import failed: " + failure, failure);
        }

        deleteRecursive(tempRoot);
        result.restartRequired = result.workspaceRestored;
        result.note = result.workspaceRestored
                ? "会话文件已写盘，harness 的会话列表按需扫盘，新会话无需重启即可出现；"
                + "storages/workspace.json（归档/置顶/顺序）由运行中的 workspace 注册表在内存持有，"
                + "重启 harness 后完整生效（本接口不会主动重启）。"
                : "会话文件已写盘；harness 的会话列表按需扫盘，通常无需重启即可看到新会话。";
        if (result.attachmentsImported > 0) {
            result.note = result.note + " 另合并了 " + result.attachmentsImported + " 个附件文件。";
        }
        return result;
    }

    private static void collectStagedAttachmentFiles(File dir, List<File> out) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        Arrays.sort(children, NAME_ORDER);
        for (File child : children) {
            if (child.isDirectory()) {
                collectStagedAttachmentFiles(child, out);
            } else if (child.isFile()) {
                out.add(child);
            }
        }
    }

    /**
     * 把 staging 里的附件文件合并进 DSH_HOME 的附件库。
     *
     * 附件是内容寻址的，但 files/&lt;hash&gt;/&lt;name&gt; 是别名；不覆盖已有文件，只补缺失的。
     * 归档内容在 extractAndValidate 阶段已经按路径哈希校验过。
     */
    private static void mergeStagedAttachments(File dshHome, File staging, List<File> staged,
                                               ImportResult result, List<File> added) throws IOException {
        String root = staging.getCanonicalPath() + File.separator;
        String homeCanonical = dshHome.getCanonicalPath();
        for (File file : staged) {
            String path = file.getCanonicalPath();
            if (!path.startsWith(root)) {
                throw new IOException("attachment staging path escaped: " + file);
            }
            String rel = path.substring(root.length());
            File target = new File(dshHome, rel);
            if (target.exists()) {
                if (!target.isFile()) {
                    throw new IOException("attachment target is not a regular file: " + rel);
                }
                result.attachmentsSkipped++;
                continue;
            }
            // 目标 home 里若已有符号链接目录，FileOutputStream 会跟随它写到库外。
            // 这里要求目标的每个路径分量都是 home 下的真实路径，不做任何链接跟随。
            String expected = new File(homeCanonical, rel).getAbsolutePath();
            if (!expected.equals(target.getCanonicalPath())) {
                throw new IOException("attachment target escapes DSH_HOME: " + rel);
            }
            ensurePrivateDirs(target.getParentFile());
            if (!file.renameTo(target)) {
                try {
                    copyFile(file, target);
                } catch (IOException e) {
                    // 复制中途失败可能留下半截文件；不能把坏对象留在附件库里。
                    target.delete();
                    throw e;
                }
                file.delete();
            }
            fixFileMode(target);
            added.add(target);
            result.attachmentsImported++;
            result.attachmentBytes += target.length();
        }
    }

    private static void ensurePrivateDirs(File dir) throws IOException {
        if (dir == null || dir.isDirectory()) {
            return;
        }
        File parent = dir.getParentFile();
        if (parent != null) {
            ensurePrivateDirs(parent);
        }
        if (!dir.mkdir() && !dir.isDirectory()) {
            throw new IOException("cannot create " + dir);
        }
        dir.setReadable(true, true);
        dir.setWritable(true, true);
        dir.setExecutable(true, true);
    }

    private static void validateWorkspaceJson(byte[] bytes) throws ArchiveException {
        String text = new String(bytes, UTF8).trim();
        if (text.isEmpty() || !text.startsWith("{") || !text.endsWith("}")) {
            throw new ArchiveException("invalid storages/workspace.json (not a JSON object)");
        }
    }

    /**
     * 解压 tar.gz 到 staging，只接受白名单条目，其他一律拒绝（ArchiveException）。
     * 返回映射后的条目集合。
     */
    private static void extractAndValidate(File archive, File staging) throws IOException {
        InputStream raw = new FileInputStream(archive);
        GZIPInputStream gz = new GZIPInputStream(new BufferedInputStream(raw, 1 << 16), 1 << 16);
        try {
            String longName = null;
            String paxPath = null;
            byte[] block = new byte[BLOCK];
            Set<String> seen = new HashSet<String>();
            long totalBytes = 0;
            int entries = 0;
            while (true) {
                if (!readBlock(gz, block)) {
                    break;
                }
                if (isEmpty(block)) {
                    // 结束块；后面可能还有填充零块，读不到数据就停
                    break;
                }
                long size = number(block, 124, 12);
                if (size < 0) {
                    throw new ArchiveException("negative entry size");
                }
                char type = (char) (block[156] & 0xFF);
                String rawName = string(block, 0, 100);
                String prefix = string(block, 345, 155);
                String name = rawName;
                if (prefix.length() > 0 && !name.startsWith("/")) {
                    name = prefix + "/" + name;
                }
                if (longName != null) {
                    name = longName;
                    longName = null;
                }
                if (paxPath != null) {
                    name = paxPath;
                    paxPath = null;
                }

                if (type == 'L') {
                    byte[] data = readData(gz, size);
                    longName = trimNul(data);
                    continue;
                }
                if (type == 'K') {
                    skipData(gz, size);
                    continue;
                }
                if (type == 'x' || type == 'g') {
                    byte[] data = readData(gz, size);
                    if (type == 'x') {
                        String p = parsePaxPath(data);
                        if (p != null) {
                            paxPath = p;
                        }
                    }
                    continue;
                }
                if (type == '1' || type == '2') {
                    throw new ArchiveException("archive entry is a link, refused: " + name);
                }
                if (type != '0' && type != '7' && type != 0 && type != '5') {
                    throw new ArchiveException("unsupported tar entry type '" + type + "': " + name);
                }
                entries++;
                if (entries > MAX_IMPORT_ENTRIES) {
                    throw new ArchiveException("archive has too many entries");
                }
                boolean isDir = type == '5' || name.endsWith("/");
                String norm = normalizeMember(name);
                if (norm.isEmpty()) {
                    if (isDir) {
                        skipData(gz, size);
                        continue;
                    }
                    throw new ArchiveException("empty archive entry name");
                }
                if (isSessionLockPath(norm)) {
                    // 导出跳过 session.lock / session.lock.d；导入同样剥离，避免旧归档把锁带进来。
                    skipData(gz, size);
                    continue;
                }
                String mapped = mapEntry(norm, isDir);
                if (!seen.add(mapped)) {
                    throw new ArchiveException("duplicate archive entry: " + norm);
                }
                File target = new File(staging, mapped);
                String stageRoot = staging.getCanonicalPath();
                String targetPath = target.getCanonicalPath();
                if (!targetPath.equals(stageRoot)
                        && !targetPath.startsWith(stageRoot + File.separator)) {
                    throw new ArchiveException("archive entry escapes staging dir: " + norm);
                }
                if (isDir) {
                    if (!target.isDirectory() && !target.mkdirs() && !target.isDirectory()) {
                        throw new IOException("mkdirs failed: " + target);
                    }
                    skipData(gz, size);
                    continue;
                }
                if (size > MAX_IMPORT_TOTAL_BYTES - totalBytes) {
                    throw new ArchiveException("archive expands beyond the import size limit");
                }
                totalBytes += size;
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()
                        && !parent.isDirectory()) {
                    throw new IOException("mkdirs failed: " + parent);
                }
                String expectedAttachment = expectedAttachmentDigest(mapped);
                MessageDigest digest = null;
                if (expectedAttachment != null) {
                    try {
                        digest = MessageDigest.getInstance("SHA-256");
                    } catch (NoSuchAlgorithmException e) {
                        throw new IOException("SHA-256 unavailable", e);
                    }
                }
                copyData(gz, target, size, digest);
                if (digest != null) {
                    String actual = hexLower(digest.digest());
                    if (!expectedAttachment.equals(actual)) {
                        throw new ArchiveException(
                                "attachment content does not match its hash: " + norm);
                    }
                }
                fixFileMode(target);
            }
        } finally {
            try {
                gz.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isSessionLockPath(String normalized) {
        for (String part : normalized.split("/")) {
            if (part.equals("session.lock") || part.equals("session.lock.d")) {
                return true;
            }
        }
        return false;
    }

    /** 规范化并校验成员名字；拒绝绝对路径、..、反斜杠、NUL 和空段。 */
    private static String normalizeMember(String raw) throws ArchiveException {
        if (raw == null) {
            throw new ArchiveException("missing entry name");
        }
        if (raw.indexOf('\0') >= 0 || raw.indexOf('\\') >= 0) {
            throw new ArchiveException("illegal character in archive entry: " + raw);
        }
        String name = raw;
        while (name.startsWith("./")) {
            name = name.substring(2);
        }
        if (name.startsWith("/")) {
            throw new ArchiveException("absolute path in archive refused: " + raw);
        }
        boolean trailing = name.endsWith("/");
        if (trailing) {
            name = name.substring(0, name.length() - 1);
        }
        if (name.isEmpty() || name.equals(".")) {
            return "";
        }
        String[] segs = name.split("/", -1);
        StringBuilder sb = new StringBuilder();
        for (String seg : segs) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                throw new ArchiveException("unsafe path in archive refused: " + raw);
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(seg);
        }
        String out = sb.toString();
        return trailing ? out + "/" : out;
    }

    /** 白名单校验并映射到 staging 内相对路径。 */
    private static String mapEntry(String normalized, boolean isDir) throws ArchiveException {
        boolean trailing = normalized.endsWith("/");
        String body = trailing ? normalized.substring(0, normalized.length() - 1) : normalized;
        String[] segs = body.split("/", -1);
        if (segs[0].equals("attachments")) {
            return mapAttachmentEntry(segs, isDir, body, normalized);
        }
        if (segs.length == 1) {
            if (!isDir && segs[0].equals("manifest.json")) {
                return body;
            }
            if (isDir && segs[0].equals("sessions")) {
                return "sessions/";
            }
            if (isDir && segs[0].equals("storages")) {
                return "storages/";
            }
            if (isDir && segs[0].startsWith("--")) {
                requireSlug(segs[0], normalized);
                return "sessions/" + body + "/";
            }
            throw new ArchiveException("unexpected archive entry: " + normalized);
        }
        if (segs.length == 2 && segs[0].equals("storages")) {
            if (!isDir && segs[1].equals("workspace.json")) {
                return body;
            }
            throw new ArchiveException("unexpected archive entry: " + normalized);
        }
        if (segs[0].equals("sessions")) {
            if (segs.length == 2) {
                requireSlug(segs[1], normalized);
                if (!isDir) {
                    throw new ArchiveException("unexpected file in sessions root: " + normalized);
                }
                return body;
            }
            requireSlug(segs[1], normalized);
            if (!isSessionDirName(segs[2])) {
                throw new ArchiveException("not a session directory: " + normalized);
            }
            if (segs.length == 3 && !isDir) {
                throw new ArchiveException("unexpected file where session dir expected: " + normalized);
            }
            return body;
        }
        // 旧扁平布局：<slug>/session-<id>/...，slug 必须是 -- 开头（如 --storage-emulated-0--）
        if (segs.length == 1 && isDir && segs[0].startsWith("--")) {
            requireSlug(segs[0], normalized);
            return "sessions/" + body + "/";
        }
        if (segs.length >= 2 && segs[0].startsWith("--")) {
            requireSlug(segs[0], normalized);
            if (!isSessionDirName(segs[1])) {
                throw new ArchiveException("unexpected archive entry: " + normalized);
            }
            if (segs.length == 2 && !isDir) {
                throw new ArchiveException("unexpected file where session dir expected: " + normalized);
            }
            return "sessions/" + body;
        }
        throw new ArchiveException("unexpected archive entry: " + normalized);
    }

    /**
     * 附件白名单：attachments/v1/{objects,file-objects}/&lt;2hex&gt;/&lt;64hex&gt;
     * 以及 attachments/v1/files/&lt;2hex&gt;/&lt;64hex&gt;/&lt;name&gt;。
     * 目录条目仅接受这些结构与正确的两位前缀、哈希段。
     */
    private static String mapAttachmentEntry(String[] segs, boolean isDir, String body, String normalized)
            throws ArchiveException {
        if (segs.length == 1) {
            if (!isDir) {
                throw new ArchiveException("unexpected attachment file: " + normalized);
            }
            return "attachments/";
        }
        if (!segs[1].equals("v1")) {
            throw new ArchiveException("unexpected archive entry: " + normalized);
        }
        if (segs.length == 2) {
            if (!isDir) {
                throw new ArchiveException("unexpected attachment file: " + normalized);
            }
            return body + "/";
        }
        String kind = segs[2];
        boolean objectKind = kind.equals("objects") || kind.equals("file-objects");
        boolean filesKind = kind.equals("files");
        if (!objectKind && !filesKind) {
            throw new ArchiveException("unexpected archive entry: " + normalized);
        }
        if (segs.length == 3) {
            if (!isDir) {
                throw new ArchiveException("unexpected attachment file: " + normalized);
            }
            return body + "/";
        }
        if (!isHex2(segs[3])) {
            throw new ArchiveException("unsafe attachment prefix: " + normalized);
        }
        if (objectKind) {
            if (segs.length == 4) {
                if (!isDir) {
                    throw new ArchiveException("unexpected attachment file: " + normalized);
                }
                return body + "/";
            }
            if (segs.length == 5) {
                if (isDir) {
                    throw new ArchiveException("unexpected attachment directory: " + normalized);
                }
                requireAttachmentHash(segs[3], segs[4], normalized);
                return body;
            }
            throw new ArchiveException("unexpected archive entry: " + normalized);
        }
        // files/<2hex>/<64hex>[/<name>]
        if (segs.length == 4) {
            if (!isDir) {
                throw new ArchiveException("unexpected attachment file: " + normalized);
            }
            return body + "/";
        }
        requireAttachmentHash(segs[3], segs[4], normalized);
        if (segs.length == 5) {
            if (!isDir) {
                throw new ArchiveException("unexpected attachment file: " + normalized);
            }
            return body + "/";
        }
        if (segs.length == 6) {
            if (isDir) {
                throw new ArchiveException("unexpected attachment directory: " + normalized);
            }
            if (!isSafeAttachmentName(segs[5])) {
                throw new ArchiveException("unsafe attachment file name: " + normalized);
            }
            return body;
        }
        throw new ArchiveException("unexpected archive entry: " + normalized);
    }

    private static void requireAttachmentHash(String prefix, String hash, String entry)
            throws ArchiveException {
        if (!isHex2(prefix) || !isHex64(hash) || !prefix.equals(hash.substring(0, 2))) {
            throw new ArchiveException("unsafe attachment hash path: " + entry);
        }
    }

    private static void requireSlug(String slug, String entry) throws ArchiveException {
        if (!isValidSlug(slug)) {
            throw new ArchiveException("unsafe project slug in archive: " + entry);
        }
    }

    private static boolean isValidSlug(String slug) {
        if (slug == null || slug.isEmpty() || slug.length() > 200
                || slug.startsWith(".") || slug.equals(".") || slug.equals("..")) {
            return false;
        }
        for (int i = 0; i < slug.length(); i++) {
            char c = slug.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) {
                return false;
            }
        }
        return !slug.contains("..");
    }

    /**
     * 会话目录名：主会话是 `session-<uuid>`，subagent 会话是裸 `<uuid>`。
     * 只做字符集与长度校验（不接受隐藏名或 `..`）。
     */
    private static boolean isSessionDirName(String name) {
        if (name == null || name.isEmpty() || name.length() > 160 || name.startsWith(".")) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) {
                return false;
            }
        }
        return !name.contains("..");
    }

    private static void copyData(InputStream in, File target, long size, MessageDigest digest)
            throws IOException {
        OutputStream out = new BufferedOutputStream(new FileOutputStream(target), 1 << 16);
        try {
            byte[] buf = new byte[1 << 16];
            long left = size;
            while (left > 0) {
                int want = (int) Math.min(buf.length, left);
                int n = in.read(buf, 0, want);
                if (n < 0) {
                    throw new ArchiveException("truncated archive entry: " + target.getName());
                }
                out.write(buf, 0, n);
                if (digest != null) {
                    digest.update(buf, 0, n);
                }
                left -= n;
            }
        } finally {
            out.close();
        }
        long pad = (BLOCK - (size % BLOCK)) % BLOCK;
        skipFully(in, pad);
    }

    /** 附件文件路径对应的内容哈希；不是附件文件返回 null。 */
    private static String expectedAttachmentDigest(String mapped) {
        if (mapped == null || !mapped.startsWith("attachments/v1/")) {
            return null;
        }
        String[] p = mapped.split("/", -1);
        if (p.length == 5 && (p[2].equals("objects") || p[2].equals("file-objects"))) {
            return p[4];
        }
        if (p.length == 6 && p[2].equals("files")) {
            return p[4];
        }
        return null;
    }

    private static String hexLower(byte[] bytes) {
        char[] alphabet = "0123456789abcdef".toCharArray();
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            int v = b & 0xFF;
            sb.append(alphabet[v >>> 4]).append(alphabet[v & 0x0F]);
        }
        return sb.toString();
    }

    private static byte[] readData(InputStream in, long size) throws IOException {
        if (size < 0 || size > (1 << 22)) {
            throw new ArchiveException("tar metadata entry too large: " + size);
        }
        byte[] data = new byte[(int) size];
        int off = 0;
        while (off < data.length) {
            int n = in.read(data, off, data.length - off);
            if (n < 0) {
                throw new ArchiveException("truncated tar metadata entry");
            }
            off += n;
        }
        long pad = (BLOCK - (size % BLOCK)) % BLOCK;
        skipFully(in, pad);
        return data;
    }

    private static void skipData(InputStream in, long size) throws IOException {
        skipFully(in, size + ((BLOCK - (size % BLOCK)) % BLOCK));
    }

    private static void skipFully(InputStream in, long count) throws IOException {
        byte[] buf = new byte[1 << 16];
        long left = count;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) {
                throw new ArchiveException("truncated archive");
            }
            left -= n;
        }
    }

    private static boolean readBlock(InputStream in, byte[] block) throws IOException {
        int off = 0;
        while (off < block.length) {
            int n = in.read(block, off, block.length - off);
            if (n < 0) {
                return off > 0 ? failTruncated() : false;
            }
            off += n;
        }
        return true;
    }

    private static boolean failTruncated() throws IOException {
        throw new ArchiveException("truncated tar block");
    }

    private static boolean isEmpty(byte[] block) {
        for (byte b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static String string(byte[] block, int off, int len) {
        int end = off;
        while (end < off + len && block[end] != 0) {
            end++;
        }
        return new String(block, off, end - off, UTF8);
    }

    private static String trimNul(byte[] data) {
        int end = data.length;
        while (end > 0 && data[end - 1] == 0) {
            end--;
        }
        return new String(data, 0, end, UTF8);
    }

    private static String parsePaxPath(byte[] data) {
        String text = new String(data, UTF8);
        String path = null;
        for (String record : text.split("\n")) {
            int sp = record.indexOf(' ');
            if (sp <= 0) {
                continue;
            }
            String kv = record.substring(sp + 1);
            int eq = kv.indexOf('=');
            if (eq < 0) {
                continue;
            }
            if (kv.substring(0, eq).equals("path")) {
                path = kv.substring(eq + 1);
            }
        }
        return path;
    }

    private static long number(byte[] block, int off, int len) throws ArchiveException {
        if ((block[off] & 0x80) != 0) {
            // GNU base-256
            long value = 0;
            for (int i = 1; i < len; i++) {
                value = (value << 8) | (block[off + i] & 0xFF);
            }
            return value;
        }
        long value = 0;
        boolean any = false;
        for (int i = 0; i < len; i++) {
            int c = block[off + i] & 0xFF;
            if (c == 0 || c == ' ') {
                if (any) {
                    break;
                }
                continue;
            }
            if (c < '0' || c > '7') {
                throw new ArchiveException("bad octal field in tar header");
            }
            any = true;
            value = (value << 3) | (c - '0');
        }
        return value;
    }

    private static byte[] readSmall(File f, int cap) throws IOException {
        if (f.length() > cap) {
            throw new ArchiveException("file too large: " + f.getName());
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(16, f.length()));
        InputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
        return out.toByteArray();
    }

    private static void writeAtomic(File dest, byte[] data) throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create " + parent);
        }
        File tmp = new File(parent, dest.getName() + ".tmp-" + Long.toHexString(System.nanoTime()));
        OutputStream out = new FileOutputStream(tmp);
        try {
            out.write(data);
        } finally {
            out.close();
        }
        if (!tmp.renameTo(dest)) {
            dest.delete();
            if (!tmp.renameTo(dest)) {
                copyFile(tmp, dest);
                tmp.delete();
            }
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        InputStream in = new FileInputStream(src);
        try {
            OutputStream out = new FileOutputStream(dst);
            try {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }

    private static void moveTree(File src, File dst) throws IOException {
        if (dst.exists()) {
            deleteRecursive(dst);
        }
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create " + parent);
        }
        if (src.renameTo(dst)) {
            return;
        }
        copyTree(src, dst);
        deleteRecursive(src);
    }

    private static void copyTree(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            if (!dst.isDirectory() && !dst.mkdirs() && !dst.isDirectory()) {
                throw new IOException("mkdirs failed: " + dst);
            }
            File[] children = src.listFiles();
            if (children != null) {
                for (File child : children) {
                    copyTree(child, new File(dst, child.getName()));
                }
            }
        } else {
            copyFile(src, dst);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        f.delete();
    }

    /** 目录 0700、文件 0600；属主即当前 App uid（文件由导入进程创建）。 */
    private static void fixPermissions(File f) {
        if (f.isDirectory()) {
            f.setReadable(true, true);
            f.setWritable(true, true);
            f.setExecutable(true, true);
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    fixPermissions(child);
                }
            }
        } else {
            fixFileMode(f);
        }
    }

    private static void fixFileMode(File f) {
        f.setReadable(true, true);
        f.setWritable(true, true);
        f.setExecutable(false, false);
    }

    // ------------------------------------------------------------------ json

    static String json(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    private static String iso(Date date) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(date);
    }
}
