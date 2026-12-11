package com.termux.window.control;

import android.os.Build;

import com.termux.shared.logger.Logger;
import com.termux.window.TermuxFloatService;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal loopback-only (127.0.0.1) HTTP/1.1 control server hosted directly inside
 * DeviceControlAccessibilityService so Termux / agy can take screenshots, read UI trees,
 * and dispatch taps/swipes/text synchronously with zero external dependencies.
 */
public class LocalControlServer {

    private static final String LOG_TAG = "TermuxFloatControlSrv";
    private static final int MAX_BODY_BYTES = 1024 * 1024; // 1 MB

    private final DeviceControlAccessibilityService mService;
    private final int mPort;
    private final ExecutorService mExecutor = Executors.newCachedThreadPool();

    private volatile boolean mRunning;
    private ServerSocket mServerSocket;

    public LocalControlServer(DeviceControlAccessibilityService service, int port) {
        mService = service;
        mPort = port;
    }

    public void start() {
        if (mRunning) return;
        mRunning = true;
        Thread acceptThread = new Thread(this::acceptLoop, "TermuxFloatControlAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public void stop() {
        mRunning = false;
        if (mServerSocket != null) {
            try {
                mServerSocket.close();
            } catch (IOException ignored) {
            }
            mServerSocket = null;
        }
        mExecutor.shutdownNow();
    }

    private void acceptLoop() {
        try {
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            mServerSocket = new ServerSocket();
            mServerSocket.setReuseAddress(true);
            mServerSocket.bind(new java.net.InetSocketAddress(loopback, mPort), 16);
            Logger.logInfo(LOG_TAG, "Listening on http://127.0.0.1:" + mPort);

            while (mRunning) {
                Socket client = mServerSocket.accept();
                mExecutor.execute(() -> handleClient(client));
            }
        } catch (IOException e) {
            if (mRunning) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Control server accept loop failed", e);
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeJson(out, 400, errorJson("Malformed HTTP request line"));
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String rawTarget = parts[1];

            String path = rawTarget;
            Map<String, String> query = new HashMap<>();
            int qIdx = rawTarget.indexOf('?');
            if (qIdx >= 0) {
                path = rawTarget.substring(0, qIdx);
                parseQuery(rawTarget.substring(qIdx + 1), query);
            }

            int contentLength = 0;
            String headerLine;
            while ((headerLine = readLine(in)) != null && !headerLine.isEmpty()) {
                int colon = headerLine.indexOf(':');
                if (colon > 0) {
                    String name = headerLine.substring(0, colon).trim().toLowerCase(Locale.US);
                    String val = headerLine.substring(colon + 1).trim();
                    if ("content-length".equals(name)) {
                        try {
                            contentLength = Integer.parseInt(val);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }

            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                writeJson(out, 413, errorJson("Request body too large"));
                return;
            }

            byte[] bodyBytes = contentLength > 0 ? readExact(in, contentLength) : new byte[0];
            String bodyStr = bodyBytes.length > 0 ? new String(bodyBytes, StandardCharsets.UTF_8) : "";

            dispatch(method, path, query, bodyStr, out);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Client handler error", e);
        }
    }

    private void dispatch(String method, String path, Map<String, String> query,
                          String bodyStr, OutputStream out) throws Exception {
        if ("GET".equals(method) && "/health".equals(path)) {
            int[] size = mService.getScreenSize();
            JSONObject res = new JSONObject()
                    .put("ok", true)
                    .put("service", "termux-float-control")
                    .put("port", mPort)
                    .put("apiLevel", Build.VERSION.SDK_INT)
                    .put("screenWidth", size[0])
                    .put("screenHeight", size[1])
                    .put("currentPackage", mService.getCurrentPackageName())
                    .put("floatVisible", TermuxFloatService.isFloatCurrentlyVisible());
            writeJson(out, 200, res);
            return;
        }

        if ("GET".equals(method) && "/screenshot".equals(path)) {
            int maxWidth = parseInt(query.get("maxWidth"), 720);
            int quality = parseInt(query.get("quality"), 75);
            boolean png = "png".equalsIgnoreCase(query.get("format"));
            boolean hideFloat = !"0".equals(query.get("hideFloat")) && !"false".equalsIgnoreCase(query.get("hideFloat"));
            boolean raw = "1".equals(query.get("raw")) || "true".equalsIgnoreCase(query.get("raw"));
            String savePath = query.get("save");
            boolean includeBase64 = "1".equals(query.get("base64")) || "true".equalsIgnoreCase(query.get("base64"))
                    || (savePath == null || savePath.trim().isEmpty());

            DeviceControlAccessibilityService.ScreenshotPayload shot =
                    mService.captureScreenshot(maxWidth, quality, png, hideFloat, savePath);
            if (!shot.ok) {
                writeJson(out, 500, errorJson(shot.error));
                return;
            }
            if (raw) {
                writeBytes(out, 200, shot.mimeType, shot.bytes);
                return;
            }
            JSONObject res = new JSONObject()
                    .put("ok", true)
                    .put("width", shot.width)
                    .put("height", shot.height)
                    .put("screenWidth", shot.screenWidth)
                    .put("screenHeight", shot.screenHeight)
                    .put("currentPackage", shot.currentPackage)
                    .put("mimeType", shot.mimeType);
            if (shot.savedPath != null) {
                res.put("path", shot.savedPath);
            }
            if (includeBase64) {
                res.put("base64", DeviceControlAccessibilityService.encodeBase64(shot.bytes));
            }
            writeJson(out, 200, res);
            return;
        }

        if ("GET".equals(method) && ("/ui".equals(path) || "/nodes".equals(path))) {
            int maxNodes = parseInt(query.get("maxNodes"), 80);
            boolean includeUnlabeled = "1".equals(query.get("all")) || "true".equalsIgnoreCase(query.get("all"));
            writeJson(out, 200, mService.dumpUiNodes(maxNodes, includeUnlabeled));
            return;
        }

        if ("POST".equals(method) && ("/tap".equals(path) || "/long_press".equals(path))) {
            JSONObject req = parseBodyJson(bodyStr);
            if (!req.has("x") || !req.has("y")) {
                writeJson(out, 400, errorJson("x and y are required"));
                return;
            }
            boolean isLong = "/long_press".equals(path);
            boolean normalized = req.optBoolean("normalized", true);
            long durationMs = req.optLong("durationMs", isLong ? 700L : 60L);
            Boolean hideFloat = req.has("hideFloat") ? req.optBoolean("hideFloat") : null;
            boolean indicator = req.optBoolean("indicator", true);

            int[] size = mService.getScreenSize();
            float px = mService.toPixelX(req.getDouble("x"), normalized, size[0]);
            float py = mService.toPixelY(req.getDouble("y"), normalized, size[1]);

            boolean ok = mService.performTap(px, py, durationMs, hideFloat, indicator);
            writeJson(out, 200, new JSONObject()
                    .put("ok", ok)
                    .put("action", isLong ? "long_press" : "tap")
                    .put("px", Math.round(px))
                    .put("py", Math.round(py))
                    .put("durationMs", durationMs));
            return;
        }

        if ("POST".equals(method) && "/swipe".equals(path)) {
            JSONObject req = parseBodyJson(bodyStr);
            double x1Val = req.has("x1") ? req.getDouble("x1") : req.getDouble("x");
            double y1Val = req.has("y1") ? req.getDouble("y1") : req.getDouble("y");
            double x2Val = req.getDouble("x2");
            double y2Val = req.getDouble("y2");
            boolean normalized = req.optBoolean("normalized", true);
            long durationMs = req.optLong("durationMs", 300L);
            Boolean hideFloat = req.has("hideFloat") ? req.optBoolean("hideFloat") : null;
            boolean indicator = req.optBoolean("indicator", true);

            int[] size = mService.getScreenSize();
            float px1 = mService.toPixelX(x1Val, normalized, size[0]);
            float py1 = mService.toPixelY(y1Val, normalized, size[1]);
            float px2 = mService.toPixelX(x2Val, normalized, size[0]);
            float py2 = mService.toPixelY(y2Val, normalized, size[1]);

            boolean ok = mService.performSwipe(px1, py1, px2, py2, durationMs, hideFloat, indicator);
            writeJson(out, 200, new JSONObject()
                    .put("ok", ok)
                    .put("action", "swipe")
                    .put("px1", Math.round(px1))
                    .put("py1", Math.round(py1))
                    .put("px2", Math.round(px2))
                    .put("py2", Math.round(py2))
                    .put("durationMs", durationMs));
            return;
        }

        if ("POST".equals(method) && "/type".equals(path)) {
            JSONObject req = parseBodyJson(bodyStr);
            String text = req.optString("text", "");
            boolean append = req.optBoolean("append", false);

            if (req.has("x") && req.has("y")) {
                boolean normalized = req.optBoolean("normalized", true);
                Boolean hideFloat = req.has("hideFloat") ? req.optBoolean("hideFloat") : null;
                boolean indicator = req.optBoolean("indicator", true);
                int[] size = mService.getScreenSize();
                float px = mService.toPixelX(req.getDouble("x"), normalized, size[0]);
                float py = mService.toPixelY(req.getDouble("y"), normalized, size[1]);
                mService.performTap(px, py, 60L, hideFloat, indicator);
                Thread.sleep(250);
            }

            boolean ok = mService.setFocusedText(text, append);
            writeJson(out, 200, new JSONObject()
                    .put("ok", ok)
                    .put("action", "type")
                    .put("length", text.length()));
            return;
        }

        if ("POST".equals(method) && "/action".equals(path)) {
            JSONObject req = parseBodyJson(bodyStr);
            String action = req.optString("action", "");
            boolean ok = mService.performNamedGlobalAction(action);
            writeJson(out, ok ? 200 : 400, new JSONObject()
                    .put("ok", ok)
                    .put("action", action));
            return;
        }

        if ("POST".equals(method) && "/open_app".equals(path)) {
            JSONObject req = parseBodyJson(bodyStr);
            String pkg = req.has("packageName") ? req.optString("packageName", "") : req.optString("package", "");
            boolean ok = mService.launchAppPackage(pkg);
            writeJson(out, ok ? 200 : 404, new JSONObject()
                    .put("ok", ok)
                    .put("packageName", pkg));
            return;
        }

        if ("POST".equals(method) && "/float".equals(path)) {
            JSONObject req = parseBodyJson(bodyStr);
            boolean visible = req.optBoolean("visible", true);
            boolean ok = TermuxFloatService.setFloatVisible(visible);
            writeJson(out, 200, new JSONObject()
                    .put("ok", ok)
                    .put("visible", visible));
            return;
        }

        writeJson(out, 404, errorJson("Not found: " + method + " " + path));
    }

    private static JSONObject parseBodyJson(String bodyStr) throws Exception {
        if (bodyStr == null || bodyStr.trim().isEmpty()) {
            return new JSONObject();
        }
        return new JSONObject(bodyStr);
    }

    private static JSONObject errorJson(String message) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("ok", false);
            obj.put("error", message != null ? message : "Unknown error");
        } catch (Exception ignored) {
        }
        return obj;
    }

    private static void parseQuery(String qs, Map<String, String> out) {
        if (qs == null || qs.isEmpty()) return;
        for (String pair : qs.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            try {
                if (eq >= 0) {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    out.put(k, v);
                } else {
                    out.put(URLDecoder.decode(pair, "UTF-8"), "1");
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static int parseInt(String val, int fallback) {
        if (val == null || val.isEmpty()) return fallback;
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
            if (baos.size() > 8192) break;
        }
        if (b == -1 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(buf, offset, length - offset);
            if (n == -1) break;
            offset += n;
        }
        if (offset == length) return buf;
        byte[] trimmed = new byte[offset];
        System.arraycopy(buf, 0, trimmed, 0, offset);
        return trimmed;
    }

    private static void writeJson(OutputStream out, int status, JSONObject json) throws IOException {
        byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
        writeBytes(out, status, "application/json; charset=utf-8", body);
    }

    private static void writeBytes(OutputStream out, int status, String contentType, byte[] body) throws IOException {
        String reason = status == 200 ? "OK"
                : status == 400 ? "Bad Request"
                : status == 404 ? "Not Found"
                : status == 413 ? "Payload Too Large"
                : "Internal Server Error";
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
