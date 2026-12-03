package com.bit.coin.utils;

import lombok.extern.slf4j.Slf4j;

import java.net.NetworkInterface;
import java.net.SocketException;
import java.security.SecureRandom;
import java.util.Enumeration;

@Slf4j
public class SnowflakeIdGenerator {

    // ID 从高到低依次为符号位、相对毫秒时间、节点号和毫秒内序号。
    private static final int SIGN_BIT = 1;
    private static final int TIMESTAMP_BIT = 41;
    private static final int NODE_ID_BIT = 2;
    private static final int SEQUENCE_BIT = 22 - NODE_ID_BIT;

    private static final long MAX_NODE_ID = (1L << NODE_ID_BIT) - 1;  // 节点号上限，由节点位宽决定
    private static final long MAX_SEQUENCE = (1L << SEQUENCE_BIT) - 1;  // 同一节点同一毫秒内的最大序号，从 0 起计

    private static final int NODE_ID_SHIFT = SEQUENCE_BIT;
    private static final int TIMESTAMP_SHIFT = NODE_ID_BIT + SEQUENCE_BIT;

    private static final long START_TIMESTAMP = 1735689600000L;  // 相对时间的起点，2025-01-01 00:00:00 UTC
    private static final long TIME_BACKWARD_THRESHOLD = 5L;  // 可等待时钟追平的最大回拨毫秒数，超过即拒绝生成 ID

    // ====================== 静态缓存节点ID（核心修改） ======================
    // 缓存的节点ID，类加载时预热生成，所有实例复用
    private static volatile Long CACHED_NODE_ID = null;
    // 安全随机单例（避免重复创建耗时）
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    // 静态锁对象（保证节点ID初始化线程安全）
    private static final Object NODE_ID_LOCK = new Object();

    // ====================== 实例变量 ======================
    private final long nodeId;
    private volatile long lastTimestamp = -1L;
    private long sequence = 0L; // 同步块内操作，无需原子类

    // ====================== 静态预热（程序启动时执行） ======================
    static {
        // 类加载时主动预热生成节点ID
        generateAndCacheNodeId();
    }

    // ====================== 构造方法 ======================
    public SnowflakeIdGenerator(long nodeId) {
        if (nodeId < 0 || nodeId > MAX_NODE_ID) {
            throw new IllegalArgumentException(
                    String.format("Node ID must be between 0 and %d (current: %d)", MAX_NODE_ID, nodeId));
        }
        this.nodeId = nodeId;
    }

    public SnowflakeIdGenerator() {
        // 复用静态缓存的节点ID
        this.nodeId = CACHED_NODE_ID;
    }

    /** 同一毫秒递增序号，序号耗尽后等到下一毫秒再分配。 */
    public synchronized long nextId() {
        long currentTimestamp = System.currentTimeMillis();

        // 1. 处理时钟回拨
        if (currentTimestamp < lastTimestamp) {
            long timeDiff = lastTimestamp - currentTimestamp;
            if (timeDiff > TIME_BACKWARD_THRESHOLD) {
                throw new RuntimeException(
                        String.format("Clock moved backwards! Refuse generate ID for %dms", timeDiff));
            }
            // 轻微回拨，等待时钟追上
            while (currentTimestamp < lastTimestamp) {
                currentTimestamp = System.currentTimeMillis();
            }
        }

        // 2. 处理同一毫秒内的序列号
        if (currentTimestamp == lastTimestamp) {
            sequence++;
            // 序列号溢出，等待下一毫秒
            if (sequence > MAX_SEQUENCE) {
                while (currentTimestamp <= lastTimestamp) {
                    currentTimestamp = System.currentTimeMillis();
                }
                sequence = 0L; // 重置序列号
            }
        } else {
            // 新的毫秒，重置序列号
            sequence = 0L;
        }

        // 3. 更新上次时间戳
        lastTimestamp = currentTimestamp;

        // 4. 拼接64位ID
        return ((currentTimestamp - START_TIMESTAMP) << TIMESTAMP_SHIFT)
                | (nodeId << NODE_ID_SHIFT)
                | sequence;
    }

    // ====================== 静态方法：生成并缓存节点ID（仅执行一次） ======================
    private static void generateAndCacheNodeId() {
        // 双重检查锁，避免多线程重复初始化
        if (CACHED_NODE_ID != null) {
            return;
        }

        synchronized (NODE_ID_LOCK) {
            if (CACHED_NODE_ID != null) {
                return;
            }

            long nodeId = 0L;
            boolean macSuccess = false;

            // 第一步：尝试从MAC地址生成节点ID
            try {
                Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
                while (interfaces.hasMoreElements()) {
                    NetworkInterface ni = interfaces.nextElement();
                    // 跳过回环/虚拟/未启用的网卡
                    if (ni.isLoopback() || ni.isVirtual() || !ni.isUp()) {
                        continue;
                    }
                    byte[] mac = ni.getHardwareAddress();
                    if (mac != null && mac.length > 0) {
                        // MAC地址转长整型（避免溢出）
                        for (int i = 0; i < Math.min(mac.length, 8); i++) {
                            nodeId |= ((long) (mac[i] & 0xFF)) << (8 * i);
                        }
                        nodeId = Math.floorMod(nodeId, MAX_NODE_ID + 1);
                        macSuccess = true;
                        break;
                    }
                }
            } catch (SocketException e) {
                log.error("获取MAC地址失败（Socket异常），将使用安全随机生成节点ID：{}", e.getMessage());
            }

            // 第二步：MAC获取失败，用安全随机生成
            if (!macSuccess) {
                // 将随机值映射到节点号范围，避免 Math.abs(Long.MIN_VALUE) 溢出返回负值。
                nodeId = SECURE_RANDOM.nextInt((int) (MAX_NODE_ID + 1));
                log.info("使用安全随机生成节点ID：{}", nodeId);
            } else {
                log.info("从MAC地址生成节点ID：{}", nodeId);
            }

            // 缓存节点ID（所有实例复用）
            CACHED_NODE_ID = nodeId;
        }
    }
}
