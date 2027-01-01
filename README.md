# InertiaAntiCheat

InertiaAntiCheat checks the Fabric client during Minecraft's configuration phase, before the player enters the world. The server can require an exact set of mod files, check selected local resource packs, and record rejection details.

## Compatibility and installation

- Minecraft Java **26.4.1**
- Fabric Loader **0.20.1** or newer
- Fabric API **0.170.1+26.4.1** or newer
- Install the same InertiaAntiCheat jar on the server and on each client.

The check runs before world entry. A client without a compatible InertiaAntiCheat installation is rejected with code `IAC-001`.

## Allowlist setup

Start the server once. It creates these folders and `config/InertiaAntiCheat/server.properties`:

```text
config/InertiaAntiCheat/allowlist/mods/
config/InertiaAntiCheat/allowlist/resourcepacks/
config/InertiaAntiCheat/quarantine/
```

Put approved Fabric mod `.jar` files in `allowlist/mods`. In the default `hash` mode, the server computes each file's SHA-256 on startup. A client mod must have the same complete file hash. The running InertiaAntiCheat jar is approved automatically.

To approve an active local resource pack, put a copy of its file or folder in `allowlist/resourcepacks`. The client checks selected packs whose IDs start with `file/`; vanilla, built-in, and server-provided packs are not counted as client-selected packs. Resource packs are hashed with the same SHA-256 file or directory algorithm as mods.

Restart the server after changing either allowlist folder. The server prints the number of loaded entries when it starts.

When upgrading from 1.1, the old `config/server/InertiaAntiCheat.toml` is not read or modified. Copy the approved mod jars into the new allowlist folder; hash entries cannot be converted back into files. The old blacklist/group validation and server-list status icon are not part of this 26.4.1 port.

### Server settings

Edit `config/InertiaAntiCheat/server.properties`:

```properties
allowlist.mode=hash
language=client
upload-rejected-mods=false
```

- `allowlist.mode=hash` requires exact SHA-256 matches and random byte-range proof for approved file-backed mods. This is the recommended mode.
- `allowlist.mode=id` reads Fabric mod IDs from the approved jars and matches client-reported IDs. This is more convenient across jar versions, but does not check exact file hashes or run proof challenges.
- `language=client` uses the client's Minecraft language. Set `en_us` or `pl_pl` to force a language for every rejection screen.
- `upload-rejected-mods=false` keeps rejected client files on the client. Set it to `true` to request rejected file-backed mod artifacts for quarantine. Upload is limited to 64 MiB per file and 128 MiB per connection. Files are saved with a `.quarantined` suffix under `config/InertiaAntiCheat/quarantine/` and are never loaded by the mod.

The client language override is in `config/InertiaAntiCheat/client.properties`:

```properties
language=auto
```

`auto`, `en_us`, and `pl_pl` are supported. Add future rejection translations to `src/main/resources/assets/inertiaanticheat/lang/<locale>.json`; keep the same keys and `{0}` placeholder where present in both locale files.

## Checks and rejection codes

In hash mode, the client reports every Fabric-loaded mod artifact with its SHA-256. For each approved file-backed mod, the server requests two randomly selected 32-byte ranges and compares the returned bytes against the approved server copy. Resource pack hashes are checked against the resource pack allowlist.

Each rejection screen shows its error code and all detected reasons. Inventories are limited to 512 mod artifacts and 128 selected file resource packs per connection. Server warnings also go to `logs/inertiaanticheat/violations-YYYY-MM-DD.jsonl` as one JSON record per rejected player.

| Code | Meaning |
| --- | --- |
| `IAC-001` | InertiaAntiCheat client payload is missing or incompatible. |
| `IAC-002` | One or more mod files or IDs are not allowlisted. |
| `IAC-003` | One or more selected local resource packs are not allowlisted. |
| `IAC-004` | A mod file could not pass proof of possession. |
| `IAC-005` | Client inventory or protocol data is invalid. |
| `IAC-007` | The client did not finish the configuration check in time. |

## Security limits

This is a Fabric client report checked by a server mod, not an operating-system attestation. It detects ordinary unapproved Fabric mods and prevents a client from passing by sending only a copied list of allowed hashes. A modified client can still falsify reports or bypass Fabric's mod discovery; a mod injected after this configuration check is not detected. Use server-side gameplay protections for cheats that do not appear as Fabric mods.

Hash mode compares bytes and verifies possession of the approved file. It does not prove that the loaded code behaves honestly. The check runs once during connection configuration; changing installed files or resource packs after that check is outside its scope.

## Build from source

Build with JDK 25:

```sh
./gradlew build
```

The distributable is `build/libs/InertiaAntiCheat-1.2.0+26.4.1.jar`. `build/libs/*-sources.jar` contains source code for the same release.

## License

GPL-3.0. See [LICENSE](LICENSE).
