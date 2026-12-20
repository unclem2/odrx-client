package ru.nsu.ccfit.zuev.osu.online;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import com.google.firebase.analytics.FirebaseAnalytics;

import com.osudroid.data.BeatmapInfo;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;

import okhttp3.Request;
import okhttp3.RequestBody;
import org.anddev.andengine.util.Debug;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.util.ArrayList;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import io.socket.client.IO;
import io.socket.client.Socket;
import io.socket.emitter.Emitter;

import ru.nsu.ccfit.zuev.osu.Config;
import ru.nsu.ccfit.zuev.osu.GlobalManager;
import ru.nsu.ccfit.zuev.osu.ResourceManager;
import ru.nsu.ccfit.zuev.osu.helper.FileUtils;
import org.json.JSONException;
import org.json.JSONObject;
import ru.nsu.ccfit.zuev.osu.*;
import ru.nsu.ccfit.zuev.osu.helper.MD5Calculator;
import ru.nsu.ccfit.zuev.osu.online.PostBuilder.RequestException;
import ru.nsu.ccfit.zuev.osu.scoring.BeatmapLeaderboardScoringMode;
import ru.nsu.ccfit.zuev.osuplus.BuildConfig;

public class OnlineManager {
    public static final String hostname = "dev.v4rx.me";
    public static final String endpoint = "https://" + hostname + "/api/";
    public static final String updateEndpoint = endpoint + "update.php?lang=";
    public static final String defaultAvatarURL = getAvatarURL(0);
    public static final String profileBannerEndpoint = "https://" + hostname + "/user/banner/";
    private static final String onlineVersion = "11";

    public static final OkHttpClient client = new OkHttpClient();

    private static OnlineManager instance = null;
    private String failMessage = "";

    private boolean stayOnline = true;
    private String ssid = "";
    private long userId = -1L;

    private String username = "";
    private String password = "";
    private String deviceID = "";
    private long rank = 0;
    private long score = 0;
    private float accuracy = 0;
    private float pp = 0;
    private String avatarURL = "";
    private String profileBannerURL = "";
    private int mapRank;

    private volatile Socket socket;

    private enum SocketState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        RECONNECT_WAIT
    }

    private final Object socketLock = new Object();
    private SocketState socketState = SocketState.DISCONNECTED;
    private boolean manualSocketDisconnect = true;
    private long socketGeneration = 0;

    private static final long RECONNECT_DELAY_MS = 1_000;
    private static final long DEBUG_RECONNECT_DELAY_MS = 500;
    private static final long MAX_RECONNECT_DELAY_MS = 30_000;
    private static final int MAX_RECONNECT_ATTEMPTS = 100;

    private int reconnectAttempts = 0;
    private final Handler reconnectHandler = new Handler(Looper.getMainLooper());
    private boolean reconnectScheduled = false;
    private boolean socketUnavailableLogged = false;
    private File socketLogFile = null;

    private final Runnable reconnectRunnable = () -> {
        synchronized (socketLock) {
            reconnectScheduled = false;

            if (manualSocketDisconnect || !stayOnline || ssid.isEmpty()
                    || socketState != SocketState.RECONNECT_WAIT) {
                return;
            }

            if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
                socketState = SocketState.DISCONNECTED;
                Debug.e("Socket reconnect: max attempts reached, giving up");
                return;
            }

            reconnectAttempts++;
            socketState = SocketState.DISCONNECTED;
            Debug.i("Socket reconnect attempt " + reconnectAttempts
                    + "/" + MAX_RECONNECT_ATTEMPTS);
        }

        connectSocketInternal();
    };

    public static OnlineManager getInstance() {
        if (instance == null) {
            instance = new OnlineManager();
        }
        return instance;
    }

    public static String getReplayURL(int playID) {
        return switch (Config.getBeatmapLeaderboardScoringMode()) {
            case SCORE -> endpoint + "upload/" + playID + ".odr";
            case PP -> endpoint + "bestpp/" + playID + ".odr";
        };
    }

    public static String getAvatarURL(long userId) {
        return "https://" + hostname + "/user/avatar/" + userId + ".png";
    }

    public static String getProfileBannerURL(long userId) {
        return profileBannerEndpoint + userId + ".png";
    }

    public void init() {
        this.stayOnline = Config.isStayOnline();
        this.username = Config.getOnlineUsername();
        this.password = Config.getOnlinePassword();
        this.deviceID = Config.getOnlineDeviceID();
        this.socketLogFile = new File(Config.getDefaultCorePath() + "/Log", "socket_log.txt");
    }

    private synchronized void logSocket(String message) {
        try {
            if (socketLogFile == null) {
                socketLogFile = new File(Config.getDefaultCorePath() + "/Log", "socket_log.txt");
            }

            File parent = socketLogFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }

            if (!socketLogFile.exists()) {
                socketLogFile.createNewFile();
            }

            String line = "[" + System.currentTimeMillis() + "] " + message + "\n";
            try (FileOutputStream stream = new FileOutputStream(socketLogFile, true)) {
                stream.write(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    private void logSocketError(String context, Throwable throwable) {
        StringWriter stringWriter = new StringWriter();
        PrintWriter printWriter = new PrintWriter(stringWriter);
        throwable.printStackTrace(printWriter);
        printWriter.flush();
        logSocket(context + "\n" + stringWriter);
    }

    /**
     * Starts a fresh socket connection. This method is also used when the
     * authenticated session changes, so an existing socket is deliberately
     * replaced.
     */
    public void connectSocket() {
        Socket oldSocket;

        synchronized (socketLock) {
            manualSocketDisconnect = false;
            reconnectAttempts = 0;
            reconnectScheduled = false;
            reconnectHandler.removeCallbacks(reconnectRunnable);

            socketGeneration++;
            socketState = SocketState.DISCONNECTED;
            oldSocket = socket;
            socket = null;
        }

        closeSocket(oldSocket);
        logSocket("connectSocket(): requested new socket connection");
        connectSocketInternal();
    }

    private void connectSocketInternal() {
        final long generation;
        final Socket oldSocket;

        synchronized (socketLock) {
            if (manualSocketDisconnect || !stayOnline || ssid.isEmpty()) {
                logSocket("connectSocketInternal(): skipped, manualDisconnect=" + manualSocketDisconnect
                        + ", stayOnline=" + stayOnline + ", hasSsid=" + !ssid.isEmpty());
                return;
            }

            if (socketState == SocketState.CONNECTING
                    || socketState == SocketState.CONNECTED) {
                logSocket("connectSocketInternal(): skipped, state=" + socketState);
                return;
            }

            reconnectHandler.removeCallbacks(reconnectRunnable);
            reconnectScheduled = false;

            socketState = SocketState.CONNECTING;
            generation = ++socketGeneration;
            logSocket("connectSocketInternal(): state->CONNECTING, generation=" + generation);

            oldSocket = socket;
            socket = null;
        }

        closeSocket(oldSocket);

        try {
            Map<String, String> auth = new java.util.HashMap<>();
            auth.put("ssid", ssid);
            auth.put("uid", String.valueOf(userId));
            auth.put("deviceID", deviceID);

            enableSocketLogs();
            logSocket("connectSocketInternal(): creating socket with auth uid=" + userId);

            Socket newSocket = IO.socket(
                    URI.create("https://ka.v4rx.me/game"),
                    IO.Options.builder()
                            .setReconnection(false)
                            .setAuth(auth)
                            .build()
            );

            synchronized (socketLock) {
                // A manual disconnect or a newer connection attempt may have
                // happened while IO.socket() was being created.
                if (generation != socketGeneration || manualSocketDisconnect) {
                    logSocket("connectSocketInternal(): stale socket created, closing (generation="
                            + generation + ", currentGeneration=" + socketGeneration
                            + ", manualDisconnect=" + manualSocketDisconnect + ")");
                    closeSocket(newSocket);
                    return;
                }

                socket = newSocket;
            }

            newSocket.on(Socket.EVENT_CONNECT, args -> {
                synchronized (socketLock) {
                    if (!isCurrentSocketLocked(newSocket, generation)) {
                        return;
                    }

                    socketState = SocketState.CONNECTED;
                    reconnectAttempts = 0;
                    reconnectScheduled = false;
                    socketUnavailableLogged = false;
                    reconnectHandler.removeCallbacks(reconnectRunnable);
                }

                Debug.i("Socket connected");
                logSocket("Socket.EVENT_CONNECT: connected");
            });

            newSocket.on(Socket.EVENT_DISCONNECT, args -> {
                boolean shouldReconnect;

                synchronized (socketLock) {
                    if (!isCurrentSocketLocked(newSocket, generation)) {
                        return;
                    }

                    socket = null;
                    socketState = SocketState.DISCONNECTED;
                    shouldReconnect = !manualSocketDisconnect;
                }

                Debug.i("Socket disconnected");
                logSocket("Socket.EVENT_DISCONNECT: disconnected, shouldReconnect=" + shouldReconnect);

                if (shouldReconnect) {
                    scheduleReconnect();
                }
            });

            newSocket.on(Socket.EVENT_CONNECT_ERROR, args -> {
                boolean shouldReconnect;

                synchronized (socketLock) {
                    if (!isCurrentSocketLocked(newSocket, generation)) {
                        return;
                    }

                    socket = null;
                    socketState = SocketState.DISCONNECTED;
                    shouldReconnect = !manualSocketDisconnect;
                }

                Debug.e("Socket connect error: "
                        + (args != null && args.length > 0 ? args[0] : "unknown error"));
                logSocket("Socket.EVENT_CONNECT_ERROR: "
                        + (args != null && args.length > 0 ? String.valueOf(args[0]) : "unknown error")
                        + ", shouldReconnect=" + shouldReconnect);

                closeSocket(newSocket);

                if (shouldReconnect) {
                    scheduleReconnect();
                }
            });

            synchronized (socketLock) {
                if (!isCurrentSocketLocked(newSocket, generation)
                        || socketState != SocketState.CONNECTING) {
                    return;
                }
            }

            newSocket.connect();
            logSocket("connectSocketInternal(): connect() called");

        } catch (Exception e) {
            synchronized (socketLock) {
                if (generation == socketGeneration) {
                    socket = null;
                    socketState = SocketState.DISCONNECTED;
                }
            }

            Debug.e("Failed to connect socket: " + e.getMessage(), e);
            logSocketError("connectSocketInternal(): failed to connect", e);
            scheduleReconnect();
        }
    }

    private boolean isCurrentSocketLocked(Socket candidate, long generation) {
        return socket == candidate && socketGeneration == generation;
    }


    private static void enableSocketLogs() {
        Logger logger = Logger.getLogger("io.socket");

        logger.setLevel(Level.FINEST);

        for (var handler : Logger.getLogger("").getHandlers()) {
            handler.setLevel(Level.FINEST);
        }
    }

    private void closeSocket(Socket target) {
        if (target == null) {
            return;
        }

        try {
            logSocket("closeSocket(): closing socket instance");
            target.off();
            target.disconnect();
        } catch (Exception e) {
            Debug.e("Error while closing socket: " + e.getMessage(), e);
            logSocketError("closeSocket(): error while closing socket", e);
        }
    }

    /**
     * Explicitly disconnects and disables automatic reconnection.
     */
    public void disconnectSocket() {
        Socket oldSocket;

        synchronized (socketLock) {
            manualSocketDisconnect = true;
            socketGeneration++;

            reconnectHandler.removeCallbacks(reconnectRunnable);
            reconnectScheduled = false;
            reconnectAttempts = 0;

            socketState = SocketState.DISCONNECTED;
            oldSocket = socket;
            socket = null;
        }

        closeSocket(oldSocket);
        logSocket("disconnectSocket(): manual disconnect requested");
    }

    public void reconnectSocket() {
        connectSocket();
    }

    private void scheduleReconnect() {
        synchronized (socketLock) {
            if (manualSocketDisconnect || !stayOnline || ssid.isEmpty()) {
                logSocket("scheduleReconnect(): skipped, manualDisconnect=" + manualSocketDisconnect
                        + ", stayOnline=" + stayOnline + ", hasSsid=" + !ssid.isEmpty());
                return;
            }

            if (socketState == SocketState.CONNECTED
                    || socketState == SocketState.CONNECTING
                    || socketState == SocketState.RECONNECT_WAIT) {
                logSocket("scheduleReconnect(): skipped, state=" + socketState);
                return;
            }

            if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
                Debug.e("Socket reconnect: max attempts reached, giving up");
                logSocket("scheduleReconnect(): max attempts reached, giving up");
                return;
            }

            if (reconnectScheduled) {
                logSocket("scheduleReconnect(): skipped, already scheduled");
                return;
            }

            long delay;

            if (BuildConfig.DEBUG) {
                delay = DEBUG_RECONNECT_DELAY_MS;
            } else {
                delay = Math.min(
                        RECONNECT_DELAY_MS * (1L << Math.min(reconnectAttempts, 5)),
                        MAX_RECONNECT_DELAY_MS
                );

                // Jitter prevents many clients from reconnecting at exactly
                // the same moment after a server/network outage.
                delay += java.util.concurrent.ThreadLocalRandom.current()
                        .nextLong(Math.max(1, delay / 5));
            }

            socketState = SocketState.RECONNECT_WAIT;
            reconnectScheduled = true;

            Debug.i("Scheduling socket reconnect in " + delay + "ms (next attempt "
                    + (reconnectAttempts + 1) + "/" + MAX_RECONNECT_ATTEMPTS + ")");
            logSocket("scheduleReconnect(): delay=" + delay + "ms, nextAttempt="
                    + (reconnectAttempts + 1) + "/" + MAX_RECONNECT_ATTEMPTS);

            reconnectHandler.postDelayed(reconnectRunnable, delay);
        }
    }

    public void onSocketEvent(String event, Emitter.Listener listener) {
        Socket currentSocket = socket;
        if (currentSocket != null) {
            currentSocket.on(event, listener);
        }
    }

    public void offSocketEvent(String event) {
        Socket currentSocket = socket;
        if (currentSocket != null) {
            currentSocket.off(event);
        }
    }

    public boolean isSocketConnected() {
        Socket currentSocket = socket;
        return currentSocket != null && currentSocket.connected();
    }

    public String getSocketConnectionStateLabel() {
        synchronized (socketLock) {
            if (!stayOnline) {
                return "OFFLINE";
            }

            if (manualSocketDisconnect) {
                return "MANUAL_DISCONNECT";
            }

            Socket currentSocket = socket;

            if (currentSocket != null && currentSocket.connected()) {
                return "CONNECTED";
            }

            if (currentSocket == null) {
                if (socketState == SocketState.CONNECTING || socketState == SocketState.RECONNECT_WAIT) {
                    return "DISCONNECTED";
                }
                return socketState.name();
            }

            return socketState.name();
        }
    }

    private boolean ensureSocketConnectedForNotify() {
        if (isSocketConnected()) {
            socketUnavailableLogged = false;
            return true;
        }

        if (!socketUnavailableLogged) {
            Debug.i("Socket is not connected; reconnect will be attempted.");
            socketUnavailableLogged = true;
        }

        boolean shouldStartConnection = false;

        synchronized (socketLock) {
            if (!manualSocketDisconnect && stayOnline && !ssid.isEmpty()
                    && socketState == SocketState.DISCONNECTED) {
                shouldStartConnection = true;
            }
        }

        if (shouldStartConnection) {
            connectSocketInternal();
        }

        return false;
    }

    public boolean socketPlayingNotify(String hash, String mods) {
        if (!ensureSocketConnectedForNotify()) {
            return false;
        }
        JSONObject data;
        try {
            data = new JSONObject();
            data.put("ssid", ssid);
            data.put("userId", userId);
            data.put("hash", hash);
            data.put("timestamp", System.currentTimeMillis());
            data.put("mods", mods);
        } catch (JSONException e) {
            return false;
        }
        Socket currentSocket = socket;
        if (currentSocket == null || !currentSocket.connected()) return false;
        currentSocket.emit("playing", data);
        return true;
    }

    public boolean socketSubmitNotify(String hash) {
        if (!ensureSocketConnectedForNotify()) {
            return false;
        }
        JSONObject data;
        try {
            data = new JSONObject();
            data.put("ssid", ssid);
            data.put("userId", userId);
            data.put("hash", hash);
            data.put("timestamp", System.currentTimeMillis());
        } catch (JSONException e) {
            return false;
        }
        Socket currentSocket = socket;
        if (currentSocket == null || !currentSocket.connected()) return false;
        currentSocket.emit("submit", data);
        return true;
    }

    public boolean socketPauseNotify(String hash, float beatmapTime) {
        if (!ensureSocketConnectedForNotify()) {
            return false;
        }
        JSONObject data;
        try {
            data = new JSONObject();
            data.put("ssid", ssid);
            data.put("userId", userId);
            data.put("hash", hash);
            data.put("timestamp", System.currentTimeMillis());
            data.put("beatmapTime", beatmapTime);
        } catch (JSONException e) {
            return false;
        }
        Socket currentSocket = socket;
        if (currentSocket == null || !currentSocket.connected()) return false;
        currentSocket.emit("pause", data);
        return true;
    }

    public boolean socketFailNotify(String hash, float beatmapTime) {
        if (!ensureSocketConnectedForNotify()) {
            return false;
        }
        JSONObject data;
        try {
            data = new JSONObject();
            data.put("ssid", ssid);
            data.put("userId", userId);
            data.put("hash", hash);
            data.put("timestamp", System.currentTimeMillis());
            data.put("beatmapTime", beatmapTime);
        } catch (JSONException e) {
            return false;
        }
        Socket currentSocket = socket;
        if (currentSocket == null || !currentSocket.connected()) return false;
        currentSocket.emit("fail", data);
        return true;
    }

    public boolean socketLeftNotify(String hash, float beatmapTime) {
        if (!ensureSocketConnectedForNotify()) {
            return false;
        }
        JSONObject data;
        try {
            data = new JSONObject();
            data.put("ssid", ssid);
            data.put("userId", userId);
            data.put("hash", hash);
            data.put("timestamp", System.currentTimeMillis());
            data.put("beatmapTime", beatmapTime);
        } catch (JSONException e) {
            return false;
        }
        Socket currentSocket = socket;
        if (currentSocket == null || !currentSocket.connected()) return false;
        currentSocket.emit("left", data);
        return true;
    }

    public boolean socketSkipNotify(String hash, float difference) {
        if (!ensureSocketConnectedForNotify()) {
            return false;
        }
        JSONObject data;
        try {
            data = new JSONObject();
            data.put("ssid", ssid);
            data.put("userId", userId);
            data.put("hash", hash);
            data.put("timestamp", System.currentTimeMillis());
            data.put("difference", difference);
        } catch (JSONException e) {
            return false;
        }
        Socket currentSocket = socket;
        if (currentSocket == null || !currentSocket.connected()) return false;
        currentSocket.emit("skip", data);
        return true;
    }

    private ArrayList<String> sendRequest(PostBuilder post, String url) throws OnlineManagerException {
        ArrayList<String> response;
        try {
            response = post.requestWithAttempts(url, 3);
        } catch (RequestException e) {
            Debug.e(e.getMessage(), e);
            failMessage = "Cannot connect to server";
            throw new OnlineManagerException("Cannot connect to server", e);
        }
        failMessage = "";

        //TODO debug code
		/*Debug.i("Received " + response.size() + " lines");
		for(String str: response)
		{
			Debug.i(str);
		}*/

        if (response.size() == 0 || response.get(0).length() == 0) {
            failMessage = "Got empty response";
            Debug.i("Received empty response!");
            return null;
        }

        if (!response.get(0).equals("SUCCESS")) {
            Debug.i("sendRequest response code:  " + response.get(0));
            if (response.size() >= 2) {
                failMessage = response.get(1);
            } else
                failMessage = "Unknown server error";
            Debug.i("Received fail: " + failMessage);
            return null;
        }


        return response;
    }

    public boolean logIn() throws OnlineManagerException {
        return logIn(username, password);
    }

    public boolean logIn(String username) throws OnlineManagerException {
        return logIn(username, password);
    }

    public synchronized boolean logIn(String username, String password) throws OnlineManagerException {
        this.username = username;
        this.password = password;

        PostBuilder post = new URLEncodedPostBuilder();
        post.addParam("username", username);
        post.addParam(
                "password",
                MD5Calculator.getStringMD5(
                        escapeHTMLSpecialCharacters(addSlashes(String.valueOf(password).trim())) + "taikotaiko"
                ));
        post.addParam("version", onlineVersion);
        post.addParam("deviceID", Config.getAndroidDeviceID());

        ArrayList<String> response = sendRequest(post, endpoint + "login.php");

        if (response == null) {
            return false;
        }
        if (response.size() < 2) {
            failMessage = "Invalid server response";
            return false;
        }

        String[] params = response.get(1).split("\\s+");
        if (params.length < 7) {
            failMessage = "Invalid server response";
            return false;
        }
        userId = Long.parseLong(params[0]);
        ssid = params[1];
        rank = Integer.parseInt(params[2]);
        score = Long.parseLong(params[3]);
        pp = Float.parseFloat(params[4]);
        accuracy = Float.parseFloat(params[5]);
        this.username = params[6];
        if (params.length >= 8) {
            avatarURL = params[7];
        } else {
            avatarURL = "";
        }
        profileBannerURL = getProfileBannerURL(userId);

        Bundle bParams = new Bundle();
        bParams.putString(FirebaseAnalytics.Param.METHOD, "ingame");
        GlobalManager.getInstance().getMainActivity().getAnalytics().logEvent(FirebaseAnalytics.Event.LOGIN, bParams);
        connectSocket();

        return true;
    }

    boolean tryToLogIn() throws OnlineManagerException {
        if (logIn(username, password) == false) {
            stayOnline = false;
            return false;
        }
        return true;
    }

    public boolean sendRecord(BeatmapInfo beatmap, String scoreData, String replayPath) throws OnlineManagerException {
        Debug.i("Sending record...");

        File replayFile = new File(replayPath);
        if (!replayFile.exists()) {
            failMessage = "Replay file not found";
            Debug.e("Replay file not found");
            return false;
        }

        var post = new FormDataPostBuilder();
        post.addParam("userID", String.valueOf(userId));
        post.addParam("ssid", ssid);
        post.addParam("filename", beatmap.getFullBeatmapName().trim());
        post.addParam("hash", beatmap.getMD5());
        post.addParam("data", scoreData);
        post.addParam("version", onlineVersion);

        MediaType replayMime = MediaType.parse("application/octet-stream");
        RequestBody replayFileBody = RequestBody.create(replayFile, replayMime);

        post.addParam("replayFile", replayFile.getName(), replayFileBody);
        post.addParam("replayFileChecksum", FileUtils.getSHA256Checksum(replayFile));

        ArrayList<String> response = sendRequest(post, endpoint + "submit.php");

        if (response == null) {
            return false;
        }

        if (failMessage.equals("Invalid record data"))
            return false;

        if (response.size() < 2) {
            failMessage = "Invalid server response";
            return false;
        }

        String[] resp = response.get(1).split("\\s+");
        if (resp.length < 4) {
            failMessage = "Invalid server response";
            return false;
        }

        rank = Integer.parseInt(resp[0]);
        score = Long.parseLong(resp[1]);
        accuracy = Float.parseFloat(resp[2]);
        mapRank = Integer.parseInt(resp[3]);
        pp = Float.parseFloat(resp[4]);

        return true;
    }

    public ArrayList<String> getTop(final String hash) throws OnlineManagerException {
        PostBuilder post = new URLEncodedPostBuilder();
        post.addParam("hash", hash);
        post.addParam("uid", String.valueOf(userId));

        if (Config.getBeatmapLeaderboardScoringMode() == BeatmapLeaderboardScoringMode.PP) {
            post.addParam("type", "pp");
        } else {
            post.addParam("type", "score");
        }

        ArrayList<String> response = sendRequest(post, endpoint + "getrank.php");

        if (response == null) {
            return new ArrayList<>();
        }

        response.remove(0);

        return response;
    }

    public RankedStatus getBeatmapStatus(String md5) throws OnlineManagerException {
        var builder = new Request.Builder().url("https://osu.direct/api/v2/md5/" + md5);
        var request = builder.build();

        try (var response = client.newCall(request).execute()) {
            if (response.isSuccessful() && response.body() != null) {
                var json = new JSONObject(response.body().string());
                return RankedStatus.valueOf(json.optInt("ranked"));
            }
        } catch (final IOException e) {
            Debug.e("getBeatmapStatus IOException " + e.getMessage(), e);
        } catch (final JSONException e) {
            Debug.e("getBeatmapStatus JSONException " + e.getMessage(), e);
        } catch (final IllegalArgumentException e) {
            Debug.e("getBeatmapStatus IllegalArgumentException " + e.getMessage(), e);
        }

        return null;
    }

    public boolean loadAvatarToTextureManager() {
        return loadAvatarToTextureManager(avatarURL);
    }

    public boolean loadProfileBannerToTextureManager() {
        return loadProfileBannerToTextureManager(profileBannerURL);
    }

    public boolean loadAvatarToTextureManager(String avatarURL) {
        if (avatarURL == null || avatarURL.isEmpty()) return false;

        String filename = MD5Calculator.getStringMD5(avatarURL);
        Debug.i("Loading avatar from " + avatarURL);
        Debug.i("filename = " + filename);
        File picfile = new File(Config.getCachePath(), filename);
        OnlineFileOperator.downloadFile(avatarURL, picfile.getAbsolutePath(), true);

        var bitmap = loadFileToBitmap(picfile);
        int imageWidth = 0, imageHeight = 0;

        if (bitmap != null) {
            imageWidth = bitmap.getWidth();
            imageHeight = bitmap.getHeight();
        }

        if (imageWidth * imageHeight > 0) {
            // Avatar has been cached locally
            ResourceManager.getInstance().loadHighQualityFile(filename, picfile);
            if (ResourceManager.getInstance().getAvatarTextureIfLoaded(avatarURL) != null) {
                return true;
            }
        } else {
            // Avatar not found, download the default avatar
            String defaultAvatarFilename = MD5Calculator.getStringMD5(defaultAvatarURL);
            File avatarFile = new File(Config.getCachePath(), defaultAvatarFilename);
            OnlineFileOperator.downloadFile(defaultAvatarURL, avatarFile.getAbsolutePath());

            bitmap = loadFileToBitmap(avatarFile);
            if (bitmap != null) {
                imageWidth = bitmap.getWidth();
                imageHeight = bitmap.getHeight();
            }

            if (imageWidth * imageHeight > 0) {
                //Avatar has been cached locally
                ResourceManager.getInstance().loadHighQualityFile(defaultAvatarFilename, avatarFile);
                if (ResourceManager.getInstance().getAvatarTextureIfLoaded(defaultAvatarURL) != null) {
                    return true;
                }
            }
        }

        Debug.i("Success!");
        return false;
    }

    public boolean loadProfileBannerToTextureManager(String bannerURL) {
        if (bannerURL == null || bannerURL.isEmpty()) return false;

        if (ResourceManager.getInstance().getProfileBannerTextureIfLoaded(bannerURL) != null) {
            return true;
        }

        String filename = MD5Calculator.getStringMD5(bannerURL);
        Debug.i("Loading profile banner from " + bannerURL);
        File bannerFile = new File(Config.getCachePath(), filename);
        OnlineFileOperator.downloadFile(bannerURL, bannerFile.getAbsolutePath(), true);

        var bitmap = loadFileToBitmap(bannerFile);
        int imageWidth = 0, imageHeight = 0;

        if (bitmap != null) {
            imageWidth = bitmap.getWidth();
            imageHeight = bitmap.getHeight();
        }

        if (imageWidth * imageHeight <= 0) {
            return false;
        }

        ResourceManager.getInstance().loadHighQualityFile(filename, bannerFile);
        return ResourceManager.getInstance().getProfileBannerTextureIfLoaded(bannerURL) != null;
    }

    private Bitmap loadFileToBitmap(File file) {
        if (!file.exists()) {
            return null;
        }

        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            return BitmapFactory.decodeFile(file.getPath());
        } catch (NullPointerException e) {
            return null;
        }
    }

    public String getScorePack(int playid) throws OnlineManagerException {
        PostBuilder post = new URLEncodedPostBuilder();
        post.addParam("playID", String.valueOf(playid));

        if (Config.getBeatmapLeaderboardScoringMode() == BeatmapLeaderboardScoringMode.PP) {
            post.addParam("type", "pp");
        } else {
            post.addParam("type", "score");
        }

        ArrayList<String> response = sendRequest(post, endpoint + "gettop.php");

        if (response == null || response.size() < 2) {
            return "";
        }

        return response.get(1);
    }

    public String getFailMessage() {
        return failMessage;
    }

    public long getRank() {
        return rank;
    }

    public long getScore() {
        return score;
    }

    public float getPP() {
        return pp;
    }

    public float getAccuracy() {
        return accuracy;
    }

    public String getAvatarURL() {
        return avatarURL;
    }

    public String getProfileBannerURL() {
        return profileBannerURL;
    }

    public String getUsername() {
        return username;
    }

    public long getUserId() {
        return userId;
    }

    public String getSessionId() {
        return ssid;
    }

    public String getPassword() {
        return password;
    }

    public String getDeviceID() {
        return deviceID;
    }

    public boolean isStayOnline() {
        return stayOnline;
    }

    public void setStayOnline(boolean stayOnline) {
        this.stayOnline = stayOnline;
    }

    public int getMapRank() {
        return mapRank;
    }

    public static class OnlineManagerException extends Exception {
        private static final long serialVersionUID = -5703212596292949401L;

        public OnlineManagerException(final String message, final Throwable cause) {
            super(message, cause);
        }

        public OnlineManagerException(final String message) {
            super(message);
        }
    }

    private String escapeHTMLSpecialCharacters(String str) {
        return str
                .replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private String addSlashes(String str) {
        return str
                .replace("'", "\\'")
                .replace("\"", "\\\"")
                .replace("\\", "\\\\");
    }
}