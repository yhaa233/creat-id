package com.dianzhong.creatid;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 独立多人服务器同步通道：
 * 拥有 OP 权限（permission level >= 2）的客户端在本地完成 JEI 对比后，将差异补丁分片 GZIP 压缩同步给服务端，
 * 服务端安全合并进 {@link RecipeIndex} 并持久化到 {@code config/creat_id/jei_overrides.tsv}。
 */
public final class JeiOverridesNetwork {
    private static final int CHUNK_SIZE = 24 * 1024;
    private static final int MAX_CHUNKS = 256;
    private static final AtomicInteger STREAM_ID = new AtomicInteger(1);

    private static final class IncomingStream {
        final int streamId;
        final byte[][] chunks;
        int received;

        IncomingStream(int streamId, int totalChunks) {
            this.streamId = streamId;
            this.chunks = new byte[totalChunks][];
        }
    }

    private static final Map<UUID, IncomingStream> INCOMING = new ConcurrentHashMap<>();

    private JeiOverridesNetwork() {
    }

    public record JeiOverridesSyncPayload(int streamId, int chunkIndex, int totalChunks, byte[] data)
            implements CustomPacketPayload {
        public static final Type<JeiOverridesSyncPayload> TYPE =
                new Type<>(ResourceLocation.fromNamespaceAndPath(CreatId.MODID, "jei_overrides_sync"));

        public static final StreamCodec<FriendlyByteBuf, JeiOverridesSyncPayload> STREAM_CODEC =
                StreamCodec.of(
                        (buf, payload) -> {
                            buf.writeVarInt(payload.streamId());
                            buf.writeVarInt(payload.chunkIndex());
                            buf.writeVarInt(payload.totalChunks());
                            buf.writeByteArray(payload.data());
                        },
                        buf -> new JeiOverridesSyncPayload(
                                buf.readVarInt(),
                                buf.readVarInt(),
                                buf.readVarInt(),
                                buf.readByteArray(CHUNK_SIZE + 1024)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public static void registerPayloads(RegisterPayloadHandlersEvent event) {
        event.registrar("1")
                .optional()
                .playToServer(
                        JeiOverridesSyncPayload.TYPE,
                        JeiOverridesSyncPayload.STREAM_CODEC,
                        JeiOverridesNetwork::handleOnServer);
    }

    /** 客户端调用：将 JEI 差异补丁分片发送给独立服务器。 */
    public static void sendToServer(Map<String, JeiRecipeMerge.JeiPatch> patches) {
        if (patches == null || patches.isEmpty()) {
            return;
        }
        try {
            byte[] compressed = JeiRecipeMerge.compressOverrides(patches);
            if (compressed.length == 0) {
                return;
            }
            int totalChunks = (compressed.length + CHUNK_SIZE - 1) / CHUNK_SIZE;
            if (totalChunks > MAX_CHUNKS) {
                CreatId.LOGGER.warn("JEI overrides payload too large to sync ({} chunks > {}); copy {} to server manually",
                        totalChunks, MAX_CHUNKS, JeiRecipeMerge.OVERRIDE_FILE);
                return;
            }
            int streamId = STREAM_ID.getAndIncrement();
            for (int i = 0; i < totalChunks; i++) {
                int start = i * CHUNK_SIZE;
                int end = Math.min(compressed.length, start + CHUNK_SIZE);
                byte[] slice = Arrays.copyOfRange(compressed, start, end);
                PacketDistributor.sendToServer(new JeiOverridesSyncPayload(streamId, i, totalChunks, slice));
            }
            CreatId.LOGGER.info("Sent {} JEI recipe overrides to server ({} bytes, {} chunks)",
                    patches.size(), compressed.length, totalChunks);
        } catch (Throwable t) {
            CreatId.LOGGER.warn("Failed to send JEI recipe overrides to server", t);
        }
    }

    private static void handleOnServer(JeiOverridesSyncPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)) {
                return;
            }
            if (!player.hasPermissions(2)) {
                CreatId.LOGGER.debug("Ignored JEI override sync from non-OP player {}", player.getGameProfile().getName());
                return;
            }
            int total = payload.totalChunks();
            int idx = payload.chunkIndex();
            if (total <= 0 || total > MAX_CHUNKS || idx < 0 || idx >= total || payload.data() == null) {
                return;
            }
            UUID uuid = player.getUUID();
            IncomingStream stream = INCOMING.compute(uuid, (k, existing) -> {
                if (existing == null || existing.streamId != payload.streamId() || existing.chunks.length != total) {
                    return new IncomingStream(payload.streamId(), total);
                }
                return existing;
            });
            synchronized (stream) {
                if (stream.chunks[idx] == null) {
                    stream.received++;
                }
                stream.chunks[idx] = payload.data();
                if (stream.received < total) {
                    return;
                }
                INCOMING.remove(uuid, stream);
            }
            try {
                ByteArrayOutputStream merged = new ByteArrayOutputStream();
                for (byte[] chunk : stream.chunks) {
                    if (chunk != null && chunk.length > 0) {
                        merged.write(chunk);
                    }
                }
                Map<String, JeiRecipeMerge.JeiPatch> patches =
                        JeiRecipeMerge.decompressOverrides(merged.toByteArray());
                if (patches.isEmpty()) {
                    return;
                }
                RecipeIndex.ensure(player.getServer());
                int applied = RecipeIndex.applyJeiPatches(
                        patches, "op-client:" + player.getGameProfile().getName(), true);
                CreatId.LOGGER.info("Applied {} JEI recipe overrides synced from OP client {} (total patches: {})",
                        applied, player.getGameProfile().getName(), patches.size());
            } catch (Throwable t) {
                CreatId.LOGGER.warn("Failed to process JEI recipe overrides from {}",
                        player.getGameProfile().getName(), t);
            }
        });
    }

    public static void clearServerStreams() {
        INCOMING.clear();
    }
}
