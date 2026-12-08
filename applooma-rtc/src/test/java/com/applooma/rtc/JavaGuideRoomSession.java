package com.applooma.rtc;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

/**
 * Compile-only check: the complete class printed in the Java guide
 * (drafts/java-android-1.0.2-guide.html, "পুরো code"). Keep the two identical.
 * Nothing here runs.
 */
// --- guide:begin ---
public final class JavaGuideRoomSession {

    /** আপনার backend থেকে token আনে। Background thread-এ কাজ করে main thread-এ উত্তর দিন। */
    public interface TokenSource {
        void fetch(String roomId, TokenCallback callback);
    }
    public interface TokenCallback {
        void onToken(String token, String wsUrl);
        void onError(Throwable error);
    }

    /** Screen যা দেখাবে। সব call main thread-এ আসে। */
    public interface Listener {
        void onJoined(String myUid);
        void onReconnecting(boolean reconnecting);           // "Reconnecting..." দেখান / সরান
        void onSeatChanged(boolean onSeat);                   // mic/camera button দেখান / লুকান
        void onUserJoined(AppRemoteUser user);
        void onUserVideo(AppRemoteUser user, boolean hasVideo);
        void onUserReconnecting(String uid, boolean reconnecting);   // seat রাখুন, spinner দেখান
        void onUserLeft(String uid, AppLeaveReason reason);          // এখন seat খালি করুন
        void onWeakNetwork(boolean weak);
        void onClosed(String why);                            // screen বন্ধ করুন, আর join নয়
    }

    private static final int MAX_REJOIN = 3;
    private static final long REJOIN_DELAY_MS = 3_000;

    private final Context context;
    private final String appId;
    private final String roomId;
    private final TokenSource tokens;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private AppEngine engine;
    private boolean leftByUser = false;
    private boolean closed = false;
    private boolean joinAsHost = false;
    private int rejoinAttempts = 0;

    public JavaGuideRoomSession(Context context, String appId, String roomId, TokenSource tokens, Listener listener) {
        this.context = context.getApplicationContext();
        this.appId = appId;
        this.roomId = roomId;
        this.tokens = tokens;
        this.listener = listener;
    }

    public AppEngine engine() { return engine; }

    /** Screen খোলার সময় একবার। host = যে live শুরু করছে; বাকি সবাই audience হিসেবে ঢোকে। */
    public void start(boolean host) {
        joinAsHost = host;
        connect();
    }

    private void connect() {
        if (closed) return;
        tokens.fetch(roomId, new TokenCallback() {
            @Override public void onToken(String token, String wsUrl) {
                if (closed) return;
                // 720p30, simulcast চালু: দুর্বল network-এর viewer ছোট layer পায়
                AppVideoConfig video = new AppVideoConfig(720, 30, 0, true);
                AppEngineOptions options = new AppEngineOptions(AppAudioScenario.MEDIA, video);
                engine = AppEngine.create(context, appId, handler, options);
                AppRole role = joinAsHost ? AppRole.HOST : AppRole.AUDIENCE;
                // (role, camera, microphone): audience-এর জন্য camera/mic উপেক্ষা করা হয়
                engine.joinChannelAsync(token, wsUrl, new AppJoinOptions(role, joinAsHost, joinAsHost));
            }
            @Override public void onError(Throwable error) {
                retryOrClose("token");
            }
        });
    }

    public void setMicrophone(boolean on) { if (engine != null) engine.enableMicrophone(on); }
    public void setCamera(boolean on)     { if (engine != null) engine.enableCamera(on); }
    public void switchCamera()            { if (engine != null) engine.switchCamera(); }

    /** নিজের camera-র ছবি। */
    public void showLocal(AppVideoView view) { if (engine != null) view.attachLocal(engine); }

    /** অন্য user-এর ছবি। Reconnect-এর পর আবার ডাকতে হয় না। */
    public void showRemote(AppVideoView view, AppRemoteUser user) { if (engine != null) view.attach(engine, user); }

    /** শুধু user নিজে "refresh" চাপলে। Timer দিয়ে ডাকবেন না। */
    public void refreshVideo(String uid) { if (engine != null) engine.resubscribe(uid, false); }

    public void reportProblem() { if (engine != null) engine.uploadDiagnostics("user_report"); }

    /** User নিজে বের হলে বা Activity সত্যিই শেষ হলে (onDestroy)। onPause/onStop-এ নয়। */
    public void leave() {
        leftByUser = true;
        closed = true;
        main.removeCallbacksAndMessages(null);
        release();
    }

    private void release() {
        if (engine == null) return;
        engine.leaveChannel();
        engine.destroy();
        engine = null;
    }

    private void close(String why) {
        if (closed) return;
        closed = true;
        main.removeCallbacksAndMessages(null);
        release();
        listener.onClosed(why);
    }

    /** SDK নিজে ২ মিনিট চেষ্টা করে পারেনি: নতুন token নিয়ে সর্বোচ্চ ৩ বার। */
    private void retryOrClose(String why) {
        if (closed || leftByUser) return;
        if (rejoinAttempts >= MAX_REJOIN) { close("network"); return; }
        rejoinAttempts++;
        release();                         // একই uid-এর দুটো engine কখনো একসাথে নয়
        listener.onReconnecting(true);
        main.postDelayed(new Runnable() {
            @Override public void run() { connect(); }
        }, REJOIN_DELAY_MS);
    }

    private final AppEventHandler handler = new AppEventHandler() {

        @Override public void onJoined(String localUid) {
            rejoinAttempts = 0;
            listener.onReconnecting(false);
            listener.onJoined(localUid);
            for (AppRemoteUser user : engine.getRemoteUsers()) listener.onUserJoined(user);
        }

        // ---- নিজের connection ----
        @Override public void onReconnecting() {
            listener.onReconnecting(true);     // এখানে leaveChannel() বা নতুন join কখনো নয়
        }

        @Override public void onReconnected() {
            listener.onReconnecting(false);    // mic, camera, seat আগের মতোই আছে
        }

        @Override public void onConnectionStateChanged(AppConnectionState state, AppConnectionReason reason) {
            if (state != AppConnectionState.DISCONNECTED && state != AppConnectionState.FAILED) return;
            if (leftByUser || closed) return;
            switch (reason) {
                case DUPLICATE_IDENTITY: close("same account joined on another device"); break;   // কখনো rejoin নয়
                case KICKED:             close("removed"); break;
                case ROOM_CLOSED:        close("live ended"); break;
                case LEAVE_CHANNEL:      break;
                case TOKEN_EXPIRED:      // নতুন token নিয়ে আবার join
                default:                 retryOrClose(reason.name()); break;
            }
        }

        @Override public void onTokenWillExpire(String token) {
            tokens.fetch(roomId, new TokenCallback() {
                @Override public void onToken(String fresh, String wsUrl) {
                    if (engine != null) engine.renewToken(fresh);     // call কাটে না
                }
                @Override public void onError(Throwable error) { /* পরের বার আবার চেষ্টা হবে */ }
            });
        }

        // ---- seat ----
        @Override public void onRoleChanged(AppRole role) {
            boolean onSeat = role != AppRole.AUDIENCE;
            if (onSeat) engine.enableMicrophone(true);    // নামলে SDK নিজে publish বন্ধ করে
            listener.onSeatChanged(onSeat);
        }

        // ---- অন্যরা ----
        @Override public void onUserJoined(AppRemoteUser user) {
            listener.onUserJoined(user);
        }

        @Override public void onUserMediaChanged(AppRemoteUser user, boolean video, boolean audio) {
            listener.onUserVideo(user, video);
        }

        @Override public void onUserStateChanged(AppRemoteUser user, AppUserState state) {
            // RECONNECTING: তার network কেটেছে, প্রায় ২০ সেকেন্ড অপেক্ষা। Seat খালি করবেন না।
            listener.onUserReconnecting(user.getUid(), state == AppUserState.RECONNECTING);
        }

        @Override public void onUserLeft(AppRemoteUser user, AppLeaveReason reason) {
            // QUIT = নিজে বের হয়েছে, DROPPED = network আর ফেরেনি, KICKED = server বের করেছে
            listener.onUserLeft(user.getUid(), reason);
        }

        // ---- quality ----
        @Override public void onVideoQualityChanged(AppVideoQualityInfo quality) {
            listener.onWeakNetwork(quality.getReason() == AppVideoQualityReason.BANDWIDTH);
        }

        @Override public void onError(Throwable error) {
            // log করুন। এখান থেকে leave/rejoin করবেন না; দরকার হলে onConnectionStateChanged আসবে।
        }
    };
}
// --- guide:end ---
