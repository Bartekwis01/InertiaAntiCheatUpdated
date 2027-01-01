package com.diffusehyperion.inertiaanticheat.server;

import com.diffusehyperion.inertiaanticheat.common.InertiaAntiCheat;
import com.diffusehyperion.inertiaanticheat.protocol.IacPayload;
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
import java.util.zip.ZipFile;

public final class InertiaAntiCheatServer implements DedicatedServerModInitializer {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int CHALLENGE_BYTES = 32;
    private static final int CHALLENGES_PER_MOD = 2;
    private static final int UPLOAD_CHUNK_BYTES = 192 * 1024;
    private static final long MAX_UPLOAD_FILE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_UPLOAD_SESSION_BYTES = 128L * 1024 * 1024;
    private static final long CHECK_TIMEOUT_NANOS = 180_000_000_000L;
    private static final ConfigurationTask.Type TASK_TYPE = new ConfigurationTask.Type("inertiaanticheat:mod_check");
    private static final Map<ServerConfigurationPacketListenerImpl, Session> SESSIONS = new ConcurrentHashMap<>();

    private static Path configDir;
    private static Path modAllowlistDir;
    private static Path packAllowlistDir;
    private static Path quarantineDir;
    private static String allowlistMode;
    private static String languageMode;
    private static boolean uploadsEnabled;
    private static Map<String, AllowedMod> allowedMods;
    private static Set<String> allowedPackHashes;
    private static Map<String, Map<String, String>> translations;

    @Override
    public void onInitializeServer() {
        configDir = FabricLoader.getInstance().getConfigDir().resolve("InertiaAntiCheat");
        modAllowlistDir = configDir.resolve("allowlist/mods");
        packAllowlistDir = configDir.resolve("allowlist/resourcepacks");
        quarantineDir = configDir.resolve("quarantine");
        try {
            Files.createDirectories(modAllowlistDir);
            Files.createDirectories(packAllowlistDir);
            Files.createDirectories(quarantineDir);
            loadSettings();
            translations = loadTranslations();
            reloadAllowlist();
        } catch (IOException e) {
            throw new IllegalStateException("Could not initialize InertiaAntiCheat server files", e);
        }

        ServerConfigurationNetworking.registerGlobalReceiver(IacPayload.TYPE, (payload, context) ->
                context.server().execute(() -> handlePayload(context.packetListener(), payload)));
        ServerConfigurationConnectionEvents.CONFIGURE.register((listener, server) -> beginCheck(listener));
        ServerConfigurationConnectionEvents.DISCONNECT.register((listener, server) -> SESSIONS.remove(listener));
        InertiaAntiCheat.LOGGER.info("InertiaAntiCheat enabled in {} allowlist mode; {} approved mod files, {} resource pack hashes.",
                allowlistMode, allowedMods.size(), allowedPackHashes.size());
    }

    private static void loadSettings() throws IOException {
        Path settingsFile = configDir.resolve("server.properties");
        if (Files.notExists(settingsFile)) {
            String template = "# InertiaAntiCheat server settings\n"
                    + "# hash checks the SHA-256 of every mod file; id checks Fabric mod IDs from approved JARs.\n"
                    + "allowlist.mode=hash\n"
                    + "# client follows the player's Minecraft language; or set en_us / pl_pl for everyone.\n"
                    + "language=client\n"
                    + "# If enabled, rejected mod files are uploaded to the quarantine folder before rejection.\n"
                    + "upload-rejected-mods=false\n";
            Files.writeString(settingsFile, template, StandardCharsets.UTF_8);
        }
        Properties settings = new Properties();
        try (var reader = Files.newBufferedReader(settingsFile, StandardCharsets.UTF_8)) {
            settings.load(reader);
        }
        allowlistMode = settings.getProperty("allowlist.mode", "hash").trim().toLowerCase(Locale.ROOT);
        if (!allowlistMode.equals("hash") && !allowlistMode.equals("id")) {
            InertiaAntiCheat.LOGGER.warn("Invalid allowlist.mode '{}'; using hash mode.", allowlistMode);
            allowlistMode = "hash";
        }
        languageMode = settings.getProperty("language", "client").trim().toLowerCase(Locale.ROOT);
        if (!Set.of("client", "en_us", "pl_pl").contains(languageMode)) {
            InertiaAntiCheat.LOGGER.warn("Invalid language '{}'; using client language.", languageMode);
            languageMode = "client";
        }
        uploadsEnabled = Boolean.parseBoolean(settings.getProperty("upload-rejected-mods", "false").trim());
    }

    private static void reloadAllowlist() throws IOException {
        Map<String, AllowedMod> mods = new HashMap<>();
        try (var files = Files.list(modAllowlistDir)) {
            for (Path path : files.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")).toList()) {
                String hash = InertiaAntiCheat.sha256(path);
                Set<String> ids = readModIds(path);
                mods.put(hash, new AllowedMod(path, path.getFileName().toString(), ids));
            }
        }
        // The anti-cheat has to be present on clients; approving the server's own artifact avoids a duplicate copy.
        FabricLoader.getInstance().getModContainer("inertiaanticheat").ifPresent(container -> {
            for (Path path : container.getOrigin().getPaths()) {
                if (!Files.isRegularFile(path)) continue;
                try {
                    mods.put(InertiaAntiCheat.sha256(path), new AllowedMod(path, path.getFileName().toString(), Set.of("inertiaanticheat")));
                } catch (IOException e) {
                    InertiaAntiCheat.LOGGER.warn("Could not hash the server's InertiaAntiCheat artifact at {}", path, e);
                }
            }
        });
        Set<String> packs = new HashSet<>();
        try (var files = Files.list(packAllowlistDir)) {
            for (Path path : files.filter(path -> Files.isRegularFile(path) || Files.isDirectory(path)).toList()) packs.add(InertiaAntiCheat.sha256(path));
        }
        allowedMods = Map.copyOf(mods);
        allowedPackHashes = Set.copyOf(packs);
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
            InertiaAntiCheat.LOGGER.warn("Could not read Fabric mod metadata from {}", jar.getFileName(), e);
        }
        return ids;
    }

    private static Map<String, Map<String, String>> loadTranslations() {
        Map<String, Map<String, String>> result = new HashMap<>();
        for (String language : List.of("en_us", "pl_pl")) {
            String resource = "/assets/inertiaanticheat/lang/" + language + ".json";
            try (var stream = InertiaAntiCheatServer.class.getResourceAsStream(resource)) {
                if (stream == null) {
                    InertiaAntiCheat.LOGGER.warn("Translation file {} is missing", resource);
                    continue;
                }
                try (var reader = new java.io.InputStreamReader(stream, StandardCharsets.UTF_8)) {
                    JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
                    Map<String, String> strings = new HashMap<>();
                    for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
                        if (entry.getValue().isJsonPrimitive()) strings.put(entry.getKey(), entry.getValue().getAsString());
                    }
                    result.put(language, Map.copyOf(strings));
                }
            } catch (Exception e) {
                InertiaAntiCheat.LOGGER.error("Could not load translation file {}", resource, e);
            }
        }
        return Map.copyOf(result);
    }

    private static void beginCheck(ServerConfigurationPacketListenerImpl listener) {
        if (!ServerConfigurationNetworking.canSend(listener, IacPayload.TYPE)) {
            Violation missing = new Violation("IAC-001", "InertiaAntiCheat client mod is missing or incompatible.");
            logViolation(listener, List.of(missing));
            listener.disconnect(Component.literal(rejectionText("en_us", List.of(missing))));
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
            InertiaAntiCheat.LOGGER.warn("Invalid InertiaAntiCheat configuration payload from {}", listener.getOwner().name(), e);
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
        session.language = languageMode.equals("client") ? normalizeLanguage(clientLanguage) : languageMode;
        JsonArray mods = data.has("mods") ? data.getAsJsonArray("mods") : new JsonArray();
        JsonArray packs = data.has("resourcePacks") ? data.getAsJsonArray("resourcePacks") : new JsonArray();
        if (mods.size() > 512 || packs.size() > 128) {
            session.violations.add(new Violation("IAC-005", "Client inventory exceeded the supported limits."));
            finishRejectedOrUpload(session);
            return;
        }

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
            boolean allowed = allowlistMode.equals("hash")
                    ? allowedMods.containsKey(hash)
                    : ids.stream().anyMatch(idValue -> allowedMods.values().stream().anyMatch(allowedMod -> allowedMod.ids().contains(idValue)));
            if (!allowed) {
                String reason = allowlistMode.equals("hash")
                        ? "Mod file is not approved: " + name + " (SHA-256 " + printableHash(hash) + ")"
                    : "Mod ID is not approved: " + ids.stream().limit(3).collect(java.util.stream.Collectors.joining(", ")) + " (" + name + ")";
                session.violations.add(new Violation("IAC-002", reason));
                session.uploadCandidates.add(report);
            }
        }

        for (JsonElement element : packs) {
            if (!element.isJsonObject()) continue;
            JsonObject pack = element.getAsJsonObject();
            String name = pack.has("name") ? safeText(pack.get("name").getAsString(), 120) : "unknown resource pack";
            String hash = pack.has("hash") ? pack.get("hash").getAsString().toLowerCase(Locale.ROOT) : "";
            if (!allowedPackHashes.contains(hash)) {
                session.violations.add(new Violation("IAC-003", "Resource pack is not approved: " + name + " (SHA-256 " + printableHash(hash) + ")"));
            }
        }

        if (!session.violations.isEmpty()) {
            finishRejectedOrUpload(session);
            return;
        }

        if (allowlistMode.equals("hash")) {
            JsonArray challenges = new JsonArray();
            for (ModReport report : session.reportedMods) {
                AllowedMod allowed = allowedMods.get(report.hash());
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
        if (!InertiaAntiCheat.sha256(upload.temporary).equals(upload.report.hash())) {
            Files.deleteIfExists(upload.temporary);
            InertiaAntiCheat.LOGGER.warn("Discarded rejected-mod upload from {} because its SHA-256 did not match the inventory.", session.listener.getOwner().name());
        } else {
            Path saved = quarantineDir.resolve(Instant.now().toEpochMilli() + "-" + upload.report.hash() + ".quarantined");
            Files.move(upload.temporary, saved, StandardCopyOption.REPLACE_EXISTING);
            session.uploadedBytes += upload.report.size();
            InertiaAntiCheat.LOGGER.warn("Quarantined rejected mod upload from {} at {}", session.listener.getOwner().name(), saved.toAbsolutePath());
        }
        session.upload = null;
        startNextUpload(session);
    }

    private static void finishAccepted(Session session) {
        session.done = true;
        SESSIONS.remove(session.listener);
        InertiaAntiCheat.LOGGER.info("Configuration check passed for {} ({})", session.listener.getOwner().name(), session.listener.getOwner().id());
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
            InertiaAntiCheat.LOGGER.warn("Rejected {} ({}): {} {}", player, uuid, violation.code(), violation.details());
        }
        try {
            Path logDir = FabricLoader.getInstance().getGameDir().resolve("logs/inertiaanticheat");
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
            InertiaAntiCheat.LOGGER.error("Could not write InertiaAntiCheat violation log", e);
        }
    }

    private static String rejectionText(String language, List<Violation> violations) {
        StringBuilder text = new StringBuilder(translate(language, "disconnect.inertiaanticheat.title"));
        for (Violation violation : violations) {
            text.append('\n').append('[').append(violation.code()).append("] ").append(localize(violation.details(), violation.code(), language));
        }
        return text.toString();
    }

    private static String localize(String details, String code, String language) {
        if (details.startsWith("InertiaAntiCheat client mod is missing")) return translate(language, "disconnect.inertiaanticheat.missing_client");
        if (details.startsWith("Mod file is not approved: ")) return translate(language, "disconnect.inertiaanticheat.mod_hash", details.substring("Mod file is not approved: ".length()));
        if (details.startsWith("Mod ID is not approved: ")) return translate(language, "disconnect.inertiaanticheat.mod_id", details.substring("Mod ID is not approved: ".length()));
        if (details.startsWith("Resource pack is not approved: ")) return translate(language, "disconnect.inertiaanticheat.resource_pack", details.substring("Resource pack is not approved: ".length()));
        if (details.startsWith("A mod file failed the random byte-range possession check: ")) return translate(language, "disconnect.inertiaanticheat.proof_failed", details.substring("A mod file failed the random byte-range possession check: ".length()));
        if (details.startsWith("Cannot prove possession of mod file: ")) return translate(language, "disconnect.inertiaanticheat.proof_unavailable", details.substring("Cannot prove possession of mod file: ".length()));
        if (details.startsWith("Mod file changed during the check: ")) return translate(language, "disconnect.inertiaanticheat.file_changed", details.substring("Mod file changed during the check: ".length()));
        if (details.startsWith("The client did not finish its configuration check")) return translate(language, "disconnect.inertiaanticheat.timeout");
        if (details.startsWith("Client inventory exceeded")) return translate(language, "disconnect.inertiaanticheat.inventory_limit");
        if (code.equals("IAC-005")) return translate(language, "disconnect.inertiaanticheat.invalid_data");
        return details;
    }

    private static String translate(String language, String key) {
        return translate(language, key, null);
    }

    private static String translate(String language, String key, String argument) {
        String value = translations.getOrDefault(language, translations.getOrDefault("en_us", Map.of())).getOrDefault(key, key);
        return argument == null ? value : value.replace("{0}", argument);
    }

    private static String normalizeLanguage(String language) {
        String normalized = language.toLowerCase(Locale.ROOT).replace('-', '_');
        return normalized.equals("pl_pl") ? "pl_pl" : "en_us";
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
