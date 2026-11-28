package com.etcos.push.config;

import com.etcos.push.Etcos;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * ETCOS 配置：服务端与客户端各自读取 config/etcos-push.json。
 * 缺省值即开箱即用：开启推送、跳过基岩版、严格校验版本、蓝色横幅。
 */
public class EtcosConfig {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static volatile EtcosConfig INSTANCE;
    private static Path file;

    // ---- 服务端 ----
    public boolean enabled = true;
    public boolean modSync = true;
    public boolean bedrockSkip = true;
    public boolean versionStrict = true;
    public int maxFileSizeMb = 64;
    /** 每 tick 最多发送多少个分块（4 × 16KB × 20tick ≈ 1.25MB/s） */
    public int chunksPerTick = 4;
    public boolean backupOldMods = true;

    // ---- OP 专属推送（默认只把注册列表推给有管理权限的玩家） ----
    /** 是否启用 OP 专属推送过滤 */
    public Boolean opOnlyPush = Boolean.TRUE;
    /** 只有达到该权限等级的玩家才会收到这些 mod id 的 jar（2 = OP） */
    public Integer opOnlyMinLevel = 2;
    /** 这些 mod id 不在普通玩家握手时下发，只对 OP 玩家下发 */
    public List<String> opOnlyPushModIds = new ArrayList<>(List.of("registrationlist"));
    /** 权限轮询间隔（tick）：10 tick = 0.5 秒，保证 /op、/deop 1 秒内生效 */
    public Integer opCheckIntervalTicks = 10;

    // ---- 推送黑名单（默认禁止会害客户端崩的 PacketEvents 系列） ----
    /** mod id 前缀命中即禁止推送 */
    public List<String> blockedModIdPrefixes = new ArrayList<>(List.of("packetevents"));
    /** jar 文件名 / 内部条目名包含关键字即禁止推送 */
    public List<String> blockedJarKeywords = new ArrayList<>(List.of("packetevents"));
    /** jar 内类路径前缀命中即禁止推送 */
    public List<String> blockedClassPrefixes = new ArrayList<>(List.of("com/github/retrooper/packetevents"));

    // ---- 横幅 ----
    public boolean banner = true;
    public boolean bannerAnsi = true;
    /** block = 方块大字；ascii = 纯 ASCII（终端乱码时切换） */
    public String bannerStyle = "block";

    public static EtcosConfig get() {
        EtcosConfig local = INSTANCE;
        if (local == null) {
            load();
            local = INSTANCE;
        }
        return local;
    }

    public static synchronized void load() {
        file = FabricLoader.getInstance().getConfigDir().resolve("etcos-push.json");
        EtcosConfig loaded = null;
        if (Files.isRegularFile(file)) {
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                loaded = GSON.fromJson(reader, EtcosConfig.class);
            } catch (Exception e) {
                Etcos.LOGGER.warn("[ETCOS] 配置读取失败，使用默认配置：{}", e.toString());
            }
        }

        if (loaded == null) {
            loaded = new EtcosConfig();
            INSTANCE = loaded;
            save();
        } else {
            INSTANCE = loaded;
        }

        if (loaded.bannerStyle == null) {
            loaded.bannerStyle = "block";
        }
        if (loaded.maxFileSizeMb <= 0) {
            loaded.maxFileSizeMb = 64;
        }
        if (loaded.chunksPerTick <= 0) {
            loaded.chunksPerTick = 4;
        }
        if (loaded.blockedModIdPrefixes == null) {
            loaded.blockedModIdPrefixes = new ArrayList<>(List.of("packetevents"));
        }
        if (loaded.blockedJarKeywords == null) {
            loaded.blockedJarKeywords = new ArrayList<>(List.of("packetevents"));
        }
        if (loaded.blockedClassPrefixes == null) {
            loaded.blockedClassPrefixes = new ArrayList<>(List.of("com/github/retrooper/packetevents"));
        }
        if (loaded.opOnlyPushModIds == null) {
            loaded.opOnlyPushModIds = new ArrayList<>(List.of("registrationlist"));
        }
        if (loaded.opOnlyPush == null) {
            loaded.opOnlyPush = Boolean.TRUE;
        }
        if (loaded.opOnlyMinLevel == null || loaded.opOnlyMinLevel < 0 || loaded.opOnlyMinLevel > 4) {
            loaded.opOnlyMinLevel = 2;
        }
        if (loaded.opCheckIntervalTicks == null || loaded.opCheckIntervalTicks < 1) {
            loaded.opCheckIntervalTicks = 10;
        }
        save();
    }

    /** mod id 是否只允许推送给 OP。 */
    public boolean isOpOnlyMod(String modId) {
        if (!Boolean.TRUE.equals(opOnlyPush) || modId == null || opOnlyPushModIds == null) {
            return false;
        }
        String target = modId.toLowerCase(java.util.Locale.ROOT);
        for (String allowed : opOnlyPushModIds) {
            if (allowed != null && target.equals(allowed.toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    public static synchronized void save() {
        EtcosConfig local = INSTANCE;
        if (local == null || file == null) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                GSON.toJson(local, writer);
            }
        } catch (IOException e) {
            Etcos.LOGGER.warn("[ETCOS] 配置写入失败：{}", e.toString());
        }
    }
}
