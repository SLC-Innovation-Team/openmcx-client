# J1: off-network startup and local profile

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

## Local identity and group profile

In Off-network mode, Settings provides a local profile editor with four fields:
identity ID, identity name, group ID and group name. The off-network screen
shows the saved identity and group.

These are application-defined prototype identifiers. They do not establish
authenticated MCX identity or group membership.

`OffNetworkProfile` in core validates the values: IDs must be non-empty and
contain no whitespace or control characters; display names must be non-blank
and contain no control characters.

`OffNetworkProfileStore` saves the complete profile as JSON in the separate
Android preferences `off-network-profile`, using format `openmcx-offnetwork/1`.
Writes use synchronous `commit()` on a worker thread.

Engine loads the local profile during off-network startup, before connected
provisioning is accessed. A missing profile leaves the local state empty.
An invalid or unsupported saved profile produces an error without preventing
off-network startup or replacing the saved data. Saving a valid profile
replaces that data and clears the error.

Stopping Engine or returning to Connected clears the local profile from runtime
state while retaining its saved values. Returning to Off-network reloads them.
Connected provisioning is retained independently.

### Validation of the local profile increment

From the repository root:

```bash
android/tools/gradle-docker.sh :app:testDebugUnitTest --tests '*OffNetwork*Test' --console=plain
android/tools/gradle-docker.sh :app:assembleDebug --console=plain
```

The automated tests cover profile storage and replacement, unsupported-format
handling, separation from connected provisioning, Engine loading and saving,
stop/start persistence, mode transitions and rejection of profile changes
while Connected. Existing off-network startup and UI tests also pass.

Manual checks completed on an Android phone on 2026-12-08:

- Required fields and an ID containing a space keep Save disabled.
- Valid values enable Save; draft values remain present while editing.
- Saving displays confirmation and updates the off-network screen.
- Force-stopping and reopening the application retains the mode and profile.
- Settings reloads the four saved values.
- Switching to Connected retains the original connected profile.
- Switching back to Off-network restores the local profile.

This validation record covers application force-stop and reopening. Device
reboot and connected-call regression results remain to be recorded separately.

## Scope and next increment

Direct voice, data and video calls, peer discovery, Wi-Fi transport, automatic
failover and Qualcomm integration are not implemented yet.

The next increment will introduce the local transport and group voice media
path, using Wi-Fi for initial application testing. Wi-Fi application tests do
not validate NR Sidelink Release 19.