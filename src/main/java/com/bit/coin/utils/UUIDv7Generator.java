package com.bit.coin.utils;

import com.fasterxml.uuid.Generators;
import com.fasterxml.uuid.impl.TimeBasedEpochGenerator;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

import static com.bit.coin.utils.SerializeUtils.bytesToHex;

/**
 * UUID V7 生成工具（标准化实现，适配去中心化场景）
 * 核心：48位毫秒级时间戳 + 74位加密随机数（RFC 9562 标准）
 */
public class UUIDv7Generator {

    // 单例生成器（线程安全，全局复用）
    private static final TimeBasedEpochGenerator UUID_V7_GENERATOR;

    static {
        // 初始化UUID V7生成器（基于毫秒级时间戳+加密随机数）
        UUID_V7_GENERATOR = Generators.timeBasedEpochGenerator();
    }

    /**
     * 生成标准UUID V7（字符串格式，36字符：xxxxxxxx-xxxx-7xxx-xxxx-xxxxxxxxxxxx）
     */
    public static String generate() {
        return UUID_V7_GENERATOR.generate().toString();
    }

    /**
     * 生成UUID V7的16进制字节数组（字节数组长度固定为16字节，大端序/Big-Endian，符合RFC 4122标准）
     * @return 16字节的UUID V7字节数组（高64位在前，低64位在后，每8字节内部为大端序）
     */
    public static byte[] generateBytesId() {
        // 生成UUID V7实例
        UUID uuid = UUID_V7_GENERATOR.generate();
        // 获取UUID的高64位和低64位
        long mostSigBits = uuid.getMostSignificantBits();
        long leastSigBits = uuid.getLeastSignificantBits();

        byte[] uuidBytes = new byte[16];

        // 处理高64位（前8字节）：大端序（高位字节在前）
        for (int i = 0; i < 8; i++) {
            uuidBytes[i] = (byte) (mostSigBits >>> (8 * (7 - i)));
        }
        // 处理低64位（后8字节）：大端序（高位字节在前）
        for (int i = 0; i < 8; i++) {
            uuidBytes[8 + i] = (byte) (leastSigBits >>> (8 * (7 - i)));
        }

        return uuidBytes;
    }

    /**
     * 生成UUID V7的原始128位值（long[2]数组，高64位+低64位）
     */
    public static long[] generateAsLongArray() {
        UUID uuid = UUID_V7_GENERATOR.generate();
        return new long[] { uuid.getMostSignificantBits(), uuid.getLeastSignificantBits() };
    }

    /**
     * 解析UUID V7的时间戳（从UUID中提取毫秒级时间戳）
     */
    public static long extractTimestamp(UUID uuid) {
        // UUID V7 高48位是毫秒级时间戳（从1970-01-01开始）
        if (uuid.version() != 7) {
            throw new IllegalArgumentException("不是UUID V7格式！");
        }
        long msb = uuid.getMostSignificantBits();
        // 提取高48位：右移16位（去掉版本/变体位）
        return (msb >> 16) & 0xFFFFFFFFFFFFL;
    }
}
