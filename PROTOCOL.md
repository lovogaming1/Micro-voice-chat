# PhoneVoice protocol and mod plan

## Flow

```
Phone browser --(WebSocket, Opus/PCM)--> Plugin --(plugin message)--> Mod (listener) --> speakers
```

- Speaker (phone user): needs NO mod. Runs `/phonevoice link` in game, opens the link on the phone.
- Listener: needs the mod (any launcher works, as long as Fabric is installed).

## Phone -> server (WebSocket binary frame)

| Bytes | Meaning |
|-------|---------|
| 0     | codec: `0` = Opus 48 kHz mono (20 ms frames), `1` = PCM16 little-endian 16 kHz mono (20 ms = 320 samples) |
| 1..n  | payload |

Max frame size: 1400 bytes.

## Server -> mod (plugin channel `phonevoice:audio`)

| Bytes   | Meaning |
|---------|---------|
| 0-15    | speaker UUID (msb, lsb, big endian) |
| 16-19   | sequence number (int, per speaker) |
| 20-31   | speaker eye position x, y, z (3 x float) |
| 32      | codec byte (as above) |
| 33..n   | payload |

## Mod -> server (plugin channel `phonevoice:hello`)

Sent once on join. Any payload (e.g. 1 byte protocol version = 1). Server then starts sending audio.

## Mod requirements (to build next)

- Fabric client mod, two builds:
  - 1.21.11 (Java 21)
  - 26.1 - 26.3 (Java 25, unobfuscated Minecraft)
- Register S2C payload `phonevoice:audio` and C2S payload `phonevoice:hello`; send hello on join.
- Per-speaker jitter buffer (about 60-100 ms), decode Opus (pure-Java Concentus) or upsample PCM 16k -> 48k.
- Play through OpenAL with 3D position (AL_POSITION) updated from the packet.
- Key `V` opens a settings screen: master volume, mute-all, per-player volume, "Get phone link" button (runs `/phonevoice link`).
- No manual setup: hello handshake and defaults are automatic.

## Known limits of this first version

- Phone page needs HTTPS (browser rule for microphone access).
- Phone is send-only; listening happens in the game through the mod.
- Audio goes through the normal Minecraft connection (TCP), not UDP like Simple Voice Chat, so it is simpler but can lag on bad networks.
- No groups, whisper, or per-world radius yet.
