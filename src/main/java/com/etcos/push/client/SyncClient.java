package com.etcos.push.client;

import com.etcos.push.Etcos;
import com.etcos.push.config.EtcosConfig;
import com.etcos.push.net.Payloads;
import com.etcos.push.net.Protocol;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * 客户端接收端（26.2）：握手 -> 上报本地模组指纹 -> 接收分块 -> SHA-256 校验 -> 写入 mods。
 */
public final class SyncClient implements ClientModInitializer {

    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "ETCOS-Sync");
        thread.setDaemon(true);
        return thread;
    });

    private static final Map<Integer, Incoming> FILES = new HashMap<>();

    private static boolean handshakeDone;
    private static long sessionId;
    private static int expectedFiles;
    private static int completedFiles;
    private static int failedFiles;
    private static int skippedFiles;
    /** 本地已有模组 id（小写），用于依赖兼容预检 */
    private static final java.util.Set<String> LOCAL_IDS = new java.util.HashSet<>();
    /** 本次服务端清单里的模组 id（小写），依赖可在本批次内互相满足 */
    private static final java.util.Set<String> MANIFEST_IDS = new java.util.HashSet<>();

    @Override
    public void onInitializeClient() {
        ClientPlayNetworking.registerGlobalReceiver(Payloads.Hello.TYPE, (payload, ctx) ->
                ctx.client().execute(() -> onHello(ctx.client(), payload)));

        ClientPlayNetworking.registerGlobalReceiver(Payloads.Manifest.TYPE, (payload, ctx) ->
                ctx.client().execute(() -> onManifest(ctx.client(), payload)));

        ClientPlayNetworking.registerGlobalReceiver(Payloads.FileStart.TYPE, (payload, ctx) ->
                ctx.client().execute(() -> onFileStart(ctx.client(), payload)));

        ClientPlayNetworking.registerGlobalReceiver(Payloads.Chunk.TYPE, (payload, ctx) ->
                ctx.client().execute(() -> onChunk(ctx.client(), payload)));

        ClientPlayNetworking.registerGlobalReceiver(Payloads.Done.TYPE, (payload, ctx) ->
                ctx.client().execute(() -> onDone(ctx.client(), payload)));

        ClientPlayNetworking.registerGlobalReceiver(Payloads.Status.TYPE, (payload, ctx) ->
                ctx.client().execute(() -> onStatus(ctx.client(), payload)));

        // 中断（断线/崩溃/退出）时立即关闭文件流并清理 .part，
        // 否则 Windows 上残留的文件句柄会让下次进服永远无法再推送。
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.DISCONNECT.register(
                (handler, client) -> {
                    cleanupTransfer("断开连接");
                    handshakeDone = false;
                });
    }

    private static void cleanupTransfer(String reason) {
        for (Incoming in : FILES.values()) {
            closeQuietly(in);
            try {
                Files.deleteIfExists(in.tmp);
            } catch (IOException ignored) {
            }
        }
        FILES.clear();
        purgeTmpDir();
        expectedFiles = 0;
        completedFiles = 0;
        failedFiles = 0;
        skippedFiles = 0;
        MANIFEST_IDS.clear();
        if (!"断开连接".equals(reason)) {
            Etcos.LOGGER.info("[ETCOS] 传输状态已清理：{}", reason);
        }
    }

    private static void purgeTmpDir() {
        try {
            Path tmpDir = modsDir().resolve(".etcos-tmp");
            if (!Files.isDirectory(tmpDir)) {
                return;
            }
            try (Stream<Path> stream = Files.list(tmpDir)) {
                stream.filter(Files::isRegularFile).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
            }
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Incoming in) {
        if (in == null) {
            return;
        }
        try {
            in.out.close();
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------
    // 握手
    // ------------------------------------------------------------------

    private static void onHello(Minecraft client, Payloads.Hello hello) {
        if (handshakeDone && sessionId == hello.sessionId()) {
            return;
        }
        // 新会话开始：先关闭上一次中断遗留的文件流并清掉 .part，保证能重新推送
        cleanupTransfer("新的握手");
        handshakeDone = true;
        sessionId = hello.sessionId();

        String localMc = SharedConstants.getCurrentVersion().name();
        Etcos.LOGGER.info("[ETCOS] 收到服务端握手：mc={} proto={} 模组数={}",
                hello.mcVersion(), hello.protocol(), hello.modCount());

        if (hello.protocol() != Protocol.VERSION) {
            say(client, "§c[ETCOS] 协议不匹配（服务端 " + hello.protocol() + " / 客户端 "
                    + Protocol.VERSION + "），已取消。");
            sendInfo(client, hello.protocol(), localMc, List.of());
            return;
        }
        if (EtcosConfig.get().versionStrict && !localMc.equalsIgnoreCase(hello.mcVersion())) {
            say(client, "§c[ETCOS] 版本不匹配（客户端 " + localMc + "，服务端 "
                    + hello.mcVersion() + "），服务端不会推送。");
            sendInfo(client, hello.protocol(), localMc, List.of());
            return;
        }

        say(client, "§9[ETCOS] 服务端正在校验本地模组…");
        IO.execute(() -> {
            List<Payloads.ClientMod> local = scanLocalMods();
            client.execute(() -> sendInfo(client, Protocol.VERSION, localMc, local));
        });
    }

    private static void sendInfo(Minecraft client, int proto, String mcVersion, List<Payloads.ClientMod> mods) {
        if (client.getConnection() == null) {
            return;
        }
        ClientPlayNetworking.send(new Payloads.Info(mcVersion, proto,
                Runtime.version().feature(), loaderVersion(), List.copyOf(mods)));
    }

    private static String loaderVersion() {
        try {
            return FabricLoader.getInstance().getModContainer("fabricloader")
                    .map(c -> c.getMetadata().getVersion().getFriendlyString())
                    .orElse("0");
        } catch (Throwable t) {
            return "0";
        }
    }

    // ------------------------------------------------------------------
    // 接收
    // ------------------------------------------------------------------

    private static void onManifest(Minecraft client, Payloads.Manifest manifest) {
        expectedFiles = manifest.entries().size();
        completedFiles = 0;
        failedFiles = 0;
        skippedFiles = 0;
        MANIFEST_IDS.clear();
        for (Payloads.ModEntry e : manifest.entries()) {
            if (e.modId() != null && !e.modId().isBlank()) {
                MANIFEST_IDS.add(e.modId().toLowerCase(Locale.ROOT));
            }
        }

        long total = 0L;
        for (Payloads.ModEntry e : manifest.entries()) {
            total += e.size();
        }

        Etcos.LOGGER.info("[ETCOS] 待接收 {} 个模组，共 {} 字节", expectedFiles, total);
        say(client, "§9[ETCOS] 服务端将推送 §e" + expectedFiles + "§9 个模组（§e"
                + String.format(Locale.ROOT, "%.1f", total / 1024.0 / 1024.0) + " MB§9），开始接收…");
    }

    private static void onFileStart(Minecraft client, Payloads.FileStart start) {
        String name;
        try {
            name = Path.of(start.name()).getFileName().toString();
        } catch (Exception e) {
            abort(client, "非法文件名：" + start.name());
            return;
        }
        if (!name.toLowerCase(Locale.ROOT).endsWith(".jar") || name.startsWith(".")) {
            abort(client, "非法文件名：" + start.name());
            return;
        }
        long maxBytes = (long) EtcosConfig.get().maxFileSizeMb * 1024L * 1024L;
        if (start.size() <= 0 || start.size() > maxBytes) {
            abort(client, "文件大小异常：" + name);
            return;
        }

        try {
            Path dir = modsDir();
            Path tmpDir = dir.resolve(".etcos-tmp");
            Files.createDirectories(tmpDir);
            Path tmp = tmpDir.resolve(name + ".part");
            // 关闭上一会话/上一文件遗留的同名流，再删除 .part。
            // Windows 上不关流直接删会 AccessDenied，导致此后永远推送失败。
            List<Integer> staleIds = new ArrayList<>();
            for (Map.Entry<Integer, Incoming> entry : FILES.entrySet()) {
                Incoming stale = entry.getValue();
                if (stale.id == start.id() || stale.tmp.equals(tmp)) {
                    closeQuietly(stale);
                    staleIds.add(entry.getKey());
                }
            }
            for (Integer staleId : staleIds) {
                FILES.remove(staleId);
            }
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException deleteFailed) {
                // 极端情况下仍被占用：换一个唯一文件名重试，绝不让旧句柄卡死整个推送
                tmp = tmpDir.resolve(name + "." + System.nanoTime() + ".part");
                Files.deleteIfExists(tmp);
            }
            OutputStream out = Files.newOutputStream(tmp);
            FILES.put(start.id(), new Incoming(start.id(), name, start.size(), start.sha(), tmp, out));
        } catch (IOException e) {
            abort(client, "无法创建临时文件：" + e.getMessage());
        }
    }

    private static void onChunk(Minecraft client, Payloads.Chunk chunk) {
        Incoming in = FILES.get(chunk.id());
        if (in == null) {
            return;
        }
        if (chunk.offset() != in.received) {
            abort(client, "分块顺序异常：" + in.name);
            return;
        }
        if (in.received + chunk.data().length > in.size) {
            abort(client, "数据超出声明大小：" + in.name);
            return;
        }
        try {
            in.out.write(chunk.data());
            in.received += chunk.data().length;
        } catch (IOException e) {
            abort(client, "写入失败：" + e.getMessage());
            return;
        }

        if (client.getConnection() != null) {
            ClientPlayNetworking.send(new Payloads.Ack(chunk.id(), in.received));
        }

        if (in.received >= in.size) {
            finishFile(client, in);
            FILES.remove(chunk.id());
        }
    }

    private static void finishFile(Minecraft client, Incoming in) {
        try {
            in.out.close();
            String actual = sha256(in.tmp);
            if (!actual.equalsIgnoreCase(in.sha)) {
                Files.deleteIfExists(in.tmp);
                failedFiles++;
                say(client, "§c[ETCOS] 校验失败：§f" + in.name);
                checkFinished(client);
                return;
            }

            if (in.name.equalsIgnoreCase(ownJarName())) {
                Files.deleteIfExists(in.tmp);
                failedFiles++;
                say(client, "§e[ETCOS] 跳过运行中的自身 jar：" + in.name + "（请手动更新）");
                checkFinished(client);
                return;
            }

            // 任何同 mod id 的 ETCOS jar 都不能在运行时落盘，否则重启后会出现重复模组
            com.etcos.push.util.ModJar.Info incoming = com.etcos.push.util.ModJar.read(in.tmp);
            if (incoming != null && Etcos.MOD_ID.equals(incoming.id())) {
                Files.deleteIfExists(in.tmp);
                failedFiles++;
                say(client, "§e[ETCOS] 服务端 ETCOS 版本与本机不同，已跳过：" + in.name
                        + "（请手动替换客户端 ETCOS jar）");
                checkFinished(client);
                return;
            }

            // 依赖兼容预检：本地没有、本批次清单里也没有的依赖 → 不写入，避免重启后崩客户端
            if (incoming != null && incoming.depends() != null) {
                for (String dep : incoming.depends().keySet()) {
                    String d = dep.toLowerCase(Locale.ROOT);
                    if (d.equals("minecraft") || d.equals("fabricloader") || d.equals("java")) {
                        continue;
                    }
                    if (LOCAL_IDS.contains(d) || MANIFEST_IDS.contains(d)) {
                        continue;
                    }
                    Files.deleteIfExists(in.tmp);
                    skippedFiles++;
                    say(client, "§e[ETCOS] 跳过与本机不兼容的模组：" + in.name
                            + "（缺少依赖 " + dep + "）");
                    checkFinished(client);
                    return;
                }
            }

            if (!backupDuplicates(in.tmp)) {
                Files.deleteIfExists(in.tmp);
                failedFiles++;
                say(client, "§c[ETCOS] 同 ID 旧模组被占用，跳过：" + in.name);
                checkFinished(client);
                return;
            }

            Path target = modsDir().resolve(in.name);
            if (Files.exists(target) && EtcosConfig.get().backupOldMods) {
                backupFile(target, in.name);
            } else if (Files.exists(target)) {
                Files.delete(target);
            }
            Files.move(in.tmp, target, StandardCopyOption.REPLACE_EXISTING);
            completedFiles++;
        } catch (IOException e) {
            failedFiles++;
            try {
                Files.deleteIfExists(in.tmp);
            } catch (IOException ignored) {
            }
            say(client, "§c[ETCOS] 落盘失败：" + in.name + "（" + e.getMessage() + "）");
        }
        checkFinished(client);
    }

    private static void onDone(Minecraft client, Payloads.Done done) {
        Etcos.LOGGER.info("[ETCOS] 服务端推送结束：{} 个模组", done.count());
    }

    private static void onStatus(Minecraft client, Payloads.Status status) {
        switch (status.code()) {
            case "BEDROCK_SKIP" -> {
                say(client, "§8[ETCOS] " + status.message());
                reset();
            }
            case "UP_TO_DATE" -> {
                say(client, "§a[ETCOS] 本地模组已是最新，无需同步。");
                reset();
            }
            case "SKIPPED" -> say(client, "§e[ETCOS] " + status.message());
            default -> {
                say(client, "§c[ETCOS] " + status.message());
                reset();
            }
        }
    }

    // ------------------------------------------------------------------
    // 收尾
    // ------------------------------------------------------------------

    /**
     * 同一个 mod id 的旧版本会造成 duplicate mod 崩溃，安装前先备份掉。
     *
     * @return false 表示存在被占用、无法移走的同 ID 旧模组，此时不应写入新文件
     */
    private static boolean backupDuplicates(Path newJar) {
        com.etcos.push.util.ModJar.Info info = com.etcos.push.util.ModJar.read(newJar);
        if (info == null || info.id() == null) {
            return true;
        }
        boolean[] success = {true};
        try (Stream<Path> stream = Files.list(modsDir())) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .forEach(p -> {
                        com.etcos.push.util.ModJar.Info other = com.etcos.push.util.ModJar.read(p);
                        if (other != null && info.id().equals(other.id())) {
                            try {
                                backupFile(p, p.getFileName().toString());
                                Etcos.LOGGER.info("[ETCOS] 已备份同 ID 旧模组：{}", p.getFileName());
                            } catch (IOException e) {
                                success[0] = false;
                                Etcos.LOGGER.warn("[ETCOS] 备份旧模组失败（可能被占用）：{}", p.getFileName());
                            }
                        }
                    });
        } catch (IOException e) {
            Etcos.LOGGER.warn("[ETCOS] 检查重复模组失败：{}", e.toString());
        }
        return success[0];
    }

    private static void backupFile(Path file, String name) throws IOException {
        Path backup = modsDir().resolve(".etcos-backup")
                .resolve(String.valueOf(System.currentTimeMillis()))
                .resolve(name);
        Files.createDirectories(backup.getParent());
        Files.move(file, backup, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void checkFinished(Minecraft client) {
        if (expectedFiles <= 0) {
            return;
        }
        if (completedFiles + failedFiles < expectedFiles) {
            return;
        }

        boolean ok = failedFiles == 0;
        StringBuilder detail = new StringBuilder("完成 " + completedFiles);
        if (skippedFiles > 0) {
            detail.append("，跳过不兼容 ").append(skippedFiles);
        }
        if (failedFiles > 0) {
            detail.append("，失败 ").append(failedFiles);
        }
        if (ok) {
            say(client, "§a[ETCOS] 同步完成：§f" + completedFiles + "§a 个模组已安装"
                    + (skippedFiles > 0 ? "，§e跳过 " + skippedFiles + " 个不兼容模组" : "")
                    + "，§e重启客户端后生效。");
        } else {
            say(client, "§c[ETCOS] 同步结束：" + detail + "。");
        }

        if (client.getConnection() != null) {
            ClientPlayNetworking.send(new Payloads.Result(ok, detail.toString()));
        }
        reset();
    }

    private static void abort(Minecraft client, String reason) {
        Etcos.LOGGER.warn("[ETCOS] 接收中止：{}", reason);
        for (Incoming in : FILES.values()) {
            try {
                in.out.close();
            } catch (IOException ignored) {
            }
            try {
                Files.deleteIfExists(in.tmp);
            } catch (IOException ignored) {
            }
        }
        FILES.clear();

        if (client.getConnection() != null) {
            ClientPlayNetworking.send(new Payloads.Result(false, reason));
        }
        say(client, "§c[ETCOS] 同步中止：" + reason);
        reset();
    }

    private static void reset() {
        for (Incoming in : FILES.values()) {
            closeQuietly(in);
        }
        FILES.clear();
        expectedFiles = 0;
        completedFiles = 0;
        failedFiles = 0;
        skippedFiles = 0;
        MANIFEST_IDS.clear();
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static Path modsDir() {
        return FabricLoader.getInstance().getGameDir().resolve("mods");
    }

    private static String ownJarName() {
        return FabricLoader.getInstance().getModContainer(Etcos.MOD_ID)
                .flatMap(container -> container.getOrigin().getPaths().stream().findFirst())
                .map(path -> path.getFileName().toString())
                .orElse("");
    }

    private static List<Payloads.ClientMod> scanLocalMods() {
        List<Payloads.ClientMod> result = new ArrayList<>();
        LOCAL_IDS.clear();
        Path dir = modsDir();
        if (!Files.isDirectory(dir)) {
            return result;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return !name.startsWith(".") && name.toLowerCase(Locale.ROOT).endsWith(".jar");
                    })
                    .forEach(p -> {
                        try {
                            com.etcos.push.util.ModJar.Info meta = com.etcos.push.util.ModJar.read(p);
                            String id = meta == null || meta.id() == null ? "" : meta.id();
                            String ver = meta == null || meta.version() == null ? "" : meta.version();
                            if (!id.isBlank()) {
                                LOCAL_IDS.add(id.toLowerCase(Locale.ROOT));
                            }
                            result.add(new Payloads.ClientMod(
                                    p.getFileName().toString(), sha256(p), id, ver));
                        } catch (IOException e) {
                            Etcos.LOGGER.warn("[ETCOS] 读取本地模组失败：{}", e.toString());
                        }
                    });
        } catch (IOException e) {
            Etcos.LOGGER.warn("[ETCOS] 扫描本地 mods 失败：{}", e.toString());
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

    private static void say(Minecraft client, String message) {
        client.execute(() -> {
            if (client.player != null) {
                client.player.sendSystemMessage(Component.literal(message));
            }
        });
    }

    private static final class Incoming {
        final int id;
        final String name;
        final long size;
        final String sha;
        final Path tmp;
        final OutputStream out;
        long received;

        Incoming(int id, String name, long size, String sha, Path tmp, OutputStream out) {
            this.id = id;
            this.name = name;
            this.size = size;
            this.sha = sha;
            this.tmp = tmp;
            this.out = out;
        }
    }
}
