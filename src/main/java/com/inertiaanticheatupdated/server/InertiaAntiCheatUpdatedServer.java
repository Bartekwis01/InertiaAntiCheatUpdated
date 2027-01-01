package com.inertiaanticheatupdated.server;

import com.inertiaanticheatupdated.common.InertiaAntiCheatUpdated;
import com.inertiaanticheatupdated.protocol.IacPayload;
import com.inertiaanticheatupdated.mixin.ServerConfigurationListenerAccessor;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.networking.v1.FabricServerConfigurationPacketListenerImpl;
import net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerConfigurationNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ConfigurationTask;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.zip.ZipFile;

public final class InertiaAntiCheatUpdatedServer implements DedicatedServerModInitializer {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int CHALLENGE_BYTES = 32;
    private static final int CHALLENGES_PER_MOD = 2;
    private static final int UPLOAD_CHUNK_BYTES = 192 * 1024;
    private static final long MAX_UPLOAD_FILE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_UPLOAD_SESSION_BYTES = 128L * 1024 * 1024;
    private static final long CHECK_TIMEOUT_NANOS = 180_000_000_000L;
    private static final ConfigurationTask.Type TASK_TYPE = new ConfigurationTask.Type("inertia-anti-cheat-updated:mod_check");
    private static final Map<ServerConfigurationPacketListenerImpl, Session> SESSIONS = new ConcurrentHashMap<>();

    private static Path configDir;
    private static Path modAllowlistDir;
    private static Path modBlocklistDir;
    private static Path modRequiredDir;
    private static Path packAllowlistDir;
    private static Path packBlocklistDir;
    private static Path quarantineDir;
    private static String policy;
    private static String allowlistMode;
    private static String fallbackLanguage;
    private static boolean uploadsEnabled;
    private static Map<String, AllowedMod> allowedMods;
    private static Map<String, AllowedMod> blockedMods;
    private static Map<String, AllowedMod> requiredMods;
    private static Set<String> allowedPackHashes;
    private static Set<String> blockedPackHashes;
    private static ConcurrentMap<String, Map<String, String>> translations;

    @Override
    public void onInitializeServer() {
        configDir = FabricLoader.getInstance().getConfigDir().resolve("inertia-anti-cheat-updated");
        modAllowlistDir = configDir.resolve("allowlist/mods");
        modBlocklistDir = configDir.resolve("blocklist/mods");
        modRequiredDir = configDir.resolve("required/mods");
        packAllowlistDir = configDir.resolve("allowlist/resourcepacks");
        packBlocklistDir = configDir.resolve("blocklist/resourcepacks");
        quarantineDir = configDir.resolve("quarantine");
        try {
            Files.createDirectories(modAllowlistDir);
            Files.createDirectories(modBlocklistDir);
            Files.createDirectories(modRequiredDir);
            Files.createDirectories(packAllowlistDir);
            Files.createDirectories(packBlocklistDir);
            Files.createDirectories(quarantineDir);
            loadSettings();
            translations = loadTranslations();
            long hashingStart = System.nanoTime();
            reloadAllowlist();
            InertiaAntiCheatUpdated.LOGGER.info("Hashed server rules: {} approved, {} blocked, and {} required mod files; {} approved and {} blocked resource packs in {} seconds.",
                    allowedMods.size(), blockedMods.size(), requiredMods.size(), allowedPackHashes.size(), blockedPackHashes.size(), elapsedSeconds(hashingStart));
        } catch (IOException e) {
            throw new IllegalStateException("Could not initialize InertiaAntiCheatUpdated server files", e);
        }

        ServerConfigurationNetworking.registerGlobalReceiver(IacPayload.TYPE, (payload, context) ->
                context.server().execute(() -> handlePayload(context.packetListener(), payload)));
        ServerConfigurationConnectionEvents.CONFIGURE.register((listener, server) -> beginCheck(listener));
        ServerConfigurationConnectionEvents.DISCONNECT.register((listener, server) -> SESSIONS.remove(listener));
        InertiaAntiCheatUpdated.LOGGER.info("Inertia Anti-Cheat Updated enabled with {} policy and {} matching mode.", policy, allowlistMode);
    }

    private static void loadSettings() throws IOException {
        Path settingsFile = configDir.resolve("server.properties");
        if (Files.notExists(settingsFile)) {
            String template = "# Inertia Anti-Cheat Updated server settings\n"
                    + "# allowlist rejects files absent from allowlist folders; blacklist rejects files present in blocklist folders.\n"
                    + "# required/mods applies in either policy and requires each listed mod to be installed.\n"
                    + "policy=allowlist\n"
                    + "# hash matches full file SHA-256 values; id matches Fabric IDs from jars in the active rule folder.\n"
                    + "allowlist.mode=hash\n"
                    + "# used only if neither the mod nor vanilla Minecraft provides a locale with translations.\n"
                    + "preferred-language=en_us\n"
                    + "# If enabled, rejected mod files are uploaded to the quarantine folder before rejection.\n"
                    + "upload-rejected-mods=false\n";
            Files.writeString(settingsFile, template, StandardCharsets.UTF_8);
        }
        Properties settings = new Properties();
        try (var reader = Files.newBufferedReader(settingsFile, StandardCharsets.UTF_8)) {
            settings.load(reader);
        }
        policy = settings.getProperty("policy", "allowlist").trim().toLowerCase(Locale.ROOT);
        if (!policy.equals("allowlist") && !policy.equals("blacklist")) {
            InertiaAntiCheatUpdated.LOGGER.warn("Invalid policy '{}'; using allowlist.", policy);
            policy = "allowlist";
        }
        allowlistMode = settings.getProperty("allowlist.mode", "hash").trim().toLowerCase(Locale.ROOT);
        if (!allowlistMode.equals("hash") && !allowlistMode.equals("id")) {
            InertiaAntiCheatUpdated.LOGGER.warn("Invalid allowlist.mode '{}'; using hash mode.", allowlistMode);
            allowlistMode = "hash";
        }
        fallbackLanguage = settings.getProperty("preferred-language", settings.getProperty("fallback-language", "en_us"))
                .trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (!fallbackLanguage.matches("[a-z]{2,3}_[a-z]{2}")) fallbackLanguage = "en_us";
        uploadsEnabled = Boolean.parseBoolean(settings.getProperty("upload-rejected-mods", "false").trim());
    }

    private static void reloadAllowlist() throws IOException {
        Map<String, AllowedMod> mods = scanModDirectory(modAllowlistDir);
        Map<String, AllowedMod> blocked = scanModDirectory(modBlocklistDir);
        Map<String, AllowedMod> required = scanModDirectory(modRequiredDir);
        // The anti-cheat has to be present on clients; approving the server's own artifact avoids a duplicate copy.
        FabricLoader.getInstance().getModContainer("inertia-anti-cheat-updated").ifPresent(container -> {
            for (Path path : container.getOrigin().getPaths()) {
                if (!Files.isRegularFile(path)) continue;
                try {
                    mods.put(InertiaAntiCheatUpdated.sha256(path), new AllowedMod(path, path.getFileName().toString(), Set.of("inertia-anti-cheat-updated")));
                } catch (IOException e) {
                    InertiaAntiCheatUpdated.LOGGER.warn("Could not hash the server's InertiaAntiCheatUpdated artifact at {}", path, e);
                }
            }
        });
        Set<String> packs = scanPackDirectory(packAllowlistDir);
        Set<String> blockedPacks = scanPackDirectory(packBlocklistDir);
        allowedMods = Map.copyOf(mods);
        blockedMods = Map.copyOf(blocked);
        requiredMods = Map.copyOf(required);
        allowedPackHashes = Set.copyOf(packs);
        blockedPackHashes = Set.copyOf(blockedPacks);
    }

    private static Map<String, AllowedMod> scanModDirectory(Path directory) throws IOException {
        Map<String, AllowedMod> mods = new HashMap<>();
        try (var files = Files.list(directory)) {
            for (Path path : files.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")).toList()) {
                mods.put(InertiaAntiCheatUpdated.sha256(path), new AllowedMod(path, path.getFileName().toString(), readModIds(path)));
            }
        }
        return mods;
    }

    private static Set<String> scanPackDirectory(Path directory) throws IOException {
        Set<String> hashes = new HashSet<>();
        try (var files = Files.list(directory)) {
            for (Path path : files.filter(path -> Files.isRegularFile(path) || Files.isDirectory(path)).toList()) {
                hashes.add(InertiaAntiCheatUpdated.sha256(path));
            }
        }
        return hashes;
    }

    private static Set<String> readModIds(Path jar) {
        Set<String> ids = new HashSet<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entry = zip.getEntry("fabric.mod.json");
            if (entry == null) return ids;
            try (var reader = new java.io.InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8)) {
                JsonObject metadata = JsonParser.parseReader(reader).getAsJsonObject();
                if (metadata.has("id")) ids.add(metadata.get("id").getAsString());
                if (metadata.has("provides") && metadata.get("provides").isJsonArray()) {
                    for (JsonElement id : metadata.getAsJsonArray("provides")) ids.add(id.getAsString());
                }
            }
        } catch (Exception e) {
            InertiaAntiCheatUpdated.LOGGER.warn("Could not read Fabric mod metadata from {}", jar.getFileName(), e);
        }
        return ids;
    }

    private static ConcurrentMap<String, Map<String, String>> loadTranslations() {
        ConcurrentMap<String, Map<String, String>> result = new ConcurrentHashMap<>();
        for (String language : List.of("en_us", "pl_pl")) result.put(language, loadTranslation(language));
        return result;
    }

    private static Map<String, String> loadTranslation(String language) {
        String resource = "/assets/inertia-anti-cheat-updated/lang/" + language + ".json";
        try (var stream = InertiaAntiCheatUpdatedServer.class.getResourceAsStream(resource)) {
            if (stream == null) return Map.of();
            try (var reader = new java.io.InputStreamReader(stream, StandardCharsets.UTF_8)) {
                JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
                Map<String, String> strings = new HashMap<>();
                for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
                    if (entry.getValue().isJsonPrimitive()) strings.put(entry.getKey(), entry.getValue().getAsString());
                }
                return Map.copyOf(strings);
            }
        } catch (Exception e) {
            InertiaAntiCheatUpdated.LOGGER.error("Could not load translation file {}", resource, e);
            return Map.of();
        }
    }

    private static void beginCheck(ServerConfigurationPacketListenerImpl listener) {
        if (!ServerConfigurationNetworking.canSend(listener, IacPayload.TYPE)) {
            ((FabricServerConfigurationPacketListenerImpl) listener).addTask(new ConfigurationTask() {
                private int ticks;

                @Override
                public void start(java.util.function.Consumer<Packet<?>> sender) { }

                @Override
                public boolean tick() {
                    if (++ticks < 2) return false;
                    Violation missing = new Violation("IAC-001", "InertiaAntiCheatUpdated client mod is missing or incompatible.");
                    String language = normalizeLanguage(((ServerConfigurationListenerAccessor) listener).iac$getClientInformation().language());
                    logViolation(listener, List.of(missing));
                    listener.disconnect(Component.literal(rejectionText(language, List.of(missing))));
                    return true;
                }

                @Override
                public ConfigurationTask.Type type() { return TASK_TYPE; }
            });
            return;
        }
        Session session = new Session(listener);
        SESSIONS.put(listener, session);
        ((FabricServerConfigurationPacketListenerImpl) listener).addTask(new ConfigurationTask() {
            @Override
            public void start(java.util.function.Consumer<Packet<?>> sender) {
                sender.accept(ServerConfigurationNetworking.createClientboundPacket(new IacPayload(IacPayload.REQUEST, "{}")));
            }

            @Override
            public boolean tick() {
                if (!session.done && System.nanoTime() - session.lastActivityAt > CHECK_TIMEOUT_NANOS) {
                    session.violations.add(new Violation("IAC-007", "The client did not finish its configuration check in time."));
                    finishRejected(session);
                }
                return session.done;
            }

            @Override
            public ConfigurationTask.Type type() {
                return TASK_TYPE;
            }
        });
    }

    private static void handlePayload(ServerConfigurationPacketListenerImpl listener, IacPayload payload) {
        Session session = SESSIONS.get(listener);
        if (session == null || session.done) return;
        session.lastActivityAt = System.nanoTime();
        try {
            JsonObject data = JsonParser.parseString(payload.data()).getAsJsonObject();
            switch (payload.kind()) {
                case IacPayload.INVENTORY -> handleInventory(session, data);
                case IacPayload.PROOF -> handleProof(session, data);
                case IacPayload.UPLOAD_CHUNK -> handleUploadChunk(session, data);
                default -> rejectMalformed(session, "Unexpected packet type " + payload.kind());
            }
        } catch (Exception e) {
            InertiaAntiCheatUpdated.LOGGER.warn("Invalid InertiaAntiCheatUpdated configuration payload from {}", listener.getOwner().name(), e);
            rejectMalformed(session, "The client sent invalid check data.");
        }
    }

    private static void handleInventory(Session session, JsonObject data) throws IOException {
        if (session.inventoryReceived) {
            rejectMalformed(session, "The client sent its inventory more than once.");
            return;
        }
        session.inventoryReceived = true;
        String clientLanguage = data.has("language") ? safeText(data.get("language").getAsString(), 16) : "en_us";
        session.language = normalizeLanguage(clientLanguage);
        JsonArray mods = data.has("mods") ? data.getAsJsonArray("mods") : new JsonArray();
        JsonArray packs = data.has("resourcePacks") ? data.getAsJsonArray("resourcePacks") : new JsonArray();
        if (mods.size() > 512 || packs.size() > 128) {
            session.violations.add(new Violation("IAC-005", "Client inventory exceeded the supported limits."));
            finishRejectedOrUpload(session);
            return;
        }

        long verifyStart = System.nanoTime();
        int checkedMods = 0;
        for (JsonElement element : mods) {
            if (!element.isJsonObject()) continue;
            JsonObject mod = element.getAsJsonObject();
            String id = mod.has("id") ? safeText(mod.get("id").getAsString(), 64) : "unknown";
            String name = mod.has("name") ? safeText(mod.get("name").getAsString(), 80) : id;
            String hash = mod.has("hash") ? mod.get("hash").getAsString().toLowerCase(Locale.ROOT) : "";
            long size = mod.has("size") ? Math.max(0, mod.get("size").getAsLong()) : 0;
            Set<String> ids = new HashSet<>();
            ids.add(id);
            if (mod.has("ids") && mod.get("ids").isJsonArray()) {
                for (JsonElement entry : mod.getAsJsonArray("ids")) if (entry.isJsonPrimitive()) ids.add(safeText(entry.getAsString(), 64));
            }
            ModReport report = new ModReport(hash, name, size, ids, mod.has("regularFile") && mod.get("regularFile").getAsBoolean());
            session.reportedMods.add(report);
            boolean listed = allowlistMode.equals("hash")
                    ? allowedMods.containsKey(hash)
                    : ids.stream().anyMatch(idValue -> allowedMods.values().stream().anyMatch(allowedMod -> allowedMod.ids().contains(idValue)));
            boolean rejected = policy.equals("allowlist") ? !listed : (allowlistMode.equals("hash")
                    ? blockedMods.containsKey(hash)
                    : ids.stream().anyMatch(idValue -> blockedMods.values().stream().anyMatch(blockedMod -> blockedMod.ids().contains(idValue))));
            if (rejected) {
                String reason = policy.equals("blacklist")
                        ? "Blocked mod: " + name + " (" + (allowlistMode.equals("hash") ? "SHA-256 " + printableHash(hash) : String.join(", ", ids.stream().limit(3).toList())) + ")"
                        : (allowlistMode.equals("hash")
                            ? "Mod file is not approved: " + name + " (SHA-256 " + printableHash(hash) + ")"
                            : "Mod ID is not approved: " + ids.stream().limit(3).collect(java.util.stream.Collectors.joining(", ")) + " (" + name + ")");
                session.violations.add(new Violation("IAC-002", reason));
                session.uploadCandidates.add(report);
            }
            checkedMods++;
            if (checkedMods % 25 == 0 || checkedMods == mods.size()) {
                InertiaAntiCheatUpdated.LOGGER.info("Verified client mod hashes: {}/{} ({}%)", checkedMods, mods.size(), checkedMods * 100 / Math.max(1, mods.size()));
            }
        }
        InertiaAntiCheatUpdated.LOGGER.info("Compared {} client mod hashes in {} seconds.", checkedMods, elapsedSeconds(verifyStart));

        for (var entry : requiredMods.entrySet()) {
            AllowedMod required = entry.getValue();
            boolean present = session.reportedMods.stream().anyMatch(report -> matchesRule(report, entry.getKey(), required));
            if (!present) {
                String rule = allowlistMode.equals("hash")
                        ? required.name() + " (SHA-256 " + printableHash(entry.getKey()) + ")"
                        : required.name() + " (Fabric mod IDs: " + String.join(", ", required.ids()) + ")";
                session.violations.add(new Violation("IAC-006", "Required mod is missing: " + rule));
            }
        }

        for (JsonElement element : packs) {
            if (!element.isJsonObject()) continue;
            JsonObject pack = element.getAsJsonObject();
            String name = pack.has("name") ? safeText(pack.get("name").getAsString(), 120) : "unknown resource pack";
            String hash = pack.has("hash") ? pack.get("hash").getAsString().toLowerCase(Locale.ROOT) : "";
            boolean rejected = policy.equals("allowlist") ? !allowedPackHashes.contains(hash) : blockedPackHashes.contains(hash);
            if (rejected) {
                String reason = policy.equals("blacklist")
                        ? "Blocked resource pack: " + name + " (SHA-256 " + printableHash(hash) + ")"
                        : "Resource pack is not approved: " + name + " (SHA-256 " + printableHash(hash) + ")";
                session.violations.add(new Violation("IAC-003", reason));
            }
        }

        if (!session.violations.isEmpty()) {
            finishRejectedOrUpload(session);
            return;
        }

        if (allowlistMode.equals("hash") && (policy.equals("allowlist") || !requiredMods.isEmpty())) {
            JsonArray challenges = new JsonArray();
            for (ModReport report : session.reportedMods) {
                AllowedMod allowed = allowedMods.get(report.hash());
                if (allowed == null) allowed = requiredMods.get(report.hash());
                if (allowed == null) continue;
                if (!report.regularFile() || !Files.isRegularFile(allowed.path())) {
                    session.violations.add(new Violation("IAC-004", "Cannot prove possession of mod file: " + report.name()));
                    continue;
                }
                long fileSize = Files.size(allowed.path());
                if (fileSize != report.size() || fileSize <= 0) {
                    session.violations.add(new Violation("IAC-004", "Mod file changed during the check: " + report.name()));
                    continue;
                }
                for (int i = 0; i < CHALLENGES_PER_MOD; i++) {
                    int length = (int) Math.min(CHALLENGE_BYTES, fileSize);
                    long offset = fileSize == length ? 0 : RANDOM.nextLong(fileSize - length + 1);
                    byte[] expected = readRange(allowed.path(), offset, length);
                    String token = UUID.randomUUID().toString();
                    session.challenges.put(token, new Challenge(expected, report.name()));
                    JsonObject challenge = new JsonObject();
                    challenge.addProperty("token", token);
                    challenge.addProperty("hash", report.hash());
                    challenge.addProperty("offset", offset);
                    challenge.addProperty("length", length);
                    challenges.add(challenge);
                }
            }
            if (!session.violations.isEmpty()) {
                finishRejected(session);
                return;
            }
            if (!challenges.isEmpty()) {
                ServerConfigurationNetworking.send(session.listener, new IacPayload(IacPayload.CHALLENGE, GSON.toJson(challenges)));
                return;
            }
        }
        finishAccepted(session);
    }

    private static boolean matchesRule(ModReport report, String hash, AllowedMod rule) {
        return allowlistMode.equals("hash")
                ? report.hash().equalsIgnoreCase(hash)
                : report.ids().stream().anyMatch(rule.ids()::contains);
    }

    private static void handleProof(Session session, JsonObject data) {
        if (!session.inventoryReceived || session.challenges.isEmpty() || session.proofReceived) {
            rejectMalformed(session, "Unexpected proof response.");
            return;
        }
        session.proofReceived = true;
        JsonArray proofs = data.has("proofs") ? data.getAsJsonArray("proofs") : new JsonArray();
        Map<String, byte[]> received = new HashMap<>();
        for (JsonElement element : proofs) {
            if (!element.isJsonObject()) continue;
            JsonObject proof = element.getAsJsonObject();
            if (!proof.has("token") || !proof.has("bytes")) continue;
            received.put(proof.get("token").getAsString(), Base64.getDecoder().decode(proof.get("bytes").getAsString()));
        }
        Set<String> failedFiles = new HashSet<>();
        for (Map.Entry<String, Challenge> expected : session.challenges.entrySet()) {
            if (!java.util.Arrays.equals(expected.getValue().bytes(), received.get(expected.getKey()))) {
                failedFiles.add(expected.getValue().name());
            }
        }
        for (String name : failedFiles) session.violations.add(new Violation("IAC-004", "A mod file failed the random byte-range possession check: " + name));
        if (session.violations.isEmpty()) finishAccepted(session);
        else finishRejectedOrUpload(session);
    }

    private static void finishRejectedOrUpload(Session session) {
        if (uploadsEnabled && !session.uploadCandidates.isEmpty()) {
            startNextUpload(session);
        } else {
            finishRejected(session);
        }
    }

    private static void startNextUpload(Session session) {
        while (session.uploadIndex < session.uploadCandidates.size()) {
            ModReport candidate = session.uploadCandidates.get(session.uploadIndex++);
            if (candidate.regularFile() && candidate.hash().matches("[0-9a-f]{64}") && candidate.size() > 0
                    && candidate.size() <= MAX_UPLOAD_FILE_BYTES
                    && session.uploadedBytes + candidate.size() <= MAX_UPLOAD_SESSION_BYTES) {
                session.upload = new Upload(candidate, configDir.resolve("quarantine").resolve(".pending-" + UUID.randomUUID()));
                requestUploadChunk(session);
                return;
            }
        }
        finishRejected(session);
    }

    private static void requestUploadChunk(Session session) {
        Upload upload = session.upload;
        if (upload == null) return;
        int length = (int) Math.min(UPLOAD_CHUNK_BYTES, upload.report.size() - upload.offset);
        JsonObject request = new JsonObject();
        request.addProperty("hash", upload.report.hash());
        request.addProperty("offset", upload.offset);
        request.addProperty("length", length);
        ServerConfigurationNetworking.send(session.listener, new IacPayload(IacPayload.UPLOAD_REQUEST, GSON.toJson(request)));
    }

    private static void handleUploadChunk(Session session, JsonObject data) throws IOException {
        Upload upload = session.upload;
        if (upload == null) {
            rejectMalformed(session, "Unexpected upload data.");
            return;
        }
        String hash = data.get("hash").getAsString();
        long offset = data.get("offset").getAsLong();
        byte[] bytes = Base64.getDecoder().decode(data.get("bytes").getAsString());
        if (!hash.equals(upload.report.hash()) || offset != upload.offset || bytes.length == 0
                || bytes.length > UPLOAD_CHUNK_BYTES || offset + bytes.length > upload.report.size()) {
            rejectMalformed(session, "Invalid rejected-mod upload chunk.");
            return;
        }
        try (RandomAccessFile file = new RandomAccessFile(upload.temporary.toFile(), "rw")) {
            file.seek(offset);
            file.write(bytes);
        }
        upload.offset += bytes.length;
        if (upload.offset < upload.report.size()) {
            requestUploadChunk(session);
            return;
        }
        if (!InertiaAntiCheatUpdated.sha256(upload.temporary).equals(upload.report.hash())) {
            Files.deleteIfExists(upload.temporary);
            InertiaAntiCheatUpdated.LOGGER.warn("Discarded rejected-mod upload from {} because its SHA-256 did not match the inventory.", session.listener.getOwner().name());
        } else {
            Path saved = quarantineDir.resolve(Instant.now().toEpochMilli() + "-" + upload.report.hash() + ".quarantined");
            Files.move(upload.temporary, saved, StandardCopyOption.REPLACE_EXISTING);
            session.uploadedBytes += upload.report.size();
            InertiaAntiCheatUpdated.LOGGER.warn("Quarantined rejected mod upload from {} at {}", session.listener.getOwner().name(), saved.toAbsolutePath());
        }
        session.upload = null;
        startNextUpload(session);
    }

    private static void finishAccepted(Session session) {
        session.done = true;
        SESSIONS.remove(session.listener);
        InertiaAntiCheatUpdated.LOGGER.info("Configuration check passed for {} ({})", session.listener.getOwner().name(), session.listener.getOwner().id());
    }

    private static void finishRejected(Session session) {
        if (session.done) return;
        session.done = true;
        SESSIONS.remove(session.listener);
        logViolation(session.listener, session.violations);
        session.listener.disconnect(Component.literal(rejectionText(session.language, session.violations)));
    }

    private static void rejectMalformed(Session session, String details) {
        if (session.done) return;
        session.violations.add(new Violation("IAC-005", details));
        finishRejected(session);
    }

    private static void logViolation(ServerConfigurationPacketListenerImpl listener, List<Violation> violations) {
        if (violations.isEmpty()) return;
        String player = listener.getOwner().name();
        String uuid = String.valueOf(listener.getOwner().id());
        for (Violation violation : violations) {
            InertiaAntiCheatUpdated.LOGGER.warn("Rejected {} ({}): {} {}", player, uuid, violation.code(), violation.details());
        }
        try {
            Path logDir = FabricLoader.getInstance().getGameDir().resolve("logs/inertia-anti-cheat-updated");
            Files.createDirectories(logDir);
            JsonObject line = new JsonObject();
            line.addProperty("timestamp", Instant.now().toString());
            line.addProperty("player", player);
            line.addProperty("uuid", uuid);
            JsonArray reasons = new JsonArray();
            for (Violation violation : violations) {
                JsonObject reason = new JsonObject();
                reason.addProperty("code", violation.code());
                reason.addProperty("details", violation.details());
                reasons.add(reason);
            }
            line.add("reasons", reasons);
            Path file = logDir.resolve("violations-" + LocalDate.now(ZoneOffset.UTC) + ".jsonl");
            Files.writeString(file, GSON.toJson(line) + System.lineSeparator(), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            InertiaAntiCheatUpdated.LOGGER.error("Could not write InertiaAntiCheatUpdated violation log", e);
        }
    }

    private static String rejectionText(String language, List<Violation> violations) {
        StringBuilder text = new StringBuilder(translate(language, "disconnect.inertia-anti-cheat-updated.title"));
        for (Violation violation : violations) {
            text.append('\n').append('[').append(violation.code()).append("] ").append(localize(violation.details(), violation.code(), language));
        }
        return text.toString();
    }

    private static String localize(String details, String code, String language) {
        if (details.startsWith("InertiaAntiCheatUpdated client mod is missing")) return translate(language, "disconnect.inertia-anti-cheat-updated.missing_client");
        if (details.startsWith("Mod file is not approved: ")) return translate(language, "disconnect.inertia-anti-cheat-updated.mod_hash", details.substring("Mod file is not approved: ".length()));
        if (details.startsWith("Mod ID is not approved: ")) return translate(language, "disconnect.inertia-anti-cheat-updated.mod_id", details.substring("Mod ID is not approved: ".length()));
        if (details.startsWith("Blocked mod: ")) return translate(language, "disconnect.inertia-anti-cheat-updated.blocked_mod", details.substring("Blocked mod: ".length()));
        if (details.startsWith("Required mod is missing: ")) return translate(language, "disconnect.inertia-anti-cheat-updated.required_missing", details.substring("Required mod is missing: ".length()));
        if (details.startsWith("Resource pack is not approved: ")) return translate(language, "disconnect.inertia-anti-cheat-updated.resource_pack", details.substring("Resource pack is not approved: ".length()));
        if (details.startsWith("Blocked resource pack: ")) return translate(language, "disconnect.inertia-anti-cheat-updated.blocked_resource_pack", details.substring("Blocked resource pack: ".length()));
        if (details.startsWith("A mod file failed the random byte-range possession check: ")) return translate(language, "disconnect.inertia-anti-cheat-updated.proof_failed", details.substring("A mod file failed the random byte-range possession check: ".length()));
        if (details.startsWith("Cannot prove possession of mod file: ")) return translate(language, "disconnect.inertia-anti-cheat-updated.proof_unavailable", details.substring("Cannot prove possession of mod file: ".length()));
        if (details.startsWith("Mod file changed during the check: ")) return translate(language, "disconnect.inertia-anti-cheat-updated.file_changed", details.substring("Mod file changed during the check: ".length()));
        if (details.startsWith("The client did not finish its configuration check")) return translate(language, "disconnect.inertia-anti-cheat-updated.timeout");
        if (details.startsWith("Client inventory exceeded")) return translate(language, "disconnect.inertia-anti-cheat-updated.inventory_limit");
        if (code.equals("IAC-005")) return translate(language, "disconnect.inertia-anti-cheat-updated.invalid_data");
        return details;
    }

    private static String translate(String language, String key) {
        return translate(language, key, null);
    }

    private static String translate(String language, String key, String argument) {
        Map<String, String> strings = translations.computeIfAbsent(language, InertiaAntiCheatUpdatedServer::loadTranslation);
        if (strings.isEmpty()) strings = translations.computeIfAbsent("en_us", InertiaAntiCheatUpdatedServer::loadTranslation);
        String value = strings.getOrDefault(key, key);
        return argument == null ? value : value.replace("{0}", argument);
    }

    private static String normalizeLanguage(String language) {
        String normalized = language.toLowerCase(Locale.ROOT).replace('-', '_');
        if (normalized.matches("[a-z]{2,3}_[a-z]{2}")
                && !translations.computeIfAbsent(normalized, InertiaAntiCheatUpdatedServer::loadTranslation).isEmpty()) {
            return normalized;
        }
        return fallbackLanguage;
    }

    private static String safeText(String value, int maxLength) {
        String cleaned = value.replaceAll("[\\p{Cntrl}]", "?");
        return cleaned.length() <= maxLength ? cleaned : cleaned.substring(0, maxLength);
    }

    private static String printableHash(String hash) {
        return hash.matches("[0-9a-f]{64}") ? hash : "invalid";
    }

    private static byte[] readRange(Path path, long offset, int length) throws IOException {
        byte[] bytes = new byte[length];
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
            file.seek(offset);
            file.readFully(bytes);
        }
        return bytes;
    }

    private static String elapsedSeconds(long startNanos) {
        return String.format(Locale.ROOT, "%.2f", (System.nanoTime() - startNanos) / 1_000_000_000.0);
    }

    private record AllowedMod(Path path, String name, Set<String> ids) { }
    private record Violation(String code, String details) { }
    private record ModReport(String hash, String name, long size, Set<String> ids, boolean regularFile) { }
    private record Challenge(byte[] bytes, String name) { }

    private static final class Upload {
        private final ModReport report;
        private final Path temporary;
        private long offset;

        private Upload(ModReport report, Path temporary) {
            this.report = report;
            this.temporary = temporary;
        }
    }

    private static final class Session {
        private final ServerConfigurationPacketListenerImpl listener;
        private long lastActivityAt = System.nanoTime();
        private final List<Violation> violations = new ArrayList<>();
        private final List<ModReport> reportedMods = new ArrayList<>();
        private final List<ModReport> uploadCandidates = new ArrayList<>();
        private final Map<String, Challenge> challenges = new HashMap<>();
        private String language = "en_us";
        private boolean inventoryReceived;
        private boolean proofReceived;
        private boolean done;
        private int uploadIndex;
        private long uploadedBytes;
        private Upload upload;

        private Session(ServerConfigurationPacketListenerImpl listener) {
            this.listener = listener;
        }
    }
}
