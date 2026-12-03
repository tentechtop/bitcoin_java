package com.bit.coin.p2p.conn;

import com.bit.coin.p2p.protocol.P2PMessage;
import com.bit.coin.utils.SnowflakeIdGenerator;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 传输层实例级运行时状态：解码消息队列、请求/响应映射、资源去重缓存与 ID 生成器。
 * 将状态收敛到 Spring Bean 实例，避免单 JVM 内多上下文互相干扰。
 */
@Component
public class QuicTransportState {

    private static final long MAX_QUEUE_BYTES = 64L * 1024 * 1024;
    private static final int MAX_WIRE_LENGTH = 8_100_000;

    private final BlockingQueue<QuicMsg> msgQueue = new LinkedBlockingQueue<>(256);
    private final AtomicLong queuedBytes = new AtomicLong();
    private final SnowflakeIdGenerator idGenerator = new SnowflakeIdGenerator();

    private final Cache<String, Long> msgExpectedConnections = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(30, TimeUnit.SECONDS)
            .build();

    private final Cache<String, CompletableFuture<P2PMessage>> msgResponseFutureCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(30, TimeUnit.SECONDS)
            .recordStats()
            .build();

    private final Cache<Long, CompletableFuture<byte[]>> byteResponseFutureCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(30, TimeUnit.SECONDS)
            .recordStats()
            .build();

    private final Cache<String, Integer> existResourceCache = Caffeine.newBuilder()
            .maximumSize(1_000_000)
            .expireAfterWrite(30, TimeUnit.SECONDS)
            .recordStats()
            .build();

    public long nextId() {
        return idGenerator.nextId();
    }

    /** 非阻塞入队；消息过大、队列已满或字节预算不足时返回 false。 */
    public boolean pushCompleteMsg(QuicMsg msg) {
        if (msg == null || msg.wireLength() > MAX_WIRE_LENGTH) {
            return false;
        }
        int length = msg.wireLength();
        long total = queuedBytes.addAndGet(length);
        if (total > MAX_QUEUE_BYTES || !msgQueue.offer(msg)) {
            queuedBytes.addAndGet(-length);
            return false;
        }
        return true;
    }

    private QuicMsg released(QuicMsg msg) {
        if (msg != null) {
            queuedBytes.addAndGet(-msg.wireLength());
        }
        return msg;
    }

    public long queuedBytes() {
        return queuedBytes.get();
    }

    /** 阻塞等待一条消息，出队时归还字节预算。 */
    public QuicMsg takeMsg() throws InterruptedException {
        return released(msgQueue.take());
    }

    /** 最多等待指定时长，超时返回 null。 */
    public QuicMsg pollMsg(long timeout, TimeUnit unit) throws InterruptedException {
        return released(msgQueue.poll(timeout, unit));
    }

    public int getQueueSize() {
        return msgQueue.size();
    }

    /** 非阻塞取出最多 16 条消息，并归还相应的队列预算。 */
    public List<QuicMsg> drainAllMsg() {
        List<QuicMsg> msgList = new ArrayList<>();
        msgQueue.drainTo(msgList, 16);
        msgList.forEach(this::released);
        return msgList;
    }

    /** 节点关闭时清理挂起请求与队列缓冲，避免滞留 Future 或过期消息。 */
    public void clearTransientState() {
        CancellationException shutdown = new CancellationException("transport is shutting down");
        msgResponseFutureCache.asMap().values().forEach(future -> future.completeExceptionally(shutdown));
        byteResponseFutureCache.asMap().values().forEach(future -> future.completeExceptionally(shutdown));
        msgResponseFutureCache.invalidateAll();
        byteResponseFutureCache.invalidateAll();
        msgExpectedConnections.invalidateAll();
        existResourceCache.invalidateAll();
        List<QuicMsg> discarded = new ArrayList<>();
        msgQueue.drainTo(discarded);
        discarded.forEach(this::released);
    }

    public Cache<String, Long> getMsgExpectedConnections() {
        return msgExpectedConnections;
    }

    public Cache<String, CompletableFuture<P2PMessage>> getMsgResponseFutureCache() {
        return msgResponseFutureCache;
    }

    public Cache<Long, CompletableFuture<byte[]>> getByteResponseFutureCache() {
        return byteResponseFutureCache;
    }

    public Cache<String, Integer> getExistResourceCache() {
        return existResourceCache;
    }
}
