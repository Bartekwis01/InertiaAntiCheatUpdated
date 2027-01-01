# Inertia Anti-Cheat Updated

![Stop people from using unwanted mods on your server!](https://cdn.modrinth.com/data/cached_images/1028d552bad40c52fd94cd12eefbddc17cbe4826.png)

![Require players to use your modpack on your server!](https://cdn.modrinth.com/data/cached_images/0487061e47d8ba4f102d479f853a0242315a86fe.png)

*The original Inertia Anti Cheat was heavily inspired and named after [Kinetic Anti-Cheat](https://www.curseforge.com/minecraft/mc-mods/kinetic-anti-cheat).*

Inertia Anti-Cheat Updated is an independent updated fork of [Inertia Anti Cheat](https://github.com/DiffuseHyperion/InertiaAntiCheat), which was heavily inspired by Kinetic Anti-Cheat. This is not an official release from the original author.

Inertia Anti-Cheat Updated checks the Fabric client during Minecraft's configuration phase, before the player enters the world. The server can require an exact set of mod files, check selected local resource packs, and record rejection details.

## Compatibility and installation

- Minecraft Java **26.4.1**
- Fabric Loader **0.20.1** or newer
- Fabric API **0.170.1+26.4.1** or newer
- Install the same Inertia Anti-Cheat Updated jar on the server and on each client.

The check runs before world entry. A client without a compatible Inertia Anti-Cheat Updated installation is rejected with code `IAC-001`.

## Allowlist setup

Start the server once. It creates these folders and `config/inertia-anti-cheat-updated/server.properties`:

```text
config/inertia-anti-cheat-updated/allowlist/mods/
config/inertia-anti-cheat-updated/allowlist/resourcepacks/
config/inertia-anti-cheat-updated/blocklist/mods/
config/inertia-anti-cheat-updated/blocklist/resourcepacks/
config/inertia-anti-cheat-updated/quarantine/
```

Put approved Fabric mod `.jar` files in `allowlist/mods`. In the default `hash` mode, the server computes each file's SHA-256 on startup. A client mod must have the same complete file hash. The running Inertia Anti-Cheat Updated jar is approved automatically.

For blacklist policy, put blocked mod jars in `blocklist/mods` and blocked resource packs in `blocklist/resourcepacks`. In blacklist mode, other mods and selected packs are allowed. The same `allowlist.mode` setting chooses whether rule jars match by SHA-256 or Fabric mod ID.

To approve an active local resource pack, put a copy of its file or folder in `allowlist/resourcepacks`. The client checks selected packs whose IDs start with `file/`; vanilla, built-in, and server-provided packs are not counted as client-selected packs. Resource packs are hashed with the same SHA-256 file or directory algorithm as mods.

Restart the server after changing either allowlist folder. The server prints the number of loaded entries when it starts.

This is an independent community fork and is not an official release from the original author. Existing settings are not automatically migrated; copy approved or blocked files into the new rules folders.

### Server settings

Edit `config/inertia-anti-cheat-updated/server.properties`:

```properties
policy=allowlist
allowlist.mode=hash
preferred-language=en_us
upload-rejected-mods=false
```

- `policy=allowlist` rejects every mod or selected local resource pack absent from the corresponding `allowlist` folder. `policy=blacklist` permits other files and rejects only files present in `blocklist/mods` or `blocklist/resourcepacks`.
- `allowlist.mode=hash` matches exact SHA-256 values and, in allowlist policy, performs random byte-range proof for approved file-backed mods. This is the recommended mode.
- `allowlist.mode=id` reads Fabric mod IDs from jars in the active rule folder and matches client-reported IDs. This is more convenient across jar versions, but does not enforce exact file hashes or run proof challenges.
- The client's configured override or vanilla Minecraft locale takes priority for rejection text.
- `preferred-language=en_us` is used only when the client's locale is unavailable or has no matching translation file. It can name any locale file packaged in the mod.
- `upload-rejected-mods=false` keeps rejected client files on the client. Set it to `true` to request rejected file-backed mod artifacts for quarantine. Upload is limited to 64 MiB per file and 128 MiB per connection. Files are saved with a `.quarantined` suffix under `config/inertia-anti-cheat-updated/quarantine/` and are never loaded by the mod.

The client language override is in `config/inertia-anti-cheat-updated/client.properties`:

```properties
language=auto
```

`auto`, `en_us`, and `pl_pl` are included. `auto` follows any Minecraft locale for which a matching translation file exists. Add a future locale as `src/main/resources/assets/inertia-anti-cheat-updated/lang/<locale>.json`; keep the same keys and numbered placeholders such as `{0}`. The server and client load locale files by name, so translations do not need code changes. A client without the mod is still localized: vanilla sends its language during configuration, and the server waits briefly for that information before rejecting the connection. `preferred-language` is used if it is unavailable or unsupported.

## Checks and rejection codes

In hash mode, the client reports every Fabric-loaded mod artifact with its SHA-256. For each approved file-backed mod, the server requests two randomly selected 32-byte ranges and compares the returned bytes against the approved server copy. Resource pack hashes are checked against the resource pack allowlist.

Each rejection screen shows its error code and all detected reasons. Inventories are limited to 512 mod artifacts and 128 selected file resource packs per connection. The client shows a progress toast while it hashes the inventory and logs total hashing time. The server logs allowlist hashing time at startup and prints mod verification progress and elapsed time per connection. Server warnings also go to `logs/inertia-anti-cheat-updated/violations-YYYY-MM-DD.jsonl` as one JSON record per rejected player.

| Code | Meaning |
| --- | --- |
| `IAC-001` | Inertia Anti-Cheat Updated client payload is missing or incompatible. |
| `IAC-002` | A mod was not allowlisted or matched the mod blacklist. |
| `IAC-003` | A selected local resource pack was not allowlisted or matched the pack blacklist. |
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

The distributable is `build/libs/inertia-anti-cheat-updated-1.3.0+26.4.1.jar`. `build/libs/*-sources.jar` contains source code for the same release.

## License

GPL-3.0. See [LICENSE](LICENSE).

You are free to use this in modpacks or wherever you like!

Please give a link back to this page or the project's GitHub when you can.
