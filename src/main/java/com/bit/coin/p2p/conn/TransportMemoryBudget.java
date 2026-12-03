package com.bit.coin.p2p.conn;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/** 节点内所有对等连接共享的内存配额，避免单节点多连接配额叠加后失去上限。 */
@Component
public final class TransportMemoryBudget {

    public static final long DEFAULT_LIMIT = 96L * 1024 * 1024;
    private final long limit;
    private final AtomicLong reserved = new AtomicLong();

    public TransportMemoryBudget() {
        this(DEFAULT_LIMIT);
    }

    public TransportMemoryBudget(long limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        this.limit = limit;
    }

    /** 原子预留跨连接共享的字节额度；成功后由调用方负责归还。 */
    public boolean reserve(int bytes) {
        if (bytes <= 0) {
            return false;
        }
        for (;;) {
            long current = reserved.get();
            if (current + bytes > limit) {
                return false;
            }
            if (reserved.compareAndSet(current, current + bytes)) {
                return true;
            }
        }
    }

    public void release(int bytes) {
        if (bytes > 0) {
            reserved.addAndGet(-bytes);
        }
    }

    public long reservedBytes() {
        return reserved.get();
    }

    public long limitBytes() {
        return limit;
    }
}
