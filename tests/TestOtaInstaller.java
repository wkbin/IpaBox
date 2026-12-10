// SPDX-License-Identifier: GPL-3.0-or-later

import dev.ipabox.app.OtaManifest;

import java.nio.charset.StandardCharsets;

public final class TestOtaInstaller {
    public static void main(String[] args) throws Exception {
        String itms = "itms-services://?action=download-manifest&url=https://192.168.110.11:8443/manifest.plist";
        String extracted = OtaManifest.extractDownloadUrl(itms);
        assertEq("https://192.168.110.11:8443/manifest.plist", extracted, "extract unencoded itms");

        String encodedItms = "itms-services://?action=download-manifest&url=https%3A%2F%2F10.0.0.5%2Fota%2Fapp.plist";
        assertEq("https://10.0.0.5/ota/app.plist", OtaManifest.extractDownloadUrl(encodedItms), "extract encoded itms");
        assertEq("https://example.com/a.ipa", OtaManifest.extractDownloadUrl("https://example.com/a.ipa"), "direct url");

        assertTrue(OtaManifest.isPrivateLanUrl("https://192.168.110.11:8443/manifest.plist"), "192.168 LAN");
        assertTrue(OtaManifest.isPrivateLanUrl("http://172.20.10.2/a.plist"), "172.16-31 LAN");
        assertTrue(OtaManifest.isPrivateLanUrl("http://mac.local:8080/a.plist"), ".local LAN");
        assertTrue(!OtaManifest.isPrivateLanUrl("https://cdn.example.com/manifest.plist"), "public host");

        String xmlAbs = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<plist version=\"1.0\"><dict><key>items</key><array><dict>"
                + "<key>assets</key><array><dict><key>kind</key><string>software-package</string>"
                + "<key>url</key><string>https://192.168.110.11:8443/builds/Demo.ipa</string></dict></array>"
                + "<key>metadata</key><dict><key>bundle-identifier</key><string>com.demo.ota</string>"
                + "<key>bundle-version</key><string>2.0.1</string><key>title</key><string>DemoOTA</string></dict>"
                + "</dict></array></dict></plist>";
        OtaManifest.ManifestInfo m1 = OtaManifest.parseManifest(
                xmlAbs.getBytes(StandardCharsets.UTF_8), "https://192.168.110.11:8443/manifest.plist");
        assertEq("https://192.168.110.11:8443/builds/Demo.ipa", m1.ipaUrl, "abs ipaUrl");
        assertEq("DemoOTA", m1.title, "manifest title");
        assertEq("com.demo.ota", m1.bundleId, "manifest bundleId");

        String xmlRel = xmlAbs.replace("https://192.168.110.11:8443/builds/Demo.ipa", "builds/RelDemo.ipa");
        OtaManifest.ManifestInfo m2 = OtaManifest.parseManifest(
                xmlRel.getBytes(StandardCharsets.UTF_8), "https://192.168.110.11:8443/ota/manifest.plist");
        assertEq("https://192.168.110.11:8443/ota/builds/RelDemo.ipa", m2.ipaUrl, "rel ipaUrl");

        System.out.println("PASS: TestOtaInstaller (itms-services URLs, LAN check, relative & absolute manifests)");
    }

    private static void assertEq(String expected, String actual, String label) {
        if (!expected.equals(actual)) {
            throw new AssertionError(label + ": expected '" + expected + "', got '" + actual + "'");
        }
    }

    private static void assertTrue(boolean cond, String label) {
        if (!cond) throw new AssertionError(label + ": expected true");
    }
}
