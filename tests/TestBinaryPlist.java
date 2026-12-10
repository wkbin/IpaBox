// SPDX-License-Identifier: GPL-3.0-or-later

import dev.ipabox.app.BinaryPlist;

import java.io.File;
import java.util.Map;

public final class TestBinaryPlist {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: TestBinaryPlist <binary.plist> <xml.plist>");
        }
        for (String path : args) {
            Map<String, Object> m = BinaryPlist.parse(new File(path));
            assertEq("com.example.ipabox", BinaryPlist.getString(m, "CFBundleIdentifier"), path + " id");
            assertEq("TestApp", BinaryPlist.getString(m, "CFBundleDisplayName"), path + " name");
            assertEq("1.2.3", BinaryPlist.getString(m, "CFBundleShortVersionString"), path + " ver");
            assertEq("AppIcon60x60", BinaryPlist.getFirstIconName(m), path + " icon");
            if (!Boolean.TRUE.equals(m.get("LSRequiresIPhoneOS"))) {
                throw new AssertionError(path + " boolean mismatch");
            }
            System.out.println("PASS: " + path + " -> " + m.get("CFBundleIdentifier") + " (" + m.get("CFBundleDisplayName") + ")");
        }
    }

    private static void assertEq(String expected, String actual, String label) {
        if (!expected.equals(actual)) {
            throw new AssertionError(label + ": expected '" + expected + "', got '" + actual + "'");
        }
    }
}
