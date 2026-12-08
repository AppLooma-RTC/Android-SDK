package com.applooma.rtc;

import android.content.Context;

/**
 * Compile-only check: the Java code in the 1.0.1 stability guide
 * (drafts/java-android-1.0.1-guide.html). If this stops compiling, the guide
 * is out of date. Nothing here runs.
 */
@SuppressWarnings("unused")
final class JavaStabilityGuideSnippets {

    private AppEngine engine;
    private boolean leftByUser = false;

    void create(Context context, String appId) {
        AppVideoConfig video = new AppVideoConfig(720, 30, 0, true);   // 720p30, three layers
        AppEngineOptions options = new AppEngineOptions(AppAudioScenario.MEDIA, video);
        engine = AppEngine.create(context, appId, handler, options);
    }

    void join(String token, String wsUrl, boolean onSeat) {
        AppRole role = onSeat ? AppRole.COHOST : AppRole.AUDIENCE;
        engine.joinChannelAsync(token, wsUrl, new AppJoinOptions(role, false, onSeat));
    }

    void takeSeat() {
        // 1. ask YOUR server; it calls POST /v1/rooms/{room}/participants/{identity}/role
        // 2. wait for onRoleChanged below. No leaveChannel(), no new join.
    }

    void userPressedLeave() {
        leftByUser = true;
        engine.leaveChannel();
        engine.destroy();
        engine = null;
    }

    void pictureLooksStuck(String uid) {
        engine.resubscribe(uid, false);   // safe in 1.0.1; the SDK already does this by itself
    }

    void reportProblem() {
        engine.uploadDiagnostics("user_report");
    }

    final AppEventHandler handler = new AppEventHandler() {
        @Override public void onReconnecting() { /* show "Reconnecting..."; do NOT leave or rejoin */ }
        @Override public void onReconnected() { /* hide it */ }

        @Override public void onConnectionStateChanged(AppConnectionState state, AppConnectionReason reason) {
            if (state == AppConnectionState.DISCONNECTED || state == AppConnectionState.FAILED) {
                if (leftByUser) return;
                switch (reason) {
                    case DUPLICATE_IDENTITY: /* same user joined elsewhere: close the screen, never rejoin */ break;
                    case KICKED:             /* removed by your server */ break;
                    case ROOM_CLOSED:        /* the live has ended */ break;
                    case TOKEN_EXPIRED:      /* fetch a new token, then join once */ break;
                    default:                 /* network: one rejoin with a fresh token after 2-3 s */ break;
                }
            }
        }

        @Override public void onRoleChanged(AppRole role) {
            if (role == AppRole.AUDIENCE) { /* left the seat: hide mic button */ }
            else { engine.enableMicrophone(true); /* on the seat */ }
        }

        @Override public void onUserStateChanged(AppRemoteUser user, AppUserState state) {
            if (state == AppUserState.RECONNECTING) { /* keep the seat, show a small spinner */ }
            else { /* ACTIVE: hide the spinner */ }
        }

        @Override public void onUserLeft(AppRemoteUser user, AppLeaveReason reason) {
            if (reason == AppLeaveReason.DROPPED) { /* network died for good: now free the seat */ }
        }

        @Override public void onTokenWillExpire(String token) {
            String fresh = "";            // fetch from your server
            engine.renewToken(fresh);
        }
    };
}
