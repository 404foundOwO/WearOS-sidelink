# Sidelink: BLE GATT transport design

Status: **draft, first decisions made** (see section 12). Each open decision has a recommendation (marked **Rec**).

**Decided by the user (2026-11-22):**
- **No scanning at first.** Connect directly to the bonded / saved watch only.
- **Simple things first:** the `hello` version check and the icon cache come before any BLE code, and are built over the existing RFCOMM link.

Written 2026-11-22 after the GATT probe (Galaxy Watch6 / Wear OS 6, Huawei nova 9 SE / Android 11).

---

## 1. Goals and non-goals

**Goals**
- Replace the always-on RFCOMM link with BLE GATT: lower power, no reflection hacks, no HFP workaround.
- Keep the existing JSON message protocol and delivery logic (acks, resend, `sync_all`, progress throttling) working unchanged.
- Keep RFCOMM selectable during the transition (fallback, and for comparing).
- Make notification icons cheap enough for BLE (about 30–40 KB/s, measured).

**Non-goals (for now)**
- Multiple phones per watch, or multiple watches per phone.
- iOS or non-Wear watches.
- Higher throughput tuning (2M PHY, pipelined writes). Not needed once icons are cached; revisit only if a real use case needs it.

---

## 2. What the probe proved (facts this design relies on)

| Fact | Consequence |
|---|---|
| Watch can advertise and host a GATT server (multi-advertiser, 2M PHY, extended adv supported). | Watch = peripheral/server, phone = central/client. |
| Phone found the watch at `XX:XX:XX:XX:XX:XX`, **the same address already saved for RFCOMM**. | The phone can connect directly to the saved device; scanning becomes a fallback, not the main path. |
| MTU 517 negotiates; **ATT caps attribute values at 512 bytes**. | Chunk size = `min(MTU-3, 512)` (`BleConstants.chunkSize`). 514 gets silently truncated and corrupts the stream. |
| Length-prefixed framing over 512-byte chunks, write-without-response, one write in flight: 235–330 kbit/s, all data verified. | A 20 KB message takes ~0.6 s; a 300 KB one ~7 s. Budget accordingly. |
| Huawei completes no-response writes normally. | The simple "next chunk on `onCharacteristicWrite`" flow control is fine. |
| **Wear OS freezes cached background apps**; GATT callbacks stop and the phone sees `status=133` after 30 s. | The watch GATT server must live in a **foreground service** that is not killed. |
| A background-started foreground service is **denied** on the watch (`uidState: RCVR`, `code: DENIED`). | The service must be started while the app is on screen, or via an exemption (section 8). |
| Galaxy Watch hides third-party logcat. | Keep a file-log fallback in debug builds. |

---

## 3. Architecture

```
 phone                                        watch
 ─────                                        ─────
 SidelinkService                              WearMirrorService (foreground)
   │                                            │
 BluetoothCommunicationManager                BluetoothCommunicationManager
   (protocol: acks, resend, sync, icons)        (protocol + notification UI)
   │                                            │
 Transport  ◄── RfcommClientTransport         Transport ◄── RfcommServerTransport
   (interface)  ◄── BleClientTransport  (new)   (interface) ◄── BleServerTransport (new)
                                                          ◄── CompositeServerTransport (new)
```

- `Transport` (already in `shared`) stays the only seam. Managers never touch sockets or GATT.
- **Phone** picks one transport from a setting.
- **Watch** listens on **both** (RFCOMM server and GATT server) during the transition, via `CompositeServerTransport`. Whichever one the phone connects on becomes active. That removes the need for a matching setting on the watch and makes the two APKs tolerant of version skew.

---

## 4. Discovery and connection (phone side)

**Decision: no scanning in the first version.** The phone connects directly to the watch it already knows. Scanning (and the location permission it needs on Android 11) is deferred; it stays documented below as a possible later fallback.

1. **Direct connect:** `getRemoteDevice(savedAddress).connectGatt(..., TRANSPORT_LE)`, where `savedAddress` is the address already stored today for RFCOMM. The watch must be bonded; the device picker already lists bonded devices only. (The probe confirmed that this address is what the watch advertises with.)
2. **Steady state:** after the first successful connect, use `autoConnect = true` for reconnects. Android then reconnects in the background when the watch advertises again, at no scan cost to us.
3. **User taps Connect:** cancel any pending autoConnect and do an immediate direct connect (`autoConnect = false`).
4. **Failure handling:** on any `status != 0` disconnect (including the infamous `133`), **close the `BluetoothGatt` object** before retrying, then recreate it. Reuse after `133` is a known source of stuck states. Retry with the same backoff as today (800 ms, 2 s, 4 s, ... max 30 s).
5. **Setup order on connect:** `requestConnectionPriority(HIGH)` -> `requestMtu(517)` -> `discoverServices()` -> enable notifications (CCCD) -> send `hello` (section 6).
6. **Idle power:** drop to `CONNECTION_PRIORITY_BALANCED` once the initial sync is done; raise to `HIGH` only around bursts, then lower again.

**Deferred, only if direct connect proves unreliable:** a scan with a `ScanFilter` on `SERVICE_UUID`, connecting only to the saved or bonded device. This would be the fallback if the watch ever switches to a private address.

**Known weakness of "no scan":** if the watch is not advertising (service dead, see section 8), a direct connect simply times out (~30 s, status 133). That is why the watch service lifecycle matters so much.

## 5. GATT layout and framing

Already defined in `shared/BleConstants.kt`:

| Item | UUID suffix | Properties |
|---|---|---|
| Service | `…ac130010` | primary |
| RX (phone → watch) | `…ac130011` | Write, Write Without Response; **encrypted** |
| TX (watch → phone) | `…ac130012` | Notify (CCCD write **encrypted**) |

- **Framing:** `[len: u32 BE][payload]`, chunked to `BleConstants.chunkSize(mtu)`. Reassembly via `FrameReassembler`. Already implemented and verified.
- **Flow control:** one write (or notify) in flight; the next goes out from `onCharacteristicWrite` / `onNotificationSent`. Same as the probe.
- **Ordering:** GATT preserves order within a connection. The watch should process incoming messages **serially** (one per connection, via a channel) instead of `scope.launch` per line, which can reorder today.
- **Head-of-line blocking:** one stream means a big message delays small ones (a reply or dismiss stuck behind 100 KB of artwork for ~3 s). Mitigation: a **priority queue between whole messages** (control and text first, assets last) plus hard size caps on assets (section 7). No interleaving inside a message.
- **Dropped from the protocol on BLE:** `ping`/`pong`, watchdog, handshake dance. The GATT supervision timeout detects dead links. (The RFCOMM transport keeps them internally; they never reach the manager.)

**Rec:** as above. No second characteristic pair unless head-of-line blocking is still a problem after the caps.

---

## 6. Protocol v2

Today's messages stay as they are. Additions, all JSON, all optional so old and new apps interoperate:

| Message | Direction | Purpose |
|---|---|---|
| `hello` `{proto: 2, features: ["asset_cache"]}` | both, first message after connect | Version and capability negotiation. A peer that never sends `hello` is treated as v1. |
| `asset_request` `{kind, hash}` | watch → phone | "I do not have this icon / artwork." |
| `asset_data` `{kind, hash, data}` | phone → watch | The small, compressed asset. |

Changes to existing messages **only when both sides advertised `asset_cache`**:
- `notification`: replace inline `icon` (base64) with `iconHash`.
- `media_status`: replace inline `artwork` with `artHash`.

If either side lacks `asset_cache` the phone keeps sending inline images exactly as today. This matters because the watch APK is installed by hand, so **version skew between phone and watch will happen**.

Unchanged and still required on every transport: `notif_ack` with the 5 s resend, `sync_all`, progress `seq` handling.

---

## 7. Icon and artwork cache

**Why not key by package:** `SidelinkService` uses `getLargeIcon() ?: smallIcon`. For chat apps the large icon is the sender's avatar, which differs per notification. A package-keyed cache would show the wrong picture. The key must be **content-based**.

**Phone**
1. Load the icon as today, then **downscale to ~96 px** (icons) or **~128 px** (artwork).
2. Hash the downscaled pixels (a few ms at most): `iconHash` = first 8 bytes of SHA-256, hex.
3. Compress (**lossy WebP**, quality ~70) **only on a cache miss**, i.e. when the watch asks for it.
4. Remember hashes the watch has confirmed this session, so repeats cost nothing.
5. Hard caps: icon ≤ ~6 KB, artwork ≤ ~16 KB. Lower quality until it fits.

**Watch**
1. Look up `iconHash` in `cacheDir/assets/v1/<hash>.webp` (the `v1` directory is the cache format version; bumping it wipes old entries).
2. Hit -> build the notification with the icon immediately, and "touch" the file (update its modified time) so it counts as recently used.
3. Miss -> **show the notification right away without the icon**, send `asset_request`, and update the notification when `asset_data` arrives.
4. Text is what matters; the icon can follow.

**Cache expiry (decided to include)**

The watch cache is bounded three ways. An entry is removed when **any** rule hits:

| Rule | Value (tunable) | Why |
|---|---|---|
| Age since last use | 30 days | Avatars of people who stopped messaging should not live forever. |
| Total size | 2 MB | Watch storage and memory are small. |
| Entry count | 200 files | Keeps the directory scan cheap. |

- **Eviction order:** oldest last-used first (least recently used), after the age rule has dropped anything expired.
- **When it runs:** on service start and after each new entry is stored. No background timer, so it costs no battery.
- **No pinning needed:** an icon already on screen is held by the posted notification itself, and the watch's Room table does not use icons for display, so evicting a cache file never changes what the user sees.
- **Corrupt entries:** if a cached file fails to decode, delete it and treat it as a miss.
- **Manual reset:** a "clear icon cache" action (and a `clear` on app data) for when something looks wrong.

**Phone side of expiry**
- The phone keeps a small in-memory LRU (about 50 entries) of `hash -> encoded bytes`, so it can answer `asset_request` after the original notification is gone.
- It does **not** try to track what the watch holds; the watch asks when it needs something, so a watch that evicted an entry just asks again.
- If the phone no longer has a hash (process restarted, LRU evicted it), it answers `asset_data` with `missing: true`. The watch then shows the notification without an icon and **remembers the miss for 10 minutes** so it does not ask in a loop.

**Implemented (Step B, 2026-11-22), icons only.** Media artwork still goes inline; it can move to the same cache later.
- Updating a notification when its icon arrives uses `setOnlyAlertOnce(true)`, so chat notifications do not buzz twice.
- If `hello` has not arrived yet when the first notification is sent, the phone falls back to the inline icon (safe, just heavier).
- Verified on the Watch6 + nova 9 SE: first sight of an icon = one `asset_request` and a ~1.1-1.3 KB WebP; the same picture again = no request; posted watch notification has a 96x96 bitmap large icon; age, size and count expiry all behave.
- Not verified: an old (v1) watch build talking to the new phone, i.e. the inline fallback with a real old APK.
- A `clear()` exists on the cache but is not wired to any UI yet.

**Cost:** a new sender pays one round trip (~0.2–0.3 s) plus ~0.1 s for ~4 KB; repeat senders and all app icons are free. Phone CPU is the same decode as today plus a hash; the PNG encode and base64 (the expensive parts) only run on a miss.

**Rec:** show-then-update (not wait), content hash, lossy WebP, the caps above. This can be built and tested over **RFCOMM first**, before BLE exists.

---

## 8. Watch service lifecycle (the risky part)

A frozen or dead watch service means no listening and no advertising, so a phone can only time out. The service must be a real foreground service (type `connectedDevice`) at all times.

**Implemented 2026-11-22**
- `ServiceStarter.start()` is the only way the service is started. It uses `startForegroundService` (the activity used a plain `startService` before).
- `BootReceiver` starts it on `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` (`RECEIVE_BOOT_COMPLETED` permission added). Both are exempt from the background foreground-service ban.
- If the service cannot promote itself to foreground it now **stops** instead of lingering as a background service that Wear OS freezes while looking alive.
- `START_STICKY` stays. The keep-alive notification stays (minimum importance).

**Verified on the Watch6 (Wear OS 6)**

| Scenario | Result |
|---|---|
| Activity opens | Service becomes foreground (`PROC_STATE_TOP`). |
| App reinstalled / updated, screen off, app never opened | Service starts by itself as foreground (`code: PACKAGE_REPLACED`), process not frozen. |
| One crash (`am crash`), screen off, app in background | Android restarts the service in the background, it promotes itself to foreground, process not frozen. |
| **Second crash a couple of minutes later** | **Android delayed the restart by ~30 minutes** (`crashCount=2`, `nextRestartTime=+29m`). Until then nothing listens. |
| `BOOT_COMPLETED` | Implemented but **not verified**: `adb` cannot send that protected broadcast. Needs a real reboot (then check without opening the app). |

**Open problem: crash backoff.** Repeated crashes (not ordinary low-memory kills) push the sticky restart out to about 30 minutes. A safety net would be a periodic check that restarts a dead service, but a start from a background job is denied on Wear OS 6 unless an exemption applies (exact alarm, or a Companion Device Manager association with `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND`). Not built; the cheapest defence is not to crash. Also worth surfacing on the phone: if a direct connect keeps timing out, tell the user to open the watch app.

**Still to do for BLE**
- `ADVERTISE_MODE_BALANCED` (not `LOW_LATENCY`) while no phone is connected; stop advertising while connected; restart advertising when the link drops.
- Host the GATT server inside this same service, not a second one.
- Companion Device Manager association: investigate only if the crash backoff proves to matter in practice.

## 9. Security

The notification stream is private content, and a GATT server advertising a known service UUID can be connected to by anyone nearby.

- **Require encryption** on RX, and on the TX CCCD (`PERMISSION_WRITE_ENCRYPTED`). The stack then enforces a bonded or encrypted link.
- **Watch accepts only the bonded phone.** In `onConnectionStateChange`, if the connecting device is not bonded (or is not the phone we paired with), call `cancelConnection`.
- The classic bond already exists (the Bluetooth log shows the phone as a `DUAL`, connected device). LE security should reuse those keys (cross-transport key derivation), but **I have not verified this**: it may show a one-time pairing prompt. Test it before relying on it.
- **Do not put the device name or any personal data in the advertisement.** It carries only the service UUID.

**Rec:** encrypted characteristics plus a bonded-device check from the first BLE version, not "later".

---

## 10. Settings and rollout

- **Phone setting** `transport`: `RFCOMM` (default for the first release), `BLE`. Exposed in the existing settings screen.
- **Watch** has no setting; it listens on both (section 3).
- Rollout steps:
  1. Commit the Transport refactor and the shared BLE files.
  2. **Step A: `hello` version check** over RFCOMM (small, and everything after depends on it).
  3. **Step B: icon cache** over RFCOMM, behind the `asset_cache` feature from `hello`.
  4. `BleServerTransport`, `BleClientTransport` (direct connect, no scan), `CompositeServerTransport`, the phone setting, the watch service changes.
  5. Hardening: reconnect soak, battery comparison, security, reboot and kill tests.
  6. Make BLE the default; keep RFCOMM for one release; then decide whether to delete it.

---

## 11. Risks and unknowns (all to be tested on the real devices)

| Risk | How we find out |
|---|---|
| Watch service gets frozen or killed and does not return | Soak test: screen off for hours, reboot, force-stop, sticky restart. |
| LE encryption triggers an unexpected pairing prompt | Enable encrypted characteristics and connect. |
| Huawei's background restrictions kill the phone's BLE client | Long idle test with the phone locked. |
| `autoConnect=true` is slow or unreliable on this phone | Measure reconnect time after turning the watch's Bluetooth off and on. |
| Real-world throughput is below the probe's 30–40 KB/s (RF noise, two radios) | Repeat the probe in a pocket and across a room. |
| CDM association is awkward on Wear OS | Prototype only if sticky restarts fail. |

---

## 12. Decisions

| # | Question | Status |
|---|---|---|
| D1 | Discovery | **Decided:** direct connect to the saved/bonded watch; **no scanning** at first. |
| D2 | Reconnect | Rec: `autoConnect=true` in steady state; immediate direct connect on user tap; close GATT on any error. |
| D3 | Watch listening | Rec: listen on RFCOMM **and** GATT (composite). Open. |
| D4 | Icons | **Decided to do first, with cache expiry** (30 days / 2 MB / 200 entries, least recently used first). Rec details: content-hash cache; show notification first, icon follows; 96 px lossy WebP, <= 6 KB. |
| D5 | Version skew | **Decided to do first:** `hello` version check; inline icons when the peer lacks `asset_cache`. |
| D6 | Security | Rec: encrypted characteristics + bonded-device check from day one. Open. |
| D7 | Service lifecycle | **Done:** `startForegroundService` + boot/update receiver + stop-if-not-foreground. Boot needs a real reboot to verify; crash backoff is a known gap; CDM only if needed. |
| D8 | Build order | **Decided:** `hello` and icon cache over RFCOMM first, then the BLE transports. |
