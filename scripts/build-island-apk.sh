#!/usr/bin/env bash
# 在设备上用 tc 自带工具链构建 DSH-for-Android APK（1.0.27 起使用）。
#
# 链：aapt2 compile → aapt2 link → javac(openjdk-21, -source 8) → D8 →
#     Repack(ZipOutputStream, lib/*.so 与 *.dex 用 STORED) → zipalign -p 4 → apksigner
#
# 为什么不用 Gradle：设备上没有，tc/ 里只有 openjdk-21、aapt2、d8、apksigner、android.jar。
# 为什么用反射写 Notification.ProgressStyle：tc/android.jar 是 API 34（VERSION_CODES 到
# UPSIDE_DOWN_CAKE），没有 API 36 的 ProgressStyle / setShortCriticalText /
# setRequestPromotedOngoing；编译期用反射，运行期在 API 36+ 设备上探测。
#
# 环境变量（全部有默认值）：
#   TC_ROOT       默认 /data/user/0/com.dsh.android/files/tc
#   ANDROID_JAR   默认 $TC_ROOT/android.jar
#   ORIG_APK      1.0.26 发布 APK（或任意含 assets/runtime.tar.gz 的 APK），用来补齐
#                 app/assets 与 app/jni 里未提交的二进制载荷；缺失时才需要
#   KEYSTORE / KS_PASS / KS_ALIAS 签名参数（发布密钥丢失时可用测试密钥出验证包）
#   OUT           输出 APK 路径
#   RUNTIME_STAMP 载荷未变时自动沿用 1.0.26 的 20261125-150310-101398，避免升级重解包
#   SKIP_VERIFY=1 跳过 apksigner verify
set -euo pipefail

HERE="$(cd "$(dirname "$0")/.." && pwd)"
APP="$HERE/app"
TC_ROOT="${TC_ROOT:-/data/user/0/com.dsh.android/files/tc}"
PREFIX="$TC_ROOT/prefix"
ANDROID_JAR="${ANDROID_JAR:-$TC_ROOT/android.jar}"
ORIG_APK="${ORIG_APK:-}"
JAVA_HOME_TC="$PREFIX/usr/lib/jvm/java-21-openjdk"
JAVA="$JAVA_HOME_TC/bin/java"
JAVAC="$JAVA_HOME_TC/bin/javac"
JAR_TOOL="$JAVA_HOME_TC/bin/jar"
AAPT2="$PREFIX/usr/bin/aapt2"
D8_JAR="$PREFIX/usr/share/java/d8.jar"
APKSIGNER_JAR="$PREFIX/usr/share/java/apksigner.jar"
TERMUX_ZIPALIGN="${TERMUX_ZIPALIGN:-/data/user/0/com.termux/files/usr/bin/zipalign}"
PLUGIN_DIR="$HERE/plugins/dsh-island"
PLUGIN_VERSION="0.1.3"
PLUGIN_TGZ="dsh-island-$PLUGIN_VERSION.tgz"
SESSION_BACKUP_DIR="$HERE/plugins/dsh-session-backup"
SESSION_BACKUP_VERSION="0.1.2"
SESSION_BACKUP_TGZ="dsh-session-backup-$SESSION_BACKUP_VERSION.tgz"
ATTACHMENT_DIR="$HERE/plugins/dsh-attachment-maintenance"
ATTACHMENT_VERSION="0.1.2"
ATTACHMENT_TGZ="dsh-attachment-maintenance-$ATTACHMENT_VERSION.tgz"
SPEECH_DIR="$HERE/plugins/dsh-speech-sherpa"
SPEECH_VERSION="0.1.3"
SPEECH_TGZ="dsh-speech-sherpa-$SPEECH_VERSION.tgz"

run_java() {
    env LD_LIBRARY_PATH="$PREFIX/usr/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" "$JAVA" "$@"
}

set -a
# shellcheck disable=SC1091
. "$HERE/VERSION"
set +a
VERSION_NAME="${APP_VERSION}+dsh.${DSH_VERSION}"
CODE="$APP_VERSION_CODE"
OUT="${OUT:-$HERE/DSH-Android-v${APP_VERSION}-dsh${DSH_VERSION}.apk}"
WORK="${WORK_DIR:-$HERE/build-island}"

echo "== 版本 =="
echo "  APP_VERSION=$APP_VERSION CODE=$CODE DSH=$DSH_VERSION name=$VERSION_NAME"
echo "  OUT=$OUT"

echo "== 依赖检查 =="
test -f "$ANDROID_JAR" || { echo "FATAL: 缺 $ANDROID_JAR"; exit 1; }
test -f "$D8_JAR" || { echo "FATAL: 缺 $D8_JAR"; exit 1; }
test -f "$APKSIGNER_JAR" || { echo "FATAL: 缺 $APKSIGNER_JAR"; exit 1; }
test -x "$AAPT2" || { echo "FATAL: 缺 $AAPT2"; exit 1; }
test -x "$JAVAC" || { echo "FATAL: 缺 $JAVAC"; exit 1; }

extract_from_orig() {
    local rel="$1" dest="$2"
    [ -n "$ORIG_APK" ] && [ -f "$ORIG_APK" ] || return 1
    mkdir -p "$(dirname "$dest")"
    unzip -p "$ORIG_APK" "$rel" > "$dest"
    [ -s "$dest" ]
}

mkdir -p "$APP/assets/plugins" "$APP/assets/probes" "$APP/libs" "$APP/jni/lib/arm64-v8a"
for rel in assets/runtime.tar.gz assets/probes/tsys.bin; do
    dest="$APP/$rel"
    if [ ! -s "$dest" ]; then
        echo "  missing app/$rel, extracting from ORIG_APK"
        extract_from_orig "$rel" "$dest" || { echo "FATAL: 缺 app/$rel（设置 ORIG_APK=1.0.26.apk）"; exit 1; }
    fi
done
for so in libonnxruntime.so libsherpa-onnx-c-api.so libsherpa-onnx-cxx-api.so libsherpa-onnx-jni.so; do
    dest="$APP/jni/lib/arm64-v8a/$so"
    if [ ! -s "$dest" ]; then
        echo "  missing app/jni/lib/arm64-v8a/$so, extracting from ORIG_APK"
        extract_from_orig "lib/arm64-v8a/$so" "$dest" || { echo "FATAL: 缺 $so（设置 ORIG_APK）"; exit 1; }
    fi
done
for jar in sherpa-onnx-classes.jar kotlin-stdlib.jar; do
    if [ ! -s "$APP/libs/$jar" ]; then
        echo "FATAL: 缺 app/libs/$jar —— 先运行 scripts/fetch-sherpa.sh（需要 python3）或手工放置" >&2
        exit 1
    fi
done

echo "== 打包内置插件 tgz（island / session-backup / attachment-maintenance / speech-sherpa） =="
pack_plugin() {
    local dir="$1" tgz="$2"
    local stage
    stage="$(mktemp -d "${TMPDIR:-/tmp}/dsh-plugin-pack.XXXXXX")"
    mkdir -p "$stage/package"
    for f in package.json index.js cordis.patch.yml README.md check.mjs; do
        cp "$dir/$f" "$stage/package/$f"
    done
    tar -C "$stage" -czf "$APP/assets/plugins/$tgz" package
    rm -rf "$stage"
    ls -la "$APP/assets/plugins/$tgz"
}
rm -f \
    "$APP/assets/plugins/dsh-island-"*.tgz \
    "$APP/assets/plugins/dsh-session-backup-"*.tgz \
    "$APP/assets/plugins/dsh-attachment-maintenance-"*.tgz \
    "$APP/assets/plugins/dsh-speech-sherpa-"*.tgz
pack_plugin "$PLUGIN_DIR" "$PLUGIN_TGZ"
pack_plugin "$SESSION_BACKUP_DIR" "$SESSION_BACKUP_TGZ"
pack_plugin "$ATTACHMENT_DIR" "$ATTACHMENT_TGZ"
pack_plugin "$SPEECH_DIR" "$SPEECH_TGZ"

echo "== 载荷指纹 / RUNTIME_STAMP =="
RUNTIME_SHA=$(sha256sum "$APP/assets/runtime.tar.gz" | cut -d' ' -f1)
if [ -z "${RUNTIME_STAMP:-}" ]; then
    if [ "$RUNTIME_SHA" = "cb191abfb8b2eb0b223882efd560905f6ff1e83c3248616f9a12709e60277f6f" ]; then
        # 与 1.0.26 的 assets/runtime.tar.gz 逐字节相同：沿用同一个 stamp，升级不重解包。
        RUNTIME_STAMP="20261125-150310-101398"
    else
        RUNTIME_STAMP="$(date +%Y%m%d-%H%M%S)-$(tar -tzf "$APP/assets/runtime.tar.gz" | wc -l | tr -d ' ')"
    fi
fi
echo "  runtime sha256=$RUNTIME_SHA"
echo "  RUNTIME_STAMP=$RUNTIME_STAMP"

rm -rf "$WORK"
mkdir -p "$WORK/classes" "$WORK/dex" "$WORK/gen" "$WORK/r/gen" "$WORK/build" "$WORK/tools"
cat > "$WORK/gen/BuildConfig.java" <<EOF
package com.dsh.android;
final class BuildConfig {
    static final String RUNTIME_STAMP = "$RUNTIME_STAMP";
    static final String APP_VERSION = "$APP_VERSION";
    static final String DSH_VERSION = "$DSH_VERSION";
    private BuildConfig() {}
}
EOF

echo "== manifest =="
sed -e "s/android:versionCode=\"[0-9]*\"/android:versionCode=\"$CODE\"/" \
    -e "s/android:versionName=\"[^\"]*\"/android:versionName=\"$VERSION_NAME\"/" \
    "$APP/AndroidManifest.xml" > "$WORK/build/AndroidManifest.xml"
grep -E 'android:versionCode|android:versionName' "$WORK/build/AndroidManifest.xml" || true

echo "== aapt2 compile =="
env LD_LIBRARY_PATH="$PREFIX/usr/lib" "$AAPT2" compile --dir "$APP/res" -o "$WORK/r/res.zip"
ls -la "$WORK/r/res.zip"

echo "== aapt2 link =="
env LD_LIBRARY_PATH="$PREFIX/usr/lib" "$AAPT2" link -o "$WORK/build/base.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$WORK/build/AndroidManifest.xml" \
    -A "$APP/assets" \
    --java "$WORK/r/gen" \
    --version-code "$CODE" --version-name "$VERSION_NAME" \
    --min-sdk-version 24 --target-sdk-version 28 \
    "$WORK/r/res.zip"
ls -la "$WORK/build/base.apk"

echo "== javac =="
find "$APP/src" "$WORK/gen" "$WORK/r/gen" -name '*.java' | sort > "$WORK/sources.txt"
wc -l "$WORK/sources.txt"
CP="$ANDROID_JAR:$APP/libs/shizuku-aidl.jar:$APP/libs/shizuku-api.jar:$APP/libs/shizuku-provider.jar:$APP/libs/shizuku-shared.jar:$APP/libs/sherpa-onnx-classes.jar:$APP/libs/kotlin-stdlib.jar"
# 注意：tc/android.jar 不含 java.* 类，不能当 -bootclasspath；用 --release 8 取 JDK 8 的
# java.* 标准库，android.* 从 classpath 的 android.jar 解析（tc/hello 也是这么编的）。
env LD_LIBRARY_PATH="$PREFIX/usr/lib" "$JAVAC" --release 8 -encoding UTF-8 -nowarn \
    -classpath "$CP" -d "$WORK/classes" @"$WORK/sources.txt"
test -f "$WORK/classes/com/dsh/android/IslandController.class"

echo "== jar + D8 =="
( cd "$WORK/classes" && env LD_LIBRARY_PATH="$PREFIX/usr/lib" "$JAR_TOOL" cf "$WORK/build/app-classes.jar" . )
run_java -Xmx2g -cp "$D8_JAR" com.android.tools.r8.D8 --min-api 24 --lib "$ANDROID_JAR" \
    --output "$WORK/dex" \
    "$WORK/build/app-classes.jar" \
    "$APP/libs/shizuku-aidl.jar" "$APP/libs/shizuku-api.jar" \
    "$APP/libs/shizuku-provider.jar" "$APP/libs/shizuku-shared.jar" \
    "$APP/libs/sherpa-onnx-classes.jar" "$APP/libs/kotlin-stdlib.jar"
ls -la "$WORK/dex"

echo "== Repack（dex 与 lib/*.so 用 STORED） =="
cat > "$WORK/tools/Repack.java" <<'EOF'
import java.io.*;
import java.util.*;
import java.util.zip.*;

/** 把 dex/ 与 lib/ 目录塞进 aapt2 生成的 base.apk：dex 与 .so 用 STORED，其余保留原压缩方式。 */
public final class Repack {
    static void copyEntry(ZipFile zip, ZipEntry e, ZipOutputStream out) throws IOException {
        byte[] data;
        try (InputStream in = zip.getInputStream(e)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            data = bos.toByteArray();
        }
        ZipEntry ne = new ZipEntry(e.getName());
        if (e.getTime() >= 0) ne.setTime(e.getTime());
        if (e.getMethod() == ZipEntry.STORED) {
            putStored(out, ne, data);
        } else {
            ne.setMethod(ZipEntry.DEFLATED);
            out.putNextEntry(ne);
            out.write(data);
            out.closeEntry();
        }
    }
    static void putStored(ZipOutputStream out, ZipEntry ne, byte[] data) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(data);
        ne.setMethod(ZipEntry.STORED);
        ne.setSize(data.length);
        ne.setCompressedSize(data.length);
        ne.setCrc(crc.getValue());
        out.putNextEntry(ne);
        out.write(data);
        out.closeEntry();
    }
    static void addDir(ZipOutputStream out, File dir, String prefix) throws IOException {
        if (!dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        Arrays.sort(files, new Comparator<File>() {
            public int compare(File a, File b) { return a.getName().compareTo(b.getName()); }
        });
        for (File f : files) {
            if (f.isDirectory()) { addDir(out, f, prefix + f.getName() + "/"); continue; }
            byte[] data = java.nio.file.Files.readAllBytes(f.toPath());
            boolean store = prefix.startsWith("lib/") || prefix.isEmpty();
            ZipEntry ne = new ZipEntry(prefix + f.getName());
            ne.setTime(f.lastModified());
            if (store) putStored(out, ne, data);
            else {
                ne.setMethod(ZipEntry.DEFLATED);
                out.putNextEntry(ne);
                out.write(data);
                out.closeEntry();
            }
        }
    }
    public static void main(String[] args) throws Exception {
        File base = new File(args[0]);
        File outFile = new File(args[1]);
        File dexDir = new File(args[2]);
        File libDir = new File(args[3]);
        try (ZipFile zip = new ZipFile(base);
             ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outFile)))) {
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.getName().startsWith("META-INF/") && e.getName().endsWith(".SF")) continue;
                copyEntry(zip, e, out);
            }
            addDir(out, dexDir, "");
            addDir(out, libDir, "lib/");
        }
        System.out.println("repacked " + outFile.length() + " bytes");
    }
}
EOF
env LD_LIBRARY_PATH="$PREFIX/usr/lib" "$JAVAC" --release 8 -nowarn -d "$WORK/tools" "$WORK/tools/Repack.java"
run_java -cp "$WORK/tools" Repack "$WORK/build/base.apk" "$WORK/build/unsigned.apk" "$WORK/dex" "$APP/jni/lib"

echo "== zipalign =="
rm -f "$WORK/build/aligned.apk"
if command -v zipalign >/dev/null 2>&1; then
    zipalign -p -f 4 "$WORK/build/unsigned.apk" "$WORK/build/aligned.apk"
elif [ -x "$TERMUX_ZIPALIGN" ] && "$TERMUX_ZIPALIGN" 2>&1 | head -1 | grep -qi zip; then
    "$TERMUX_ZIPALIGN" -p -f 4 "$WORK/build/unsigned.apk" "$WORK/build/aligned.apk"
else
    /system/bin/su -c "$TERMUX_ZIPALIGN -p -f 4 '$WORK/build/unsigned.apk' '$WORK/build/aligned.apk'"
fi
ls -la "$WORK/build/aligned.apk"

echo "== apksigner =="
if [ -z "${KEYSTORE:-}" ] || [ -z "${KS_PASS:-}" ]; then
    echo "KEYSTORE / KS_PASS 未设置，保留未签名产物：$WORK/build/aligned.apk"
    exit 0
fi
KS_ALIAS="${KS_ALIAS:-dshandroid}"
rm -f "$OUT"
KS_PASS="$KS_PASS" env LD_LIBRARY_PATH="$PREFIX/usr/lib" "$JAVA" -jar "$APKSIGNER_JAR" sign \
    --ks "$KEYSTORE" --ks-key-alias "$KS_ALIAS" \
    --ks-pass env:KS_PASS --key-pass env:KS_PASS \
    --out "$OUT" "$WORK/build/aligned.apk"
if [ "${SKIP_VERIFY:-0}" != "1" ]; then
    env LD_LIBRARY_PATH="$PREFIX/usr/lib" "$JAVA" -jar "$APKSIGNER_JAR" verify --print-certs "$OUT"
fi
echo "== done =="
ls -la "$OUT"
sha256sum "$OUT"
