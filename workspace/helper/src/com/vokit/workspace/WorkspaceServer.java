package com.vokit.workspace;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * VOkit workspace helper. Runs under ADB shell via app_process and owns
 * independent Android virtual displays, virtual-display H.264 encoders and
 * per-display input injection.
 */
public final class WorkspaceServer {
    static final String SOCKET_NAME = "vokit_workspace";
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    private static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 << 9;
    private static final int FLAG_TRUSTED = 1 << 10;
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
    private static final int FLAG_OWN_FOCUS = 1 << 14;
    private static final int FLAG_DEVICE_DISPLAY_GROUP = 1 << 15;
    private static final int FLAG_ALLOWS_CONTENT_MODE_SWITCH = 1 << 17;
    private static final int FLAG_PUBLIC = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
    private static final int FLAG_PRESENTATION = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
    private static final int FLAG_OWN_CONTENT_ONLY = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
    private static final int COMMON_FLAGS = FLAG_PUBLIC | FLAG_PRESENTATION | FLAG_SUPPORTS_TOUCH
            | FLAG_ROTATES_WITH_CONTENT | FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP
            | FLAG_ALWAYS_UNLOCKED | FLAG_TOUCH_FEEDBACK_DISABLED | FLAG_OWN_FOCUS
            | FLAG_DEVICE_DISPLAY_GROUP | FLAG_DESTROY_CONTENT_ON_REMOVAL;

    private static final Map<Integer, DisplayRecord> DISPLAYS = new ConcurrentHashMap<>();
    private static final List<AudioClient> AUDIO_CLIENTS = new ArrayList<>();
    private static WorkspaceAudio AUDIO_CAPTURE;

    interface FrameSink {
        void onConfig(byte[] data);
        void onFrame(byte[] data);
    }

    private WorkspaceServer() {
    }

    public static void main(String[] args) {
        try {
            WorkspaceEnv.init();
            WorkspaceAudio.recoverVolume();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    synchronized (AUDIO_CLIENTS) {
                        if (AUDIO_CAPTURE != null) {
                            AUDIO_CAPTURE.stop();
                            AUDIO_CAPTURE = null;
                        }
                    }
                    WorkspaceEnv.leaveOffscreenInteractive();
                    WorkspaceEnv.releaseWakeLock();
                } catch (Throwable ignored) {
                }
            }));
            LocalServerSocket server = new LocalServerSocket(SOCKET_NAME);
            Thread keeper = new Thread(WorkspaceServer::keepDisplaysAwake, "vokit-ws-power");
            keeper.setDaemon(true);
            keeper.start();
            System.err.println("vokit-workspace helper ready");
            while (true) {
                LocalSocket socket = server.accept();
                Thread worker = new Thread(() -> handleConnection(socket), "vokit-ws-conn");
                worker.setDaemon(true);
                worker.start();
            }
        } catch (Throwable error) {
            error.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void keepDisplaysAwake() {
        while (true) {
            try {
                if (!DISPLAYS.isEmpty()) {
                    if (!WorkspaceEnv.isInteractive() && !WorkspaceEnv.isForcedPanelOff()) {
                        WorkspaceEnv.enterOffscreenInteractive();
                    }
                    if (WorkspaceEnv.isForcedPanelOff()) {
                        WorkspaceEnv.setPhysicalDisplayPower(false);
                    }
                    WorkspaceEnv.acquireWakeLock();
                    for (DisplayRecord record : DISPLAYS.values()) {
                        if (record.virtualDisplay != null) {
                            WorkspaceEnv.requestDisplayPower(record.id, true);
                        }
                    }
                }
                Thread.sleep(500);
            } catch (InterruptedException interrupted) {
                return;
            } catch (Throwable error) {
                System.err.println("vokit-workspace power keeper error: " + error);
            }
        }
    }

    private static void handleConnection(LocalSocket socket) {
        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8), 64 * 1024);
            String first = reader.readLine();
            if (first == null) {
                socket.close();
                return;
            }
            JSONObject hello = new JSONObject(first);
            String type = hello.optString("type", "control");
            if ("stream".equals(type)) {
                handleStream(socket, hello.getInt("displayId"), reader);
            } else if ("audio".equals(type)) {
                handleAudio(socket, reader);
            } else {
                handleControl(socket, reader);
            }
        } catch (Throwable error) {
            System.err.println("vokit-workspace connection error: " + error);
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void handleControl(LocalSocket socket, BufferedReader reader) throws IOException {
        OutputStream out = socket.getOutputStream();
        String line;
        while ((line = reader.readLine()) != null) {
            JSONObject response;
            try {
                response = dispatch(new JSONObject(line));
            } catch (Throwable error) {
                response = new JSONObject();
                try {
                    response.put("ok", false);
                    response.put("error", String.valueOf(error.getMessage() == null ? error.toString() : error.getMessage()));
                } catch (Throwable ignored) {
                }
            }
            byte[] encoded = (response.toString() + "\n").getBytes(StandardCharsets.UTF_8);
            synchronized (out) {
                out.write(encoded);
                out.flush();
            }
        }
    }

    private static JSONObject dispatch(JSONObject request) throws Exception {
        JSONObject response = new JSONObject();
        String op = request.optString("op");
        switch (op) {
            case "ping":
                response.put("ok", true);
                response.put("android", Build.VERSION.RELEASE);
                response.put("sdk", Build.VERSION.SDK_INT);
                response.put("model", Build.MODEL);
                return response;
            case "apps":
                return appsResponse();
            case "create":
                return createDisplay(request);
            case "resize":
                return resizeDisplay(request);
            case "destroy":
                return destroyDisplay(request);
            case "launch":
                return launchOnDisplay(request);
            case "home":
                return launchHomeOnDisplay(request);
            case "input":
                return inputOnDisplay(request);
            default:
                response.put("ok", false);
                response.put("error", "unknown op");
                return response;
        }
    }

    private static JSONObject appsResponse() throws Exception {
        JSONArray raw = WorkspaceEnv.listApps();
        List<JSONObject> apps = new ArrayList<>();
        for (int i = 0; i < raw.length(); i++) {
            apps.add(raw.getJSONObject(i));
        }
        Collections.sort(apps, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject left, JSONObject right) {
                return left.optString("label").compareToIgnoreCase(right.optString("label"));
            }
        });
        JSONArray sorted = new JSONArray();
        for (JSONObject app : apps) {
            sorted.put(app);
        }
        JSONObject response = new JSONObject();
        response.put("ok", true);
        response.put("apps", sorted);
        return response;
    }

    private static JSONObject createDisplay(JSONObject request) throws Exception {
        String kind = request.optString("kind", "app");
        boolean desktop = "desktop".equals(kind);
        boolean mirror = "mirror".equals(kind);
        boolean deferLaunch = request.optBoolean("defer_launch", false);
        int width = clamp(request.optInt("width", 900), 160, 4096);
        int height = clamp(request.optInt("height", 700), 160, 4096);
        int dpi = clamp(request.optInt("dpi", 240), 72, 640);
        int fps = clamp(request.optInt("fps", 60), 15, 120);
        int refresh = clamp(request.optInt("refresh", fps), 15, 120);
        int bitrate = clamp(request.optInt("bitrate", defaultBitrate(width, height, fps)), 500_000, 40_000_000);
        String name = request.optString("name", desktop ? "vokit-desktop" : mirror ? "vokit-mirror" : "vokit-app");
        int sourceDisplayId = request.optInt("source_display_id", 0);

        // vivo sets mirror_built_in_display=1, which makes displays using
        // ALLOWS_CONTENT_MODE_SWITCH unable to host tasks. Use an ordinary
        // system-decorated virtual display for desktop mode and switch that
        // display to freeform windowing after creation instead.
        int flags = COMMON_FLAGS | FLAG_OWN_CONTENT_ONLY | FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS;

        DisplayRecord record = new DisplayRecord();
        record.kind = kind;
        record.desktop = desktop;
        record.mirror = mirror;
        record.sourceDisplayId = sourceDisplayId;
        record.width = width;
        record.height = height;
        record.dpi = dpi;
        record.fps = fps;
        record.refreshRate = refresh;
        record.packageName = request.optString("package", "");
        record.activityName = request.optString("activity", "");

        DisplayManager dm = WorkspaceEnv.displayManager();
        Surface surface = null;
        MediaCodec codec = null;
        try {
            MediaCodec[] holder = new MediaCodec[1];
            Encoder encoder = new Encoder(record, width, height, fps, bitrate, holder);
            codec = holder[0];
            surface = encoder.getSurface();
            VirtualDisplayConfig.Builder builder = new VirtualDisplayConfig.Builder(name, width, height, dpi)
                    .setFlags(flags)
                    .setSurface(surface);
            if (refresh > 0) {
                builder.setRequestedRefreshRate((float) refresh);
            }
            VirtualDisplay vd;
            if (mirror) {
                vd = WorkspaceEnv.createMirrorDisplay(name, width, height, sourceDisplayId, surface);
            } else {
                vd = dm.createVirtualDisplay(builder.build());
            }
            if (vd == null || vd.getDisplay() == null) {
                encoder.stop();
                throw new IllegalStateException("virtual display was not created");
            }
            int id = vd.getDisplay().getDisplayId();
            record.id = id;
            record.inputDisplayId = mirror ? sourceDisplayId : id;
            int[] sourceSize = mirror ? WorkspaceEnv.displayRealSize(sourceDisplayId) : null;
            record.inputWidth = sourceSize != null && sourceSize.length == 2 && sourceSize[0] > 0 ? sourceSize[0] : width;
            record.inputHeight = sourceSize != null && sourceSize.length == 2 && sourceSize[1] > 0 ? sourceSize[1] : height;
            record.virtualDisplay = vd;
            record.encoder = encoder;
            DISPLAYS.put(id, record);

            boolean launched = true;
            if (!mirror && !deferLaunch && !record.packageName.isEmpty()) {
                launched = WorkspaceEnv.launchActivity(id, record.packageName, record.activityName);
            }
            WorkspaceEnv.acquireWakeLock();
            WorkspaceEnv.requestDisplayPower(id, true);
            encoder.requestSyncFrame();

            JSONObject response = new JSONObject();
            response.put("ok", true);
            response.put("display_id", id);
            response.put("kind", kind);
            response.put("width", width);
            response.put("height", height);
            response.put("dpi", dpi);
            response.put("fps", fps);
            response.put("refresh", refresh);
            response.put("launched", launched);
            response.put("input_width", record.inputWidth);
            response.put("input_height", record.inputHeight);
            return response;
        } catch (Throwable error) {
            try {
                if (surface != null) {
                    surface.release();
                }
                if (codec != null) {
                    codec.release();
                }
            } catch (Throwable ignored) {
            }
            throw error;
        }
    }

    private static JSONObject resizeDisplay(JSONObject request) throws Exception {
        int id = request.getInt("displayId");
        DisplayRecord record = DISPLAYS.get(id);
        if (record == null) {
            throw new IllegalStateException("display not found");
        }
        int width = clamp(request.optInt("width", record.width), 160, 4096);
        int height = clamp(request.optInt("height", record.height), 160, 4096);
        synchronized (record) {
            if (width == record.width && height == record.height) {
                return displayResponse(record);
            }
            int bitrate = clamp(request.optInt("bitrate", defaultBitrate(width, height, record.fps)), 500_000, 40_000_000);
            Encoder replacement = new Encoder(record, width, height, record.fps, bitrate, new MediaCodec[1]);
            Encoder old = record.encoder;
            record.virtualDisplay.resize(width, height, record.dpi);
            record.virtualDisplay.setSurface(replacement.getSurface());
            record.encoder = replacement;
            record.width = width;
            record.height = height;
            if (record.mirror) {
                int[] sourceSize = WorkspaceEnv.displayRealSize(record.sourceDisplayId);
                if (sourceSize != null && sourceSize.length == 2 && sourceSize[0] > 0) {
                    record.inputWidth = sourceSize[0];
                    record.inputHeight = sourceSize[1];
                }
            } else {
                record.inputWidth = width;
                record.inputHeight = height;
            }
            if (old != null) {
                old.stop();
            }
            replacement.requestSyncFrame();
            broadcastMetadata(record);
            return displayResponse(record);
        }
    }

    private static JSONObject displayResponse(DisplayRecord record) throws Exception {
        JSONObject response = new JSONObject();
        response.put("ok", true);
        response.put("display_id", record.id);
        response.put("width", record.width);
        response.put("height", record.height);
        response.put("dpi", record.dpi);
        return response;
    }

    private static JSONObject destroyDisplay(JSONObject request) throws Exception {
        int id = request.getInt("displayId");
        DisplayRecord record = DISPLAYS.remove(id);
        if (record != null) {
            record.close();
        }
        if (DISPLAYS.isEmpty()) {
            WorkspaceEnv.leaveOffscreenInteractive();
            WorkspaceEnv.releaseWakeLock();
        }
        JSONObject response = new JSONObject();
        response.put("ok", true);
        return response;
    }

    private static JSONObject launchHomeOnDisplay(JSONObject request) throws Exception {
        int id = request.getInt("displayId");
        DisplayRecord record = DISPLAYS.get(id);
        if (record == null) {
            throw new IllegalStateException("display not found");
        }
        boolean launched = WorkspaceEnv.launchHomeActivity(id);
        JSONObject response = new JSONObject();
        response.put("ok", launched);
        if (!launched) {
            response.put("error", "home activity launch denied");
        }
        return response;
    }

    private static JSONObject launchOnDisplay(JSONObject request) throws Exception {
        int id = request.getInt("displayId");
        DisplayRecord record = DISPLAYS.get(id);
        if (record == null) {
            throw new IllegalStateException("display not found");
        }
        String pkg = request.getString("package");
        String activity = request.optString("activity", "");
        boolean launched = WorkspaceEnv.launchActivity(id, pkg, activity);
        JSONObject response = new JSONObject();
        response.put("ok", launched);
        if (!launched) {
            response.put("error", "activity launch denied");
        }
        return response;
    }

    private static JSONObject inputOnDisplay(JSONObject request) throws Exception {
        int id = request.getInt("displayId");
        DisplayRecord record = DISPLAYS.get(id);
        if (record == null) {
            throw new IllegalStateException("display not found");
        }
        boolean injected = injectInput(record, request);
        JSONObject response = new JSONObject();
        response.put("ok", injected);
        if (!injected) {
            response.put("error", "input injection denied");
        }
        return response;
    }

    private static void handleStream(LocalSocket socket, int displayId, BufferedReader reader) throws IOException {
        DisplayRecord record = DISPLAYS.get(displayId);
        if (record == null) {
            throw new IOException("display not found");
        }
        StreamClient client = new StreamClient(socket);
        synchronized (record) {
            record.streams.add(client);
            Encoder encoder = record.encoder;
            if (encoder != null) {
                byte[] config = encoder.getConfig();
                if (config != null) {
                    client.sendConfig(config);
                }
            }
            sendMetadata(record, client);
            if (record.encoder != null) {
                record.encoder.requestSyncFrame();
            }
        }
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                try {
                    JSONObject input = new JSONObject(line);
                    injectInput(record, input);
                } catch (Throwable error) {
                    System.err.println("vokit-workspace input error: " + error);
                }
            }
        } finally {
            synchronized (record) {
                record.streams.remove(client);
            }
            client.close();
        }
    }

    private static void handleAudio(LocalSocket socket, BufferedReader reader) throws IOException {
        AudioClient client = new AudioClient(socket);
        synchronized (AUDIO_CLIENTS) {
            AUDIO_CLIENTS.add(client);
            if (AUDIO_CAPTURE == null) {
                WorkspaceAudio capture = new WorkspaceAudio(WorkspaceServer::broadcastAudio);
                try {
                    capture.start();
                    AUDIO_CAPTURE = capture;
                } catch (Throwable error) {
                    System.err.println("vokit-workspace audio unavailable: " + error);
                    AUDIO_CLIENTS.remove(client);
                    client.close();
                }
            }
        }
        try {
            while (reader.readLine() != null) {
                // Audio connections are output-only; keep reading to notice close.
            }
        } catch (IOException ignored) {
        } finally {
            WorkspaceAudio capture = null;
            synchronized (AUDIO_CLIENTS) {
                AUDIO_CLIENTS.remove(client);
                if (AUDIO_CLIENTS.isEmpty() && AUDIO_CAPTURE != null) {
                    capture = AUDIO_CAPTURE;
                    AUDIO_CAPTURE = null;
                }
            }
            client.close();
            if (capture != null) {
                capture.stop();
            }
        }
    }

    private static void broadcastAudio(byte[] pcm) {
        List<AudioClient> snapshot;
        synchronized (AUDIO_CLIENTS) {
            if (AUDIO_CLIENTS.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<>(AUDIO_CLIENTS);
        }
        for (AudioClient client : snapshot) {
            client.sendAudio(pcm);
        }
    }

    private static void sendMetadata(DisplayRecord record, StreamClient client) {
        try {
            JSONObject info = new JSONObject();
            info.put("display_id", record.id);
            info.put("kind", record.kind);
            info.put("width", record.width);
            info.put("height", record.height);
            info.put("dpi", record.dpi);
            info.put("fps", record.fps);
            info.put("refresh", record.refreshRate);
            info.put("source_display_id", record.sourceDisplayId);
            info.put("stage", "display");
            client.sendMetadata(info.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private static void broadcastMetadata(DisplayRecord record) {
        List<StreamClient> snapshot;
        synchronized (record) {
            snapshot = new ArrayList<>(record.streams);
        }
        for (StreamClient client : snapshot) {
            sendMetadata(record, client);
        }
    }

    private static boolean injectInput(DisplayRecord record, JSONObject input) {
        String kind = input.optString("kind");
        switch (kind) {
            case "touch":
                return injectTouch(record, input);
            case "scroll":
                return injectScroll(record, input);
            case "key":
                return WorkspaceEnv.key(record.inputDisplayId, input.optString("action", "down").equals("up")
                                ? android.view.KeyEvent.ACTION_UP : android.view.KeyEvent.ACTION_DOWN,
                        input.optInt("keycode"), input.optInt("meta", 0));
            case "text":
                return WorkspaceEnv.text(record.inputDisplayId, input.optString("text", ""));
            case "tap":
                float x = (float) input.optDouble("x", 0);
                float y = (float) input.optDouble("y", 0);
                boolean down = sendTouch(record, MotionEvent.ACTION_DOWN, x, y, 0);
                boolean up = sendTouch(record, MotionEvent.ACTION_UP, x, y, 0);
                return down && up;
            default:
                return false;
        }
    }

    private static boolean injectTouch(DisplayRecord record, JSONObject input) {
        String action = input.optString("action", "move");
        float x = (float) input.optDouble("x", 0);
        float y = (float) input.optDouble("y", 0);
        int motionAction;
        if ("down".equals(action)) {
            motionAction = MotionEvent.ACTION_DOWN;
            synchronized (record) {
                record.touchDownTime = SystemClock.uptimeMillis();
            }
        } else if ("up".equals(action)) {
            motionAction = MotionEvent.ACTION_UP;
        } else if ("cancel".equals(action)) {
            motionAction = MotionEvent.ACTION_CANCEL;
        } else {
            motionAction = MotionEvent.ACTION_MOVE;
        }
        return sendTouch(record, motionAction, x, y, input.optInt("pointer", 0));
    }

    private static float scaleX(DisplayRecord record, float x) {
        if (record.width <= 0 || record.inputWidth <= 0) {
            return x;
        }
        return x * record.inputWidth / record.width;
    }

    private static float scaleY(DisplayRecord record, float y) {
        if (record.height <= 0 || record.inputHeight <= 0) {
            return y;
        }
        return y * record.inputHeight / record.height;
    }

    private static boolean sendTouch(DisplayRecord record, int action, float rawX, float rawY, int pointerId) {
        float x = scaleX(record, rawX);
        float y = scaleY(record, rawY);
        long now = SystemClock.uptimeMillis();
        long downTime;
        synchronized (record) {
            if (action == MotionEvent.ACTION_DOWN) {
                record.touchDownTime = now;
            }
            downTime = record.touchDownTime == 0 ? now : record.touchDownTime;
        }
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[1];
        properties[0] = new MotionEvent.PointerProperties();
        properties[0].id = pointerId;
        properties[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = action == MotionEvent.ACTION_UP ? 0f : 1f;
        coords[0].size = 1f;
        MotionEvent event = MotionEvent.obtain(downTime, now, action, 1, properties, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        boolean result = false;
        if (event != null) {
            result = WorkspaceEnv.inject(event, record.inputDisplayId);
            event.recycle();
        }
        return result;
    }

    private static boolean injectScroll(DisplayRecord record, JSONObject input) {
        float x = scaleX(record, (float) input.optDouble("x", 0));
        float y = scaleY(record, (float) input.optDouble("y", 0));
        float hscroll = (float) input.optDouble("hscroll", 0);
        float vscroll = (float) input.optDouble("vscroll", 0);
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[1];
        properties[0] = new MotionEvent.PointerProperties();
        properties[0].id = 0;
        properties[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = x;
        coords[0].y = y;
        coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll);
        coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);
        MotionEvent event = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, properties,
                coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        boolean result = false;
        if (event != null) {
            result = WorkspaceEnv.inject(event, record.inputDisplayId);
            event.recycle();
        }
        return result;
    }

    private static int defaultBitrate(int width, int height, int fps) {
        long pixels = (long) width * height;
        long rate = Math.max(2_000_000L, pixels * 4L * Math.max(30, fps) / 30L);
        return (int) Math.min(rate, 16_000_000L);
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    static final class DisplayRecord {
        int id;
        String kind;
        boolean desktop;
        boolean mirror;
        int sourceDisplayId;
        int inputDisplayId;
        int inputWidth;
        int inputHeight;
        int width;
        int height;
        int dpi;
        int fps;
        int refreshRate;
        String packageName;
        String activityName;
        VirtualDisplay virtualDisplay;
        Encoder encoder;
        final List<StreamClient> streams = new ArrayList<>();
        long touchDownTime;

        synchronized void close() {
            List<StreamClient> snapshot = new ArrayList<>(streams);
            streams.clear();
            for (StreamClient client : snapshot) {
                client.close();
            }
            if (virtualDisplay != null) {
                try {
                    virtualDisplay.release();
                } catch (Throwable ignored) {
                }
                virtualDisplay = null;
            }
            if (encoder != null) {
                encoder.stop();
                encoder = null;
            }
        }
    }

    static final class StreamClient {
        private final LocalSocket socket;
        private final OutputStream out;
        private volatile boolean closed;

        StreamClient(LocalSocket socket) throws IOException {
            this.socket = socket;
            this.out = socket.getOutputStream();
        }

        synchronized void sendConfig(byte[] data) {
            send(2, data);
        }

        synchronized void sendMetadata(byte[] data) {
            send(1, data);
        }

        synchronized void sendFrame(byte[] data) {
            send(2, data);
        }

        private void send(int kind, byte[] data) {
            if (closed || data == null) {
                return;
            }
            try {
                byte[] header = new byte[5];
                header[0] = (byte) kind;
                header[1] = (byte) (data.length >>> 24);
                header[2] = (byte) (data.length >>> 16);
                header[3] = (byte) (data.length >>> 8);
                header[4] = (byte) data.length;
                out.write(header);
                out.write(data);
                out.flush();
            } catch (IOException error) {
                close();
            }
        }

        synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    static final class AudioClient {
        private final LocalSocket socket;
        private final OutputStream out;
        private volatile boolean closed;

        AudioClient(LocalSocket socket) throws IOException {
            this.socket = socket;
            this.out = socket.getOutputStream();
        }

        synchronized void sendAudio(byte[] pcm) {
            if (closed || pcm == null || pcm.length == 0) {
                return;
            }
            try {
                byte[] header = new byte[5];
                header[0] = 3;
                header[1] = (byte) (pcm.length >>> 24);
                header[2] = (byte) (pcm.length >>> 16);
                header[3] = (byte) (pcm.length >>> 8);
                header[4] = (byte) pcm.length;
                out.write(header);
                out.write(pcm);
                out.flush();
            } catch (IOException error) {
                close();
            }
        }

        synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    static final class Encoder implements FrameSink {
        private final DisplayRecord owner;
        private final MediaCodec codec;
        private final Surface surface;
        private final int width;
        private final int height;
        private final Thread drainThread;
        private volatile boolean running = true;
        private volatile byte[] config;

        Encoder(DisplayRecord owner, int width, int height, int fps, int bitrate, MediaCodec[] holder) throws IOException {
            this.owner = owner;
            this.width = width;
            this.height = height;
            MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            if (Build.VERSION.SDK_INT >= 23) {
                format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            }
            if (Build.VERSION.SDK_INT >= 26) {
                format.setInteger(MediaFormat.KEY_LATENCY, 1);
                format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L);
            }
            MediaCodec created = MediaCodec.createEncoderByType("video/avc");
            created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface input = created.createInputSurface();
            created.start();
            this.codec = created;
            this.surface = input;
            if (holder != null && holder.length > 0) {
                holder[0] = created;
            }
            this.drainThread = new Thread(this::drain, "vokit-ws-encoder-" + width + "x" + height);
            this.drainThread.setDaemon(true);
            this.drainThread.start();
        }

        Surface getSurface() {
            return surface;
        }

        byte[] getConfig() {
            return config;
        }

        void requestSyncFrame() {
            try {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(params);
            } catch (Throwable ignored) {
            }
        }

        private void drain() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (running) {
                try {
                    int index = codec.dequeueOutputBuffer(info, 100_000L);
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        continue;
                    }
                    if (index < 0) {
                        continue;
                    }
                    ByteBuffer buffer = codec.getOutputBuffer(index);
                    if (buffer != null && info.size > 0) {
                        byte[] data = new byte[info.size];
                        buffer.position(info.offset);
                        buffer.get(data, 0, info.size);
                        byte[] normalized = normalize(data);
                        boolean configFlag = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        if (configFlag) {
                            config = normalized;
                            onConfig(normalized);
                        } else if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                            onFrame(normalized);
                        } else {
                            onFrame(normalized);
                        }
                    }
                    codec.releaseOutputBuffer(index, false);
                } catch (Throwable error) {
                    if (running) {
                        // A stopping/reconfiguring codec commonly throws IllegalStateException.
                        if (!(error instanceof IllegalStateException)) {
                            System.err.println("vokit-workspace encoder error: " + error);
                        }
                    }
                    if (!running) {
                        break;
                    }
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException interrupted) {
                        break;
                    }
                }
            }
        }

        private byte[] normalize(byte[] data) {
            if (data.length >= 4 && data[0] == 0 && data[1] == 0 && data[2] == 0 && data[3] == 1) {
                return data;
            }
            if (data.length >= 3 && data[0] == 0 && data[1] == 0 && data[2] == 1) {
                return data;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + 16);
            int position = 0;
            while (position + 4 <= data.length) {
                int length = ((data[position] & 0xff) << 24) | ((data[position + 1] & 0xff) << 16)
                        | ((data[position + 2] & 0xff) << 8) | (data[position + 3] & 0xff);
                if (length <= 0 || position + 4 + length > data.length) {
                    return data;
                }
                out.write(0);
                out.write(0);
                out.write(0);
                out.write(1);
                out.write(data, position + 4, length);
                position += 4 + length;
            }
            return position == data.length && out.size() > 0 ? out.toByteArray() : data;
        }

        @Override
        public void onConfig(byte[] data) {
            List<StreamClient> snapshot;
            synchronized (owner) {
                snapshot = new ArrayList<>(owner.streams);
            }
            for (StreamClient client : snapshot) {
                client.sendConfig(data);
            }
        }

        @Override
        public void onFrame(byte[] data) {
            List<StreamClient> snapshot;
            synchronized (owner) {
                snapshot = new ArrayList<>(owner.streams);
            }
            for (StreamClient client : snapshot) {
                client.sendFrame(data);
            }
        }

        void stop() {
            running = false;
            drainThread.interrupt();
            try {
                drainThread.join(500);
            } catch (InterruptedException ignored) {
            }
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
            try {
                surface.release();
            } catch (Throwable ignored) {
            }
        }
    }
}
