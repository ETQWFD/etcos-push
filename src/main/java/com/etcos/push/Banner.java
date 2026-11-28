package com.etcos.push;

import com.etcos.push.config.EtcosConfig;

/**
 * 启动横幅：模组初始化时在终端打印蓝色大写 ETCOS。
 * <p>整个启动流程只打印一次，启动脚本里不再重复。</p>
 */
public final class Banner {

    private static final String[] BLOCK_ART = {
            "███████╗████████╗ ██████╗ ██████╗ ███████╗",
            "██╔════╝╚══██╔══╝██╔════╝██╔═══██╗██╔════╝",
            "█████╗     ██║   ██║     ██║   ██║███████╗",
            "██╔══╝     ██║   ██║     ██║   ██║╚════██║",
            "███████╗   ██║   ╚██████╗╚██████╔╝███████║",
            "╚══════╝   ╚═╝    ╚═════╝ ╚═════╝ ╚══════╝"
    };

    private static final String[] ASCII_ART = {
            "##### #####  ####  ####  #####",
            "#     #     #  #  #  #  #    ",
            "####  ####  #  #  #  #  #####",
            "#     #     #  #  #  #      #",
            "##### #      ###  ####  #####"
    };

    private Banner() {
    }

    public static void print() {
        EtcosConfig cfg = EtcosConfig.get();
        if (!cfg.banner) {
            return;
        }

        boolean ansi = cfg.bannerAnsi;
        String blue = ansi ? "\u001B[1;34m" : "";
        String reset = ansi ? "\u001B[0m" : "";

        String[] art = "ascii".equalsIgnoreCase(cfg.bannerStyle) ? ASCII_ART : BLOCK_ART;

        StringBuilder sb = new StringBuilder(512);
        sb.append('\n');
        for (String line : art) {
            sb.append(blue).append(line).append(reset).append('\n');
        }

        System.out.println(sb);
        System.out.flush();
    }
}
