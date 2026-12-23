package local.jiexian.phone;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.List;
import okhttp3.HttpUrl;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class PrivateUpdaterTest {
    @Test public void manifestV2SignatureVerificationProtectsAllFieldsIncludingPublishedAt() throws Exception {
        KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA");
        rsaGen.initialize(2048);
        KeyPair rsa = rsaGen.generateKeyPair();
        KeyPair wrongRsa = rsaGen.generateKeyPair();

        String sha = "e0ec986623f239290a0fd734f2e3dd85d34763d1b4a53644a40517a7d6dc9e95";
        String publishedAt = "2026-12-23 18:00";
        String notes = "• 适配 gpt-live-1.2\n• 阿里云 HTTPS 私有直连更新";
        String canonical = PrivateUpdater.canonicalManifestPayload(
                45, "2.0.3", "PhoneReceptionist-private.apk", 3500000L, sha, publishedAt, notes);

        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(rsa.getPrivate());
        signer.update(canonical.getBytes(StandardCharsets.UTF_8));
        String sigB64 = Base64.getEncoder().encodeToString(signer.sign());

        JSONObject validJson = new JSONObject()
                .put("versionCode", 45)
                .put("versionName", "2.0.3")
                .put("apkFile", "PhoneReceptionist-private.apk")
                .put("apkSize", 3500000L)
                .put("sha256", sha)
                .put("notes", notes)
                .put("publishedAt", publishedAt)
                .put("signature", sigB64);

        PrivateUpdater.UpdateManifest parsed = PrivateUpdater.parseAndVerifyManifest(validJson.toString(), rsa.getPublic());
        assertEquals(45, parsed.versionCode());
        assertEquals("2.0.3", parsed.versionName());
        assertEquals("PhoneReceptionist-private.apk", parsed.apkFile());
        assertEquals(3500000L, parsed.apkSize());
        assertEquals(sha, parsed.sha256());
        assertEquals(publishedAt, parsed.publishedAt());
        assertEquals(notes, parsed.notes());

        try {
            PrivateUpdater.parseAndVerifyManifest(validJson.toString(), wrongRsa.getPublic());
            fail("Expected SecurityException for wrong signing key");
        } catch (SecurityException expected) {}

        for (String field : new String[]{"sha256", "notes", "versionName", "apkFile", "publishedAt"}) {
            JSONObject tampered = new JSONObject(validJson.toString());
            tampered.put(field, field.equals("sha256")
                    ? "0000000000000000000000000000000000000000000000000000000000000000"
                    : field.equals("apkFile") ? "evil.apk"
                    : field.equals("publishedAt") ? "2099-01-01 00:00" : "tampered");
            try {
                PrivateUpdater.parseAndVerifyManifest(tampered.toString(), rsa.getPublic());
                fail("Expected SecurityException when tampering " + field);
            } catch (SecurityException expected) {}
        }

        KeyPairGenerator ecGen = KeyPairGenerator.getInstance("EC");
        ecGen.initialize(256);
        KeyPair ec = ecGen.generateKeyPair();
        Signature ecSigner = Signature.getInstance("SHA256withECDSA");
        ecSigner.initSign(ec.getPrivate());
        ecSigner.update(canonical.getBytes(StandardCharsets.UTF_8));
        JSONObject ecJson = new JSONObject(validJson.toString())
                .put("signature", Base64.getEncoder().encodeToString(ecSigner.sign()));
        assertEquals(45, PrivateUpdater.parseAndVerifyManifest(ecJson.toString(), ec.getPublic()).versionCode());
    }

    @Test public void httpsAndPinnedCaRequiredAndApkUrlResolutionBlocksTraversalAndCrossOrigin() {
        String fakeCaB64 = Base64.getEncoder().encodeToString(new byte[128]);
        assertFalse(PrivateUpdater.isConfigured("http://198.51.100.10/ota/manifest.json", "tok", fakeCaB64));
        assertFalse(PrivateUpdater.isConfigured("https://198.51.100.10:80/ota/manifest.json", "tok", ""));
        assertFalse(PrivateUpdater.isConfigured("https://198.51.100.10:80/ota/manifest.json", "tok", "not-base64!!!"));
        assertTrue(PrivateUpdater.isConfigured("https://198.51.100.10:80/ota/manifest.json", "tok", fakeCaB64));

        try {
            PrivateUpdater.resolveApkUrl("http://198.51.100.10/ota-secret123/manifest.json", "PhoneReceptionist-private.apk");
            fail("Expected SecurityException for cleartext http:// manifestUrl");
        } catch (SecurityException expected) {}

        HttpUrl resolved = PrivateUpdater.resolveApkUrl(
                "https://198.51.100.10:80/ota-secret123/manifest.json",
                "PhoneReceptionist-private.apk");
        assertEquals("https://198.51.100.10:80/ota-secret123/PhoneReceptionist-private.apk", resolved.toString());

        for (String bad : new String[]{
                "../secret.apk",
                "sub/app.apk",
                "https://evil.example.com/app.apk",
                "app.apk?redirect=1",
                "not-an-apk.dex",
                ""
        }) {
            try {
                PrivateUpdater.resolveApkUrl("https://198.51.100.10:80/ota-secret123/manifest.json", bad);
                fail("Expected SecurityException for unsafe apkFile: " + bad);
            } catch (SecurityException expected) {}
        }
    }

    @Test public void nonRecursiveFlatJsonParserRejectsDeepNestingWithoutStackOverflow() {
        String deepNest = "{\"a\":" + "{".repeat(25000) + "}".repeat(25001);
        try {
            PrivateUpdater.parseFlatJsonObject(deepNest);
            fail("Expected SecurityException on nested JSON");
        } catch (SecurityException expected) {}

        String dupKeys = "{\"versionCode\":45,\"versionCode\":46}";
        try {
            PrivateUpdater.parseFlatJsonObject(dupKeys);
            fail("Expected SecurityException on duplicate keys");
        } catch (SecurityException expected) {}
    }

    @Test public void boundedSubprocessReturnsAtTimeoutEvenWhenGrandchildHoldsPipesAndBlocksStdinLock() throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java").toString();
        Path sleeper = Files.createTempFile("HangTree", ".java");
        try {
            String src = "public class HangTree {"
                    + " public static void main(String[] a) throws Exception {"
                    + "   if (a.length == 0) {"
                    + "     new ProcessBuilder(System.getProperty(\"java.home\") + java.io.File.separator + \"bin\" + java.io.File.separator + \"java\","
                    + "       \"" + sleeper.toAbsolutePath().toString().replace("\\", "\\\\") + "\", \"child\").inheritIO().start();"
                    + "   }"
                    + "   System.out.print(\"Success: partial\"); System.out.flush();"
                    + "   Thread.sleep(6000);"
                    + " }"
                    + "}";
            Files.write(sleeper, src.getBytes(StandardCharsets.UTF_8));
            // 4 MB stdin payload forces BufferedOutputStream.write() to block in kernel pipe buffer while holding stream lock
            byte[] largePayload = new byte[4 * 1024 * 1024];
            long t0 = System.nanoTime();
            AudioUserService.CmdResult res = AudioUserService.runBoundedProcess(
                    List.of(javaBin, sleeper.toAbsolutePath().toString()),
                    new ByteArrayInputStream(largePayload),
                    largePayload.length,
                    500L);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue("Process must time out cleanly", res.timedOut());
            assertTrue("Async reaper must prevent BufferedOutputStream lock stall; elapsedMs=" + elapsedMs, elapsedMs < 1500L);
        } finally {
            Files.deleteIfExists(sleeper);
        }
    }

    @Test public void detachedCommitCommandsPassPosixShellSyntaxAndAndroid16AudioChecks() throws Exception {
        byte[] certA = new byte[]{1, 2, 3, 4};
        byte[] certB = new byte[]{5, 6, 7, 8};
        assertTrue(PrivateUpdater.sameSignerSet(new byte[][]{certA}, new byte[][]{certA.clone()}));
        assertTrue(PrivateUpdater.sameSignerSet(new byte[][]{certA, certB}, new byte[][]{certB, certA}));
        assertFalse(PrivateUpdater.sameSignerSet(new byte[][]{certA}, new byte[][]{certB}));
        assertFalse(PrivateUpdater.sameSignerSet(new byte[][]{certA}, new byte[][]{certA, certB}));
        assertFalse(PrivateUpdater.sameSignerSet(new byte[][]{}, new byte[][]{}));

        assertEquals("987654321", AudioUserService.parseInstallSessionId("Success: created install session [987654321]\n"));
        assertNull(AudioUserService.parseInstallSessionId("Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]"));
        assertNull(AudioUserService.parseInstallSessionId("Success: [123; reboot]"));
        assertNull(AudioUserService.parseInstallSessionId("Success: []"));

        String inner = AudioUserService.buildCommitInnerScript();
        assertEquals("Inner script must contain zero single quotes", -1, inner.indexOf('\''));
        assertTrue(inner.contains("Requested mode|Actual mode|mMode"));
        assertTrue(inner.contains("MODE_NORMAL"));
        assertTrue(inner.contains("Failed to read while dumping service"));
        assertTrue(inner.contains("exit 21"));

        List<String> shizukuCmd = AudioUserService.buildShizukuDetachedCommitCommand("12345");
        List<String> rootCmd = AudioUserService.buildRootDetachedCommitCommand("12345");
        assertEquals(6, shizukuCmd.size());
        assertEquals("12345", shizukuCmd.get(5));

        try {
            AudioUserService.buildShizukuDetachedCommitCommand("123;rm");
            fail("Expected IllegalArgumentException for unsafe sessionId");
        } catch (IllegalArgumentException expected) {}

        // Validate real POSIX shell parsing via bash --posix -n if available on host (Git Bash on Windows / Linux CI)
        String bashBin = findBashBinary();
        assertNotNull("Expected bash binary for POSIX syntax verification", bashBin);
        for (String scriptToParse : new String[]{inner, shizukuCmd.get(2), rootCmd.get(2)}) {
            byte[] scriptBytes = (scriptToParse + "\n").getBytes(StandardCharsets.UTF_8);
            AudioUserService.CmdResult parseRes = AudioUserService.runBoundedProcess(
                    List.of(bashBin, "--posix", "-n"),
                    new ByteArrayInputStream(scriptBytes), scriptBytes.length, 4000L);
            assertFalse("bash --posix -n timed out", parseRes.timedOut());
            assertEquals("POSIX shell syntax error in: " + scriptToParse + " -> " + parseRes.output(),
                    0, parseRes.exitCode());
        }

        // Behavioral replay of all 18 fail-closed & AOSP Android 14-16 bullet-prefixed scenarios
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0", 0, "  - Requested mode = MODE_NORMAL\n  - Actual mode = MODE_NORMAL", 0, 0, "commit");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0\n  mCallState=0", 0, "  - Requested mode = MODE_NORMAL\n  - Actual mode = MODE_NORMAL", 0, 0, "commit");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0", 0, "  - Requested mode = MODE_IN_COMMUNICATION\n  - Actual mode = MODE_IN_COMMUNICATION", 0, 20, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0\n  mCallState=0", 0, "  Requested mode = MODE_NORMAL\n  Actual mode = MODE_NORMAL", 0, 0, "commit");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=1", 0, "  Requested mode = MODE_NORMAL\n  Actual mode = MODE_NORMAL", 0, 20, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0\n  mCallState=2", 0, "  Requested mode = MODE_NORMAL\n  Actual mode = MODE_NORMAL", 0, 20, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0", 0, "  Requested mode = MODE_IN_COMMUNICATION\n  Actual mode = MODE_IN_COMMUNICATION", 0, 20, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0", 0, "  Requested mode = MODE_NORMAL\n  Actual mode = MODE_IN_CALL", 0, 20, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0", 0, "  Mode: MODE_CALL_SCREENING", 0, 20, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0", 0, "  Requested mode = MODE_FUTURE_ANDROID17_CALL", 0, 20, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0", 0, "  Actual mode = MODE_INVALID", 0, 21, "abandon");
        assertCommitScriptScenario(bashBin, inner, "", 0, "", 0, 21, "abandon");
        assertCommitScriptScenario(bashBin, inner, "Permission Denial: can't dump telephony.registry", 0, "Permission Denial: can't dump audio", 0, 21, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0\n*** SERVICE telephony.registry DUMP TIMEOUT (2000ms) EXPIRED ***", 0, "  Requested mode = MODE_NORMAL", 0, 21, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0\n*** SERVICE 'telephony.registry' DUMP FAILED: Failed to read while dumping service ***", 0, "  Requested mode = MODE_NORMAL", 0, 21, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0", 0, "  Requested mode = MODE_NORMAL\nError in poll while dumping service audio", 0, 21, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0", 1, "  Requested mode = MODE_NORMAL\n  Actual mode = MODE_NORMAL", 0, 21, "abandon");
        assertCommitScriptScenario(bashBin, inner, "  mCallState=0", 0, "  Requested mode = MODE_NORMAL\n  Actual mode = MODE_NORMAL", 1, 21, "abandon");
    }

    private static void assertCommitScriptScenario(String bashBin, String innerScript,
                                                   String telOut, int telExit,
                                                   String audOut, int audExit,
                                                   int expectedExit, String expectedAction) throws Exception {
        Path mockDir = Files.createTempDirectory("jiexian-mockbin-");
        try {
            Path logFile = mockDir.resolve("actions.log");
            Path telFile = mockDir.resolve("tel.txt");
            Path audFile = mockDir.resolve("aud.txt");
            Files.write(telFile, telOut.getBytes(StandardCharsets.UTF_8));
            Files.write(audFile, audOut.getBytes(StandardCharsets.UTF_8));

            String mockDirPosix = mockDir.toAbsolutePath().toString().replace('\\', '/');
            Files.write(mockDir.resolve("dumpsys"), ("#!/bin/sh\n"
                    + "for arg in \"$@\"; do\n"
                    + "  case \"$arg\" in\n"
                    + "    telephony.registry) cat \"" + mockDirPosix + "/tel.txt\"; exit " + telExit + " ;;\n"
                    + "    audio) cat \"" + mockDirPosix + "/aud.txt\"; exit " + audExit + " ;;\n"
                    + "  esac\n"
                    + "done\n").getBytes(StandardCharsets.UTF_8));
            Files.write(mockDir.resolve("cmd"), ("#!/bin/sh\n"
                    + "printf \"%s\\n\" \"$*\" >> \"" + mockDirPosix + "/actions.log\"\n"
                    + "exit 0\n").getBytes(StandardCharsets.UTF_8));
            Files.write(mockDir.resolve("am"), ("#!/bin/sh\n"
                    + "printf \"am %s\\n\" \"$*\" >> \"" + mockDirPosix + "/actions.log\"\n"
                    + "exit 0\n").getBytes(StandardCharsets.UTF_8));
            mockDir.resolve("dumpsys").toFile().setExecutable(true);
            mockDir.resolve("cmd").toFile().setExecutable(true);
            mockDir.resolve("am").toFile().setExecutable(true);

            String testable = innerScript
                    .replace("/system/bin/", mockDirPosix + "/")
                    .replace("sleep 1;", "sleep 0.01;")
                    .replace("sleep 0.08;", "sleep 0.01;");
            String driver = "run_inner() { " + testable + "\n}\nrun_inner 98765\n";
            byte[] driverBytes = driver.getBytes(StandardCharsets.UTF_8);
            AudioUserService.CmdResult res = AudioUserService.runBoundedProcess(
                    List.of(bashBin, "--posix"),
                    new ByteArrayInputStream(driverBytes), driverBytes.length, 4000L);
            assertFalse("Scenario timed out", res.timedOut());
            assertEquals("Unexpected exit code for tel=" + telOut + " aud=" + audOut, expectedExit, res.exitCode());
            String actions = Files.exists(logFile) ? new String(Files.readAllBytes(logFile), StandardCharsets.UTF_8) : "";
            if ("commit".equals(expectedAction)) {
                assertTrue("Expected install-commit in actions: " + actions, actions.contains("install-commit 98765"));
                assertFalse("Must not abandon on idle commit: " + actions, actions.contains("install-abandon"));
            } else {
                assertTrue("Expected install-abandon in actions: " + actions, actions.contains("install-abandon 98765"));
                assertFalse("Must NEVER commit when aborted: " + actions, actions.contains("install-commit"));
            }
        } finally {
            File[] children = mockDir.toFile().listFiles();
            if (children != null) for (File c : children) c.delete();
            Files.deleteIfExists(mockDir);
        }
    }

    private static String findBashBinary() {
        String[] candidates = new String[]{
                "C:\\Program Files\\Git\\bin\\bash.exe",
                "C:\\Program Files\\Git\\usr\\bin\\bash.exe",
                "/bin/bash",
                "/usr/bin/bash"
        };
        for (String c : candidates) {
            if (new File(c).isFile()) return c;
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
            for (String dir : pathEnv.split(File.pathSeparator)) {
                File f = new File(dir, win ? "bash.exe" : "bash");
                if (f.isFile()) return f.getAbsolutePath();
            }
        }
        return null;
    }
}
