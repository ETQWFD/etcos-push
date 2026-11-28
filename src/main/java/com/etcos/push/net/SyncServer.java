package com.etcos.push.net;

import com.etcos.push.Etcos;
import com.etcos.push.config.EtcosConfig;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.BossEvent;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 服务端推送核心（26.2 payload 版）。
 * <p>玩家加入 -> 握手（版本校验）-> 客户端上报本地模组指纹 -> 差量清单
 * -> 16KB 分块 + ACK 流控推送 -> 客户端落盘校验 -> 重启生效。</p>
 */
public final class SyncServer {

    private static final Map<UUID, Session> SESSIONS = new HashMap<>();
    private static final Map<String, ModFile> CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<String> REPORTED_BLOCKED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 上一次轮询到的权限等级，用于 /op、/deop 后 0.5 秒内触发推送或停止。 */
    private static final Map<UUID, Integer> LAST_OP_LEVELS = new java.util.concurrent.ConcurrentHashMap<>();

    private static final long HANDSHAKE_TIMEOUT_MS = 45_000L;
    private static final long IDLE_TIMEOUT_MS = 120_000L;

    private SyncServer() {
    }

    // ------------------------------------------------------------------
    // 注册
    // ------------------------------------------------------------------

    public static void register() {
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                server.execute(() -> onJoin(handler.getPlayer())));

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            Session s = SESSIONS.remove(handler.getPlayer().getUUID());
            if (s != null) {
                s.close();
            }
            LAST_OP_LEVELS.remove(handler.getPlayer().getUUID());
        });

        ServerPlayNetworking.registerGlobalReceiver(Payloads.Info.TYPE, (payload, ctx) ->
                ctx.server().execute(() -> onClientInfo(ctx.player(), payload)));

        ServerPlayNetworking.registerGlobalReceiver(Payloads.Ack.TYPE, (payload, ctx) ->
                ctx.server().execute(() -> onAck(ctx.player(), payload.id(), payload.acked())));

        ServerPlayNetworking.registerGlobalReceiver(Payloads.Result.TYPE, (payload, ctx) ->
                ctx.server().execute(() -> onResult(ctx.player(), payload.ok(), payload.message())));

        ServerTickEvents.END_SERVER_TICK.register(SyncServer::tick);

        // 开服后后台预热哈希，避免首个玩家进来时卡主线程
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            Thread warm = new Thread(() -> {
                List<ModFile> mods = scanMods();
                int opOnly = 0;
                List<String> opOnlyNames = new ArrayList<>();
                for (ModFile file : mods) {
                    if (file.opOnly) {
                        opOnly++;
                        opOnlyNames.add(file.modId + " (" + file.name + ")");
                    }
                }
                Etcos.LOGGER.info("[ETCOS] 模组扫描预热完成：{} 个可推送模组，其中 OP 专属 {} 个 {}",
                        mods.size(), opOnly, opOnlyNames);
            }, "ETCOS-Prewarm");
            warm.setDaemon(true);
            warm.start();
        });
    }

    // ------------------------------------------------------------------
    // 玩家加入 / 握手
    // ------------------------------------------------------------------

    public static void onJoin(ServerPlayer player) {
        EtcosConfig cfg = EtcosConfig.get();
        LAST_OP_LEVELS.put(player.getUUID(), opLevel(player));
        if (!cfg.enabled || !cfg.modSync) {
            return;
        }

        if (cfg.bedrockSkip && isBedrockPlayer(player)) {
            Etcos.LOGGER.info("[ETCOS] {} 是基岩版/互通玩家，跳过推送", player.getName().getString());
            sendStatus(player, "BEDROCK_SKIP", "基岩版/互通玩家不参与模组推送");
            return;
        }

        Session stale = SESSIONS.remove(player.getUUID());
        if (stale != null) {
            // 上一次会话可能中断残留（boss bar / 半成品状态），先清理再开新会话
            stale.close();
        }
        Session session = new Session(player.getUUID(), player, System.nanoTime());
        SESSIONS.put(player.getUUID(), session);

        int modCount = scanMods().size();
        send(player, new Payloads.Hello(
                Protocol.VERSION,
                SharedConstants.getCurrentVersion().name(),
                session.sessionId,
                modCount));

        Etcos.LOGGER.info("[ETCOS] 已向 Java 玩家 {} 发起模组同步握手", player.getName().getString());
    }

    public static void requestResync(ServerPlayer player) {
        Session old = SESSIONS.remove(player.getUUID());
        if (old != null) {
            old.close();
        }
        onJoin(player);
    }

    private static void onClientInfo(ServerPlayer player, Payloads.Info info) {
        Session session = SESSIONS.get(player.getUUID());
        if (session == null) {
            return;
        }
        session.touch();

        EtcosConfig cfg = EtcosConfig.get();
        String serverMc = SharedConstants.getCurrentVersion().name();

        if (info.protocol() != Protocol.VERSION) {
            fail(session, "客户端 ETCOS 协议过旧（v" + info.protocol() + "，服务端 v"
                    + Protocol.VERSION + "），请把客户端 ETCOS 更新到 " + Protocol.VERSION_LABEL);
            return;
        }
        if (cfg.versionStrict && !serverMc.equalsIgnoreCase(info.mcVersion())) {
            fail(session, "版本不匹配：客户端 " + info.mcVersion() + " / 服务端 " + serverMc);
            return;
        }

        Set<String> clientHashes = new HashSet<>();
        Set<String> clientIds = new HashSet<>();
        for (Payloads.ClientMod mod : info.mods()) {
            if (mod.sha() != null && !mod.sha().isEmpty()) {
                clientHashes.add(mod.sha().toLowerCase(Locale.ROOT));
            }
            if (mod.modId() != null && !mod.modId().isBlank()) {
                clientIds.add(mod.modId().toLowerCase(Locale.ROOT));
            }
        }

        List<ModFile> all = scanMods();
        boolean op = opLevel(player) >= cfg.opOnlyMinLevel;
        long maxBytes = (long) cfg.maxFileSizeMb * 1024L * 1024L;

        // 第一阶段：缺失 + 尺寸 + MC/Loader/Java 版本兼容
        List<ModFile> candidates = new ArrayList<>();
        int skippedSize = 0;
        for (ModFile file : all) {
            if (file.opOnly && !op) {
                // OP 专属模组（默认 registrationlist）绝不向普通玩家下发
                continue;
            }
            if (file.size > maxBytes) {
                if (REPORTED_BLOCKED.add("size:" + file.name)) {
                    Etcos.LOGGER.warn("[ETCOS] 跳过超大模组 {}（{} MB）", file.name, file.size / 1024L / 1024L);
                }
                skippedSize++;
                continue;
            }
            if (clientHashes.contains(file.sha)) {
                // 客户端已有完全相同的 jar：跳过，不重复推送
                continue;
            }
            String versionReason = versionCompatReason(file, info, serverMc);
            if (versionReason != null) {
                if (REPORTED_BLOCKED.add("ver:" + file.name + ':' + versionReason)) {
                    Etcos.LOGGER.warn("[ETCOS] 跳过与客户端版本不兼容的模组 {}：{}", file.name, versionReason);
                }
                skippedSize++;
                continue;
            }
            candidates.add(file);
        }

        // 第二阶段：模组依赖闭包。可用集合 = 客户端已有 ∪ 本次将推送的模组 id，
        // 迭代剔除依赖无法满足的模组（含依赖链、循环依赖处理）。
        Set<String> available = new HashSet<>(clientIds);
        for (ModFile f : candidates) {
            if (f.modId != null && !f.modId.isBlank()) {
                available.add(f.modId.toLowerCase(Locale.ROOT));
            }
        }
        boolean changed = true;
        int skippedDep = 0;
        while (changed) {
            changed = false;
            for (java.util.Iterator<ModFile> it = candidates.iterator(); it.hasNext(); ) {
                ModFile f = it.next();
                String reason = depCompatReason(f, available);
                if (reason != null) {
                    it.remove();
                    changed = true;
                    skippedDep++;
                    if (REPORTED_BLOCKED.add("dep:" + f.name + ':' + reason)) {
                        Etcos.LOGGER.warn("[ETCOS] 跳过客户端不兼容的模组 {}：{}", f.name, reason);
                    }
                }
            }
        }

        List<ModFile> queue = candidates;
        long total = 0L;
        for (ModFile file : queue) {
            total += file.size;
        }
        int skipped = skippedSize + skippedDep;

        session.queue = queue;
        session.totalBytes = total;

        if (queue.isEmpty()) {
            if (skipped > 0) {
                sendStatus(player, "UP_TO_DATE",
                        "客户端模组已与服务端一致（另有 " + skipped + " 个不兼容/超大模组已跳过）");
                Etcos.LOGGER.info("[ETCOS] {} 无需推送（已是最新），跳过 {} 个不兼容或超大模组",
                        player.getName().getString(), skipped);
            } else {
                sendStatus(player, "UP_TO_DATE", "客户端模组已与服务端一致");
                Etcos.LOGGER.info("[ETCOS] {} 无需推送（已是最新）", player.getName().getString());
            }
            SESSIONS.remove(player.getUUID());
            session.close();
            return;
        }

        if (skipped > 0) {
            sendStatus(player, "SKIPPED",
                    "已跳过 " + skipped + " 个与客户端不兼容或超大的模组（详见服务端日志）");
        }

        sendManifest(session);

        session.started = true;
        session.bar = new ServerBossEvent(
                player.getUUID(),
                Component.literal("ETCOS · 模组同步"),
                BossEvent.BossBarColor.BLUE,
                BossEvent.BossBarOverlay.PROGRESS);
        session.bar.setProgress(0.0f);
        session.bar.addPlayer(player);

        Etcos.LOGGER.info("[ETCOS] {} 需要同步 {} 个模组，共 {} 字节",
                player.getName().getString(), queue.size(), total);
        pump(session);
    }

    // ------------------------------------------------------------------
    // 推送
    // ------------------------------------------------------------------

    private static void pump(Session s) {
        if (!s.started || s.finished || s.queue.isEmpty()) {
            return;
        }

        int budget = Math.max(1, EtcosConfig.get().chunksPerTick);
        while (budget-- > 0) {
            if (s.fileId >= s.queue.size()) {
                complete(s);
                return;
            }

            ModFile file = s.queue.get(s.fileId);
            if (s.data == null) {
                try {
                    s.data = Files.readAllBytes(file.path);
                } catch (IOException e) {
                    abort(s, "服务端读取模组失败：" + file.name);
                    return;
                }
                sendFileStart(s, file);
            }

            if (s.fileSent >= file.size && s.fileAcked >= file.size) {
                s.fileId++;
                s.data = null;
                s.fileSent = 0L;
                s.fileAcked = 0L;
                continue;
            }

            if (s.fileSent - s.fileAcked >= Protocol.WINDOW) {
                return;
            }

            int len = (int) Math.min(Protocol.CHUNK_SIZE, file.size - s.fileSent);
            if (len <= 0) {
                return;
            }

            byte[] chunk = new byte[len];
            System.arraycopy(s.data, (int) s.fileSent, chunk, 0, len);
            send(s.player, new Payloads.Chunk(s.fileId, s.fileSent, chunk));

            s.fileSent += len;
            s.sentBytes += len;
            s.speedWindowBytes += len;
            s.touch();
        }

        updateBar(s);
    }

    private static void sendManifest(Session s) {
        List<Payloads.ModEntry> entries = new ArrayList<>(s.queue.size());
        for (ModFile file : s.queue) {
            entries.add(new Payloads.ModEntry(file.name, file.size, file.sha,
                    file.modId == null ? "" : file.modId));
        }
        send(s.player, new Payloads.Manifest(List.copyOf(entries)));
    }

    private static void sendFileStart(Session s, ModFile file) {
        send(s.player, new Payloads.FileStart(s.fileId, file.name, file.size, file.sha));
    }

    private static void updateBar(Session s) {
        if (s.bar == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (s.speedWindowStart == 0L) {
            s.speedWindowStart = now;
        }
        long elapsed = now - s.speedWindowStart;
        if (elapsed >= 500L) {
            double instant = s.speedWindowBytes * 1000.0 / (double) elapsed;
            s.bytesPerSec = s.bytesPerSec <= 0.0 ? instant : s.bytesPerSec * 0.55 + instant * 0.45;
            s.speedWindowStart = now;
            s.speedWindowBytes = 0L;
        }
        if (!s.finished && now - s.lastBarUpdate < 250L) {
            return;
        }
        s.lastBarUpdate = now;

        float progress = s.totalBytes <= 0L ? 1.0f : (float) ((double) s.sentBytes / (double) s.totalBytes);
        progress = Math.min(1.0f, Math.max(0.0f, progress));
        s.bar.setProgress(progress);

        StringBuilder name = new StringBuilder("ETCOS · 模组同步 ")
                .append(Math.min(s.fileId, s.queue.size())).append('/').append(s.queue.size())
                .append(" · ").append((int) (progress * 100)).append('%');
        if (s.finished) {
            name.append(" · 等待客户端校验");
        } else if (s.bytesPerSec >= 1024.0) {
            name.append(" · ").append(formatSpeed(s.bytesPerSec));
            long remaining = Math.max(0L, s.totalBytes - s.sentBytes);
            long eta = (long) (remaining / s.bytesPerSec);
            if (eta <= 0L) {
                name.append(" · 即将完成");
            } else if (eta < 60L) {
                name.append(" · 剩余 ").append(eta).append(" 秒");
            } else {
                name.append(" · 剩余 ").append(eta / 60L).append(" 分").append(eta % 60L).append(" 秒");
            }
        } else {
            name.append(" · 计算速度中…");
        }
        s.bar.setName(Component.literal(name.toString()));
    }

    private static String formatSpeed(double bytesPerSec) {
        if (bytesPerSec >= 1024.0 * 1024.0) {
            return String.format(Locale.ROOT, "%.1f MB/s", bytesPerSec / 1024.0 / 1024.0);
        }
        return String.format(Locale.ROOT, "%.0f KB/s", bytesPerSec / 1024.0);
    }

    private static void complete(Session s) {
        if (s.finished) {
            return;
        }
        s.finished = true;
        s.sentBytes = s.totalBytes;

        if (s.bar != null) {
            s.bar.setProgress(1.0f);
            s.bar.setName(Component.literal("ETCOS · 已推送 " + s.queue.size() + " 个模组，等待客户端校验"));
            // 客户端校验 + 落盘大文件可能耗时较长，留足回执时间
            s.cleanupAt = System.currentTimeMillis() + 120_000L;
        }

        send(s.player, new Payloads.Done(s.queue.size(), s.totalBytes));

        Etcos.LOGGER.info("[ETCOS] 已向 {} 推送 {} 个模组（{} 字节），等待客户端结果",
                s.player.getName().getString(), s.queue.size(), s.totalBytes);
    }

    // ------------------------------------------------------------------
    // 客户端回执
    // ------------------------------------------------------------------

    private static void onAck(ServerPlayer player, int fileId, long acked) {
        Session s = SESSIONS.get(player.getUUID());
        if (s == null || !s.started || s.finished) {
            return;
        }
        if (fileId < 0 || fileId >= s.queue.size() || fileId != s.fileId) {
            return;
        }
        long size = s.queue.get(fileId).size;
        s.fileAcked = Math.max(s.fileAcked, Math.min(acked, size));
        s.touch();
        pump(s);
    }

    private static void onResult(ServerPlayer player, boolean ok, String message) {
        Session s = SESSIONS.get(player.getUUID());
        if (s != null) {
            if (s.bar != null) {
                s.bar.removeAllPlayers();
                s.bar.setVisible(false);
            }
            SESSIONS.remove(player.getUUID());
        }
        if (ok) {
            Etcos.LOGGER.info("[ETCOS] {} 模组同步成功：{}", player.getName().getString(), message);
        } else {
            Etcos.LOGGER.warn("[ETCOS] {} 模组同步失败：{}", player.getName().getString(), message);
        }
    }

    /**
     * 每 opCheckIntervalTicks 检查一次在线玩家权限。
     * 玩家刚获得 OP：立刻重新握手，把 registrationlist 等 OP 专属模组推给他。
     * 玩家失去 OP：立刻关闭进行中的推送会话，不再向非 OP 下发管理模组。
     */
    private static void checkOpChanges(MinecraftServer server) {
        EtcosConfig cfg = EtcosConfig.get();
        if (!cfg.enabled || !cfg.modSync || !cfg.opOnlyPush) {
            return;
        }
        int interval = Math.max(1, cfg.opCheckIntervalTicks);
        if (server.getTickCount() % interval != 0) {
            return;
        }

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            int level = opLevel(player);
            Integer previous = LAST_OP_LEVELS.put(player.getUUID(), level);
            if (previous == null) {
                continue;
            }
            boolean wasOp = previous >= cfg.opOnlyMinLevel;
            boolean isOp = level >= cfg.opOnlyMinLevel;
            if (!wasOp && isOp) {
                if (ServerPlayNetworking.canSend(player, Payloads.Hello.TYPE)) {
                    Etcos.LOGGER.info("[ETCOS] {} 获得管理权限（level {}），立即重推 OP 专属模组",
                            player.getName().getString(), level);
                    requestResync(player);
                } else {
                    Etcos.LOGGER.debug("[ETCOS] {} 获得管理权限，但客户端未安装 ETCOS，等待其安装",
                            player.getName().getString());
                }
            } else if (wasOp && !isOp) {
                Session session = SESSIONS.remove(player.getUUID());
                if (session != null) {
                    session.close();
                }
                Etcos.LOGGER.info("[ETCOS] {} 失去管理权限（level {}），已停止 OP 专属推送",
                        player.getName().getString(), level);
            }
        }
    }

    private static int opLevel(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) {
            return 0;
        }
        return server.getProfilePermissions(new NameAndId(player.getGameProfile())).level().id();
    }

    // ------------------------------------------------------------------
    // tick：超时与补推
    // ------------------------------------------------------------------

    private static void tick(MinecraftServer server) {
        checkOpChanges(server);
        long now = System.currentTimeMillis();
        for (Session s : new ArrayList<>(SESSIONS.values())) {
            if (s.cleanupAt > 0L && now >= s.cleanupAt) {
                s.close();
                SESSIONS.remove(s.uuid);
                continue;
            }
            if (!s.started) {
                if (now - s.createdAt > HANDSHAKE_TIMEOUT_MS) {
                    Etcos.LOGGER.info("[ETCOS] {} 未响应握手（可能未安装 ETCOS 客户端），已超时",
                            s.player.getName().getString());
                    sendStatus(s.player, "NO_CLIENT", "客户端未安装 ETCOS 推送模组");
                    s.close();
                    SESSIONS.remove(s.uuid);
                }
                continue;
            }
            if (now - s.lastActivity > IDLE_TIMEOUT_MS) {
                abort(s, "客户端长时间无响应");
                continue;
            }
            if (!s.finished) {
                pump(s);
            }
            updateBar(s);
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static void fail(Session s, String reason) {
        Etcos.LOGGER.warn("[ETCOS] 拒绝向 {} 推送：{}", s.player.getName().getString(), reason);
        sendStatus(s.player, "VERSION_MISMATCH", reason);
        s.close();
        SESSIONS.remove(s.uuid);
    }

    private static void abort(Session s, String reason) {
        Etcos.LOGGER.warn("[ETCOS] 中止向 {} 的推送：{}", s.player.getName().getString(), reason);
        sendStatus(s.player, "ABORTED", reason);
        s.close();
        SESSIONS.remove(s.uuid);
    }

    private static void sendStatus(ServerPlayer player, String code, String message) {
        send(player, new Payloads.Status(code, message));
    }

    private static void send(ServerPlayer player, net.minecraft.network.protocol.common.custom.CustomPacketPayload payload) {
        try {
            ServerPlayNetworking.send(player, payload);
        } catch (Exception e) {
            Etcos.LOGGER.debug("[ETCOS] 发送 {} 失败：{}", payload.type().id(), e.toString());
        }
    }

    private static boolean isBedrockPlayer(ServerPlayer player) {
        UUID uuid = player.getUUID();
        String name = player.getGameProfile().name();
        // Floodgate 基岩版玩家：UUID 以 00000000-0000-0000-0009 开头；名字以 . 前缀
        return uuid.toString().startsWith("00000000-0000-0000-0009") || name.startsWith(".");
    }

    /**
     * MC / Fabric Loader / Java 版本兼容检查（第一阶段）。
     * 返回 null 表示兼容，否则返回不兼容原因。
     */
    private static String versionCompatReason(ModFile file, Payloads.Info info, String serverMc) {
        for (java.util.Map.Entry<String, String> dep : file.depends.entrySet()) {
            String key = dep.getKey().toLowerCase(Locale.ROOT);
            String spec = dep.getValue();
            switch (key) {
                case "minecraft" -> {
                    String actual = info.mcVersion();
                    if (cfgVersionMismatch(spec, actual)) {
                        return "需要 Minecraft " + spec + "，客户端为 " + actual;
                    }
                }
                case "fabricloader" -> {
                    String actual = info.loaderVersion();
                    if (actual == null || actual.isBlank() || cfgVersionMismatch(spec, actual)) {
                        return "需要 Fabric Loader " + spec + "，客户端为 "
                                + (actual == null || actual.isBlank() ? "未知" : actual);
                    }
                }
                case "java" -> {
                    String actual = String.valueOf(info.javaVersion());
                    if (info.javaVersion() <= 0 || cfgVersionMismatch(spec, actual)) {
                        return "需要 Java " + spec + "，客户端为 Java " + actual;
                    }
                }
                default -> {
                    // 模组依赖在第二阶段闭包检查
                }
            }
        }
        // 服务端 MC 版本必须与客户端一致才可推送（versionStrict=false 时也做硬校验）
        if (!serverMc.equalsIgnoreCase(info.mcVersion())) {
            return "服务端 Minecraft " + serverMc + " 与客户端 " + info.mcVersion() + " 不一致";
        }
        return null;
    }

    /** 模组 id 依赖检查（第二阶段）：依赖必须已在客户端或本次推送集合中。 */
    private static String depCompatReason(ModFile file, Set<String> available) {
        for (String dep : file.depends.keySet()) {
            String key = dep.toLowerCase(Locale.ROOT);
            if (key.equals("minecraft") || key.equals("fabricloader") || key.equals("java")) {
                continue;
            }
            if (!available.contains(key)) {
                return "依赖 " + dep + " 客户端未安装且无法推送";
            }
        }
        return null;
    }

    private static boolean cfgVersionMismatch(String spec, String actual) {
        return !versionSatisfied(spec, actual);
    }

    /** 简化版 Fabric 版本谓词：支持 *、>= > <= < = != 与空格分隔的多条件 AND。 */
    static boolean versionSatisfied(String spec, String actual) {
        if (spec == null || spec.isBlank() || spec.equals("*")) {
            return true;
        }
        if (actual == null || actual.isBlank()) {
            return false;
        }
        String a = normalizeVersion(actual);
        for (String token : spec.trim().split("\\s+")) {
            if (token.isEmpty() || token.equals("*")) {
                continue;
            }
            StringBuilder op = new StringBuilder();
            int i = 0;
            while (i < token.length() && "!<>=~^".indexOf(token.charAt(i)) >= 0) {
                op.append(token.charAt(i));
                i++;
            }
            String want = normalizeVersion(token.substring(i));
            if (want.isEmpty() || want.equals("*")) {
                continue;
            }
            int c = compareVersions(a, want);
            boolean ok = switch (op.toString()) {
                case "", "=" -> c == 0;
                case ">" -> c > 0;
                case ">=" -> c >= 0;
                case "<" -> c < 0;
                case "<=" -> c <= 0;
                case "!=" -> c != 0;
                default -> c == 0;
            };
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeVersion(String v) {
        String out = v.trim();
        if (out.startsWith("v") && out.length() > 1 && Character.isDigit(out.charAt(1))) {
            out = out.substring(1);
        }
        int plus = out.indexOf('+');
        if (plus >= 0) {
            out = out.substring(0, plus);
        }
        return out;
    }

    private static int compareVersions(String a, String b) {
        String[] pa = a.split("[.\\-_]");
        String[] pb = b.split("[.\\-_]");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            String x = i < pa.length ? pa[i] : "0";
            String y = i < pb.length ? pb[i] : "0";
            long nx = parseLong(x);
            long ny = parseLong(y);
            int c;
            if (nx >= 0 && ny >= 0) {
                c = Long.compare(nx, ny);
            } else {
                c = x.compareTo(y);
            }
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.replaceAll("[^0-9]", ""));
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static List<ModFile> scanMods() {
        Path dir = FabricLoader.getInstance().getGameDir().resolve("mods");
        List<ModFile> result = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return result;
        }

        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return !name.startsWith(".") && name.toLowerCase(Locale.ROOT).endsWith(".jar");
                    })
                    .sorted()
                    .forEach(p -> {
                        try {
                            String name = p.getFileName().toString();
                            long size = Files.size(p);
                            long mtime = Files.getLastModifiedTime(p).toMillis();
                            ModFile cached = CACHE.get(name);
                            if (cached != null && cached.size == size && cached.mtime == mtime) {
                                result.add(cached);
                                return;
                            }
                            com.etcos.push.util.ModJar.Info info = com.etcos.push.util.ModJar.read(
                                    p,
                                    EtcosConfig.get().blockedModIdPrefixes,
                                    EtcosConfig.get().blockedJarKeywords,
                                    EtcosConfig.get().blockedClassPrefixes);
                            if (info == null || info.isServerOnly()) {
                                // 非 Fabric 模组或仅服务端模组：推给客户端会导致启动崩溃，直接跳过
                                return;
                            }
                            if (info.isBlocked()) {
                                if (REPORTED_BLOCKED.add(name)) {
                                    Etcos.LOGGER.warn("[ETCOS] 禁止推送模组 {}：{}", name, info.blockedReason());
                                }
                                return;
                            }
                            ModFile file = new ModFile(name, size, sha256(p), p, mtime,
                                    info.id(), info.version() == null ? "" : info.version(),
                                    EtcosConfig.get().isOpOnlyMod(info.id()),
                                    info.depends() == null
                                            ? java.util.Map.of() : info.depends());
                            CACHE.put(name, file);
                            result.add(file);
                        } catch (IOException e) {
                            Etcos.LOGGER.warn("[ETCOS] 读取模组失败：{}", e.toString());
                        }
                    });
        } catch (IOException e) {
            Etcos.LOGGER.warn("[ETCOS] 扫描 mods 目录失败：{}", e.toString());
        }

        return result;
    }

    private static String sha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 不可用", e);
        }
    }

    // ------------------------------------------------------------------
    // 数据
    // ------------------------------------------------------------------

    private record ModFile(String name, long size, String sha, Path path, long mtime,
                           String modId, String modVersion, boolean opOnly,
                           java.util.Map<String, String> depends) {
    }

    private static final class Session {
        final UUID uuid;
        final ServerPlayer player;
        final long sessionId;
        final long createdAt = System.currentTimeMillis();
        long lastActivity = System.currentTimeMillis();

        List<ModFile> queue = List.of();
        int fileId = 0;
        byte[] data;
        long fileSent;
        long fileAcked;
        long sentBytes;
        long totalBytes;
        boolean started;
        boolean finished;
        ServerBossEvent bar;
        long cleanupAt;
        long speedWindowStart;
        long speedWindowBytes;
        double bytesPerSec;
        long lastBarUpdate;

        Session(UUID uuid, ServerPlayer player, long sessionId) {
            this.uuid = uuid;
            this.player = player;
            this.sessionId = sessionId;
        }

        void touch() {
            this.lastActivity = System.currentTimeMillis();
        }

        void close() {
            if (bar != null) {
                bar.removeAllPlayers();
                bar.setVisible(false);
            }
        }
    }
}
