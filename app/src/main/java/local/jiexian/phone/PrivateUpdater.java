package local.jiexian.phone;

import android.app.DownloadManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.SigningInfo;
import android.content.res.AssetFileDescriptor;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.*;

/**
 * Manual-only private HTTPS OTA updater backed by the user's Aliyun server.
 * Enforces zero background polling, HTTPS + pinned CA transport, active-call interlock,
 * non-recursive flat manifest parsing, detached manifest signature verification (jiexian-ota-v2)
 * using the installed app's own X.509 signing public key, highest-version anti-replay tracking,
 * single-FD lseek(0) TOCTOU-free SHA-256 verification, archive signing-certificate pinning,
 * Shizuku zero-permission hot installation, and post-commit survival fallback.
 */
final class PrivateUpdater {
    static final long MIN_APK_BYTES = 100_000L, MAX_APK_BYTES = 80L * 1024L * 1024L;
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final String PREFS_OTA = "private_ota_state";
    private static final String KEY_HIGHEST_VC = "highest_verified_vc";
    private static final String KEY_EXPORT_SHA = "exported_sha256";
    private static final String KEY_EXPORT_URI = "exported_uri";
    private static final String KEY_EXPORT_NAME = "exported_name";

    private static final AtomicBoolean GLOBAL_BUSY = new AtomicBoolean(false);
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "private-ota-worker");
        t.setDaemon(true);
        return t;
    });
    record UiSnapshot(boolean awaitingCommit, UpdateManifest manifest, InstallResult lastResult) {}
    interface CommitListener { void onCommitFallback(UpdateManifest manifest, InstallResult result); }

    private static volatile File cachedVerifiedApk;
    private static volatile String cachedSha256;
    private static volatile OkHttpClient cachedHttpClient;
    private static volatile String cachedCaKey;
    private static volatile boolean awaitingCommitConfirmation;
    private static volatile UpdateManifest lastKnownManifest;
    private static volatile InstallResult lastCommitResult;
    private static volatile CommitListener activeCommitListener;

    record UpdateManifest(int versionCode, String versionName, String apkFile,
                          long apkSize, String sha256, String notes, String publishedAt) {}

    enum InstallMode { SHIZUKU_COMMITTED, ROOT_COMMITTED, SAVED_TO_DOWNLOADS, FAILED }
    record InstallResult(InstallMode mode, String message) {}

    private final Context app;
    private volatile Call activeCall;
    private volatile boolean cancelled;

    PrivateUpdater(Context context) {
        this.app = context.getApplicationContext();
    }

    static boolean isConfigured() {
        return isConfigured(BuildConfig.PRIVATE_UPDATE_URL, BuildConfig.PRIVATE_UPDATE_TOKEN, BuildConfig.PRIVATE_UPDATE_CA_B64);
    }

    static boolean isConfigured(String url, String token, String caB64) {
        if (url == null || token == null || caB64 == null) return false;
        String u = url.trim(), t = token.trim(), ca = caB64.trim();
        if (u.isEmpty() || t.isEmpty() || ca.isEmpty()) return false;
        try {
            if (Base64.getDecoder().decode(ca).length < 64) return false;
        } catch (IllegalArgumentException badB64) {
            return false;
        }
        HttpUrl parsed = HttpUrl.parse(u);
        return parsed != null && "https".equals(parsed.scheme()) && !parsed.host().isEmpty();
    }

    static UiSnapshot attachCommitListener(CommitListener listener) {
        activeCommitListener = listener;
        return new UiSnapshot(awaitingCommitConfirmation, lastKnownManifest, lastCommitResult);
    }

    static void detachCommitListener(CommitListener listener) {
        if (activeCommitListener == listener) {
            activeCommitListener = null;
        }
    }

    private static synchronized OkHttpClient httpClient() throws Exception {
        String caB64 = BuildConfig.PRIVATE_UPDATE_CA_B64 == null ? "" : BuildConfig.PRIVATE_UPDATE_CA_B64.trim();
        if (caB64.isEmpty()) {
            throw new SecurityException("私有更新源缺少锁定 CA 证书配置");
        }
        if (cachedHttpClient != null && caB64.equals(cachedCaKey)) {
            return cachedHttpClient;
        }
        OkHttpClient.Builder builder = SocketVoiceEngine.client.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS);
        byte[] der = Base64.getDecoder().decode(caB64);
        Certificate caCert = CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setCertificateEntry("private-ota-ca", caCert);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        X509TrustManager x509Tm = null;
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager candidate) {
                x509Tm = candidate;
                break;
            }
        }
        if (x509Tm == null) throw new SecurityException("无法初始化私有更新 TLS 信任锚");
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, new TrustManager[]{x509Tm}, null);
        builder.sslSocketFactory(sc.getSocketFactory(), x509Tm);
        OkHttpClient built = builder.build();
        cachedCaKey = caB64;
        cachedHttpClient = built;
        return built;
    }

    static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(data));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    static String canonicalManifestPayload(int versionCode, String versionName, String apkFile,
                                           long apkSize, String sha256, String publishedAt, String notes) {
        return "jiexian-ota-v2\n"
                + versionCode + "\n"
                + versionName.trim() + "\n"
                + apkFile.trim() + "\n"
                + apkSize + "\n"
                + sha256.trim().toLowerCase(Locale.ROOT) + "\n"
                + (publishedAt == null ? "" : publishedAt.trim()) + "\n"
                + sha256Hex((notes == null ? "" : notes.trim()).getBytes(StandardCharsets.UTF_8));
    }

    static boolean isSafeApkFileName(String name) {
        return name != null
                && !name.contains("..")
                && name.matches("^[A-Za-z0-9._-]{1,80}\\.apk$");
    }

    static HttpUrl resolveApkUrl(String manifestUrl, String apkFile) {
        if (!isSafeApkFileName(apkFile)) {
            throw new SecurityException("更新清单中的安装包文件名非法");
        }
        HttpUrl base = HttpUrl.parse(manifestUrl == null ? "" : manifestUrl.trim());
        if (base == null || base.pathSize() == 0) {
            throw new SecurityException("私有更新地址配置无效");
        }
        if (!"https".equals(base.scheme())) {
            throw new SecurityException("私有更新源必须启用 HTTPS 加密传输");
        }
        HttpUrl resolved = base.newBuilder()
                .setPathSegment(base.pathSize() - 1, apkFile.trim())
                .query(null)
                .fragment(null)
                .build();
        if (!"https".equals(resolved.scheme())
                || !resolved.host().equals(base.host())
                || resolved.port() != base.port()) {
            throw new SecurityException("禁止跨源下载更新包");
        }
        return resolved;
    }

    /**
     * Zero-recursion O(1)-stack flat JSON object parser.
     * Rejects nested objects/arrays immediately so crafted 64KB payloads can never cause StackOverflowError.
     */
    static Map<String, String> parseFlatJsonObject(String jsonText) {
        if (jsonText == null) throw new SecurityException("更新清单为空");
        int n = jsonText.length();
        int[] pos = new int[]{skipWs(jsonText, 0, n)};
        if (pos[0] >= n || jsonText.charAt(pos[0]) != '{') {
            throw new SecurityException("更新清单格式非法");
        }
        pos[0] = skipWs(jsonText, pos[0] + 1, n);
        Map<String, String> out = new LinkedHashMap<>();
        if (pos[0] < n && jsonText.charAt(pos[0]) == '}') {
            pos[0] = skipWs(jsonText, pos[0] + 1, n);
            if (pos[0] != n) throw new SecurityException("更新清单包含多余尾部数据");
            return out;
        }
        while (true) {
            if (pos[0] >= n || jsonText.charAt(pos[0]) != '"') {
                throw new SecurityException("更新清单字段名格式非法");
            }
            String key = readJsonString(jsonText, pos, n);
            if (out.containsKey(key)) {
                throw new SecurityException("更新清单存在重复字段");
            }
            pos[0] = skipWs(jsonText, pos[0], n);
            if (pos[0] >= n || jsonText.charAt(pos[0]) != ':') {
                throw new SecurityException("更新清单缺少键值分隔符");
            }
            pos[0] = skipWs(jsonText, pos[0] + 1, n);
            if (pos[0] >= n) throw new SecurityException("更新清单意外截断");
            char ch = jsonText.charAt(pos[0]);
            if (ch == '"') {
                out.put(key, readJsonString(jsonText, pos, n));
            } else if (ch == '-' || (ch >= '0' && ch <= '9')) {
                int start = pos[0];
                if (ch == '-') pos[0]++;
                if (pos[0] >= n || jsonText.charAt(pos[0]) < '0' || jsonText.charAt(pos[0]) > '9') {
                    throw new SecurityException("更新清单数值格式非法");
                }
                while (pos[0] < n) {
                    char d = jsonText.charAt(pos[0]);
                    if (d >= '0' && d <= '9') pos[0]++;
                    else break;
                }
                if (pos[0] < n && (jsonText.charAt(pos[0]) == '.' || jsonText.charAt(pos[0]) == 'e' || jsonText.charAt(pos[0]) == 'E')) {
                    throw new SecurityException("更新清单整数字段不允许浮点数");
                }
                out.put(key, jsonText.substring(start, pos[0]));
            } else if (jsonText.startsWith("null", pos[0])) {
                pos[0] += 4;
                out.put(key, "");
            } else {
                throw new SecurityException("更新清单禁止嵌套结构或非标字段类型");
            }
            pos[0] = skipWs(jsonText, pos[0], n);
            if (pos[0] >= n) throw new SecurityException("更新清单未正常闭合");
            char sep = jsonText.charAt(pos[0]);
            if (sep == ',') {
                pos[0] = skipWs(jsonText, pos[0] + 1, n);
                if (pos[0] < n && jsonText.charAt(pos[0]) == '}') {
                    throw new SecurityException("更新清单末尾存在多余逗号");
                }
            } else if (sep == '}') {
                pos[0] = skipWs(jsonText, pos[0] + 1, n);
                break;
            } else {
                throw new SecurityException("更新清单语法错误");
            }
        }
        if (pos[0] != n) {
            throw new SecurityException("更新清单包含多余尾部数据");
        }
        return out;
    }

    private static int skipWs(String s, int i, int n) {
        while (i < n) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') i++;
            else break;
        }
        return i;
    }

    private static String readJsonString(String s, int[] pos, int n) {
        int i = pos[0] + 1; // skip opening '"'
        StringBuilder sb = new StringBuilder();
        while (i < n) {
            char c = s.charAt(i++);
            if (c == '"') {
                pos[0] = i;
                return sb.toString();
            }
            if (c < 0x20) {
                throw new SecurityException("更新清单字符串包含未转义控制字符");
            }
            if (c == '\\') {
                if (i >= n) throw new SecurityException("更新清单转义序列截断");
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (i + 4 > n) throw new SecurityException("更新清单 Unicode 转义截断");
                        int cp = 0;
                        for (int k = 0; k < 4; k++) {
                            int digit = Character.digit(s.charAt(i++), 16);
                            if (digit < 0) throw new SecurityException("更新清单 Unicode 转义非法");
                            cp = (cp << 4) | digit;
                        }
                        sb.append((char) cp);
                    }
                    default -> throw new SecurityException("更新清单存在非法转义符");
                }
            } else {
                sb.append(c);
            }
        }
        throw new SecurityException("更新清单字符串未闭合");
    }

    private static String requireField(Map<String, String> map, String key) {
        String v = map.get(key);
        if (v == null || v.trim().isEmpty()) {
            throw new SecurityException("更新清单缺少必填字段：" + key);
        }
        return v.trim();
    }

    static boolean verifyManifestSignature(String canonicalPayload, String signatureB64, PublicKey publicKey) {
        if (canonicalPayload == null || signatureB64 == null || signatureB64.isBlank() || publicKey == null) {
            return false;
        }
        try {
            byte[] sigBytes = Base64.getDecoder().decode(signatureB64.trim());
            String alg = "EC".equalsIgnoreCase(publicKey.getAlgorithm()) ? "SHA256withECDSA" : "SHA256withRSA";
            Signature verifier = Signature.getInstance(alg);
            verifier.initVerify(publicKey);
            verifier.update(canonicalPayload.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(sigBytes);
        } catch (Exception e) {
            return false;
        }
    }

    static UpdateManifest parseAndVerifyManifest(String jsonText, PublicKey signerPublicKey) {
        if (signerPublicKey == null) throw new SecurityException("更新清单签名公钥为空");
        return parseAndVerifyManifest(jsonText, List.of(signerPublicKey));
    }

    static UpdateManifest parseAndVerifyManifest(String jsonText, List<PublicKey> signerPublicKeys) {
        if (signerPublicKeys == null || signerPublicKeys.isEmpty()) {
            throw new SecurityException("更新清单签名公钥为空");
        }
        if (jsonText == null || jsonText.isBlank() || jsonText.length() > MAX_MANIFEST_BYTES) {
            throw new SecurityException("更新清单为空或体积超限");
        }
        Map<String, String> obj = parseFlatJsonObject(jsonText);
        int versionCode;
        long apkSize;
        try {
            versionCode = Integer.parseInt(requireField(obj, "versionCode"));
            apkSize = Long.parseLong(requireField(obj, "apkSize"));
        } catch (NumberFormatException nfe) {
            throw new SecurityException("更新清单版本号或体积数值非法");
        }
        String versionName = requireField(obj, "versionName");
        String apkFile = requireField(obj, "apkFile");
        String sha256 = requireField(obj, "sha256").toLowerCase(Locale.ROOT);
        String notes = obj.getOrDefault("notes", "").trim();
        String publishedAt = obj.getOrDefault("publishedAt", "").trim();
        String signature = requireField(obj, "signature");

        if (versionCode <= 0) throw new SecurityException("更新版本号非法");
        if (versionName.length() > 40 || !versionName.matches("^[0-9A-Za-z._+-]+$")) {
            throw new SecurityException("更新版本名格式非法");
        }
        if (!isSafeApkFileName(apkFile)) {
            throw new SecurityException("更新包文件名格式非法");
        }
        if (apkSize < MIN_APK_BYTES || apkSize > MAX_APK_BYTES) {
            throw new SecurityException("更新包体积超出安全范围");
        }
        if (!sha256.matches("^[0-9a-f]{64}$")) {
            throw new SecurityException("更新包 SHA-256 格式非法");
        }
        if (publishedAt.length() > 32 || !publishedAt.matches("^[0-9A-Za-z :._+-]*$")) {
            throw new SecurityException("发布时间字段格式非法");
        }
        if (notes.length() > 4000) {
            throw new SecurityException("更新说明长度超出安全上限");
        }
        String canonical = canonicalManifestPayload(versionCode, versionName, apkFile, apkSize, sha256, publishedAt, notes);
        boolean verified = false;
        for (PublicKey pk : signerPublicKeys) {
            if (verifyManifestSignature(canonical, signature, pk)) {
                verified = true;
                break;
            }
        }
        if (!verified) {
            throw new SecurityException("更新清单数字签名校验失败，已拦截");
        }
        return new UpdateManifest(versionCode, versionName, apkFile, apkSize, sha256, notes, publishedAt);
    }

    static boolean sameSignerSet(byte[][] expectedCerts, byte[][] candidateCerts) {
        if (expectedCerts == null || candidateCerts == null
                || expectedCerts.length == 0 || expectedCerts.length != candidateCerts.length) {
            return false;
        }
        Set<String> expectedHex = new HashSet<>();
        for (byte[] cert : expectedCerts) {
            if (cert == null || cert.length == 0) return false;
            expectedHex.add(sha256Hex(cert));
        }
        Set<String> candidateHex = new HashSet<>();
        for (byte[] cert : candidateCerts) {
            if (cert == null || cert.length == 0) return false;
            candidateHex.add(sha256Hex(cert));
        }
        return expectedHex.size() == candidateHex.size() && expectedHex.equals(candidateHex);
    }

    private static android.content.pm.Signature[] activeSigners(SigningInfo info) {
        if (info == null) return null;
        android.content.pm.Signature[] contents = info.getApkContentsSigners();
        if (contents != null && contents.length > 0) return contents;
        if (info.hasMultipleSigners()) return null;
        android.content.pm.Signature[] history = info.getSigningCertificateHistory();
        return history == null || history.length == 0 ? null : new android.content.pm.Signature[]{history[history.length - 1]};
    }

    private static byte[][] toRawCerts(android.content.pm.Signature[] sigs) {
        if (sigs == null || sigs.length == 0) return null;
        byte[][] out = new byte[sigs.length][];
        for (int i = 0; i < sigs.length; i++) {
            if (sigs[i] == null) return null;
            out[i] = sigs[i].toByteArray();
        }
        return out;
    }

    private byte[][] installedSignerBytes() throws Exception {
        PackageInfo self = app.getPackageManager().getPackageInfo(
                app.getPackageName(),
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
        byte[][] certs = toRawCerts(activeSigners(self.signingInfo));
        if (certs == null || certs.length == 0) {
            throw new SecurityException("无法读取当前应用签名证书");
        }
        return certs;
    }

    private List<PublicKey> installedPublicKeys() throws Exception {
        byte[][] certs = installedSignerBytes();
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        List<PublicKey> keys = new ArrayList<>(certs.length);
        for (byte[] der : certs) {
            X509Certificate x509 = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));
            keys.add(x509.getPublicKey());
        }
        return keys;
    }

    private SharedPreferences otaPrefs() {
        return app.getSharedPreferences(PREFS_OTA, Context.MODE_PRIVATE);
    }

    private int enforceAndRecordHighestVersion(int manifestVersionCode) {
        SharedPreferences prefs = otaPrefs();
        int highestSeen = Math.max(BuildConfig.VERSION_CODE, prefs.getInt(KEY_HIGHEST_VC, BuildConfig.VERSION_CODE));
        if (manifestVersionCode < highestSeen) {
            throw new SecurityException("检测到旧版更新清单重放（低于历史已验证版本 Build " + highestSeen + "），已拦截");
        }
        if (manifestVersionCode > highestSeen) {
            prefs.edit().putInt(KEY_HIGHEST_VC, manifestVersionCode).apply();
        }
        return highestSeen;
    }

    void checkUpdate(Consumer<UpdateManifest> onSuccess, Consumer<String> onError) {
        if (!isConfigured()) {
            LineAccess.main.post(() -> onError.accept("当前构建未配置 HTTPS 私有更新源"));
            return;
        }
        if (!GLOBAL_BUSY.compareAndSet(false, true)) {
            LineAccess.main.post(() -> onError.accept("正在执行检查或更新任务，请稍候"));
            return;
        }
        WORKER.execute(() -> {
            Call call = null;
            try {
                List<PublicKey> pubKeys = installedPublicKeys();
                OkHttpClient client = httpClient();
                Request req = new Request.Builder()
                        .url(BuildConfig.PRIVATE_UPDATE_URL.trim())
                        .header("X-Update-Token", BuildConfig.PRIVATE_UPDATE_TOKEN.trim())
                        .header("Cache-Control", "no-cache")
                        .get()
                        .build();
                call = client.newCall(req);
                activeCall = call;
                if (cancelled) {
                    call.cancel();
                    return;
                }
                try (Response resp = call.execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) {
                        postError(onError, "私有更新服务器返回 HTTP " + resp.code());
                        return;
                    }
                    byte[] raw = readBoundedBytes(resp.body().byteStream(), MAX_MANIFEST_BYTES);
                    String json = new String(raw, StandardCharsets.UTF_8);
                    UpdateManifest manifest = parseAndVerifyManifest(json, pubKeys);
                    enforceAndRecordHighestVersion(manifest.versionCode());
                    if (manifest.versionCode() > BuildConfig.VERSION_CODE) {
                        lastKnownManifest = manifest;
                        lastCommitResult = null;
                    }
                    if (!cancelled) {
                        LineAccess.main.post(() -> { if (!cancelled) onSuccess.accept(manifest); });
                    }
                }
            } catch (SecurityException se) {
                postError(onError, se.getMessage());
            } catch (IOException ioe) {
                if (!cancelled) postError(onError, "连接阿里云 HTTPS 更新源失败，请检查移动网络");
            } catch (Throwable t) {
                if (t instanceof OutOfMemoryError oom) throw oom;
                postError(onError, "解析更新信息失败");
            } finally {
                if (activeCall == call) activeCall = null;
                GLOBAL_BUSY.set(false);
            }
        });
    }

    void downloadAndInstall(UpdateManifest manifest, Consumer<String> onProgress, Consumer<InstallResult> onDone) {
        if (manifest == null || !isConfigured()) {
            LineAccess.main.post(() -> onDone.accept(new InstallResult(InstallMode.FAILED, "更新信息无效")));
            return;
        }
        if (manifest.versionCode() <= BuildConfig.VERSION_CODE) {
            LineAccess.main.post(() -> onDone.accept(new InstallResult(InstallMode.FAILED, "当前已是最新或更高版本，拒绝降级安装")));
            return;
        }
        if (isCallBusy()) {
            LineAccess.main.post(() -> onDone.accept(new InstallResult(InstallMode.FAILED,
                    "当前存在来电或正在通话，为防止通话中断已暂停更新，请挂断后再试")));
            return;
        }
        if (!GLOBAL_BUSY.compareAndSet(false, true)) {
            LineAccess.main.post(() -> onDone.accept(new InstallResult(InstallMode.FAILED, "更新任务正在进行中")));
            return;
        }
        WORKER.execute(() -> {
            boolean holdBusyForWatchdog = false;
            try {
                enforceAndRecordHighestVersion(manifest.versionCode());
                lastKnownManifest = manifest;
                lastCommitResult = null;
                File apkFile = reuseOrDownloadVerifiedApk(manifest, onProgress);
                if (cancelled || apkFile == null) return;
                if (isCallBusy()) {
                    postDone(onDone, new InstallResult(InstallMode.FAILED,
                            "安装包已校验就绪，但当前有来电或通话切入，请通话结束后再点更新（无需重下）"));
                    return;
                }
                postProgress(onProgress, "签名与 SHA-256 双重校验通过，正在提交无损覆盖安装…");
                InstallResult res = installVerifiedApk(apkFile, manifest);
                lastCommitResult = res;
                if (res.mode() == InstallMode.SHIZUKU_COMMITTED || res.mode() == InstallMode.ROOT_COMMITTED) {
                    holdBusyForWatchdog = true;
                    awaitingCommitConfirmation = true;
                    scheduleProcessCommitWatchdog(app, manifest);
                }
                postDone(onDone, res);
            } catch (SecurityException se) {
                postDone(onDone, new InstallResult(InstallMode.FAILED, se.getMessage()));
            } catch (IOException ioe) {
                if (!cancelled) {
                    postDone(onDone, new InstallResult(InstallMode.FAILED, "下载更新包中断，请稍后重试"));
                }
            } catch (Throwable t) {
                if (t instanceof OutOfMemoryError oom) throw oom;
                postDone(onDone, new InstallResult(InstallMode.FAILED, "更新失败：" + t.getClass().getSimpleName()));
            } finally {
                activeCall = null;
                if (!holdBusyForWatchdog) {
                    GLOBAL_BUSY.set(false);
                }
            }
        });
    }

    /**
     * Process-owned 6.5s survival watchdog holding GLOBAL_BUSY until confirmation completes.
     * Survives Activity rotation or exit so background commit failures are never orphaned.
     */
    private static void scheduleProcessCommitWatchdog(Context appCtx, UpdateManifest manifest) {
        LineAccess.main.postDelayed(() -> WORKER.execute(() -> {
            InstallResult fallback;
            try {
                PackageInfo self = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
                if (self.getLongVersionCode() >= manifest.versionCode()) {
                    return;
                }
                File apk = cachedVerifiedApk;
                if (apk != null && apk.isFile() && apk.length() == manifest.apkSize()
                        && manifest.sha256().equals(fileSha256(apk))) {
                    try (ParcelFileDescriptor pfd = openAndVerifyReadOnlyFd(apk, manifest)) {
                        String savedName = ensureExportedToDownloadsStatic(appCtx, pfd, manifest);
                        fallback = new InstallResult(InstallMode.SAVED_TO_DOWNLOADS,
                                "后台静默提交未生效（可能被澎湃/系统安装确认拦截，或来电切入自动中止）：已同步导出至系统「下载/"
                                        + savedName + "」，可点下方打开下载手动覆盖安装，或在开发者选项开启「USB 安装」后重试。");
                    }
                } else {
                    fallback = new InstallResult(InstallMode.FAILED,
                            "后台静默安装未完成，请检查 Shizuku 与开发者选项「USB 安装」状态后点击重试");
                }
            } catch (Throwable ignored) {
                fallback = new InstallResult(InstallMode.FAILED, "后台静默安装未完成，请点击重试");
            } finally {
                awaitingCommitConfirmation = false;
                GLOBAL_BUSY.set(false);
            }
            lastCommitResult = fallback;
            final InstallResult out = fallback;
            LineAccess.main.post(() -> {
                CommitListener listener = activeCommitListener;
                if (listener != null) listener.onCommitFallback(manifest, out);
            });
        }), 6500L);
    }

    private File reuseOrDownloadVerifiedApk(UpdateManifest manifest, Consumer<String> onProgress) throws Exception {
        File existing = cachedVerifiedApk;
        if (existing != null && existing.isFile()
                && existing.length() == manifest.apkSize()
                && manifest.sha256().equals(cachedSha256)
                && manifest.sha256().equals(fileSha256(existing))) {
            verifyArchivePackageAndCertificate(existing, manifest);
            return existing;
        }

        File otaDir = new File(app.getCacheDir(), "ota");
        if (!otaDir.exists() && !otaDir.mkdirs()) {
            throw new IOException("无法创建缓存目录");
        }
        pruneStaleOtaFiles(otaDir, existing);

        File partFile = File.createTempFile("ota-dl-", ".part", otaDir);
        File finalFile = new File(otaDir, "verified-" + manifest.versionCode() + "-"
                + manifest.sha256().substring(0, 16) + "-" + Long.toUnsignedString(System.nanoTime()) + ".apk");

        HttpUrl apkUrl = resolveApkUrl(BuildConfig.PRIVATE_UPDATE_URL, manifest.apkFile());
        OkHttpClient client = httpClient();
        Request req = new Request.Builder()
                .url(apkUrl)
                .header("X-Update-Token", BuildConfig.PRIVATE_UPDATE_TOKEN.trim())
                .header("Cache-Control", "no-cache")
                .get()
                .build();
        Call call = client.newCall(req);
        activeCall = call;
        if (cancelled) {
            call.cancel();
            partFile.delete();
            return null;
        }
        postProgress(onProgress, "正在从阿里云 HTTPS 满速拉取 v" + manifest.versionName() + " 安装包…");
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long total = 0;
        try (Response resp = call.execute()) {
            if (!resp.isSuccessful() || resp.body() == null) {
                partFile.delete();
                throw new IOException("HTTP " + resp.code());
            }
            try (InputStream in = resp.body().byteStream();
                 FileOutputStream out = new FileOutputStream(partFile)) {
                byte[] buf = new byte[16384];
                int lastPct = -1;
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (cancelled) {
                        partFile.delete();
                        return null;
                    }
                    total += n;
                    if (total > manifest.apkSize()) {
                        partFile.delete();
                        throw new SecurityException("下载数据超出签名清单体积，已安全丢弃");
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                    int pct = (int) ((total * 100L) / manifest.apkSize());
                    if (pct / 10 != lastPct / 10) {
                        lastPct = pct;
                        postProgress(onProgress, "正在下载 v" + manifest.versionName() + "（" + pct + "%）…");
                    }
                }
                out.flush();
            }
        } catch (Exception e) {
            partFile.delete();
            throw e;
        } finally {
            if (activeCall == call) activeCall = null;
        }

        if (total != manifest.apkSize()) {
            partFile.delete();
            throw new SecurityException("安装包下载不完整，已丢弃");
        }
        String actualSha = toHex(md.digest());
        if (!actualSha.equals(manifest.sha256())) {
            partFile.delete();
            throw new SecurityException("安装包 SHA-256 校验不一致，已安全拦截");
        }
        if (!partFile.renameTo(finalFile)) {
            partFile.delete();
            throw new IOException("重命名已校验安装包失败");
        }
        try {
            verifyArchivePackageAndCertificate(finalFile, manifest);
        } catch (Exception e) {
            finalFile.delete();
            throw e;
        }
        File prev = cachedVerifiedApk;
        cachedVerifiedApk = finalFile;
        cachedSha256 = actualSha;
        if (prev != null && !prev.equals(finalFile)) prev.delete();
        return finalFile;
    }

    private static void pruneStaleOtaFiles(File otaDir, File keepFile) {
        File[] files = otaDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (keepFile != null && keepFile.equals(f)) continue;
            f.delete();
        }
    }

    /**
     * Opens a single read-only kernel FD, verifies exact byte length + SHA-256 directly on that FD,
     * and rewinds offset to 0 via lseek(SEEK_SET) to eliminate path-reopen TOCTOU before installation.
     */
    private static ParcelFileDescriptor openAndVerifyReadOnlyFd(File apkFile, UpdateManifest manifest) throws Exception {
        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(apkFile, ParcelFileDescriptor.MODE_READ_ONLY);
        boolean ok = false;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16384];
            long total = 0;
            FileDescriptor rawFd = pfd.getFileDescriptor();
            Os.lseek(rawFd, 0L, OsConstants.SEEK_SET);
            while (true) {
                int n = Os.read(rawFd, buf, 0, buf.length);
                if (n <= 0) break;
                total += n;
                if (total > manifest.apkSize()) {
                    throw new SecurityException("安装包句柄体积校验异常");
                }
                md.update(buf, 0, n);
            }
            if (total != manifest.apkSize() || !toHex(md.digest()).equals(manifest.sha256())) {
                throw new SecurityException("安装包句柄哈希复核不一致，已拦截");
            }
            Os.lseek(rawFd, 0L, OsConstants.SEEK_SET);
            ok = true;
            return pfd;
        } finally {
            if (!ok) {
                try { pfd.close(); } catch (IOException ignored) {}
            }
        }
    }

    private void verifyArchivePackageAndCertificate(File apkFile, UpdateManifest manifest) throws Exception {
        PackageManager pm = app.getPackageManager();
        PackageInfo archive = pm.getPackageArchiveInfo(
                apkFile.getAbsolutePath(),
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
        if (archive == null) {
            throw new SecurityException("无法解析下载的 APK 安装包");
        }
        if (!app.getPackageName().equals(archive.packageName)) {
            throw new SecurityException("安装包应用包名不匹配，已拦截");
        }
        if (archive.getLongVersionCode() != manifest.versionCode()) {
            throw new SecurityException("安装包内部版本号与签名清单不一致，已拦截");
        }
        if (archive.getLongVersionCode() <= BuildConfig.VERSION_CODE) {
            throw new SecurityException("拒绝降级或平级重复覆盖");
        }
        byte[][] installedCerts = installedSignerBytes();
        byte[][] archiveCerts = toRawCerts(activeSigners(archive.signingInfo));
        if (!sameSignerSet(installedCerts, archiveCerts)) {
            throw new SecurityException("安装包签名证书与本机版本不一致，已拦截");
        }
    }

    private InstallResult installVerifiedApk(File apkFile, UpdateManifest manifest) throws Exception {
        if (cancelled) {
            return new InstallResult(InstallMode.FAILED, "更新操作已取消");
        }
        ILineAudio binder = LineAccess.currentBinder();
        if (binder == null) {
            try {
                if (LineAccess.granted()) {
                    LineAccess.main.post(LineAccess::connect);
                    for (int i = 0; i < 12 && !cancelled; i++) {
                        Thread.sleep(200);
                        binder = LineAccess.currentBinder();
                        if (binder != null) break;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (cancelled) {
            return new InstallResult(InstallMode.FAILED, "更新操作已取消");
        }
        if (isCallBusy()) {
            return new InstallResult(InstallMode.FAILED, "来电切入，已暂停覆盖安装保住通话");
        }

        if (binder != null) {
            try (ParcelFileDescriptor pfd = openAndVerifyReadOnlyFd(apkFile, manifest)) {
                String err = binder.installSelfUpdate(pfd, manifest.apkSize());
                if (err == null || err.isEmpty()) {
                    return new InstallResult(InstallMode.SHIZUKU_COMMITTED,
                            "已向系统提交 Shizuku 无损热更新（v" + manifest.versionName() + "），正在等待系统完成切换（约 2–6 秒）…");
                }
                if (err.contains("通话") || err.contains("响铃") || err.contains("来电") || err.contains("正在执行")) {
                    return new InstallResult(InstallMode.FAILED, err);
                }
            } catch (SecurityException se) {
                throw se;
            } catch (Exception ignored) {
                // Fall through to Root / Downloads fallback
            }
        }

        if (cancelled) {
            return new InstallResult(InstallMode.FAILED, "更新操作已取消");
        }

        try (ParcelFileDescriptor rootFd = openAndVerifyReadOnlyFd(apkFile, manifest)) {
            InstallResult rootRes = tryRootInstall(rootFd, manifest.apkSize(), manifest.versionName());
            if (rootRes != null) return rootRes;
        } catch (SecurityException se) {
            throw se;
        } catch (Exception ignored) {}

        try (ParcelFileDescriptor dlFd = openAndVerifyReadOnlyFd(apkFile, manifest)) {
            String savedName = ensureExportedToDownloadsStatic(app, dlFd, manifest);
            return new InstallResult(InstallMode.SAVED_TO_DOWNLOADS,
                    "未检测到 Shizuku 运行：已将校验通过的安装包保存至系统「下载/" + savedName
                            + "」。启动 Shizuku 后再点「立即更新」可一键静默热更，或点下方「打开系统下载目录」手动安装。");
        } catch (SecurityException se) {
            throw se;
        } catch (Exception e) {
            return new InstallResult(InstallMode.FAILED,
                    "请先启动 Shizuku 服务后再点「立即更新」完成免确认覆盖安装");
        }
    }

    private InstallResult tryRootInstall(ParcelFileDescriptor verifiedFd, long apkSize, String versionName) {
        String sessionId = null;
        try {
            if (cancelled || isCallBusy()) return null;
            AudioUserService.CmdResult createRes = AudioUserService.runBoundedProcess(
                    List.of("su", "-c", "/system/bin/cmd package install-create -r --user 0 -S " + apkSize),
                    null, 0L, 6_000L);
            if (createRes.timedOut() || createRes.exitCode() != 0) return null;
            sessionId = AudioUserService.parseInstallSessionId(createRes.output());
            if (sessionId == null) return null;

            InputStream fdStream = new FileInputStream(verifiedFd.getFileDescriptor());
            AudioUserService.CmdResult writeRes = AudioUserService.runBoundedProcess(
                    List.of("su", "-c", "/system/bin/cmd package install-write -S " + apkSize + " " + sessionId + " base.apk -"),
                    fdStream, apkSize, 30_000L);
            if (writeRes.timedOut() || writeRes.stdinOverflow() || writeRes.stdinCopied() != apkSize || writeRes.exitCode() != 0) {
                abandonRootSession(sessionId);
                return null;
            }
            if (cancelled || isCallBusy()) {
                abandonRootSession(sessionId);
                return new InstallResult(InstallMode.FAILED, "来电切入或页面已关闭，已自动中止安装");
            }
            new ProcessBuilder(AudioUserService.buildRootDetachedCommitCommand(sessionId)).start();
            return new InstallResult(InstallMode.ROOT_COMMITTED,
                    "已向系统提交 Root 无损热更新（v" + versionName + "），正在等待系统完成切换（约 2–6 秒）…");
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            abandonRootSession(sessionId);
            return null;
        }
    }

    private static void abandonRootSession(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return;
        try {
            AudioUserService.runBoundedProcess(
                    List.of("su", "-c", "/system/bin/cmd package install-abandon " + sessionId),
                    null, 0L, 3_000L);
        } catch (Exception ignored) {}
    }

    private static boolean verifyExistingMediaStoreSha256(ContentResolver resolver, Uri uri,
                                                          long expectedSize, String expectedSha256) {
        try (AssetFileDescriptor afd = resolver.openAssetFileDescriptor(uri, "r")) {
            if (afd == null) return false;
            long declared = afd.getLength();
            if (declared >= 0 && declared != expectedSize) return false;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16384];
            long total = 0;
            try (InputStream in = afd.createInputStream()) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > expectedSize) return false;
                    md.update(buf, 0, n);
                }
            }
            return total == expectedSize && toHex(md.digest()).equals(expectedSha256);
        } catch (Exception e) {
            return false;
        }
    }

    private static String ensureExportedToDownloadsStatic(Context appCtx, ParcelFileDescriptor verifiedFd,
                                                          UpdateManifest manifest) throws Exception {
        SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_OTA, Context.MODE_PRIVATE);
        String prevSha = prefs.getString(KEY_EXPORT_SHA, "");
        String prevUriStr = prefs.getString(KEY_EXPORT_URI, "");
        String prevName = prefs.getString(KEY_EXPORT_NAME, "");
        ContentResolver resolver = appCtx.getContentResolver();
        if (manifest.sha256().equals(prevSha) && !prevUriStr.isEmpty() && !prevName.isEmpty()) {
            if (verifyExistingMediaStoreSha256(resolver, Uri.parse(prevUriStr), manifest.apkSize(), manifest.sha256())) {
                return prevName;
            }
        }

        String displayName = "PhoneReceptionist-v" + manifest.versionName() + ".apk";
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("无法写入系统下载目录");
        try {
            Os.lseek(verifiedFd.getFileDescriptor(), 0L, OsConstants.SEEK_SET);
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) throw new IOException("无法打开下载输出流");
                byte[] buf = new byte[16384];
                while (true) {
                    int n = Os.read(verifiedFd.getFileDescriptor(), buf, 0, buf.length);
                    if (n <= 0) break;
                    out.write(buf, 0, n);
                }
                out.flush();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, done, null, null);

            String actualName = displayName;
            try (android.database.Cursor c = resolver.query(uri,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String queried = c.getString(0);
                    if (queried != null && !queried.isBlank()) actualName = queried;
                }
            } catch (Exception ignored) {}

            prefs.edit()
                    .putString(KEY_EXPORT_SHA, manifest.sha256())
                    .putString(KEY_EXPORT_URI, uri.toString())
                    .putString(KEY_EXPORT_NAME, actualName)
                    .apply();
            return actualName;
        } catch (Exception e) {
            try { resolver.delete(uri, null, null); } catch (Exception ignored) {}
            throw e;
        }
    }

    static Intent viewDownloadsIntent() {
        return new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private boolean isCallBusy() {
        if (PhoneService.hasActiveCall()) return true;
        AudioManager am = app.getSystemService(AudioManager.class);
        return am != null && AudioUserService.isBusyAudioMode(am.getMode());
    }

    private static String fileSha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        }
        return toHex(md.digest());
    }

    private static byte[] readBoundedBytes(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0, n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) throw new SecurityException("响应数据超出上限");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private void postProgress(Consumer<String> cb, String text) {
        if (!cancelled && cb != null) LineAccess.main.post(() -> { if (!cancelled) cb.accept(text); });
    }

    private void postError(Consumer<String> cb, String text) {
        if (!cancelled && cb != null) LineAccess.main.post(() -> { if (!cancelled) cb.accept(text); });
    }

    private void postDone(Consumer<InstallResult> cb, InstallResult res) {
        if (!cancelled && cb != null) LineAccess.main.post(() -> { if (!cancelled) cb.accept(res); });
    }

    void cancel() {
        cancelled = true;
        Call call = activeCall;
        if (call != null) call.cancel();
    }
}
