package com.etcos.push.net;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;

/**
 * 26.2 网络层：CustomPacketPayload 封装。
 * <p>协议内容（握手 / 清单 / 分块 / ACK）不变，只是换成 26.2 的 payload + StreamCodec 机制。</p>
 */
public final class Payloads {

    private Payloads() {
    }

    private static Identifier channel(String path) {
        return Identifier.fromNamespaceAndPath("etcos", path);
    }

    /** 服务端模组清单条目（modId 供客户端做依赖兼容预检） */
    public record ModEntry(String name, long size, String sha, String modId) {
    }

    /** 客户端本地模组条目（modId + 版本供服务端做依赖兼容判断） */
    public record ClientMod(String name, String sha, String modId, String modVersion) {
    }

    // ------------------------------------------------------------------
    // 服务端 -> 客户端
 // ------------------------------------------------------------------

    public record Hello(int protocol, String mcVersion, long sessionId, int modCount) implements CustomPacketPayload {
        public static final Type<Hello> TYPE = new Type<>(channel("s2c/hello"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Hello> CODEC = StreamCodec.ofMember(
                (p, buf) -> {
                    buf.writeVarInt(p.protocol());
                    buf.writeUtf(p.mcVersion(), 64);
                    buf.writeLong(p.sessionId());
                    buf.writeVarInt(p.modCount());
                },
                buf -> new Hello(buf.readVarInt(), buf.readUtf(64), buf.readLong(), buf.readVarInt()));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record Manifest(List<ModEntry> entries) implements CustomPacketPayload {
        public static final Type<Manifest> TYPE = new Type<>(channel("s2c/manifest"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Manifest> CODEC = StreamCodec.ofMember(
                (p, buf) -> {
                    buf.writeVarInt(p.entries().size());
                    for (ModEntry e : p.entries()) {
                        buf.writeUtf(e.name(), 255);
                        buf.writeLong(e.size());
                        buf.writeUtf(e.sha(), 64);
                        buf.writeUtf(e.modId() == null ? "" : e.modId(), 128);
                    }
                },
                buf -> {
                    int count = Math.max(0, Math.min(buf.readVarInt(), 8192));
                    List<ModEntry> list = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        String name = buf.readUtf(255);
                        long size = buf.readLong();
                        String sha = buf.readUtf(64);
                        String modId = buf.readUtf(128);
                        list.add(new ModEntry(name, size, sha, modId));
                    }
                    return new Manifest(List.copyOf(list));
                });

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record FileStart(int id, String name, long size, String sha) implements CustomPacketPayload {
        public static final Type<FileStart> TYPE = new Type<>(channel("s2c/file_start"));
        public static final StreamCodec<RegistryFriendlyByteBuf, FileStart> CODEC = StreamCodec.ofMember(
                (p, buf) -> {
                    buf.writeVarInt(p.id());
                    buf.writeUtf(p.name(), 255);
                    buf.writeLong(p.size());
                    buf.writeUtf(p.sha(), 64);
                },
                buf -> new FileStart(buf.readVarInt(), buf.readUtf(255), buf.readLong(), buf.readUtf(64)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record Chunk(int id, long offset, byte[] data) implements CustomPacketPayload {
        public static final Type<Chunk> TYPE = new Type<>(channel("s2c/chunk"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Chunk> CODEC = StreamCodec.ofMember(
                (p, buf) -> {
                    buf.writeVarInt(p.id());
                    buf.writeLong(p.offset());
                    buf.writeByteArray(p.data());
                },
                buf -> new Chunk(buf.readVarInt(), buf.readLong(),
                        buf.readByteArray(Protocol.CHUNK_SIZE + 32)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record Done(int count, long total) implements CustomPacketPayload {
        public static final Type<Done> TYPE = new Type<>(channel("s2c/done"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Done> CODEC = StreamCodec.ofMember(
                (p, buf) -> {
                    buf.writeVarInt(p.count());
                    buf.writeLong(p.total());
                },
                buf -> new Done(buf.readVarInt(), buf.readLong()));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record Status(String code, String message) implements CustomPacketPayload {
        public static final Type<Status> TYPE = new Type<>(channel("s2c/status"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Status> CODEC = StreamCodec.ofMember(
                (p, buf) -> {
                    buf.writeUtf(p.code(), 64);
                    buf.writeUtf(p.message(), 512);
                },
                buf -> new Status(buf.readUtf(64), buf.readUtf(512)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    // ------------------------------------------------------------------
    // 客户端 -> 服务端
    // ------------------------------------------------------------------

    public record Info(String mcVersion, int protocol, int javaVersion, String loaderVersion,
                       List<ClientMod> mods) implements CustomPacketPayload {
        public static final Type<Info> TYPE = new Type<>(channel("c2s/info"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Info> CODEC = StreamCodec.ofMember(
                (p, buf) -> {
                    buf.writeUtf(p.mcVersion(), 64);
                    buf.writeVarInt(p.protocol());
                    buf.writeVarInt(p.javaVersion());
                    buf.writeUtf(p.loaderVersion() == null ? "" : p.loaderVersion(), 64);
                    buf.writeVarInt(p.mods().size());
                    for (ClientMod m : p.mods()) {
                        buf.writeUtf(m.name(), 255);
                        buf.writeUtf(m.sha(), 64);
                        buf.writeUtf(m.modId() == null ? "" : m.modId(), 128);
                        buf.writeUtf(m.modVersion() == null ? "" : m.modVersion(), 64);
                    }
                },
                buf -> {
                    String mc = buf.readUtf(64);
                    int proto = buf.readVarInt();
                    int javaVer = buf.readVarInt();
                    String loader = buf.readUtf(64);
                    int count = Math.max(0, Math.min(buf.readVarInt(), 8192));
                    List<ClientMod> list = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        String name = buf.readUtf(255);
                        String sha = buf.readUtf(64);
                        String modId = buf.readUtf(128);
                        String modVer = buf.readUtf(64);
                        list.add(new ClientMod(name, sha, modId, modVer));
                    }
                    return new Info(mc, proto, javaVer, loader, List.copyOf(list));
                });

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record Ack(int id, long acked) implements CustomPacketPayload {
        public static final Type<Ack> TYPE = new Type<>(channel("c2s/ack"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Ack> CODEC = StreamCodec.ofMember(
                (p, buf) -> {
                    buf.writeVarInt(p.id());
                    buf.writeLong(p.acked());
                },
                buf -> new Ack(buf.readVarInt(), buf.readLong()));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record Result(boolean ok, String message) implements CustomPacketPayload {
        public static final Type<Result> TYPE = new Type<>(channel("c2s/result"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Result> CODEC = StreamCodec.ofMember(
                (p, buf) -> {
                    buf.writeBoolean(p.ok());
                    buf.writeUtf(p.message(), 512);
                },
                buf -> new Result(buf.readBoolean(), buf.readUtf(512)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** 双向通道注册，必须在任何收发之前完成。 */
    public static void register() {
        PayloadTypeRegistry.clientboundPlay().register(Hello.TYPE, Hello.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Manifest.TYPE, Manifest.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(FileStart.TYPE, FileStart.CODEC);
        PayloadTypeRegistry.clientboundPlay().registerLarge(Chunk.TYPE, Chunk.CODEC, Protocol.CHUNK_SIZE + 64);
        PayloadTypeRegistry.clientboundPlay().register(Done.TYPE, Done.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Status.TYPE, Status.CODEC);

        PayloadTypeRegistry.serverboundPlay().register(Info.TYPE, Info.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(Ack.TYPE, Ack.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(Result.TYPE, Result.CODEC);
    }
}
