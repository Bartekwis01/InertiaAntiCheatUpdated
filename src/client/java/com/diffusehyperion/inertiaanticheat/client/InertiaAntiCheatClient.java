package com.diffusehyperion.inertiaanticheat.client;

import com.diffusehyperion.inertiaanticheat.common.InertiaAntiCheat;
import com.diffusehyperion.inertiaanticheat.protocol.IacPayload;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

public final class InertiaAntiCheatClient implements ClientModInitializer {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Map<String, Path> FILES_BY_HASH = new HashMap<>();
    private static String languageOverride = "auto";

    @Override
    public void onInitializeClient() {
        loadSettings();
        ClientConfigurationNetworking.registerGlobalReceiver(IacPayload.TYPE, (payload, context) ->
                context.client().execute(() -> handlePayload(payload, context.responseSender())));
        InertiaAntiCheat.LOGGER.info("InertiaAntiCheat client initialized");
    }

    private static void loadSettings() {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("InertiaAntiCheat/client.properties");
        try {
            Files.createDirectories(file.getParent());
            if (Files.notExists(file)) Files.writeString(file,
                    "# language can be auto, en_us, or pl_pl\nlanguage=auto\n", StandardCharsets.UTF_8);
            Properties properties = new Properties();
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
            String configured = properties.getProperty("language", "auto").trim().toLowerCase(Locale.ROOT).replace('-', '_');
            if (Set.of("auto", "en_us", "pl_pl").contains(configured)) languageOverride = configured;
            else InertiaAntiCheat.LOGGER.warn("Invalid InertiaAntiCheat language '{}'; using auto.", configured);
        } catch (IOException e) {
            InertiaAntiCheat.LOGGER.warn("Could not load InertiaAntiCheat client settings", e);
        }
    }

    private static void handlePayload(IacPayload payload, net.fabricmc.fabric.api.networking.v1.PacketSender sender) {
        try {
            switch (payload.kind()) {
                case IacPayload.REQUEST -> sendInventory(sender);
                case IacPayload.CHALLENGE -> answerChallenges(payload.data(), sender);
                case IacPayload.UPLOAD_REQUEST -> sendUploadChunk(payload.data(), sender);
                default -> InertiaAntiCheat.LOGGER.warn("Unexpected InertiaAntiCheat server packet type {}", payload.kind());
            }
        } catch (Exception e) {
            InertiaAntiCheat.LOGGER.error("Could not answer the InertiaAntiCheat configuration check", e);
        }
    }

    private static void sendInventory(net.fabricmc.fabric.api.networking.v1.PacketSender sender) throws IOException {
        FILES_BY_HASH.clear();
        JsonObject inventory = new JsonObject();
        JsonArray mods = new JsonArray();
        Map<Path, Set<String>> idsByPath = new HashMap<>();
        Map<Path, String> namesByPath = new HashMap<>();
        for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
            String id = mod.getMetadata().getId();
            if (Set.of("minecraft", "java", "fabricloader").contains(id)) continue;
            List<Path> paths = mod.getOrigin().getPaths();
            if (paths.isEmpty()) paths = List.of(mod.getRootPath());
            for (Path path : paths) {
                Path normalized = path.toAbsolutePath().normalize();
                idsByPath.computeIfAbsent(normalized, ignored -> new HashSet<>()).add(id);
                namesByPath.putIfAbsent(normalized, normalized.getFileName() == null ? id : normalized.getFileName().toString());
            }
        }
        for (Map.Entry<Path, Set<String>> entry : idsByPath.entrySet()) {
            Path path = entry.getKey();
            String hash;
            try {
                hash = InertiaAntiCheat.sha256(path);
            } catch (IOException e) {
                InertiaAntiCheat.LOGGER.warn("Could not hash loaded mod artifact {}", path, e);
                hash = "";
            }
            if (!hash.isEmpty()) FILES_BY_HASH.put(hash, path);
            JsonObject mod = new JsonObject();
            List<String> sortedIds = entry.getValue().stream().sorted().toList();
            mod.addProperty("id", sortedIds.isEmpty() ? "unknown" : sortedIds.getFirst());
            JsonArray ids = new JsonArray();
            sortedIds.forEach(ids::add);
            mod.add("ids", ids);
            mod.addProperty("name", namesByPath.get(path));
            mod.addProperty("hash", hash);
            mod.addProperty("size", Files.isRegularFile(path) ? Files.size(path) : 0L);
            mod.addProperty("regularFile", Files.isRegularFile(path));
            mods.add(mod);
        }
        JsonArray packs = selectedResourcePacks();
        inventory.add("mods", mods);
        inventory.add("resourcePacks", packs);
        inventory.addProperty("language", selectedLanguage());
        sender.sendPacket(new IacPayload(IacPayload.INVENTORY, GSON.toJson(inventory)));
    }

    private static JsonArray selectedResourcePacks() {
        JsonArray packs = new JsonArray();
        Minecraft minecraft = Minecraft.getInstance();
        Path packDirectory = minecraft.getResourcePackDirectory();
        for (String id : minecraft.getResourcePackRepository().getSelectedIds()) {
            if (!id.startsWith("file/")) continue;
            String fileName = id.substring("file/".length());
            Path path = packDirectory.resolve(fileName).normalize();
            if (!path.startsWith(packDirectory.normalize())) continue;
            try {
                String hash = InertiaAntiCheat.sha256(path);
                if (Files.isRegularFile(path)) FILES_BY_HASH.put(hash, path);
                JsonObject pack = new JsonObject();
                pack.addProperty("name", fileName);
                pack.addProperty("hash", hash);
                packs.add(pack);
            } catch (IOException e) {
                JsonObject pack = new JsonObject();
                pack.addProperty("name", fileName);
                pack.addProperty("hash", "");
                packs.add(pack);
                InertiaAntiCheat.LOGGER.warn("Could not hash selected resource pack {}", path, e);
            }
        }
        return packs;
    }

    private static void answerChallenges(String json, net.fabricmc.fabric.api.networking.v1.PacketSender sender) throws IOException {
        JsonArray challenges = JsonParser.parseString(json).getAsJsonArray();
        JsonArray proofs = new JsonArray();
        for (JsonElement element : challenges) {
            JsonObject challenge = element.getAsJsonObject();
            String hash = challenge.get("hash").getAsString();
            Path path = FILES_BY_HASH.get(hash);
            if (path == null || !Files.isRegularFile(path)) continue;
            long offset = challenge.get("offset").getAsLong();
            int length = challenge.get("length").getAsInt();
            if (offset < 0 || length < 1 || length > 128 || offset + length > Files.size(path)) continue;
            byte[] bytes = new byte[length];
            try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
                file.seek(offset);
                file.readFully(bytes);
            }
            JsonObject proof = new JsonObject();
            proof.addProperty("token", challenge.get("token").getAsString());
            proof.addProperty("bytes", Base64.getEncoder().encodeToString(bytes));
            proofs.add(proof);
        }
        JsonObject response = new JsonObject();
        response.add("proofs", proofs);
        sender.sendPacket(new IacPayload(IacPayload.PROOF, GSON.toJson(response)));
    }

    private static void sendUploadChunk(String json, net.fabricmc.fabric.api.networking.v1.PacketSender sender) throws IOException {
        JsonObject request = JsonParser.parseString(json).getAsJsonObject();
        String hash = request.get("hash").getAsString();
        long offset = request.get("offset").getAsLong();
        int length = request.get("length").getAsInt();
        Path path = FILES_BY_HASH.get(hash);
        byte[] bytes = new byte[0];
        if (path != null && Files.isRegularFile(path) && offset >= 0 && length > 0 && length <= 192 * 1024 && offset + length <= Files.size(path)) {
            bytes = new byte[length];
            try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
                file.seek(offset);
                file.readFully(bytes);
            }
        }
        JsonObject response = new JsonObject();
        response.addProperty("hash", hash);
        response.addProperty("offset", offset);
        response.addProperty("bytes", Base64.getEncoder().encodeToString(bytes));
        sender.sendPacket(new IacPayload(IacPayload.UPLOAD_CHUNK, GSON.toJson(response)));
    }

    private static String selectedLanguage() {
        if (!languageOverride.equals("auto")) return languageOverride;
        String language = Minecraft.getInstance().options.languageCode.toLowerCase(Locale.ROOT).replace('-', '_');
        return language.equals("pl_pl") ? "pl_pl" : "en_us";
    }
}
