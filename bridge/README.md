# GarlicTransfer Bridge

`firestick/` contains a fixed-purpose, dependency-free IPv4 forwarder for the rooted Fire Stick. It binds TCP 1004 and 1005 and UDP 1006, forwarding respectively to the phone on TCP 11004, TCP 11005 and UDP 11006. TCP bytes are copied unchanged in both directions; UDP keeps a separate connected upstream socket per original client address/port and expires idle associations after 30 seconds. TCP connect failures time out after 5 seconds; idle TCP sessions close after 6 minutes. The UDP `GTBRIDGE/1 PING` probe is local to the bridge and does not replace the required DDP round-trip test. Lease heartbeats are accepted only from the configured phone IP.

The helper has only `run`, `status` and `stop` operations. APK startup uses a 90 second heartbeat lease (`--lease 90`) and sends a UDP heartbeat every 25 seconds; if the app/service or Wi-Fi disappears, the helper closes all three listeners within about 90 seconds. Use `--lease 0` (the manual default) for a persistent manually managed process. It has no network shell or arbitrary-command listener. Runtime files are `/data/local/tmp/garlic-bridge.pid`, `.ready`, and an optional log file. Stop sends SIGTERM and waits for listeners to close. It changes no kernel settings.

## Build and test

The static helper was built with Go 1.27.4 using `GOOS=linux GOARCH=arm GOARM=7 CGO_ENABLED=0`. The result is an ELF32 ARM EABI5 static binary and was executed on the Fire Stick (Fire OS/Android 12, API 29, `armeabi-v7a`). `GOOS=android` did not build: the installed Go toolchain requires external/CGO linking for Android, and no Android NDK is installed. The Linux ARM binary uses Linux kernel syscalls and was verified on the target device.

Run `go test ./...` here for TCP bidirectional payload and UDP client-isolation tests. The protocol-level DDP host-address and advertised command-port behavior is covered by `:core:test`.

## Manual installation and operation

The binary can be copied to the Termux home directory over the existing SSH alias and moved with the verified root account:

```sh
scp garlic-bridge-armv7 tomate:garlic-bridge-armv7
ssh tomate 'su -c "mv /data/data/com.termux/files/home/garlic-bridge-armv7 /data/local/tmp/garlic-bridge-armv7 && chmod 700 /data/local/tmp/garlic-bridge-armv7"'
ssh tomate 'su -c "/data/local/tmp/garlic-bridge-armv7 run --phone PHONE_LAN_IP"'
ssh tomate 'su -c "/data/local/tmp/garlic-bridge-armv7 status"'
ssh tomate 'su -c "/data/local/tmp/garlic-bridge-armv7 stop"'
```

The application starts the remote helper through Termux `RUN_COMMAND`, serves its packaged helper over a one-shot loopback HTTP endpoint, and retains the SSH private key only inside Termux. While an upload is selected it starts its upload server on 11004/11005/11006, sets `advertisedCommandPort=1004`, and sets `advertiseAddress` to the route-selected Fire Stick LAN address. It probes TCP through both forwarded ports and checks real SRCH/LAUNCH4 responses, including advertised address consistency. `host-address` and the binary `consoleInfo()` address are both sourced from this one explicit address.

## Termux RUN_COMMAND requirements

The installed Termux is 0.118.3 and supports Java `RUN_COMMAND` results (the API requires 0.109+). The app declares `com.termux.permission.RUN_COMMAND`; after installing a built APK, the user must grant it in Android App Info. Termux must also have `allow-external-apps=true` in `~/.termux/termux.properties` and reload settings. This setting gives the granted caller authority to execute commands in Termux context, so the app must keep its command paths and argument list fixed and must never accept shell fragments from a network peer. The app must use the documented `com.termux.app.RunCommandService` and `com.termux.RUN_COMMAND` intent, with background execution and a result `PendingIntent`. SSH must use the existing Termux OpenSSH config/host-key checking; never set `StrictHostKeyChecking=no` or put the private key into app files.

## Work completed and remaining Android wiring

This source revision adds Compose bridge controls, Termux `RUN_COMMAND` control, automatic helper deployment, foreground lifecycle management with a 90 second remote lease, high-port selection in `UploadService`, DDP address/port verification, and helper tests. The Android changes could not be compiled in this Termux environment because the Android SDK platform/build-tools are unavailable; live Termux RUN_COMMAND and PS5 transfer remain unverified. The installed Termux `termux.properties` did not contain `allow-external-apps`, so Termux currently retains its secure default. No app permission or Termux policy was changed.

For one-time Termux setup, open `~/.termux/termux.properties`, add exactly `allow-external-apps=true` once, save it, and run `termux-reload-settings`. Then open Android Settings → Apps → GarlicTransfer → Permissions → Additional permissions and grant **Run commands in Termux environment**. Grant this permission only to the GarlicTransfer APK you intend to use; this Android build has not yet been compiled in this environment. Current official API documentation: <https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent>.
