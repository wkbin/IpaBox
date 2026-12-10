// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Embedded HTTP/1.1 developer bridge for Mac/PC tooling (`tools/ipabox-dev`).
 * Accepts IPA uploads, triggers container install/launch/clear/uninstall, and streams guest logs.
 */
final class DevBridgeServer {
    private static final String TAG = "IpaBoxDev";
    private static final int MAX_HEADER_BYTES = 32 * 1024;
    private static final long MAX_IPA_BYTES = 2L << 30;
    private static final int COPY_BUF = 64 * 1024;

    private final Context app;
    private final int port;
    private final boolean allowLan;
    private final String token;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    DevBridgeServer(Context appContext, int port, boolean allowLan, String token) {
        this.app = appContext.getApplicationContext();
        this.port = port;
        this.allowLan = allowLan;
        this.token = token != null ? token : "";
    }

    synchronized void start() throws IOException {
        if (running) return;
        InetAddress bindAddr = InetAddress.getByName(allowLan ? "0.0.0.0" : "127.0.0.1");
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new java.net.InetSocketAddress(bindAddr, port), 16);
        serverSocket = ss;
        running = true;
        acceptThread = new Thread(this::acceptLoop, "ipabox-dev-accept");
        acceptThread.start();
        Log.i(TAG, "DevBridge listening on " + bindAddr.getHostAddress() + ":" + port);
    }

    synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) { }
            serverSocket = null;
        }
        pool.shutdownNow();
    }

    static String findLanIpv4() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (SocketException ignored) { }
        return null;
    }

    private void acceptLoop() {
        while (running && serverSocket != null) {
            try {
                Socket client = serverSocket.accept();
                pool.execute(() -> handleClient(client));
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept error", e);
                break;
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(30_000);
            InputStream in = s.getInputStream();
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 16 * 1024);

            InetAddress remote = s.getInetAddress();
            boolean isLoopback = remote != null && remote.isLoopbackAddress();
            if (!allowLan && !isLoopback) {
                writeJson(out, 403, "Forbidden", "{\"ok\":false,\"error\":\"LAN disabled\"}");
                return;
            }

            String headerBlock = readHeaders(in);
            if (headerBlock == null) return;

            String[] lines = headerBlock.split("\r\n");
            if (lines.length == 0) {
                writeJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Empty request\"}");
                return;
            }
            String[] reqParts = lines[0].split(" ");
            if (reqParts.length < 2) {
                writeJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Malformed request line\"}");
                return;
            }
            String method = reqParts[0].toUpperCase(Locale.ROOT);
            String rawTarget = reqParts[1];

            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int idx = lines[i].indexOf(':');
                if (idx > 0) {
                    headers.put(lines[i].substring(0, idx).trim().toLowerCase(Locale.ROOT),
                            lines[i].substring(idx + 1).trim());
                }
            }

            String path = rawTarget;
            Map<String, String> query = new HashMap<>();
            int qIdx = rawTarget.indexOf('?');
            if (qIdx >= 0) {
                path = rawTarget.substring(0, qIdx);
                parseQuery(rawTarget.substring(qIdx + 1), query);
            }

            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                serveAsset(out, "dev-console.html", "text/html; charset=utf-8", null);
                return;
            }
            if ("GET".equals(method) && "/tools/ipabox-dev".equals(path)) {
                serveAsset(out, "tools/ipabox-dev", "text/x-python; charset=utf-8",
                        "attachment; filename=\"ipabox-dev\"");
                return;
            }

            String origin = headers.get("origin");
            if (origin != null && !isAllowedOrigin(origin, headers.get("host"), port)) {
                writeJson(out, 403, "Forbidden",
                        "{\"ok\":false,\"error\":\"Cross-origin request rejected\"}");
                return;
            }

            String supplied = extractToken(headers);
            boolean tokenRequired = allowLan || !isLoopback;
            if ((tokenRequired && !constantTimeEquals(token, supplied))
                    || (!tokenRequired && supplied != null && !supplied.isEmpty() && !constantTimeEquals(token, supplied))) {
                writeJson(out, 401, "Unauthorized",
                        "{\"ok\":false,\"error\":\"Invalid or missing developer token\"}");
                return;
            }

            dispatch(method, path, query, headers, in, out, s);
        } catch (IOException e) {
            Log.d(TAG, "client closed: " + e.getMessage());
        } catch (RuntimeException e) {
            Log.w(TAG, "request handler error", e);
        }
    }

    private void dispatch(String method, String path, Map<String, String> query,
                          Map<String, String> headers, InputStream in, OutputStream out, Socket s)
            throws IOException {
        if ("GET".equals(method) && "/v1/status".equals(path)) {
            handleStatus(out);
            return;
        }
        if ("POST".equals(method) && "/v1/container/start".equals(path)) {
            if (Setup.needed(app)) {
                writeJson(out, 409, "Conflict", "{\"ok\":false,\"error\":\"Setup required\"}");
                return;
            }
            Kernel.State st = Kernel.boot(app);
            boolean ok = st == Kernel.State.RUNNING;
            writeJson(out, ok ? 200 : 500, ok ? "OK" : "Internal Server Error",
                    "{\"ok\":" + ok + ",\"state\":" + jsonStr(st.name()) + "}");
            return;
        }
        if ("POST".equals(method) && "/v1/container/stop".equals(path)) {
            Kernel.shutdown();
            writeJson(out, 200, "OK", "{\"ok\":true}");
            return;
        }
        if ("POST".equals(method) && "/v1/install".equals(path)) {
            handleInstall(query, headers, in, out);
            return;
        }
        if ("POST".equals(method) && "/v1/apps/launch".equals(path)) {
            String bundleId = query.get("bundleId");
            if (bundleId == null || bundleId.isEmpty()) {
                writeJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Missing bundleId\"}");
                return;
            }
            if (Setup.needed(app)) {
                writeJson(out, 409, "Conflict", "{\"ok\":false,\"error\":\"Setup required\"}");
                return;
            }
            String appName = query.get("name");
            if (appName == null || appName.isEmpty()) appName = bundleId;
            launchAppUiAndDaemon(bundleId, appName);
            writeJson(out, 200, "OK",
                    "{\"ok\":true,\"bundleId\":" + jsonStr(bundleId) + "}");
            return;
        }
        if ("POST".equals(method) && "/v1/apps/clear".equals(path)) {
            String bundleId = query.get("bundleId");
            if (bundleId == null || bundleId.isEmpty()) {
                writeJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Missing bundleId\"}");
                return;
            }
            boolean ok = AppRegistry.clearAppData(app, bundleId);
            writeJson(out, ok ? 200 : 500, ok ? "OK" : "Internal Server Error",
                    "{\"ok\":" + ok + ",\"bundleId\":" + jsonStr(bundleId) + "}");
            return;
        }
        if ("POST".equals(method) && "/v1/apps/uninstall".equals(path)) {
            String bundleId = query.get("bundleId");
            if (bundleId == null || bundleId.isEmpty()) {
                writeJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Missing bundleId\"}");
                return;
            }
            AppRegistry.AppInfo target = findUserApp(bundleId);
            if (target == null) {
                writeJson(out, 404, "Not Found", "{\"ok\":false,\"error\":\"App not found\"}");
                return;
            }
            boolean ok = AppRegistry.uninstallApp(app, target);
            writeJson(out, ok ? 200 : 500, ok ? "OK" : "Internal Server Error",
                    "{\"ok\":" + ok + ",\"bundleId\":" + jsonStr(bundleId) + "}");
            return;
        }
        if ("GET".equals(method) && "/v1/crashes".equals(path)) {
            handleCrashes(out);
            return;
        }
        if ("GET".equals(method) && "/v1/logs".equals(path)) {
            handleLogs(query, out, s);
            return;
        }
        writeJson(out, 404, "Not Found", "{\"ok\":false,\"error\":\"Unknown endpoint\"}");
    }

    private void handleStatus(OutputStream out) throws IOException {
        boolean setupNeeded = Setup.needed(app);
        boolean containerRunning = !setupNeeded && Kernel.isRunning();
        boolean gpu = ContainerSettings.isGpuEnabled(app);
        boolean hasDaemon = ContainerBridge.hasDirectLaunchDaemon(app);
        List<AppRegistry.AppInfo> apps = setupNeeded
                ? java.util.Collections.emptyList()
                : AppRegistry.scanUserApps(app);

        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"ok\":true");
        sb.append(",\"app\":\"IpaBox\"");
        sb.append(",\"version\":").append(jsonStr(versionName()));
        sb.append(",\"setupNeeded\":").append(setupNeeded);
        sb.append(",\"containerRunning\":").append(containerRunning);
        sb.append(",\"gpuEnabled\":").append(gpu);
        sb.append(",\"hasDirectLaunchDaemon\":").append(hasDaemon);
        sb.append(",\"bind\":").append(jsonStr((allowLan ? "0.0.0.0:" : "127.0.0.1:") + port));
        sb.append(",\"lanAllowed\":").append(allowLan);
        sb.append(",\"apps\":[");
        for (int i = 0; i < apps.size(); i++) {
            AppRegistry.AppInfo a = apps.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"bundleId\":").append(jsonStr(a.bundleId));
            sb.append(",\"name\":").append(jsonStr(a.displayName));
            sb.append(",\"version\":").append(jsonStr(a.version));
            sb.append(",\"dataBytes\":").append(AppRegistry.dataSize(app, a.bundleId));
            sb.append('}');
        }
        sb.append("]}");
        writeJson(out, 200, "OK", sb.toString());
    }

    private void handleInstall(Map<String, String> query, Map<String, String> headers,
                               InputStream in, OutputStream out) throws IOException {
        if (Setup.needed(app)) {
            writeJson(out, 409, "Conflict", "{\"ok\":false,\"error\":\"Setup required before installing\"}");
            return;
        }
        String lenStr = headers.get("content-length");
        if (lenStr == null) {
            writeJson(out, 411, "Length Required", "{\"ok\":false,\"error\":\"Content-Length header required\"}");
            return;
        }
        long len;
        try {
            len = Long.parseLong(lenStr);
        } catch (NumberFormatException e) {
            writeJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Invalid Content-Length\"}");
            return;
        }
        if (len <= 0 || len > MAX_IPA_BYTES) {
            writeJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Invalid payload size\"}");
            return;
        }

        String filename = headers.get("x-filename");
        if (filename == null || filename.isEmpty()) filename = "dev-upload.ipa";
        File tmpFile = new File(app.getCacheDir(), "dev-upload-" + System.currentTimeMillis() + ".ipa");
        try {
            try (OutputStream fos = new FileOutputStream(tmpFile)) {
                byte[] buf = new byte[COPY_BUF];
                long remaining = len;
                while (remaining > 0) {
                    int want = (int) Math.min(buf.length, remaining);
                    int n = in.read(buf, 0, want);
                    if (n < 0) {
                        writeJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Truncated upload body\"}");
                        return;
                    }
                    fos.write(buf, 0, n);
                    remaining -= n;
                }
            }

            IpaInstaller.InstallResult res = IpaInstaller.installFile(app, tmpFile, filename);
            if (!res.ok) {
                writeJson(out, 400, "Bad Request",
                        "{\"ok\":false,\"error\":" + jsonStr(res.error != null ? res.error : "Install failed") + "}");
                return;
            }

            if (!Kernel.isRunning()) {
                Kernel.boot(app);
            }

            boolean wantLaunch = "1".equals(query.get("launch")) || "true".equalsIgnoreCase(query.get("launch"));
            boolean launched = false;
            if (wantLaunch && res.bundleId != null && !res.bundleId.isEmpty()) {
                for (int i = 0; i < 20; i++) {
                    if (findUserApp(res.bundleId) != null) break;
                    try {
                        Thread.sleep(400);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                launchAppUiAndDaemon(res.bundleId, res.displayName != null ? res.displayName : res.bundleId);
                launched = true;
            }

            String json = "{\"ok\":true"
                    + ",\"bundleId\":" + jsonStr(res.bundleId)
                    + ",\"displayName\":" + jsonStr(res.displayName)
                    + ",\"launched\":" + launched
                    + "}";
            writeJson(out, 200, "OK", json);
        } finally {
            tmpFile.delete();
        }
    }

    private void handleCrashes(OutputStream out) throws IOException {
        List<File> crashes = listCrashFiles();
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"crashes\":[");
        for (int i = 0; i < crashes.size(); i++) {
            File f = crashes.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"name\":").append(jsonStr(f.getName()))
                    .append(",\"size\":").append(f.length())
                    .append(",\"mtimeMs\":").append(f.lastModified())
                    .append('}');
        }
        sb.append("]}");
        writeJson(out, 200, "OK", sb.toString());
    }

    private void handleLogs(Map<String, String> query, OutputStream out, Socket s) throws IOException {
        String source = query.get("source");
        if (source == null || source.isEmpty()) source = "ikernel";
        long tail = 65536L;
        String tailParam = query.get("tail");
        if (tailParam != null) {
            try {
                tail = Math.max(0L, Math.min(4L << 20, Long.parseLong(tailParam)));
            } catch (NumberFormatException ignored) { }
        }
        boolean follow = "1".equals(query.get("follow")) || "true".equalsIgnoreCase(query.get("follow"));

        File logFile = resolveLogFile(source);
        if (!follow) {
            byte[] data = readTailBytes(logFile, tail);
            String hdr = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "Content-Length: " + data.length + "\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
            if (data.length > 0) out.write(data);
            out.flush();
            return;
        }

        s.setSoTimeout(0);
        String hdr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        long offset = 0;
        if (logFile != null && logFile.isFile()) {
            long len = logFile.length();
            offset = Math.max(0L, len - tail);
            offset = streamRange(logFile, offset, len, out);
        }

        byte[] buf = new byte[16 * 1024];
        while (running && !s.isClosed()) {
            if ("crash".equals(source)) {
                File latest = resolveLogFile("crash");
                if (latest != null && !latest.equals(logFile)) {
                    logFile = latest;
                    offset = 0L;
                }
            }
            if (logFile != null && logFile.isFile()) {
                long len = logFile.length();
                if (len < offset) offset = 0L;
                if (len > offset) {
                    offset = streamRange(logFile, offset, len, out, buf);
                }
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private File resolveLogFile(String source) {
        File home = Kernel.home(app);
        switch (source.toLowerCase(Locale.ROOT)) {
            case "gpu":
                return new File(home, "gpu-host.log");
            case "crash": {
                List<File> crashes = listCrashFiles();
                return crashes.isEmpty() ? null : crashes.get(0);
            }
            case "ikernel":
            default:
                return new File(home, "ikernel.log");
        }
    }

    private List<File> listCrashFiles() {
        List<File> out = new ArrayList<>();
        File home = Kernel.home(app);
        for (String rel : new String[] {
                "root/private/var/mobile/Library/Logs/CrashReporter",
                "root/private/var/root/Library/Logs/CrashReporter"
        }) {
            File dir = new File(home, rel);
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f.isFile()) out.add(f);
            }
        }
        out.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return out;
    }

    private AppRegistry.AppInfo findUserApp(String bundleId) {
        for (AppRegistry.AppInfo info : AppRegistry.scanUserApps(app)) {
            if (bundleId.equals(info.bundleId)) return info;
        }
        return null;
    }

    private void launchAppUiAndDaemon(String bundleId, String appName) {
        if (!Kernel.isRunning()) {
            Kernel.boot(app);
        }
        Intent launch = new Intent(app, ContainerActivity.class)
                .putExtra(ContainerActivity.EXTRA_BUNDLE_ID, bundleId)
                .putExtra(ContainerActivity.EXTRA_APP_NAME, appName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        app.startActivity(launch);
        ContainerBridge.requestLaunch(app, bundleId);
    }

    private String versionName() {
        try {
            String vn = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
            return vn != null ? vn : "0.3.0";
        } catch (PackageManager.NameNotFoundException e) {
            return "0.3.0";
        }
    }

    private static byte[] readTailBytes(File f, long maxBytes) throws IOException {
        if (f == null || !f.isFile() || maxBytes <= 0) return new byte[0];
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            long start = Math.max(0L, len - maxBytes);
            int count = (int) Math.min(Integer.MAX_VALUE, len - start);
            byte[] out = new byte[count];
            raf.seek(start);
            raf.readFully(out);
            return out;
        }
    }

    private static long streamRange(File f, long start, long end, OutputStream out) throws IOException {
        return streamRange(f, start, end, out, new byte[16 * 1024]);
    }

    private static long streamRange(File f, long start, long end, OutputStream out, byte[] buf) throws IOException {
        if (end <= start) return start;
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start);
            long remaining = end - start;
            long pos = start;
            while (remaining > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) break;
                out.write(buf, 0, n);
                pos += n;
                remaining -= n;
            }
            out.flush();
            return pos;
        }
    }

    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
        int state = 0;
        while (buf.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b < 0) return buf.size() == 0 ? null : buf.toString("ISO-8859-1");
            buf.write(b);
            if ((state == 0 && b == '\r')
                    || (state == 1 && b == '\n')
                    || (state == 2 && b == '\r')
                    || (state == 3 && b == '\n')) {
                state++;
                if (state == 4) {
                    return buf.toString("ISO-8859-1");
                }
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
        return null;
    }

    private static void parseQuery(String qs, Map<String, String> out) {
        for (String pair : qs.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            try {
                if (eq > 0) {
                    out.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                } else {
                    out.put(URLDecoder.decode(pair, "UTF-8"), "");
                }
            } catch (IllegalArgumentException | IOException ignored) { }
        }
    }

    private static String extractToken(Map<String, String> headers) {
        String direct = headers.get("x-ipabox-token");
        if (direct != null && !direct.isEmpty()) return direct.trim();
        String auth = headers.get("authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return auth.substring(7).trim();
        }
        return null;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        byte[] ab = a.getBytes(StandardCharsets.UTF_8);
        byte[] bb = b.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(ab, bb);
    }

    private static void writeJson(OutputStream out, int code, String reason, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private void serveAsset(OutputStream out, String assetPath, String contentType, String contentDisposition)
            throws IOException {
        byte[] bytes;
        try (InputStream in = app.getAssets().open(assetPath)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16 * 1024];
            for (int n; (n = in.read(chunk)) > 0; ) {
                buf.write(chunk, 0, n);
            }
            bytes = buf.toByteArray();
        } catch (IOException e) {
            writeJson(out, 404, "Not Found", "{\"ok\":false,\"error\":\"Asset not found\"}");
            return;
        }
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 200 OK\r\n");
        hdr.append("Content-Type: ").append(contentType).append("\r\n");
        hdr.append("Content-Length: ").append(bytes.length).append("\r\n");
        if (contentDisposition != null) {
            hdr.append("Content-Disposition: ").append(contentDisposition).append("\r\n");
        }
        hdr.append("Cache-Control: no-store\r\n");
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static boolean isAllowedOrigin(String origin, String hostHeader, int port) {
        String trimmed = origin.trim();
        if (trimmed.equalsIgnoreCase("http://127.0.0.1:" + port)
                || trimmed.equalsIgnoreCase("http://localhost:" + port)) {
            return true;
        }
        return hostHeader != null && !hostHeader.isEmpty()
                && trimmed.equalsIgnoreCase("http://" + hostHeader.trim());
    }

    private static String jsonStr(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    else sb.append(ch);
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
