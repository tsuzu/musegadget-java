# musegadget-java

An unofficial Java reimplementation of the Muse Gadgets client protocol,
protocol-compatible with the Linux Device SDK in
[facebookincubator/muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk).

Written in **pure Java on the JDK only** — no external dependencies, no
JUnit. It is a port of the verified Go implementation
([musegadget-go](https://github.com/tsuzu/musegadget-go)), which itself
matches the wire formats of the upstream Python reference implementation.

The code deliberately depends only on standard APIs (`java.*`,
`javax.crypto`, …) and not on Android APIs, so it can be embedded in an
Android project as plain Java source. BLE and WebSocket transports sit
behind interfaces; the core of the implementation is the cryptography,
framing, and protocol state machines.

## Status

- Pairing v5 test vectors from the upstream SDK **pass** (see
  *Verification* below).
- Noise handshake / transport ciphertext / envelope bytes match the
  Go / Python reference byte for byte.
- Self-consistency end-to-end tests pass against a fake VM: register,
  chat, invoke, subscribe, and unpaired handling.
- **No real Muse account connection has been attempted.** Verification
  stops at test vectors, golden bytes, and fake-VM tests.
- **The BLE GATT server transport is a stub** (see *Limitations*).

## Requirements

- JDK 21

## Build

```sh
./build.sh        # compile src/ into out/
```

## Test

```sh
./build.sh test   # compile main + test sources and run all suites
```

Tests do not use JUnit: `tests/musegadget/tests/TestRunner.java` (a plain
`main`-method runner) executes each test class in turn. Run it from the
project root, because the pairing tests read the vectors from
`testdata/link_pairing_v5.json`.

All 11 suites pass: WireJson, Config, Identity, Pairing, Noise, Ble,
MuseApi, Streaming, LinkClient, Executor, Service.

## CLI usage

The entry point is `musegadget.cli.Main`:

```sh
java -cp out musegadget.cli.Main info
java -cp out musegadget.cli.Main pair [--timeout <seconds>] [--force]
java -cp out musegadget.cli.Main run [--run-as ACCOUNT]
java -cp out musegadget.cli.Main send-user-msg [--session-id ID] [--image FILE] <message...>
java -cp out musegadget.cli.Main unpair
```

Exit codes and messages match the Go version. Note that `pair` currently
ends with the stub factory's honest `ERR_UNAVAILABLE` error until a real
BLE `ServerFactory` implementation is injected (see *Limitations*).

You need an SDK token (`mgst_…`) from
[gadgets.muse.ai/settings/sdk-tokens](https://gadgets.muse.ai/settings/sdk-tokens)
and Developer Mode enabled in the Muse app (Settings > Devices) to pair
a real device. State (identity, pairing material) is stored as JSON files
with 0600 permissions in the state directory; never commit that directory.

## Layout

| Java package | Go equivalent | Contents |
| --- | --- | --- |
| `musegadget.wirejson` | `wirejson` | JSON reproducing Python `json.dumps` byte semantics (key order preserved, `ensure_ascii`, float formatting); the wire formats depend on this |
| `musegadget.util` | — | Hex / base64url codecs |
| `musegadget.config` | `config` | State directory, atomic 0600 JSON state files, SDK token (`mgst_…`) validation |
| `musegadget.identity` | `identity` | Node id `homelink-xxxxxx`, BLE name, MAC generation (locally administered, unicast) |
| `musegadget.pairing` | `pairing` | Pairing v5: P-256 ECDH + HKDF-SHA256 + AES-256-GCM (JCE only), `confirm_app` policy, replay rejection, 60-second expiry |
| `musegadget.ble` | `ble` | `0xFE` chunk framing, pairing setup controller (including `get_device_info` responses and provision generation handling). Real transport sits behind the `Server` / `ServerFactory` interfaces |
| `musegadget.museapi` | `museapi` | `fetch_vms`, device token refresh (`hatch_refresh:` prefix handling included). `HttpClient` is replaceable for testing |
| `musegadget.noise` | `noise` | `Noise_XX_25519_AESGCM_SHA256`, hand-implemented (AES-GCM nonce is **big-endian**, matching the reference), protobuf-style envelope / framing. X25519 comes from the JDK |
| `musegadget.streaming` | `streaming` | HTTP stream multiplexing over a Noise session, NDJSON reader |
| `musegadget.linkclient` | `linkclient` | `/link-control` (little-endian u32 length prefix + JSON; registration uses `platform: "linux"` / `device_family: "homehub"`), `send_chat` / `send_voice` / `send_image`, `subscribe_chat`, TTS (with legacy fallback on 404). WebSocket sits behind `WsTransport`; the production implementation uses `java.net.http.WebSocket` |
| `musegadget.executor` | `executor` | `device.health`, `system.run`, drop-in commands, `file.read` / `file.write` (96 KiB cap, atomic writes via a `.musegadget-partial` file) |
| `musegadget.service` | `service` | Reconnect supervisor (backoff, gated token refresh), local API over a Unix domain socket, pair orchestration, `openVoiceSession()` for realtime calls |
| `musegadget.voicecall` | — | Realtime voice call client: NDJSON over a duplex Noise HTTP stream (`POST /voice/realtime?call_id=…`, `hatch.voice.call.start` + capability offer), PCM16LE mono 24 kHz mic frames (40 ms), reply-audio gating/interruption (`ReplyGate`), half-duplex mic gating, `/voice/end-call` cleanup. Blocking-thread API: supply an `AudioSource`/`AudioSink`, call `run()`, hang up with `stop()` |
| `musegadget.cli` | `cmd/musegadget` | Entry point: `pair` / `run` / `send-user-msg` / `info` / `unpair` |

### Link registration notes

Registration always uses `platform: "linux"` and
`device_family: "homehub"`. It intentionally never uses family `link`
and never advertises `device.ota`: the server pushes ESP32 firmware
updates to `link` devices.

## Limitations

Honest list of what is stubbed, unverified, or different:

- **BLE transport is a stub:** `ble.StubFactory` always throws
  `ERR_UNAVAILABLE`, and `pair` exits with that error. All protocol
  logic above the transport is implemented and tested; on a real device,
  inject a `ServerFactory` implementation (on Android, a bridge backed
  by `BluetoothGattServer`).
- **No Android archive:** There is no `.aar` (or gomobile equivalent) in
  this repository. The sources are plain Java and are shaped to drop
  into an Android project as-is, but building and running on Android is
  **unverified**.
- **VIDEO protocol is out of scope:** The upstream repository's
  `android/` directory is "Muse Gadgets Test", a sample app that streams
  phone camera video to a gadget display over Wi-Fi. It is not a gadget
  client SDK and is not implemented here.
- **No real account connection has been attempted.**

### Differences from the Go version

- **No privilege switching in the executor:** Pure Java cannot
  `setuid` / `setgid` a child process, so `system.run` and drop-in
  commands run with the JVM's credentials (only `HOME` / `USER` /
  `LOGNAME` / `PATH` are adjusted to the target account). The Go version
  switches credentials when run as root.
- **Account resolution:** There is no `os/user` equivalent, so accounts
  are resolved by parsing `/etc/passwd` and `/etc/group`, with
  `user.name` / `user.home` fallbacks. "Is root" is approximated as
  `user.name == "root"`.
- **Exit codes for signal-killed children** come from the JVM's
  `exitValue()` (128 + signal), unlike Go's negative signal numbers.
- **Local socket deadlines:** Per-connection deadlines have no direct
  equivalent on Unix `SocketChannel` and are not implemented; the 0660
  socket mode is applied, but the root:gid `chown` is not. `file.write`
  creates new files with mode 0644 because the process umask cannot be
  read from pure Java.
- **WebSocket text frames** in the JDK transport are delivered as UTF-8
  bytes (the Go version ignores / rejects them; the VM is not expected
  to send them). The 20-second handshake read deadline of the Go version
  is not reproduced (the JDK's own connect timeout still applies).
- Errors are unified as the unchecked `MuseGadgetException`; only
  `Session.run()` returns a result via the `Outcome` enum. The version
  string lives in `MuseApi.VERSION` (`"0.1.0"`).

## Verification

No real Muse account was contacted during development. Verification
consists of:

- The upstream pairing test vectors (`testdata/link_pairing_v5.json` —
  factual test data from the upstream SDK): `community_v5`,
  `official_v5`, and `community_app_v5`, including transcript, ECDH
  secret, session keys, `session_id`, and `client_finished` decryption.
- Noise golden bytes: handshake with fixed keys, transport ciphertext,
  and envelope bytes identical to the Go / Python reference.
- A self-consistency end-to-end test against a fake VM (in-memory
  WebSocket pair + a real Noise responder): register → sendChat →
  link.invoke → subscribeChat → link.unpaired shutdown.
- All 11 test suites pass from a clean build via `./build.sh test`.

## Important notices

- This is an **unofficial** reimplementation. It is not affiliated with
  or endorsed by Meta.
- Per the upstream SDK's own terms, Muse Gadgets is **not a supported
  developer platform**: the SDK, tokens, and protocol can change or stop
  working without notice. Do not rely on this code for anything you
  cannot afford to lose when that happens.
- Pairing requires an SDK token issued for your own account. Keep
  tokens and pairing state files private; they are credentials.

## Related projects

- [musegadget-go](https://github.com/tsuzu/musegadget-go) — the same
  client implemented in Go, including a gomobile-oriented Android
  facade.

## License

Licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE).

This project is a clean reimplementation informed by the upstream
Apache-2.0-licensed SDK; the pairing test vector JSON is factual test
data reproduced from that SDK.
