package com.etcos.push.net;

/** ETCOS 推送协议常量。 */
public final class Protocol {

    /** 协议版本：客户端与服务端必须一致 */
    public static final int VERSION = 2;
    /** 协议对应的模组版本号（展示用） */
    public static final String VERSION_LABEL = "1.26.6+26.3";

    /** 单个数据块大小 */
    public static final int CHUNK_SIZE = 16384;
    /** 未确认窗口大小（约 128KB） */
    public static final long WINDOW = 131072L;

    private Protocol() {
    }
}
