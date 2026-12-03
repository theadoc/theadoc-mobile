# Connect theadoc-mobile to Olymp

The Olymp origin is fixed when the APK is built. Users never enter it. `scripts/build-apk.sh` reads `OLYMP_ORIGIN` and defaults to `https://olymp.theadoc.de`. It accepts only an HTTPS origin without a path, or HTTP on loopback or the emulator host `10.0.2.2` (for example `OLYMP_ORIGIN=http://10.0.2.2:8787 mise run dev` against a local Olymp).

Run `mise run apk` to build the signed, versioned APK under `build/`. With an Android device connected and USB debugging authorized, `mise run dev` builds, installs, and opens the app.

In the Android app, open **Account** and enter your Olymp login name and password. Choose **Sign in**, or **Create account** if you are new to Olymp. Use **Include notes from this local workspace** to move guest notes into that account.

Olymp is a relay ([protocol 2.0](../../vendor/olymp-2.0.0.md)): it stores no notes. The phone keeps the complete base and syncs with the account's other devices while they are online at the same time. While the app is in the foreground it holds a WebSocket to `/v1/relay` (`core/RelaySocket.java`); in the background the connection closes after 20 seconds. The periodic job and network changes reconnect briefly in the background and leave once the phone matches the devices that are online. **Account** lists the signed-in devices with which are online, signs out another device, and deletes the account.

While the session is valid, **Account** never asks for the password again, because each sign-in creates another 30-day Olymp session. When Olymp rejects the session (relay close code 4001, e.g. after 30 days, a revocation from another device or a deleted account), sync pauses, notes stay on the device, and **Account** asks for the password to **Sign in again** to the same account.

When the Olymp domain changes, build and install an APK with the new `OLYMP_ORIGIN`, then **Sign out** (Account notes that the stored session belongs to another origin) and sign in with the same credentials after the service has moved. Disable guest-note inclusion if you only want to reopen the existing account. Android uses a separate local replica for each Olymp origin, which fills from another of your devices once both are online. When moving the service to a new VPS, preserve `/var/lib/olymp` (accounts, sessions and the matching `opaque-setup-v1`).
