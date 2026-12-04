# J1: explicit off-network startup

This increment adds **Settings > Operating mode > Connected / Off-network**. The
choice is saved in separate Android preferences. Existing installations default
to Connected. Switching mode is refused while a voice or video call is active.

Off-network startup returns before loading `Provisioning.config()`, the TLS
context or `McxClient`. It therefore also works without connected provisioning.
It shows a separate startup screen, without the connected call controls or a
request to import a connected MCX profile. The imported profile and Keystore
credentials are retained for Connected mode. This is a runtime choice; selecting
Off-network does not erase the connected profile or stop the Android service.

The foreground service follows the saved mode, including a sticky restart or a
start from `BootReceiver`. Off-network releases the connected network observers
and Wi-Fi lock, cancels the SIP keepalive alarm and does not request the
microphone foreground-service type at idle. A late keepalive broadcast does not
rearm the alarm. The debug status reports `operating_mode: off-network`,
`phase: off-network`, `registered: false` and `connected_engine: false`.

The local debug control socket stays available in debug builds. In off-network
startup mode it accepts only `ping` and `status`; commands that could probe a
server, activate or replace the connected profile are refused. This change does
not disable Android networking; a local Wi-Fi transport will be added later.

## Validation

From the repository root, using the existing Docker build environment:

```bash
android/tools/gradle-docker.sh :app:testDebugUnitTest --tests '*OffNetworkStartupTest' --tests '*OffNetworkUiTest' --console=plain
android/tools/gradle-docker.sh :core:test :app:assembleDebug --console=plain
```

The new tests cover startup without provisioning, bypass of an invalid connected
bundle and CA, retention of the files, mode persistence, a return to Connected,
cancellation of a pre-existing keepalive alarm and the off-network screen's
return action. They do not prove a connected call still works on a real phone.

On the provisioned phone, install the new APK with `adb install -r`, retaining
application data. With the server stopped:

1. Select Off-network in Settings. The startup screen must appear without
   Connecting, connected call controls or a provisioning request.
2. Force-stop and reopen the app; then reboot the phone and reopen it. The saved
   off-network mode must still apply. Capture logs/traffic to confirm automatic
   server connection attempts have stopped.
3. Return to Connected. The original identity and profile must be available.
   Restart the MCX server and verify registration and a connected call.
4. On a separate unprovisioned test installation, select Off-network and repeat
   startup. Do not clear the provisioned user's application data for this test.

Run the repository's existing connected regression scenarios before merging.
Cold-start, device-reboot and actual network-regression results must be recorded
separately from compilation and unit-test results.

## Scope and next increment

No direct voice, data or video calls, local group configuration, peer discovery,
Wi-Fi transport, automatic failover or Qualcomm integration are implemented here.
An explicit local identity/group profile is the next part of J1, before the J2
media path. Wi-Fi application tests do not validate NR Sidelink Release 19.
