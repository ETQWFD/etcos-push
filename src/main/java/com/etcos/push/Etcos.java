package com.etcos.push;

import com.etcos.push.config.EtcosConfig;
import com.etcos.push.net.Payloads;
import com.etcos.push.net.SyncServer;
import net.fabricmc.api.ModInitializer;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * ETCOS 推送模组主入口（Minecraft 26.2 / Java 25）。
 * <p>专用服务端：把服务端 mods 目录里的全部可推送模组按真实协议推给 Java 客户端；
 * 客户端：接收、校验并落盘。基岩版 / 互通服玩家不推送。</p>
 */
public final class Etcos implements ModInitializer {

    public static final String MOD_ID = "etcos";
    public static final String MOD_NAME = "ETCOS 推送模组";
    public static final Logger LOGGER = LoggerFactory.getLogger("ETCOS");

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    @Override
    public void onInitialize() {
        EtcosConfig.load();

        // 蓝色大写 ETCOS：只在模组初始化时打印这一次
        Banner.print();

        Payloads.register();
        SyncServer.register();

        LOGGER.info("[ETCOS] 推送模组 v{} 初始化完成，协议 v{}",
                com.etcos.push.net.Protocol.VERSION_LABEL,
                com.etcos.push.net.Protocol.VERSION);
    }
}
