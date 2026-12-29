# Changelog

## rtc-android 1.0.3 — 2026-12-29

- Fixed: the app could be closed by a native crash (SIGABRT on the `EncoderQueue` thread, `IllegalStateException: Wrong thread`) on phones that encode video in hardware. When the camera had been off for more than 30 s with `enableCamera(false)`, leaving the channel or turning the camera on again reached the encoder on a different thread, which the encoder does not allow. The encoder now keeps its thread until it is released. No change is needed in the app.

## rtc-android 1.0.2 — 2026-12-08

- Fixed: a user could be taken out of the room in the middle of a session when the network changed or was weak. If the upload connection failed at that moment, the SDK took it for a network that blocks our media ports, left the room and joined again through the cloud proxy (TLS 443); the others saw the user leave, and on a weak link the proxy join could fail several times. That check now runs only right after a join (45 s, with a network, not while reconnecting). Later in the session the normal reconnect handles it and the session is kept.

- A join that fails because the phone lost its network for a moment (moving between Wi-Fi and mobile data while joining) is tried directly once more when the network is back. Before, any network error during the join put the whole session on the cloud proxy (TLS 443, over TCP), which is meant for networks that block UDP and is worse on a weak link. The proxy is now used only when the direct join had a network and still did not connect within 8 s.

## rtc-android 1.0.1 — 2026-12-08

- Fixed: the app could close by itself while a remote picture was stuck. When a camera picture stayed at 0 fps the SDK dropped and re-took its subscription; two of those close together (the watchdog and an app calling `resubscribe()`, or two users stalled in the same second) could abort the process inside the media library, and the user was out of the room. A stuck picture is now brought back by switching the stream off and on, which asks the sender for a new key frame without renegotiating the connection. The subscription is dropped and re-taken only when that did not help twice, never two at once and at most once a minute for the room.
- The stalled-video watchdog and `resubscribe()` no longer act while the server has paused a video for a weak downlink; the server resumes it by itself. In a crowded room that was most stalls, and each attempt added load to a link that was already short.
- Fixed: a short drop of the signalling connection no longer makes the phone join the room again. The quick resume succeeded, but the transport did not recognise it and rejoined 0.6 s later: the microphone and camera were republished (4 s without sound in the middle case, over 20 s in one of ten), the others saw the user leave and come back, and the server closed the old session as `DUPLICATE_IDENTITY`. On our servers 86% of resumes ended this way, with a good network before most of them. A resume now stays a resume: nothing is republished. Needs `rtc-core-android` 3.0.1, which this version depends on.
- Fixed: a phone that lost its network for a few seconds (Wi-Fi off, moving between Wi-Fi and mobile data) joined the room again instead of resuming. The resume was tried once; if the new network was not ready at that moment, the next attempt was a full join, which the server answered by closing the old session as `DUPLICATE_IDENTITY` and sending `participant_left`. A resume is now retried for 15 s. Tested on two phones: 17 drops of 2 to 12 s all resumed in the same session; after about 20 s without a network the server ends the session and the phone joins again, without a duplicate.
- `uikit-android` 0.5.1: built against this version. 0.5.0 crashed with `NoSuchMethodError` when used with `rtc-android` 1.0.x; use 0.5.1.
- When the app's process dies while the user is in a room (a crash, the system killing it), the next join reports it with the last lines of that session's log and the reason Android gives. A user closing the app is not reported. Nothing is sent when `remoteDiagnostics` is off.
- `resubscribe(uid)` is safe to call repeatedly: at most one recovery per user in 15 s, whoever asks. With `autoRecoverStalledVideo` on (the default) an app does not need to call it.

## rtc-android 1.0.0 — 2026-12-05

Calls that hold on weak and changing networks, from what developers reported in November.

- Users are no longer taken out of a room by their own reconnect. When the server asked a struggling phone to reconnect (a negotiation that timed out in a busy multi-host room, a dropped link), the phone joined again and the server closed its old session as `DUPLICATE_IDENTITY`; that close reached the app as `onDisconnected("DUPLICATE_IDENTITY")` and the app treated it as "signed in elsewhere". Within 30 s of its own reconnect the SDK now rejoins silently with the same token (at most 3 times in 10 minutes, so a real second device still wins): the app sees `onReconnecting` → `onReconnected`, the microphone and camera come back as they were.
- Back in the room after a longer loss of network. Without any network the reconnect used to give up after about 38 s and the user was out, even when the network came back a moment later; in about one of four tests it hung and never came back. The SDK now waits for the phone's network and joins again with the same token, with the microphone and camera as they were, for `AppEngineOptions.reconnectTimeoutMs` (default 120 000, at most 600 000) after the connection was lost. **Behaviour change:** `onDisconnected` after a lost network comes later (about two minutes instead of 38 s) with the reason `NETWORK_LOST` instead of `UNKNOWN_REASON`; show "Reconnecting…" from `onReconnecting`, and call `leaveChannel()` if the user wants out earlier.
- Voice that gets through on a weak network. The microphone's bitrate now follows the uplink: when voice packets are lost or the round trip balloons, HD_VOICE steps down 128 → 64 → 32 → 20 kbps within seconds and climbs back when the link is clean (a bitrate that failed is not retried for a minute, then two, up to eight). HD_VOICE was a fixed 128 kbps, about 220 kbps on the wire with its redundancy. Rooms with three or four open microphones use at most 64 kbps each, five or more 48 kbps. `AppAudioOptions.adaptiveBitrate = false` keeps the fixed bitrate.
- Voice before video (`AppEngineOptions.voiceFirst`, default true): when voices keep breaking up because of this phone's own network, the SDK stops receiving remote video until it recovers; when your own voice is being lost on the way up, it lowers the camera's bitrate. One speaker with a bad uplink does not trigger it on the listeners. Both are reported by `onFallbackStateChanged`, so show "weak network, audio only" there. Calling `setRemoteSubscribeFallback` / `setLocalPublishFallback` (NONE included) replaces it for that direction.
- `AppStats.quality` is lowered when the phone measures worse than the server's rating (loss, round-trip time, voices breaking up), and is LOST while the SDK is reconnecting. Expect GOOD and POOR more often than before on the same networks.
- Fixed: with the AUDIO_ONLY fallback active, the stalled-video watchdog resubscribed the video the fallback had turned off. Fixed: the publish fallback raised simulcast layers too high after a republish, and failed when `minBitrate` was above the lowered bitrate.
- `AppVideoConfig.startBitrate`: where the bandwidth estimate starts when the camera is published. By default the SDK reuses the last estimate this phone measured on the same kind of network (Wi-Fi / mobile, kept 7 days, 80% of what was measured), or 800 kbps when there is none; never above `maxBitrate`. Before, the estimate started at a few hundred kbps and a host on a long-round-trip link needed a minute or more to reach 720p.
- `AppVideoConfig.minBitrate` is now applied on the camera's sender (with simulcast, on the top layer). Before, it was accepted but had no effect on Android. Above what the network carries the encoder still sends this much, so keep it modest.
- `AppAudioOptions.mediaModeWhileListening` (default off): in the MEDIA scenario the phone plays in normal media mode while your microphone is off, so remote audio comes from the loudspeaker like any video app, also on phones that keep call-mode audio on the earpiece (Samsung Galaxy A21s seen). Turning the microphone on switches to call mode with echo cancellation before the recorder opens; turning it off goes back. Choosing the earpiece keeps call mode.
- `AppEngineOptions.connectTimeoutMs` (2 000–15 000, default 5 000): how long the direct connection may take before the SDK gives up on it and, with `cloudProxy` AUTO, retries through the cloud proxy.
- `onFirstRemoteVideoFrameTimings(uid, AppFirstFrameTimings)`: the moment of `onFirstRemoteVideoFrame` with where the time went: `connectedMs`, `videoSubscribedMs` (the stream arrived) and `firstFrameMs`, each from `joinChannel`. The same line is written to the debug log.

## rtc-android 0.9.2 — 2026-11-11

Fixes from the Cute Live / Nur Live report of 11 Nov.

- Gift events are accepted only from the AppLooma server. A data frame of type `applooma.gift` published by a participant (anyone in a room may publish data) used to be reported as a real gift; it is now dropped.
- `enableMicrophone(false)` / `enableCamera(...)` called while a join is in flight are remembered and applied when the join completes, instead of being overridden by the join options. A user who re-entered a room muted was heard while their button showed muted.
- Speaker off now really moves playout to the earpiece in the MEDIA scenario: on Android 12+ the SDK sets the communication device (`setCommunicationDevice`) after selecting a route, which many phones (vivo, realme, Infinix) need; the legacy speakerphone flag alone left media playout on the loudspeaker. `onAudioRouteChanged` fires once the selection has gone through, and `currentAudioRoute` reflects it. Same for `setAudioRoute(...)`.
- A failed publisher renegotiation ("Failed to set local offer sdp … order of m-lines", seen when a texture processor was installed within a second of publishing H.264 with the VP8 backup layer) no longer leaves the camera off the server: the engine detects it and republishes the camera after 1.5 s, within the camera restart budget (3 per session).
- First session after an SDK update: the join waits up to 1.5 s for the server's per-phone rules before publishing, so a phone whose hardware H.264 the server has denied does not publish it once more. Before, the rules only applied from the second session on.
- Viewer "no picture" reports on a producing hardware encoder count towards the codec fallback after two reports in three minutes (was three).

## rtc-android 0.9.1 — 2026-11-11

- Smart routing is tried twice with a 3 s wait each (was once, 2 s) and a final failure is logged as a warning (`AppLoomaRTC`: "Smart routing failed…"). Before, a slow route answer made the phone connect to the token's server in silence while later joiners were routed elsewhere, and one live stream ran as two rooms (Nur Live, 10 Nov). The API side no longer waits on a media server that has stopped answering.
- `AppAudioOptions.releaseMicrophoneOnMute` (default false): with it, `enableMicrophone(false)` unpublishes and stops the microphone track instead of muting it, so the recorder closes, the phone's microphone indicator goes off and another app can record; unmuting republishes in a few hundred milliseconds. Equivalent to Agora's `enableLocalAudio(false)`. While the SDK's music player is playing, mute keeps the capture open either way.
- Viewer "no picture" reports on a hardware encoder that is producing frames used to be treated as the viewer's network and never triggered a codec fallback. Three such reports within three minutes now count towards the one automatic fallback, like reports on a silent encoder (seen on Samsung SM-A217F hardware H.264: seven reports in three minutes, viewers black, no fallback).

## rtc-android 0.9.0 · uikit-android 0.5.0 — 2026-11-11

- `onUserStateChanged(user, AppUserState)`: a remote user whose connection dropped is reported RECONNECTING and kept in the roster for `AppEngineOptions.remoteLeaveGraceMs` (default 20 s). If they come back in time you get ACTIVE, with no `onUserLeft`/`onUserJoined` pair; if not, `onUserLeft(user, DROPPED)` follows. `AppRemoteUser.state` carries the same value. Set the grace to 0 for the old behaviour.
- `onConnectionStateChanged(AppConnectionState, AppConnectionReason)` and `AppEngine.connectionState`: CONNECTING, CONNECTED, RECONNECTING, DISCONNECTED, FAILED with a typed reason (JOIN_SUCCESS, JOIN_FAILED, NETWORK_LOST, NETWORK_RESTORED, TOKEN_EXPIRED, KICKED, DUPLICATE_IDENTITY, ROOM_CLOSED, LEAVE_CHANNEL, UNKNOWN). `onDisconnected(String)` still fires.
- Webhooks: `participant.role_changed` (after `POST /v1/rooms/{room}/participants/{identity}/role`) and `room.host_left` (a host's session ended and they did not return within 20 s; immediate when they quit or were removed).
- uikit-android 0.5.0 is the same UI kit rebuilt on 0.9.0.

## rtc-android 0.8.1 · rtc-core-android 3.0.0 — 2026-11-10

- No API changes. The transport core is now fully AppLooma-branded: Kotlin packages `com.applooma.rtc.transport.*`, generated protocol classes under `com.applooma.rtc.transport.proto`, WebRTC classes under plain `org.webrtc`. Nothing in the published AAR, sources jar or `javap` output names a third-party engine.
- Because WebRTC now lives in `org.webrtc`, an app that also bundles another copy of `org.webrtc` (for example react-native-webrtc in a hybrid app) cannot load both. Native Android apps are not affected; the React Native SDK keeps its own WebRTC module.
- If you referenced any transport or WebRTC type directly (unsupported), those imports change to the packages above.

## rtc-android 0.8.0 · rtc-core-android 2.12.2 · uikit-android 0.4.0 — 2026-11-10

- uikit-android 0.4.0 is the same UI kit rebuilt on rtc-android 0.8.0; no API changes.

- `onUserLeft(user, reason)` with `AppLeaveReason`: QUIT, DROPPED, KICKED, DUPLICATE_IDENTITY, ROOM_CLOSED or UNKNOWN; also `AppRemoteUser.leaveReason`. The one-argument `onUserLeft(user)` still fires.
- **Behaviour change:** when your own connection drops, the other users are no longer reported through `onUserLeft`; you get `onDisconnected(reason)` alone. A viewer whose network fails no longer sees the host as gone.
- During and after your own reconnect, people who stayed are not reported as left and joined again. Anyone who really left meanwhile gets `onUserLeft(DROPPED)`, anyone new `onUserJoined`, then `onUsersResynced(users)` carries the full roster.
- `onUserRoleChanged(user, oldRole, newRole)` when your server promotes or demotes someone else, distinct from `onUserMediaChanged`.
- Transport core 2.12.2: a remote participant's disconnect reason is kept on the participant until the disconnect event, so the SDK can read it.
- Timings written down: a user whose connection fails is reported as left after the server's 20 s grace period; your own reconnect attempts give up after about 12 s each.

## rtc-android 0.7.2 — 2026-11-07

- When the camera encoder stalls again after the automatic codec switch, the camera is republished on the same encoder instead of staying black for the rest of the live. At most 3 times per session, at least 30 s apart.
- The camera republish log line now reports the real result (`published` / `not published after 2 s`) instead of a misleading `published=false`.

## rtc-android 0.7.1 — 2026-11-07

- A join on an engine that was already destroyed is ignored (with a warning in the log) instead of failing, retrying and reporting `onError`. Apps that rejoined from `onError` could loop, and every extra join pushed the live session out of the room.
- No relay retry after the engine's own resources were released: that error is not a network problem.
- `joinChannel()` while a join is already running on the same engine is ignored.
- Log warnings for 10 or more joins in a minute, and for a second engine joining while another is still in a channel. Keep one engine for the app's lifetime and wait before retrying after `onError`.

## rtc-android 0.7.0 · uikit-android 0.3.0 · beauty-android 0.2.0 — 2026-11-04

- **Breaking:** minimum Android is now 7.0 (API 24), up from 6.0 (API 23), matching Google Play services. Apps with `minSdk 23` must raise it to 24.
- Built against Android 16 (compileSdk 36) with Android Gradle Plugin 8.9.1. Google Play requires new apps and updates to target API 36; the SDK is tested there.
- 16 KB page size: every native library the SDK ships or pulls in is 16 KB aligned.
- No API changes from 0.6.5.

## rtc-android 0.6.5 · uikit-android 0.2.23 — 2026-11-04

- `loadHistoryAsync(limit, before, AppHistoryCallback)`: stored chat from Java, result on the main thread.

## rtc-android 0.6.4 · uikit-android 0.2.22 — 2026-11-04

- A join that finishes connecting after `leaveChannel()` / `destroy()` now disconnects at once instead of staying in the room. Before, that leftover connection used the same user id and could push the user's real session out (`DUPLICATE_IDENTITY`), which ended a host's live for viewers.
- uikit-android 0.2.22: built on rtc-android 0.6.4.

## rtc-android 0.6.3 — 2026-11-04

- Leaving a room while it is still joining is no longer reported as a failed join. `joinChannel` throws `JoinAbandonedException` (a `CancellationException`); `joinChannelAsync` no longer calls `onError` for it, and the SDK no longer starts a pointless cloud-proxy retry. Before, quickly swiping through rooms showed up as "PeerConnectionFactory has been disposed" / "Job was cancelled" errors.

## rtc-android 0.6.2 — 2026-11-04

- Stored chat: `suspend fun loadHistory(limit, before): AppHistoryPage` reads the channel's stored chat with the join token, newest first; `nextBefore` pages back. Throws `AppException` (`CHAT_NOT_IN_PLAN` when the plan has no stored chat).
- `AppMessage.senderSentAt`: the sending phone's own timestamp (nullable). `sentAt` stays the arrival time on this phone.

## rtc-android 0.6.1 · uikit-android 0.2.21 · beauty-android 0.1.3 — 2026-10-29

- Faster recovery on a weak network: each reconnect attempt now gives up within about 12 s and the next one starts on a fresh connection, and a 10 s keep-alive ping notices a dead link early. Before, one attempt could hang for 40 s and more on a bad Wi-Fi (seen on realme RMX3941). Use `onReconnecting` / `onReconnected` to show a "Reconnecting…" banner.
- beauty-android 0.1.3: `AppBeauty.create` no longer freezes a slow phone. The face model loads on a background thread; frames before it is ready are drawn without face tracking (fixes an ANR on Infinix).
- uikit-android 0.2.21: built on rtc-android 0.6.1.

## rtc-android 0.6.0 · uikit-android 0.2.20 — 2026-10-29

- Room acoustics: `setAudioEffectPreset(AppAudioEffect)` with 8 rooms (KTV, CONCERT, STUDIO, PHONOGRAPH, STEREO, SPACIAL, ETHEREAL, VOICE_3D), keys `ktv concert studio phonograph stereo spacial ethereal 3d`. A reverb everyone in the room hears; no added delay.
- Voice style: `setVoiceStylePreset(AppVoiceStyle)` with 11 styles (MAGNETIC, FRESH, VITALITY, DEEP, MELLOW, CLEAR, RESOUNDING, RINGING, POP, RNB, AUTOTUNE), keys `magnetic fresh vitality deep mellow clear resounding ringing pop rnb autotune`. EQ and a gentle compressor; AUTOTUNE snaps the pitch to the nearest note (about 27 ms added delay).
- Voice changer, voice style and room acoustics combine (applied in that order).
- HD_VOICE now sends mono Opus at 128 kbps (was 64 kbps): noticeably clearer voice on the loudspeaker.
- Voice rooms: use `AppAudioScenario.MEDIA` (as for live streams). CALL plays everyone through the phone's voice-call path, which sounds narrow on the loudspeaker; echo cancellation and noise suppression stay on with MEDIA.
- uikit-android 0.2.20: built on rtc-android 0.6.0. No UIKit API changes.

## rtc-android 0.5.0 · uikit-android 0.2.19 — 2026-10-28

- Voice changer: `setVoiceChangerPreset(AppVoiceChanger)` with 15 voices (BABY, FEMALE, MALE, DEEP_MALE, NEUTRAL, CARTOON, CHIPMUNK, SHIN_CHAN, GIRLISH_MAN, IRON_LADY, MONSTER, ROBOT, GROOT, DARTH_VADER, PHONE) and OFF. Everyone in the room hears it. Works before or after joining, switches instantly, survives role changes. Stable keys for storing the choice: `AppVoiceChanger.key` / `fromKey`. About 16 ms of added delay for pitch-changing voices; measured cost on a budget MediaTek phone is about 7 % of one core while a voice is on, nothing while OFF.
- In-ear monitoring: `enableInEarMonitoring(Boolean)`, `setInEarMonitoringVolume(0..100)`. The speaker hears their processed voice on headphones only (silent on loudspeaker/earpiece, so it can never cause an echo).
- FEMALE moves the pitch about 7.5 semitones but the formants only about 15 %, the way a real woman’s voice differs from a man’s, so it sounds like an adult woman rather than a child (about 45 ms added delay; every other voice about 16 ms).
- uikit-android 0.2.19: built on rtc-android 0.5.0. No UIKit API changes.

## rtc-android 0.4.25 · uikit-android 0.2.18 — 2026-10-28

- Fixed a crash on some phones: `UnsupportedOperationException: Cannot create AudioTrack` from the call-mode audio keep-alive (a silent track that stops Android 11+ dropping call mode in a quiet room). The SDK now runs its own keep-alive with every step guarded: a refusal is logged once, the keep-alive switches off for the rest of the process, and the call continues.
- `AppAudioOptions.audioKeepAlive` (default true). False never uses the keep-alive.
- The AppLooma server can turn the keep-alive off per phone model (device rule `disableAudioKeepAlive`, served as `audio.keepAlive: false`).
- Lines passed to `enableDebugLogging` no longer carry third-party component names.
- uikit-android 0.2.18: built on rtc-android 0.4.25. No UIKit API changes.

## uikit-android 0.2.17

- Built on rtc-android 0.4.24 (smart routing). No UIKit API changes.

## rtc-android 0.4.24 — 2026-10-12

- Smart routing: just before connecting, the SDK asks the AppLooma API which media server suits this device; the first caller pins the room and everyone else follows it. Only applies to applooma.dev URLs, with a 2 s timeout and a silent fallback to the URL you passed. Opt out with `AppJoinOptions(smartRouting = false)`.

## rtc-android 0.4.22 · uikit-android 0.2.16 — 2026-10-03

- An engine with `AppAudioScenario.CALL` starts on the earpiece again with the default HD_VOICE profile, as it did before 0.4.21 (0.4.21 started 1-to-1 calls on the loudspeaker). MEDIA engines (live streams, voice rooms) still start on the loudspeaker. `setEnableSpeakerphone` is unchanged.
- uikit-android 0.2.16: built on rtc-android 0.4.22. No UIKit API changes.

## rtc-android 0.4.21 · uikit-android 0.2.15 — 2026-10-03

- uikit-android 0.2.15: built on rtc-android 0.4.21. No UIKit API changes.
- Audio quality profiles: `AppAudioOptions.profile` with `AppAudioProfile.SPEECH`, `HD_VOICE` (default) and `MUSIC`. Set at create time; combines with `AppAudioScenario`.
  - HD_VOICE: 48 kHz voice capture with the phone's own echo canceller and noise suppressor plus the engine's echo cancelling, noise suppression and AGC, call audio mode, high-pass filter, mono Opus 64 kbps (was 32 kbps), RED on, 48 kHz playout. Tuned by listening tests against other live apps on MediaTek and vivo phones.
  - SPEECH: phone-like 1-to-1 calls, mono 32 kbps. With the CALL scenario the call starts on the earpiece.
  - MUSIC: 48 kHz stereo capture where the phone supports it, all processing off, 128 kbps, media audio mode. Use with headphones.
  - The log shows the profile in force at join (`audio profile=HD_VOICE source=voice in=48000 out=48000 aec=on+hw ns=on hwns=on agc=on mode=call bitrate=64k ...`).
- Video: `AppVideoMode.STABLE_HD` now degrades BALANCED by default (was KEEP_RESOLUTION). Holding 720p while the bandwidth estimate ramped up left live streams at 6-13 fps for their first 10-20 s; now the picture stays smooth (measured 29 fps within 8 s on realme RMX3941) and grows to full size as bandwidth allows. ULTRA_HD_4K still keeps resolution; an explicit `degradation` is honoured.
- Switching to the back camera no longer shows a mirrored picture for a few seconds.
- A publisher connection that fails right after join is retried through the relay instead of leaving the host without video.
- Diagnostics: one `mic probe` log line per session reports the capture rate and how much of the voice band arrives.

## rtc-android 0.4.20 · uikit-android 0.2.14 — 2026-09-30

- rtc-android 0.4.20: the encoded camera picture never exceeds the video tier. When the camera delivers a larger frame than the tier asks for (960x720 for a 540p tier), the sender scales it down instead of encoding the full frame.
- Live bitrate changes from `setVideoConfig` apply again in apps built with a code shrinker: the SDK now reaches the camera's sender by three routes and ships keep rules for them. Previously every change logged "encoder parameters not reachable".
- Codec recovery no longer republishes the camera on a viewer's "no picture" report when the stream is already software and single layer, or when the local encoder is producing and sending frames. The report is logged and sent as a `viewer_stall` device report instead; a republish blacked out every viewer and could not help.
- Weak phones: a phone with at most 4 cores, a low-RAM flag or a small memory class starts at 540p20 on a software encoder. On any phone, a software encoder below 12 fps for 10 s steps down one tier (540p, then 360p, at 20 fps) without a republish; it may step back up once after 60 s of steady frame rate. Each step is logged and reported through `onVideoQualityChanged` with reason `CPU`.
- Two engines at once (PK): a second engine does not open the camera while another engine in the app publishes it. SDK log lines from an engine carry its number (`e1`, `e2`).

## rtc-android 0.4.19 · uikit-android 0.2.13 — 2026-09-29

- uikit-android 0.2.13: built on rtc-android 0.4.19. No UIKit API changes.
- Cloud proxy auto-retry no longer reports a disconnect to the app while it switches to the relay.
- Codec2 H.264: Baseline SPS rewritten to Constrained Baseline flags.

## rtc-android 0.4.18 · uikit-android 0.2.12 — 2026-09-28

- uikit-android 0.2.12: an Enhance button (beauty + low light) in the live stream host controls, as in the call screen. rtc-android stays 0.4.18 (only doc comments changed).
- Docs: stale "Unreleased" notes in the rtc-android API docs now name the version that shipped each API (0.4.11 video modes and 4K, 0.4.16 encoder self-test, network test, fallbacks, token renewal, region and remote diagnostics, 0.4.17 cloud proxy, 0.4.18 Clear Voice, audience latency and codec detection); the Android reference page likewise (2160p since 0.4.11, view re-bind fixes since 0.4.13).
- Sample apps (Java, Kotlin): the header shows the AppLooma brand mark instead of a letter.

## rtc-android 0.4.18 · uikit-android 0.2.11 — 2026-09-28

- uikit-android 0.2.11: built on rtc-android 0.4.18; adds an Enhance button (beauty + low light) to the call controls.
- MediaTek/Codec2 hardware H.264 path available behind remote device config (off by default).
- Video enhancement: `AppEngine.setVideoEnhance(AppVideoEnhance(beauty, lowLight, sharpen, warmth))` (null turns it off; `AppVideoEnhance.Portrait` preset). Edge-preserving skin smoothing, adaptive low-light boost, sharpening and warmth on the camera frames before encoding, on the CPU at half resolution with reused buffers. Runs before any `setVideoProcessor` processor. `AppVideoFilters` is public for use in your own processor. UIKit: an Enhance button (beauty + low light) in the call controls. Covered by unit tests.
- Clear Voice: `AppAudioOptions.noiseSuppressionMode` (`AppNoiseSuppression.STANDARD` default, `CLEAR`, `OFF`) and `engine.setNoiseSuppressionMode(mode)` / `noiseSuppressionMode`. CLEAR adds a spectral noise suppressor (DSP, not a neural model; 10 ms latency) in the microphone post-processing. Unit tests: white noise down at least 6 dB, a 440 Hz tone within 3 dB.
- Audience latency: `AppEngineOptions.audienceLatency` (`AppAudienceLatency.ULTRA_LOW` default, `LOW`, `STANDARD`), applied only while audience. No receive-buffer control on Android: LOW behaves like ULTRA_LOW; STANDARD turns on the VIDEO_LOW_QUALITY subscribe fallback unless the app set one.
- Codec detection: `AppEngine.getSupportedVideoCodecs(context)` returns `AppVideoCodecCapability(mime, hardware, encoder, decoder)` for VP8, VP9, H.264, H.265 and AV1.

## rtc-android 0.4.17 · uikit-android 0.2.10 — 2026-09-28

- uikit-android 0.2.10: built on rtc-android 0.4.17 (cloud proxy over TLS 443 with automatic retry). No UIKit API changes.

- Cloud proxy for restrictive networks: `AppEngineOptions.cloudProxy` (`AppCloudProxy.AUTO` default, `FORCE_TLS_443`, `OFF`). FORCE_TLS_443 joins with relay-only transport through AppLooma's relay on TLS 443; AUTO retries a join once that way when the direct join fails with a connection or network timeout, and logs it. New `AppEventHandler.onProxyStateChanged(state, autoRetry)`, `AppProxyState` (`DIRECT`, `CONNECTING`, `CONNECTED`) and `AppEngine.proxyState`. Retry rule covered by unit tests.

## rtc-android 0.4.16 · uikit-android 0.2.9 — 2026-09-27

- Remote diagnostics: the SDK keeps its last 1500 log lines in memory (always, even with debug logging off; no audio, video or messages) and uploads them, scrubbed of names, metadata, user ids, tokens and URL parameters, when a call had a problem (codec fallback, a viewer reporting no picture, encoder self-test failure, join failure, 3 or more reconnects, an encoder error), when support turned collection on for the device or project, or on the new `AppEngine.uploadDiagnostics(reason)`. Sent at leave or disconnect (and once 60 s into the call), gzip, on a background thread; offline, one pending upload is kept on disk for the next join. Opt out with `AppEngineOptions.remoteDiagnostics = false`. Kept 14 days. Ring buffer, scrubber and trigger rules covered by unit tests.
- Encoder self-test: new `AppEngine.runEncoderSelfTest(context, callback)`. It encodes about 30 synthetic 720p frames through the hardware H.264 encoder the SDK would use (never the camera) and checks for parameter sets or a key frame and real output within 2 s; background thread, 3 s total timeout, every codec released. Runs by itself once per install and SDK version after the first `create()`; turn off with `AppEngineOptions.encoderSelfTest = false`. A failing encoder is remembered for 30 days (software path from the first publish) and an anonymous `encoder_error` device report is kept on the phone and sent with the next join (reports need a join token). New `AppEncoderSelfTestResult`. Decision rules covered by unit tests.
- Region hint: `AppEngineOptions.region` (`AppRegion.AUTO`, `BD`, `IN`, `SA`, `SG`, `US`; default `AUTO`). Preparation for multi-region: the token endpoint still returns one server URL, so today the value is only sent with the device-tuning request and device reports, and logged at join.
- Pre-call network test: `startNetworkTest(serverUrl, token, callback)` / `stopNetworkTest()`. A separate short connection (nothing published) sampled for about 5 s; `AppNetworkTestResult` with uplink/downlink quality, RTT, jitter and loss, or `error` (10 s timeout). No echo test on Android yet.
- Network fallback: `setRemoteSubscribeFallback(option)` and `setLocalPublishFallback(option)` with `AppFallbackOption.NONE`, `VIDEO_LOW_QUALITY`, `AUDIO_ONLY`. Poor network for about 4 s starts it, good for about 10 s restores it. New `AppEventHandler.onFallbackStateChanged(isLocal, state)`.
- Token renewal: `AppEventHandler.onTokenWillExpire(token)` about 30 s before the token's expiry (decoded locally), and `renewToken(token)`, which replaces the token the SDK uses for its own requests and re-arms the warning. The live connection's credential is refreshed by the media server while connected.
- uikit-android 0.2.9: built on rtc-android 0.4.16 (encoder self-test, region hint, network test, fallback options, token renewal, remote diagnostics). No UIKit API changes.

## rtc-android 0.4.15 · uikit-android 0.2.8 — 2026-09-27

- uikit-android 0.2.8: built on rtc-android 0.4.15, so the UIKit screens get automatic codec recovery and per-device video settings. No UIKit API changes.
- Automatic codec recovery. While the camera is on, the SDK checks each stats tick that the encoder keeps producing frames and a key frame within 4 s of publishing; unhealthy for more than 5 s, or an encoder that fails to start or encode, and the camera is republished on software VP8 (software tier: 720p20 in STABLE_HD). A hardware encoder found bad is remembered per device, encoder and SDK version for 30 days, so the next session starts on the working path.
- Viewer side: a subscribed, enabled remote camera that decodes no picture for more than 6 s while its sender has it on is reported to that publisher only, on a reserved internal data topic. Internal topics (prefix `_al.`) are never delivered to the app's message or data callbacks.
- Publisher side: reports from 2 different viewers within 20 s (or from the only other person in a 1:1 call) republish the camera on a safer path: software VP8 when a hardware encoder was in use, otherwise once more as a single layer. At most once per join.
- New `AppEventHandler.onVideoCodecFallback(from, to, reason)`: `from`/`to` like `"h264:hw"` → `"vp8:sw"`; `reason` is `no_frames`, `encoder_error` or `viewers_cannot_decode`. Each step is in the debug log. Decision rules covered by unit tests.
- Per-device tuning: at join the SDK fetches video settings for this phone model in the background (never delaying the join, 3 s timeout), caches them with their ETag and lifetime, and applies them from the next camera publish: hardware encoders to avoid, codec choice, resolution, frame rate and bitrate caps, single layer. Anonymous device reports (make, model, OS and SDK version, encoder, codec and outcome; no user, identity or IP address) are sent in small batches: one `ok` after 20 s of healthy publishing, and one per fallback or viewer report. All of it fails silently.

## rtc-android 0.4.14

- Black camera from newer Qualcomm phones fixed: H.264 is published only through the encoders the engine has always driven (`OMX.qcom.`, `OMX.Exynos.`). Codec2 H.264 encoders (`c2.qti`, `c2.mtk`) produced a stream no other phone could bind (realme RMX5555: every viewer black). Those phones publish VP8, which works everywhere.

## uikit-android 0.2.7

- uikit-android: loudspeaker button on the live stream (host and viewer), voice room and call screens. Speaker icon when on, speaker-off when on the earpiece; while a Bluetooth or wired headset carries the audio it shows headphones, does nothing and reads "Headset in use". Screen-reader labels "Loudspeaker on"/"Loudspeaker off". Starts on the loudspeaker for live, voice rooms and video calls, on the earpiece for voice calls.

## rtc-android 0.4.13 · uikit-android 0.2.6

- `setSpeakerphone()` is remembered when called before the first join and applied as soon as audio starts; voice rooms in the CALL scenario came up on the earpiece. New `isSpeakerphoneOn`.

- Remote video no longer stays at 0 fps after a layout change with adaptive stream on. `AppVideoView` remembers what it shows and re-binds when it returns to a window (it used to stop for good once it left one), and follows a remote user's camera through unsubscribe/resubscribe. New `AppEngine.resubscribe(uid, includeAudio = false)`. New `AppEngineOptions.autoRecoverStalledVideo` (default true): a remote camera in a visible view, whose sender is publishing, received at 0 fps for more than 4 s is resubscribed, at most once per 15 s per user, and logged in the debug log.
- `AppEngineOptions.adaptiveStream: Boolean?` (null = by mode: on in ADAPTIVE, off in STABLE_HD / ULTRA_HD_4K), so ADAPTIVE users can turn it off.
- `setRemoteVideoEnabled` works with adaptive stream on: the engine ignored the pause request there, so the SDK now unsubscribes/subscribes the video instead. `setRemoteVideoQuality` is still ignored with adaptive stream on (the view size picks the layer); this is now logged and documented.
- Local preview: a view attached with `attachLocal` no longer freezes after a seat change or a move between layouts (leaving the window dropped it from the self-view registry), and re-binds when a restart swaps the native track inside the same track object. `onLocalVideoChanged` also fires for those restarts.
- `setVideoConfig`: the "republish" path only muted and unmuted the same camera track, so bitrate, codec and simulcast changes never took effect and every viewer saw the camera mute. Bitrate and degradation now change on the live encoder with no interruption; a codec or simulcast change unpublishes and publishes a new track; resolution/fps restart the camera in place. Subscriptions are not touched. Debug log lines around each step.
- Several engines (a PK battle) share one audio route. An engine created or joining while another is in a channel adopts that engine's audio scenario and route (logging a warning when its own differs) instead of moving everyone to the earpiece; the route is released only when the last engine leaves.
- `AppVideoView.setMirror(Boolean)` / `resetMirror()`: view-only mirroring, front-camera self-view mirrored by default.
- `AppEngine.setVideoProcessor(AppVideoProcessor?)`: capture-side frame hook on I420 `AppVideoFrame`s, before encoding and preview; survives restarts and republishes.
- `onMessage` docs: payload types, how `from` is verified, arrival-time `sentAt`, queue limit.
- `setMicGain()` and `setAgcTargetLevel()` no longer silence the microphone. The engine hands the microphone stage floats in 16-bit range (±32768); the processor assumed ±1, so any gain other than unity squashed the voice to ±1 in the limiter. It now detects the scale and works in true dBFS, which also makes the noise gate levels correct. Covered by unit tests.

## rtc-android 0.4.12

- Voice-room seats: a speaker put back on a seat can be heard again. A seat change arrives as two events (role and publish permission) in either order; the SDK reacted to the role alone, tried to publish before the permission existed, and never retried when the permission arrived. It now acts on the pair and publishes the microphone as soon as both allow it.

## rtc-android 0.4.11 · uikit-android 0.2.5

- Echo: the software echo canceller is now the default (`AppAudioOptions.preferHardwareEffects = false`). Many budget phones ship a weak hardware canceller, and in loudspeaker voice rooms a speaker heard their own voice come back quietly. Apps that play in-room music through the SDK player on the loudspeaker can set `preferHardwareEffects = true`, because only the platform canceller references that playout.

- Stable HD on software-encoder phones (no usable hardware encoder, e.g. MediaTek today) runs 720p at a steady 20 fps instead of 30: measured on a realme RMX3941, 30 fps swung between 2 and 28 fps under CPU limit. Camera capture follows the same rate. An app that sets `fps` or `height` keeps its value.

- `AppVideoMode` on `AppVideoConfig.mode`: `STABLE_HD` (new default), `ULTRA_HD_4K` (premium, opt-in), `ADAPTIVE` (the previous behaviour). STABLE_HD publishes one layer (no simulcast), keeps resolution under pressure (`KEEP_RESOLUTION`) and turns adaptive stream off so receivers keep the full picture. Its size is chosen once per phone: 1080p30 at 3.5 Mbps where the chosen codec has a hardware encoder, 720p30 at 1.8 Mbps where it would be encoded on the CPU. Fixes a 1:1 call on a MediaTek phone swinging between 160p and 1280p.
- `ULTRA_HD_4K`: 2160p30 (3840x2160), one layer, 25 Mbps, resolution kept. Only where the hardware encoder for the chosen codec accepts 3840x2160; otherwise STABLE_HD with a warning. `AppEngine.isUltraHdSupported()` returns the check.
- Fields set explicitly still win over the mode. `AppVideoConfig.height` now defaults to 0 (= by mode) and `simulcast` to `null` (= by mode; on in ADAPTIVE, off otherwise); `degradation = AUTO` means KEEP_RESOLUTION outside ADAPTIVE. `height = 2160` is a new preset.
- UIKit: the call screen's quality badge no longer shows a pixel count — "HD" normally, "Weak network" after five seconds of a bandwidth-limited camera or heavy audio loss. Call and live screens no longer force 720p and follow the default mode.
- Hardware video encoding on MediaTek, Unisoc, HiSilicon, Intel and Codec2-only Qualcomm chipsets. The SDK now ships its own video encoder factory: it enumerates the phone's MediaCodec encoders and drives any hardware H.264, VP8, VP9, AV1 or H.265 encoder from a known vendor (on Android 10+ any encoder the platform flags as hardware-accelerated), instead of only the two vendor prefixes the previous factory accepted. Phones such as the realme RMX3941 (Helio G85) and Infinix X6532C, which used to fall back to software VP8, now publish hardware H.264 at 720p/1080p. A hardware encoder that fails to start falls back to the software encoder for that codec (VP8/VP9/AV1) per simulcast layer.
- `AppVideoCodec.AUTO` now prefers hardware H.264, then hardware VP8, then software VP8. Every codec but VP8 still carries the VP8 backup layer.
- One EGL context is shared by the encoder, the decoders and every `AppVideoView` for the life of the process (rooms no longer create and release their own).
- `enableDebugLogging` prints the encoder chosen for the published codec at join (`video codec=h264 encoder=… mime=… hardware=…`).

## rtc-android 0.4.10

- `AppVideoConfig.degradation` — `AppVideoDegradation.KEEP_RESOLUTION` / `KEEP_FRAMERATE` / `BALANCED` / `AUTO` (what the encoder gives up first under pressure), applied through the engine's publish defaults; `AppVideoConfig.minBitrate` (reserved — the engine exposes no per-sender floor on Android yet).
- Default bitrate caps raised when `maxBitrate` is 0: 4 Mbps at 1080p, 2.2 Mbps at 720p (was 3 / 1.7). New `height = 1440` preset (2560×1440, 5 Mbps, 30 fps).
- `AppVideoCodec.AV1` where the chipset has a hardware AV1 encoder (otherwise AUTO with a warning); `AppVideoCodec.H265` resolves to AUTO — the engine has no H.265 encoder path on Android. Every codec but VP8 keeps the VP8 backup layer. `setVideoConfig` republishes when the codec or degradation changes.
- `AppEventHandler.onVideoQualityChanged(quality)` — `AppVideoQualityInfo(width, height, fps, bitrateKbps, layer, reason)` for your own camera, checked every two seconds while it is on and reported on change.
- Bluetooth headsets: the engine's device switcher now prefers a connected Bluetooth headset, then a wired headset, then the loudspeaker (MEDIA) or the earpiece (CALL), and re-evaluates on every device change. New `AppAudioRoute`, `AppEngine.getAudioRoutes()`, `AppEngine.currentAudioRoute`, `AppEngine.setAudioRoute(route): Boolean` and `AppEventHandler.onAudioRouteChanged(route, available)` for an in-call route picker; `setSpeakerphone` is built on them. On Android 12+ the app must hold `BLUETOOTH_CONNECT` at runtime or no headset is offered — the engine logs a warning at join when it is missing. Request it next to `RECORD_AUDIO` and treat a refusal as non-fatal.

## uikit-android 0.2.4

- The permission dialog also asks for `BLUETOOTH_CONNECT` on Android 12+, so Bluetooth headsets work in the kit screens. Only microphone/camera remain required; refusing Bluetooth does not block the join.
