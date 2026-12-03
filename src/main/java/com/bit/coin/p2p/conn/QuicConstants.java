package com.bit.coin.p2p.conn;

/** 传输层纯编译期常量；运行时队列与缓存状态见 {@link QuicTransportState}。 */
public final class QuicConstants {

    /** 整条消息的重试次数上限，单个分片另行计数。 */
    public static final int MAX_RETRY_COUNT = 3;

    /** 同一消息两次重试的最短间隔，单位为毫秒。 */
    public static final long RETRY_INTERVAL_MS = 150;

    /** 单条消息允许拆分的最多帧数。 */
    public static final int MAX_FRAME = 8192;

    private QuicConstants() {}
}
