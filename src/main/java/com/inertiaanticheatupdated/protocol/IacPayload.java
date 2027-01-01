package com.inertiaanticheatupdated.protocol;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

public record IacPayload(int kind, String data) implements CustomPacketPayload {
    public static final int REQUEST = 0;
    public static final int INVENTORY = 1;
    public static final int CHALLENGE = 2;
    public static final int PROOF = 3;
    public static final int UPLOAD_REQUEST = 4;
    public static final int UPLOAD_CHUNK = 5;
    public static final int MAX_TEXT = 1_000_000;

    public static final Type<IacPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("inertia-anti-cheat-updated", "config_check"));
    public static final StreamCodec<FriendlyByteBuf, IacPayload> CODEC = StreamCodec.of(
            (buf, payload) -> {
                buf.writeVarInt(payload.kind());
                buf.writeUtf(payload.data(), MAX_TEXT);
            },
            buf -> new IacPayload(buf.readVarInt(), buf.readUtf(MAX_TEXT))
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
