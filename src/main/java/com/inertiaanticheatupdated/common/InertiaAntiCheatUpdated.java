package com.inertiaanticheatupdated.common;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import com.inertiaanticheatupdated.protocol.IacPayload;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Comparator;

public final class InertiaAntiCheatUpdated implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("InertiaAntiCheatUpdated");
    public static final Path CONFIG_DIR = FabricLoader.getInstance().getConfigDir().resolve("inertia-anti-cheat-updated");

    @Override
    public void onInitialize() {
        try {
            Files.createDirectories(CONFIG_DIR);
        } catch (IOException e) {
            throw new IllegalStateException("Could not create InertiaAntiCheatUpdated config directory", e);
        }
        PayloadTypeRegistry.clientboundConfiguration().registerLarge(IacPayload.TYPE, IacPayload.CODEC, 2_000_000);
        PayloadTypeRegistry.serverboundConfiguration().registerLarge(IacPayload.TYPE, IacPayload.CODEC, 2_000_000);
        LOGGER.info("InertiaAntiCheatUpdated initialized");
    }

    public static String sha256(Path path) throws IOException {
        MessageDigest digest = sha256Digest();
        if (Files.isRegularFile(path)) {
            try (InputStream input = Files.newInputStream(path)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (read > 0) digest.update(buffer, 0, read);
                }
            }
        } else if (Files.isDirectory(path)) {
            try (var files = Files.walk(path)) {
                for (Path child : files.filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(p -> path.relativize(p).toString().replace('\\', '/'))).toList()) {
                    byte[] name = path.relativize(child).toString().replace('\\', '/').getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    digest.update(java.nio.ByteBuffer.allocate(4).putInt(name.length).array());
                    digest.update(name);
                    digest.update(java.nio.ByteBuffer.allocate(8).putLong(Files.size(child)).array());
                    try (InputStream input = Files.newInputStream(child)) {
                        byte[] buffer = new byte[64 * 1024];
                        int read;
                        while ((read = input.read(buffer)) >= 0) {
                            if (read > 0) digest.update(buffer, 0, read);
                        }
                    }
                }
            }
        } else {
            throw new IOException("Not a readable file or directory: " + path);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
