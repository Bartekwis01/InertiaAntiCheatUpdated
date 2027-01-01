# Inertia Anti-Cheat Updated

![Stop people from using unwanted mods on your server!](https://cdn.modrinth.com/data/cached_images/1028d552bad40c52fd94cd12eefbddc17cbe4826.png)

*Inertia Anti-Cheat Updated is an updated fork of [Inertia Anti Cheat](https://github.com/DiffuseHyperion/InertiaAntiCheat), which was heavily inspired and named after Kinetic Anti-Cheat. This is not an official release from the original author.*

Inertia Anti-Cheat Updated checks the Fabric client during Minecraft's configuration phase, before the player enters the world. The goal of this mod is to prevent the usage of unapproved mods on the server(eg. cheats). This is accomplished by checking the mods that the client has installed against a list of allowed/blocked ones, compiling hashes of them and requesting random snippets to verify.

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
config/inertia-anti-cheat-updated/required/mods/
config/inertia-anti-cheat-updated/quarantine/
```

Put approved Fabric mod `.jar` files in `allowlist/mods`. In the default `hash` mode, the server computes each file's SHA-256 on startup. A client mod must have the same complete file hash. The running Inertia Anti-Cheat Updated jar is approved automatically.

For blacklist policy, put blocked mod jars in `blocklist/mods` and blocked resource packs in `blocklist/resourcepacks`. In blacklist mode, other mods and selected packs are allowed. The same `allowlist.mode` setting chooses whether rule jars match by SHA-256 or Fabric mod ID.

`required/mods` is an independent rule that applies with either policy. Put each mandatory mod jar there. Every listed mod must be installed by the client, while the normal policy still decides which other mods are allowed. For example, with `policy=blacklist`, put A and B in `required/mods`, put D in `blocklist/mods`, and leave C out of both: A and B are required, C is allowed, and D is rejected. In hash mode, required files also receive the random byte-range possession check.

To approve a resource pack, put a copy of its file or folder in `allowlist/resourcepacks`. The client checks selected packs whose IDs start with `file/`. Vanilla, built-in, and server-provided packs are not counted as client-selected packs. Resource packs are hashed with the same SHA-256 file or directory algorithm as mods.

Restart the server after changing any allowlist, blocklist, or required folder. The server prints the number of loaded entries when it starts.

### Server settings

Edit `config/inertia-anti-cheat-updated/server.properties`:

```properties
policy=allowlist
allowlist.mode=hash
preferred-language=en_us
upload-rejected-mods=false
```

- `policy=allowlist` rejects every mod or selected local resource pack absent from the corresponding `allowlist` folder. `policy=blacklist` permits other files and rejects only files present in `blocklist/mods` or `blocklist/resourcepacks`.
- `required/mods` is always enforced in addition to the selected policy. Each mod jar in that folder must be present on the client.
- `allowlist.mode=hash` matches exact SHA-256 values and, in allowlist policy, performs random byte-range proof for approved file-backed mods. This is the recommended mode.
- `allowlist.mode=id` reads Fabric mod IDs from jars in the active rule folder and matches client-reported IDs. This is more convenient across jar versions, but does not enforce exact file hashes or run proof challenges.
- The player's vanilla Minecraft locale takes priority for rejection text. There is no separate client language override.
- `preferred-language=en_us` is used only when the client's locale is unavailable or has no matching translation file. It can name any locale file packaged in the mod.
- `upload-rejected-mods=false` keeps rejected client files on the client. Set it to `true` to request rejected file-backed mod artifacts for quarantine. Upload is limited to 64 MiB per file and 128 MiB per connection. Files are saved with a `.quarantined` suffix under `config/inertia-anti-cheat-updated/quarantine/` and are never loaded by the mod.

English and Polish translations are included. Add a future locale as `src/main/resources/assets/inertia-anti-cheat-updated/lang/<locale>.json`; keep the same keys and numbered placeholders such as `{0}`. `preferred-language` is used if the client's locale is unavailable.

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
| `IAC-006` | A mod in `required/mods` is missing. |
| `IAC-007` | The client did not finish the configuration check in time. |

## Is this foolproof?

Probably not. This mod was only designed to combat script kiddies. In short, it would take a bit of effort to bypass this, but it will stop most regular cheaters from joining. It detects ordinary unapproved Fabric mods and prevents a client from passing by sending only a copied list of allowed hashes.

## Build from source

Build with JDK 25:

```sh
./gradlew build
```

The distributable is `build/libs/inertia-anti-cheat-updated-1.3.0+26.4.1.jar`. `build/libs/*-sources.jar` contains source code for the same release.

## Installation

Download the mo from Modrinth (as soon as it gets verified)

## License

GPL-3.0. See [LICENSE](LICENSE).

You are free to use this in modpacks or wherever you like!

You are free to modify this code to suit your needs or make an updated version as long as you include LICENSE notice.

Please give a link back to this page as well as [the base of this version](https://github.com/DiffuseHyperion/InertiaAntiCheat).

## A note

This is an unofficial fork. I used AI extensively to modify the code of the original mod. I gave the AI a list of things to do including updating this mod for newest Minecraft and adding some features I needed, then read through its code and made some corrections. I also tested the mod by using it on my personal server. When I was satisfied with the performance of this, I decided to publish it on modrinth and github.
