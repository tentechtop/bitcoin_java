package com.bit.coin.p2p.conn;

import com.bit.coin.p2p.protocol.P2PMessage;
import com.bit.coin.p2p.protocol.ProtocolEnum;
import com.bit.coin.p2p.production.P2PErrorCode;
import com.bit.coin.p2p.production.P2PTransferErrorEvents;
import com.bit.coin.p2p.production.P2PTransferErrorRecord;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import static com.bit.coin.p2p.conn.FrameQueueElement.PRIORITY_NORMAL;
import static com.bit.coin.p2p.conn.QuicConstants.MAX_FRAME;
import static com.bit.coin.p2p.protocol.P2PMessage.newRequestMessage;
import static com.bit.coin.utils.HexByteArraySerializer.bytesToHex;

/**
 *【已发送未确认队列】
 *               ↙          ↓          ↘
 * 超时重传（数据超时重传）  ACK确认（删除）  数据过期（强制删除）
 *
 * 接收方接收窗口是1024*1024字节
 * 发送1024*1024字节 并立即扣减远程窗口1024*1024 此时窗口是0 等待接收方回补窗口
 * 接收方收到1024*1024 扣减本地1024*1024 当数据处理完成或者过期时回补1024*1024字节 （当数据大于1024*1024字节时 要提前消费 并回补)
 */
@Slf4j
@Data
public class QuicConnection implements QuicConnectionInterFace {

    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private final QuicConnectionManager connectionManager;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private final QuicTransportState transportState;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private final TransportMemoryBudget memoryBudget;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private final P2PTransferErrorEvents transferErrorEvents;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private final P2PGlobalTrafficController fallbackOutboundTraffic;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private volatile byte[] localPeerId;

    public QuicConnection() {
        this(null, new QuicTransportState(), new TransportMemoryBudget(), new P2PTransferErrorEvents());
    }

    public QuicConnection(QuicConnectionManager connectionManager) {
        this(connectionManager,
                connectionManager != null && connectionManager.getTransportState() != null
                        ? connectionManager.getTransportState()
                        : new QuicTransportState(),
                connectionManager != null && connectionManager.getMemoryBudget() != null
                        ? connectionManager.getMemoryBudget()
                        : new TransportMemoryBudget(),
                connectionManager != null && connectionManager.getTransferErrorEvents() != null
                        ? connectionManager.getTransferErrorEvents()
                        : new P2PTransferErrorEvents());
        if (connectionManager != null) {
            this.localPeerId = connectionManager.getSelfPeerId();
        }
    }

    QuicConnection(QuicConnectionManager connectionManager,
            QuicTransportState transportState,
            TransportMemoryBudget memoryBudget,
            P2PTransferErrorEvents transferErrorEvents) {
        this.connectionManager = connectionManager;
        this.transportState = transportState == null ? new QuicTransportState() : transportState;
        this.memoryBudget = memoryBudget == null ? new TransportMemoryBudget() : memoryBudget;
        this.transferErrorEvents = transferErrorEvents == null ? new P2PTransferErrorEvents() : transferErrorEvents;
        this.fallbackOutboundTraffic = connectionManager == null
                ? P2PGlobalTrafficController.fromSystemProperties()
                : null;
    }

    private boolean sendFrameWithoutResponse(QuicFrame frame) {
        return connectionManager != null && connectionManager.sendFrameWithoutResponse(frame);
    }

    private void disConnectRemoteByPeerId(String peerId) {
        if (connectionManager != null) {
            connectionManager.disConnectRemoteByPeerId(peerId);
        }
    }

    private int reserveGlobalOutboundBytes(int requestedBytes) {
        return connectionManager != null
                ? connectionManager.reserveGlobalOutboundBytes(requestedBytes)
                : fallbackOutboundTraffic.reserve(requestedBytes);
    }

    private void refundGlobalOutboundBytes(int bytes) {
        if (connectionManager != null) {
            connectionManager.refundGlobalOutboundBytes(bytes);
        } else {
            fallbackOutboundTraffic.refund(bytes);
        }
    }

    private long getGlobalOutboundAvailableBytes() {
        return connectionManager != null
                ? connectionManager.getGlobalOutboundAvailableBytes()
                : fallbackOutboundTraffic.availableBytes();
    }

    private byte[] resolveLocalPeerId() {
        if (localPeerId != null) {
            return localPeerId;
        }
        return connectionManager == null ? null : connectionManager.getSelfPeerId();
    }

    private String peerId;// 节点ID
    private long connectionId;// 连接ID
    private volatile InetSocketAddress remoteAddress;  // 远程地址,支持连接迁移
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    private SessionCipher sessionCipher;
    private volatile boolean expired = false;//是否过期
    private volatile long lastSeen = System.currentTimeMillis();//最后访问时间
    private boolean isOutbound;// 是否出站连接

    // 单帧最大负载由路径MTU估算器动态收敛。
    public volatile int MAX_FRAME_PAYLOAD = PathMtuEstimator.DEFAULT_DATAGRAM_BYTES - QuicFrame.FIXED_HEADER_LENGTH
            - SessionCipher.OVERHEAD_BYTES;
    private PathMtuEstimator pathMtuEstimator = new PathMtuEstimator();
    private RelayPath relayPath;

    public void setRelayPath(RelayPath path) {
        senderLock.lock();
        try {
            this.relayPath = path;
            if (path != null) {
                int mtu = RelayTransport.INNER_DATAGRAM_BYTES;
                pathMtuEstimator = new PathMtuEstimator(mtu, mtu, mtu);
                MAX_FRAME_PAYLOAD = pathMtuEstimator.currentPayloadBytes();
            }
        } finally {
            senderLock.unlock();
        }
    }

    public void flushDelayedAcks() {
        List<QuicFrame> pendingAcks = null;
        receiverLock.lock();
        try {
            if (expired) {
                return;
            }
            long now = System.currentTimeMillis();
            for (ReceiveQuicData data : receiveDataMap.values()) {
                QuicFrame ack = data.pollDelayedAck(now, localRwnd.get());
                if (ack != null) {
                    if (pendingAcks == null) {
                        pendingAcks = new ArrayList<>();
                    }
                    pendingAcks.add(ack);
                }
            }
        } finally {
            receiverLock.unlock();
        }
        if (pendingAcks != null) {
            for (QuicFrame ack : pendingAcks) {
                sendFrameWithoutResponse(ack);
            }
        }
    }

    private volatile long lastActivityTime = lastSeen;

    // 待发送数据：每个连接对应一个发送队列。
    private ConcurrentHashMap<Long, SendQuicData> unAckedDataMap = new ConcurrentHashMap<>();
    // 数据顺序：新数据加入队尾，重传数据可插入队首。
    private final OrderedConcurrentSet unAckedDataSet = new OrderedConcurrentSet();

    //接收数据
    private ConcurrentHashMap<Long, ReceiveQuicData> receiveDataMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Integer> receiveMemory = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Integer> sendMemory = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AtomicInteger> receiveWindowReservations = new ConcurrentHashMap<>();

    /** 坏数据数据阈值（超过则标记连接失效） */
    private static final int EXPIRED_DATA_THRESHOLD = 3;
    /** 坏数据 发送坏数据+接收坏数据 */
    private final AtomicInteger expiredDataCount = new AtomicInteger(0);

    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private final Object statsLock = new Object();

    // 发送完成记录：键为数据ID，值为发送完成时间或过期时间
    private Map<Long, Long> sendMap = transferHistory();
    // 接收完成记录：键为数据ID，值为接收完成时间或过期时间
    private Map<Long, Long> receiveMap = transferHistory();
    static final long TRANSFER_LIFETIME_MS = 30_000;  // 单次收发任务的存活上限，超时重试也计入，单位为毫秒

    private static Map<Long, Long> transferHistory() {
        return com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(4096)
                .expireAfterWrite(60, TimeUnit.SECONDS).<Long, Long>build().asMap();
    }

    //发送方「可发送量」= 接收方通告的「剩余窗口」 - 发送方「已发送未确认的数据量」
    /** 单连接接收窗口大小，覆盖当前最大分片集合并给重组留出余量。 */
    public static final int INIT_WINDOW_SIZE = 16 * 1024 * 1024;

    // ========== 拆分锁：发送方/接收方各自独立 ==========
    /** 发送方窗口操作锁：保护远端接收窗口与已发送未确认字节数 */
    private final ReentrantLock senderLock = new ReentrantLock();
    /** 接收方窗口操作锁：保护本地接收窗口与待处理字节数 */
    private final ReentrantLock receiverLock = new ReentrantLock();

    // 发送方视角：远程接收方通过确认帧通告的剩余窗口。
    private final AtomicInteger remoteRwnd = new AtomicInteger(INIT_WINDOW_SIZE);

    // 接收方视角：本地剩余接收窗口。
    private final AtomicInteger localRwnd = new AtomicInteger(INIT_WINDOW_SIZE);
    private final LocalCongestionWindow congestionWindow = new LocalCongestionWindow();
    private final AtomicLong sentBytes = new AtomicLong(0);
    private final AtomicLong receivedBytes = new AtomicLong(0);
    private final Map<Long, Long> pingSendTimeMap = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
            .maximumSize(256)
            .expireAfterWrite(30, TimeUnit.SECONDS)
            .<Long, Long>build()
            .asMap();
    private volatile long lastRttMillis = -1;
    private volatile long lastStatsTime = System.currentTimeMillis();
    private volatile long lastStatsSentBytes = 0;
    private volatile long lastStatsReceivedBytes = 0;
    private volatile double sendBytesPerSecond = 0;
    private volatile double receiveBytesPerSecond = 0;

    private final BoundedFrameSendQueue frameSendQueue = new BoundedFrameSendQueue(this.unAckedDataMap);

    private void touchActivity(long now) {
        lastActivityTime = now;
    }

    private void touchReceived(long now) {
        lastSeen = now;
        lastActivityTime = now;
    }

    public void recordFrameSent(int bytes) {
        touchActivity(System.currentTimeMillis());
        if (bytes > 0) {
            sentBytes.addAndGet(bytes);
        }
    }

    public void recordFrameReceived(int bytes) {
        touchReceived(System.currentTimeMillis());
        if (bytes > 0) {
            receivedBytes.addAndGet(bytes);
        }
    }

    public boolean isExpectedRemoteAddress(InetSocketAddress incomingAddress) {
        if (incomingAddress == null) {
            return false;
        }
        InetSocketAddress expectedAddress = remoteAddress;
        if (expectedAddress == null) {
            remoteAddress = incomingAddress;
            return true;
        }
        return expectedAddress.equals(incomingAddress);
    }

    public QuicConnectionStats snapshotStats(long now) {
        synchronized (statsLock) {
            long elapsedMillis = Math.max(1, now - lastStatsTime);
            long currentSentBytes = sentBytes.get();
            long currentReceivedBytes = receivedBytes.get();
            sendBytesPerSecond = (currentSentBytes - lastStatsSentBytes) * 1000.0 / elapsedMillis;
            receiveBytesPerSecond = (currentReceivedBytes - lastStatsReceivedBytes) * 1000.0 / elapsedMillis;
            lastStatsTime = now;
            lastStatsSentBytes = currentSentBytes;
            lastStatsReceivedBytes = currentReceivedBytes;

            return new QuicConnectionStats(
                    peerId,
                    connectionId,
                    remoteAddress == null ? "" : remoteAddress.toString(),
                    isOutbound,
                    expired,
                    lastSeen,
                    Math.max(0, now - lastActivityTime),
                    currentSentBytes,
                    currentReceivedBytes,
                    sendBytesPerSecond,
                    receiveBytesPerSecond,
                    lastRttMillis,
                    remoteRwnd.get(),
                    localRwnd.get(),
                    congestionWindow.get(),
                    congestionWindow.getSlowStartThreshold(),
                    frameSendQueue.getPendingSizeMB(),
                    frameSendQueue.getSentUnAckedSizeMB(),
                    frameSendQueue.getSentUnAckedSize(),
                    MAX_FRAME_PAYLOAD,
                    pathMtuEstimator.currentDatagramBytes(),
                    getGlobalOutboundAvailableBytes());
        }
    }

    public void handleFrame(QuicFrame quicFrame) {
        if (expired) {
            return;
        }
        // 基础校验：帧为空/无dataId直接返回
        if (quicFrame == null) {
            log.warn("[处理ACK帧] 无效的确认帧，connectionId={}", connectionId);
            return;
        }
        QuicFrameEnum frameEnum = QuicFrameEnum.fromCode(quicFrame.getFrameType());
        if (quicFrame.getDataId() <= 0 && frameEnum != QuicFrameEnum.OFF_FRAME) {
            log.warn("[handleFrame] invalid dataId, connectionId={}, frameType={}, dataId={}",
                    connectionId, frameEnum, quicFrame.getDataId());
            return;
        }
        touchReceived(System.currentTimeMillis());
        switch (frameEnum) {
            case DATA_FRAME:
                handleDataFrame(quicFrame);
                break;
            case DATA_ACK_FRAME:
                handleDataACKFrame(quicFrame);
                break;
            case ALL_ACK_FRAME:
                handleAllACKFrame(quicFrame);
                break;
            case BATCH_ACK_FRAME:
                handleBatchACKFrame(quicFrame);
                break;
            case BITMAP_ACK_FRAME:
                handleBitMapACKFrame(quicFrame);
                break;
            case PING_FRAME:
                handlePingFrame(quicFrame);
                break;
            case PONG_FRAME:
                handlePongFrame(quicFrame);
                break;
            case OFF_FRAME:
                handleOffFrame(quicFrame);
                break;
            case CANCEL_FRAME:
                handleCancelFrame(quicFrame);
                break;
            case UPDATE_WINDOW_FRAME:
                handleUpdateWindowFrame(quicFrame);
                break;
            default:
                break;
        }
    }

    private record DataFrameOutcome(boolean disconnectExpired, QuicFrame replyFrame, boolean shouldRelease) {
    }

    private void handleDataFrame(QuicFrame quicFrame) {
        DataFrameOutcome outcome;
        receiverLock.lock();
        try {
            outcome = handleDataFrameLocked(quicFrame);
        } finally {
            receiverLock.unlock();
        }
        if (outcome.disconnectExpired()) {
            disConnectRemoteByPeerId(peerId);
            return;
        }
        if (outcome.replyFrame() != null) {
            sendFrameWithoutResponse(outcome.replyFrame());
        }
        if (outcome.shouldRelease() && receiverLock.getHoldCount() == 0) {
            release();
        }
    }

    private DataFrameOutcome handleDataFrameLocked(QuicFrame quicFrame) {
        if (expired) {
            return new DataFrameOutcome(true, null, false);
        }
        // 已处理或已过期的数据直接取消，避免重复扣减接收窗口。
        Long finished = receiveMap.get(quicFrame.getDataId());
        if (finished != null) {
            QuicFrame reply = buildCancelFrame(quicFrame, localRwnd.get());
            if (finished > 0) {
                reply.setFrameType(QuicFrameEnum.ALL_ACK_FRAME.getCode());
            }
            return new DataFrameOutcome(false, reply, false);
        }
        // ========== 1. 基础参数准备 ==========
        long dataId = quicFrame.getDataId();
        int framePayloadSize = quicFrame.getFrameTotalLength();
        ReceiveQuicData receiveQuicData = receiveDataMap.get(dataId);
        if (receiveQuicData != null) {
            // 检查接收中的数据是否已过期。
            if (System.currentTimeMillis() - receiveQuicData.getStartReceiveTime() > receiveQuicData.getExpireTime()) {
                log.warn("[数据过期] dataId={}已过期，丢弃帧", dataId);
                receiveDataMap.remove(dataId);
                releaseReservedReceiveWindow(dataId);
                return new DataFrameOutcome(false, buildCancelFrame(quicFrame, localRwnd.get()), false);
            }
        } else {
            if (receiveDataMap.size() >= 16) {
                return new DataFrameOutcome(false, buildCancelFrame(quicFrame, localRwnd.get()), false);
            }
            int memory = Math.multiplyExact(quicFrame.getTotal(), QuicFrame.MAX_FRAME_TOTAL_LENGTH + 256);
            if (!memoryBudget.reserve(memory)) {
                return new DataFrameOutcome(false, buildCancelFrame(quicFrame, localRwnd.get()), false);
            }
            receiveMemory.put(dataId, memory);
            receiveQuicData = new ReceiveQuicData();
            receiveQuicData.setDataId(dataId);
            receiveQuicData.setConnectionId(quicFrame.getConnectionId());
            receiveQuicData.setTotal(quicFrame.getTotal());
            receiveQuicData.setRemoteAddress(quicFrame.getRemoteAddress());
            receiveQuicData.setStartReceiveTime(System.currentTimeMillis());
            receiveQuicData.setExpireTime(TRANSFER_LIFETIME_MS);
            receiveDataMap.put(dataId, receiveQuicData);
        }
        boolean newInboundFrame = !receiveQuicData.hasReceivedSequence(quicFrame.getSequence());
        // 仅对非空业务帧扣减窗口
        if (framePayloadSize > 0 && newInboundFrame) {
            // 窗口不足 → 缓存或拒绝
            if (!deductLocalWindow(framePayloadSize)) {
                QuicFrame replyFrame = handleWindowNotEnough(quicFrame);
                return new DataFrameOutcome(false, replyFrame, shouldReleaseAfterReceiverError());
            }
            reserveReceiveWindow(dataId, framePayloadSize);
            log.debug("[窗口扣减成功] dataId={}，扣减{}B，剩余窗口{}B",
                    dataId, framePayloadSize, localRwnd.get());
        }
        ReceiveResult receiveResult = receiveQuicData.handleFrame(quicFrame, localRwnd.get());
        // 接收窗口在数据完成、失败或过期后统一回补。
        if (!receiveResult.isSuccess()) {
            receiveDataMap.remove(dataId);
            releaseReservedReceiveWindow(dataId);
            return new DataFrameOutcome(false, buildCancelFrame(quicFrame, localRwnd.get()), false);
        }
        if (receiveResult.isCompleted()) {
            releaseReservedReceiveWindow(dataId);
            boolean delivered = deliverCompletedData(receiveQuicData, quicFrame);
            receiveDataMap.remove(dataId);
            if (!delivered) {
                return new DataFrameOutcome(false, buildCancelFrame(quicFrame, localRwnd.get()),
                        shouldReleaseAfterReceiverError());
            }
            receiveMap.put(dataId, System.currentTimeMillis());
        }
        return new DataFrameOutcome(false, receiveResult.getAckFrame(), shouldReleaseAfterReceiverError());
    }

    private boolean shouldReleaseAfterReceiverError() {
        return !expired && (expiredDataCount.get() >= EXPIRED_DATA_THRESHOLD
                || maliciousFrameCount.get() >= EXPIRED_DATA_THRESHOLD);
    }

    /** 解析已由传输层 SessionCipher 认证解密并重组的消息，优先交付等待响应的调用方，其余送入消费队列。 */
    private boolean deliverCompletedData(ReceiveQuicData receiveQuicData, QuicFrame sourceFrame) {
        byte[] combinedFullData = receiveQuicData.getCombinedFullData();
        if (combinedFullData == null) {
            log.error("[receive complete failed] connectionId={} dataId={} combined data is null",
                    connectionId, sourceFrame.getDataId());
            return false;
        }
        try {
            QuicMsg quicMsg = QuicMsg.fromWire(connectionId, sourceFrame.getDataId(), combinedFullData);
            return (connectionManager != null && connectionManager.completeResponse(quicMsg))
                    || transportState.pushCompleteMsg(quicMsg);
        } catch (Exception e) {
            int badCount = expiredDataCount.incrementAndGet();
            log.error("[decode received data failed] connectionId={} peerId={} dataId={} badDataCount={}",
                    connectionId, peerId, sourceFrame.getDataId(), badCount, e);
            InetSocketAddress errorRemoteAddress = sourceFrame.getRemoteAddress() == null
                    ? remoteAddress
                    : sourceFrame.getRemoteAddress();
            transferErrorEvents.publish(P2PTransferErrorRecord.now(
                    peerId,
                    errorRemoteAddress == null ? "" : errorRemoteAddress.toString(),
                    P2PErrorCode.RECEIVE_DECRYPT_FAILED,
                    "decode received data failed",
                    sourceFrame.getDataId(),
                    connectionId,
                    e));
            return false;
        }
    }

    private boolean deductLocalWindow(int bytes) {
        if (bytes <= 0) {
            return true;
        }
        receiverLock.lock();
        try {
            int current = localRwnd.get();
            if (current < bytes) {
                return false;
            }
            localRwnd.set(current - bytes);
            return true;
        } finally {
            receiverLock.unlock();
        }
    }

    private void releaseLocalWindow(int bytes) {
        if (bytes <= 0) {
            return;
        }
        receiverLock.lock();
        try {
            int next = Math.min(INIT_WINDOW_SIZE, localRwnd.get() + bytes);
            localRwnd.set(next);
        } finally {
            receiverLock.unlock();
        }
    }

    private void reserveReceiveWindow(long dataId, int bytes) {
        if (bytes <= 0) {
            return;
        }
        receiveWindowReservations
                .computeIfAbsent(dataId, key -> new AtomicInteger())
                .addAndGet(bytes);
    }

    private void releaseReservedReceiveWindow(long dataId) {
        Integer memory = receiveMemory.remove(dataId);
        if (memory != null) {
            memoryBudget.release(memory);
        }
        AtomicInteger reserved = receiveWindowReservations.remove(dataId);
        if (reserved == null) {
            return;
        }
        int bytes = reserved.get();
        if (bytes > 0) {
            releaseLocalWindow(bytes);
            consumeWaitQueue();
            log.debug("[接收窗口回补] dataId={} bytes={} localWindow={}", dataId, bytes, localRwnd.get());
        }
    }

    private void handleDataACKFrame(QuicFrame quicFrame) {
        long dataId = quicFrame.getDataId();
        int sequence = quicFrame.getSequence();
        int i = quicFrame.readAckFrameWindowSize();//窗口大小
        boolean acked = false;
        senderLock.lock();
        try {
            SendQuicData sendQuicData = unAckedDataMap.get(dataId);
            if (sendQuicData != null && !sendQuicData.isExpired() && !sendQuicData.isCompleted()) {
                //修改远程窗口 将远程窗口 设置为i
                updateRemoteReceiveWindow(i);
                //通知数据来处理
                boolean isCompleted = sendQuicData.onAckReceived(sequence);
                int ackedBytes;
                if (isCompleted) {
                    //立即删除不做任何判断
                    removeSendData(dataId);
                    //将这个ID加入到已经发送
                    sendMap.put(dataId, System.currentTimeMillis());
                    //通知队列
                    ackedBytes = frameSendQueue.ackAllFramesByDataId(dataId);
                } else {
                    //通知队列
                    ackedBytes = frameSendQueue.ackFrame(dataId, sequence);
                }
                if (ackedBytes > 0) {
                    onAckedOutboundBytes(ackedBytes);
                    acked = true;
                }
            }
        } finally {
            senderLock.unlock();
        }
        if (acked) {
            pickUnAckedFrames();
        }
    }

    private void onAckedOutboundBytes(int ackedBytes) {
        if (ackedBytes <= 0) {
            return;
        }
        pathMtuEstimator.onAckedBytes(ackedBytes);
        MAX_FRAME_PAYLOAD = pathMtuEstimator.currentPayloadBytes();
        congestionWindow.onAckedBytes(ackedBytes, MAX_FRAME_PAYLOAD);
    }

    private void handleAllACKFrame(QuicFrame quicFrame) {
        long dataId = quicFrame.getDataId();
        int i = quicFrame.readAckFrameWindowSize();//窗口大小
        log.info("handleAllACKFrame接收方窗口{}", i);
        boolean acked = false;
        senderLock.lock();
        try {
            SendQuicData sendQuicData = unAckedDataMap.get(dataId);
            if (sendQuicData != null && !sendQuicData.isExpired() && !sendQuicData.isCompleted()) {
                //修改远程窗口 将远程窗口 设置为i
                updateRemoteReceiveWindow(i);
                //将这个ID加入到已经发送
                sendMap.put(dataId, System.currentTimeMillis());
                //立即删除不做任何判断
                removeSendData(dataId);
                //通知队列
                int ackedBytes = frameSendQueue.ackAllFramesByDataId(dataId);
                if (ackedBytes > 0) {
                    onAckedOutboundBytes(ackedBytes);
                    acked = true;
                }
            }
        } finally {
            senderLock.unlock();
        }
        if (acked) {
            pickUnAckedFrames();
        }
    }

    private void handleBatchACKFrame(QuicFrame quicFrame) {
        long dataId = quicFrame.getDataId();
        int i = quicFrame.readBatchAckFrameWindowSize();
        log.debug("handleBatchACKFrame 窗口大小是{}", i);
        boolean acked = false;
        senderLock.lock();
        try {
            SendQuicData sendQuicData = unAckedDataMap.get(dataId);
            if (sendQuicData != null && !sendQuicData.isExpired() && !sendQuicData.isCompleted()) {
                //修改远程窗口 将远程窗口 设置为i
                updateRemoteReceiveWindow(i);
                int[] ints = quicFrame.readBatchAckFrameSequences();
                AckResult ackResult = sendQuicData.handleBatchACKFrame(ints);
                int ackedBytes = 0;
                if (ackResult.isSuccess()) {
                    boolean completed = ackResult.isCompleted();
                    if (completed) {
                        //将这个ID加入到已经发送
                        sendMap.put(dataId, System.currentTimeMillis());
                        //立即删除不做任何判断
                        removeSendData(dataId);
                        //通知队列
                        ackedBytes = frameSendQueue.ackAllFramesByDataId(dataId);
                    } else {
                        ackedBytes = frameSendQueue.batchAckFrame(dataId, ints);
                    }
                }
                if (ackedBytes > 0) {
                    onAckedOutboundBytes(ackedBytes);
                    acked = true;
                }
            }
        } finally {
            senderLock.unlock();
        }
        if (acked) {
            pickUnAckedFrames();
        }
    }

    private void handleBitMapACKFrame(QuicFrame quicFrame) {
        long dataId = quicFrame.getDataId();
        boolean acked = false;
        senderLock.lock();
        try {
            SendQuicData sendQuicData = unAckedDataMap.get(dataId);
            if (sendQuicData != null && !sendQuicData.isExpired() && !sendQuicData.isCompleted()) {
                AckResult ackResult = sendQuicData.handleBitMapACKFrame(quicFrame.getPayload());
                int ackedBytes = 0;
                if (ackResult.isSuccess()) {
                    updateRemoteReceiveWindow(ackResult.getReceiveWindow());
                    if (ackResult.isCompleted()) {
                        sendMap.put(dataId, System.currentTimeMillis());
                        removeSendData(dataId);
                        ackedBytes = frameSendQueue.ackAllFramesByDataId(dataId);
                    } else {
                        ackedBytes = frameSendQueue.batchAckFrame(dataId, ackResult.getNewlyAckedSequences());
                    }
                }
                if (ackedBytes > 0) {
                    onAckedOutboundBytes(ackedBytes);
                    acked = true;
                }
            }
        } finally {
            senderLock.unlock();
        }
        if (acked) {
            pickUnAckedFrames();
        }
    }

    private void handleUpdateWindowFrame(QuicFrame quicFrame) {
        int i = quicFrame.readAckFrameWindowSize();//窗口大小
        log.info("handleUpdateWindowFrame接收方窗口{}", i);
        senderLock.lock();
        try {
            updateRemoteReceiveWindow(i);
        } finally {
            senderLock.unlock();
        }
        pickUnAckedFrames();
    }

    private void handleCancelFrame(QuicFrame quicFrame) {
        handleAllACKFrame(quicFrame);
    }

    private void handleOffFrame(QuicFrame quicFrame) {
        release();
    }

    private void handlePongFrame(QuicFrame quicFrame) {
        log.debug("收到pong帧{}", quicFrame);
        lastSeen = System.currentTimeMillis();
        Long pingTime = pingSendTimeMap.remove(quicFrame.getDataId());
        if (pingTime != null) {
            lastRttMillis = Math.max(0, lastSeen - pingTime);
        }
    }

    private void handlePingFrame(QuicFrame quicFrame) {
        log.debug("处理ping{}", quicFrame);
        QuicFrame pongFrame = new QuicFrame();//已经释放
        //更新连接访问时间
        lastSeen = System.currentTimeMillis();
        //回复PONG帧
        pongFrame.setConnectionId(connectionId);
        pongFrame.setDataId(quicFrame.getDataId()); // 临时数据ID
        pongFrame.setFrameType(QuicFrameEnum.PONG_FRAME.getCode());
        pongFrame.setTotal(1); // 单帧无需分片
        pongFrame.setSequence(0);
        pongFrame.setFrameTotalLength(QuicFrame.FIXED_HEADER_LENGTH); // 无载荷
        pongFrame.setRemoteAddress(quicFrame.getRemoteAddress());
        sendFrameWithoutResponse(pongFrame);
    }

    /**
     * 释放连接  停止所有的数据发送（严格按 senderLock -> receiverLock 顺序加锁，避免死锁）
     */
    public void release() {
        senderLock.lock();
        try {
            receiverLock.lock();
            try {
                if (expired) {
                    return;
                }
                expired = true;
                receiveMemory.values().forEach(memoryBudget::release);
                receiveMemory.clear();
                sendMemory.values().forEach(memoryBudget::release);
                sendMemory.clear();
                windowWaitQueue.clear();
                pingSendTimeMap.clear();
                sendMap.clear();
                receiveMap.clear();
                if (sessionCipher != null) {
                    sessionCipher.close();
                }

                //发送数据
                unAckedDataMap.clear();
                unAckedDataSet.clear();
                frameSendQueue.clear();

                //接收数据
                receiveDataMap.clear();
                receiveWindowReservations.clear();
            } finally {
                receiverLock.unlock();
            }
        } finally {
            senderLock.unlock();
        }
    }

    /**
     * 给目标节点发送ping
     */
    public void ping() {
        if (expired) {
            return;
        }
        //发送ping
        QuicFrame pingFrame = new QuicFrame();
        try {
            // 主动发送PING帧
            long dataId = transportState.nextId();
            pingFrame.setConnectionId(connectionId);
            pingFrame.setDataId(dataId);
            pingFrame.setFrameType(QuicFrameEnum.PING_FRAME.getCode());
            pingFrame.setTotal(1);
            pingFrame.setSequence(0);
            pingFrame.setFrameTotalLength(QuicFrame.FIXED_HEADER_LENGTH);
            pingFrame.setRemoteAddress(remoteAddress);
            pingSendTimeMap.put(dataId, System.currentTimeMillis());
            sendFrameWithoutResponse(pingFrame);
        } catch (Exception e) {
            log.error("[出站心跳异常] 连接ID:{}", connectionId, e);
        }
    }

    /**
     * 清理过期数据（发送/接收分别独立加锁，互不阻塞）
     */
    public void cleanExpiredData() {
        long currentTime = System.currentTimeMillis();
        if (expired) {
            return;
        }
        try {
            senderLock.lock();
            try {
                if (!expired) {
                    cleanExpiredSendData(currentTime);
                }
            } finally {
                senderLock.unlock();
            }

            receiverLock.lock();
            try {
                if (!expired) {
                    cleanExpiredReceiveData(currentTime);
                }
            } finally {
                receiverLock.unlock();
            }
        } catch (Exception e) {
            log.error("[清理过期数据异常] connectionId={}", connectionId, e);
        }
    }

    /**
     * 清理过期的接收数据
     * 规则：
     * - 超期未完成重组 → 删除+回补本地接收窗口
     * - 已完成重组 → 从映射表中移除，并在 receiveMap 中标记
     */
    private void cleanExpiredReceiveData(long currentTime) {
        if (receiveDataMap.isEmpty()) {
            return;
        }

        // 遍历接收数据（使用迭代器保证并发安全）
        Iterator<Map.Entry<Long, ReceiveQuicData>> iterator = receiveDataMap.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, ReceiveQuicData> entry = iterator.next();
            long dataId = entry.getKey();
            ReceiveQuicData receiveData = entry.getValue();

            // 1. 数据已完成接收 → 标记并移除
            if (receiveData.isCompleted()) {
                log.debug("[接收数据完成] dataId={} 清理", dataId);
                receiveMap.put(dataId, currentTime); // 标记为已处理
                iterator.remove();
                releaseReservedReceiveWindow(dataId);
                continue;
            }

            // 2. 数据过期（超期未完成重组）→ 回补窗口+删除
            long startReceiveTime = receiveData.getStartReceiveTime();
            long expireTime = receiveData.getExpireTime();  // 从首次接收起算的整条消息重组时限
            if (currentTime - startReceiveTime > expireTime) {
                log.warn("[接收数据过期] dataId={} 超过{}ms未完成重组", dataId, expireTime);
                // 删除数据
                iterator.remove();
                receiveMap.put(dataId, -currentTime); // 传输失败时，不能向发送方确认数据已送达。
                // 坏数据计数+1
                releaseReservedReceiveWindow(dataId);
                expiredDataCount.incrementAndGet();
            }
        }
    }

    /**
     * 清理过期的发送数据
     * 规则：
     * - 超时（未在超时时间内收到ACK）：标记为待重传（仅重传1次，避免无限重传）
     * - 过期（超期未完成）：直接删除 + 回补远程接收窗口
     * - 已完成/已处理：直接删除
     */
    private void cleanExpiredSendData(long currentTime) {
        if (unAckedDataSet.isEmpty()) {
            return;
        }

        // 加锁保证并发安全（避免遍历过程中数据被修改）
        // 遍历所有待确认的dataId（使用迭代器遍历，但使用Set.remove()删除）
        Iterator<Long> iterator = unAckedDataSet.iterator();
        while (iterator.hasNext()) {
            Long dataId = iterator.next();
            SendQuicData sendData = unAckedDataMap.get(dataId);

            // 数据已被移除（空指针保护）
            if (sendData == null) {
                unAckedDataSet.remove(dataId);
                continue;
            }

            // 1. 数据已完成发送 → 直接删除
            if (sendData.isCompleted()) {
                removeSendData(dataId);
                sendMap.put(dataId, currentTime); // 标记为已处理，避免重复ACK
                log.debug("[清理发送数据] dataId={} 已完成发送，移除", dataId);
                continue;
            }

            // 2. 计算超时/过期时间
            long sendTime = sendData.getSendTime();
            long timeout = sendData.getTimeout(); // 单次发送超时（500ms）
            long expireTime = sendData.getExpireTime();  // 从发送起算的整条消息存活时限
            long timeoutDeadline = sendTime + timeout;
            long expireDeadline = sendTime + expireTime;

            // 3. 超时
            if (currentTime > timeoutDeadline && currentTime <= expireDeadline
                    && frameSendQueue.retransmitFrame(dataId, timeout) > 0) {
                sendData.incrementRetryCount(); // 此处统计总重试次数，重试上限按帧计算。
                congestionWindow.onTimeout();
                pathMtuEstimator.onPotentialBlackHole();
                MAX_FRAME_PAYLOAD = pathMtuEstimator.currentPayloadBytes();
                log.debug("[发送数据超时] dataId={} 超时，准备重传（重传次数={}）", dataId, sendData.getRetryCount());
                // 重传逻辑：将数据ID放回队首，优先发送
                unAckedDataSet.offerFirst(dataId);
                //单帧超过150ms未ACK的都重新发送
                continue;
            }

            // 4. 数据过期（超期未完成）→ 删除+回补远程接收窗口
            if (currentTime > expireDeadline) {
                log.warn("[发送数据过期] dataId={} 超过{}ms未完成", dataId, expireTime);
                // 删除数据
                congestionWindow.onTimeout();
                pathMtuEstimator.onPotentialBlackHole();
                MAX_FRAME_PAYLOAD = pathMtuEstimator.currentPayloadBytes();
                frameSendQueue.expireDataById(dataId);
                removeSendData(dataId);
                sendMap.put(dataId, currentTime); // 标记为已处理
                // 坏数据计数+1
                expiredDataCount.incrementAndGet();
            }
        }
    }

    /**
     * 移除已完成/已确认的发送数据（统一包装类参数，null安全）
     * @param dataId 数据ID（允许null，null时直接返回）
     */
    private void removeSendData(Long dataId) {
        if (dataId != null) {
            Integer memory = sendMemory.remove(dataId);
            if (memory != null) {
                memoryBudget.release(memory);
            }
        }
        // 前置null校验：避免无意义的移除操作，同时打日志便于排查
        if (dataId == null) {
            log.warn("[移除已完成数据] 数据ID为null，跳过移除操作");
            return;
        }
        // 先删Set（遍历依赖），再删Map，逻辑不变
        boolean isSetRemoved = unAckedDataSet.remove(dataId);
        boolean isMapRemoved = unAckedDataMap.remove(dataId) != null;
        // 日志细化：区分“存在并移除”和“不存在”，便于排查数据一致性问题
        if (isSetRemoved || isMapRemoved) {
            log.debug("[移除已完成数据] dataId={}，Set移除={}，Map移除={}", dataId, isSetRemoved, isMapRemoved);
        } else {
            log.debug("[移除已完成数据] dataId={} 不存在，无需移除", dataId);
        }
    }

    /**
     * 构建发送数据
     * @param connectionId 连接ID
     * @param dataId 数据ID
     * @param sendData 需要发送的数据
     * @param maxFrameSize 每帧最多maxFrameSize字节
     * @return
     */
    public static SendQuicData buildSendData(long connectionId, long dataId,
            byte[] sendData, InetSocketAddress remoteAddress, int maxFrameSize) {
        // 前置校验
        if (sendData == null) {
            throw new IllegalArgumentException("数据不能为空");
        }
        if (maxFrameSize <= 0) {
            throw new IllegalArgumentException("单帧最大帧载荷长度必须大于0，当前值: " + maxFrameSize);
        }
        if (remoteAddress == null) {
            throw new IllegalArgumentException("目标地址不能为空");
        }

        SendQuicData quicData = new SendQuicData();
        quicData.setConnectionId(connectionId);
        quicData.setDataId(dataId);

        int fullDataLength = sendData.length;
        int totalFrames = (fullDataLength + maxFrameSize - 1) / maxFrameSize;
        //如果总帧数大于MAX_FRAME 直接报错
        if (totalFrames > MAX_FRAME) {
            log.info("当前帧数量{} ", totalFrames);
            throw new IllegalArgumentException("帧数量超出最大限制");
        }
        // 计算分片总数：向上取整（避免因整数除法丢失最后一个不完整分片）
        quicData.setTotal(totalFrames);//分片总数
        quicData.setFrameArray(new QuicFrame[totalFrames]);
        // 2. 分片构建QuicFrame
        try {
            for (int sequence = 0; sequence < totalFrames; sequence++) {
                // 创建帧实例
                QuicFrame frame = new QuicFrame();
                frame.setConnectionId(connectionId);
                frame.setDataId(dataId);
                frame.setTotal(totalFrames);
                frame.setFrameType(QuicFrameEnum.DATA_FRAME.getCode());
                frame.setSequence(sequence);
                frame.setRemoteAddress(remoteAddress);

                int startIndex = sequence * maxFrameSize;
                int endIndex = Math.min(startIndex + maxFrameSize, fullDataLength);
                int currentPayloadLength = endIndex - startIndex;

                // 截取载荷数据（从原始数据复制对应区间）
                byte[] payload = new byte[currentPayloadLength];
                System.arraycopy(sendData, startIndex, payload, 0, currentPayloadLength);
                // 设置帧的总长度（固定头部 + 实际载荷长度）
                frame.setFrameTotalLength(QuicFrame.FIXED_HEADER_LENGTH + currentPayloadLength);
                frame.setPayload(payload);
                quicData.getFrameArray()[sequence] = frame;
                log.debug("构建分片完成: connectionId={}, dataId={}, 序列号={}, 载荷长度={}, 总长度={}",
                        connectionId, dataId, sequence, currentPayloadLength, frame.getFrameTotalLength());
            }
            quicData.setSize(sendData.length);
        } catch (Exception e) {
            log.error("构建QuicData失败 connectionId={}, dataId={}", connectionId, dataId, e);
            // 异常时释放已创建的帧
            throw new RuntimeException("构建QuicData失败", e);
        }
        return quicData;
    }

    @Override
    public byte[] sendData(String peerId, ProtocolEnum protocol, byte[] sendMsg, int time) {
        try {
            P2PMessage p2PMessage = newRequestMessage(resolveLocalPeerId(), protocol, sendMsg);
            byte[] serialize = p2PMessage.serialize();
            String requestId = bytesToHex(p2PMessage.getRequestId());
            CompletableFuture<P2PMessage> responseFuture = null;
            if (protocol.isHasResponse()) {
                responseFuture = new CompletableFuture<>();
                transportState.getMsgExpectedConnections().put(requestId, connectionId);
                transportState.getMsgResponseFutureCache().put(requestId, responseFuture);
            }
            sendData(serialize);
            if (protocol.isHasResponse()) {
                try {
                    byte[] data = responseFuture.get(time, TimeUnit.MILLISECONDS).serialize();
                    log.debug("返回结果时间{}", System.currentTimeMillis());
                    return data;
                } finally {
                    transportState.getMsgResponseFutureCache().invalidate(requestId);
                    transportState.getMsgExpectedConnections().invalidate(requestId);
                }
            } else {
                return null;
            }
        } catch (Exception e) {
            log.error("发送数据失败", e);
            return null;
        }
    }

    /** 为消息预留传输内存，再按路径负载上限分片入队，等待发送与确认（传输层已由 SessionCipher 逐帧加密认证）。 */
    @Override
    public void sendData(byte[] data) {
        boolean shouldDispatch = false;
        senderLock.lock();
        try {
            if (data == null || data.length == 0 || data.length > 8_100_000 || unAckedDataMap.size() >= 32
                    || unAckedDataMap.values().stream()
                            .mapToLong(value -> value.getFrameArray() == null ? 0
                                    : (long) value.getFrameArray().length * QuicFrame.MAX_FRAME_TOTAL_LENGTH)
                            .sum() + data.length > 16L * 1024 * 1024) {
                throw new IllegalArgumentException("Per-connection send budget exceeded");
            }
            if (expired) {
                log.warn("[send data skipped] connectionId={} peerId={} is expired", connectionId, peerId);
                return;
            }
            long dataId = transportState.nextId();
            int memory = Math.addExact(data.length * 2,
                    ((data.length + MAX_FRAME_PAYLOAD - 1) / MAX_FRAME_PAYLOAD) * 256);
            if (!memoryBudget.reserve(memory)) {
                throw new IllegalStateException("Global transport memory budget reached");
            }
            sendMemory.put(dataId, memory);
            SendQuicData sendQuicData;
            try {
                sendQuicData = buildSendData(connectionId, dataId, data, remoteAddress, MAX_FRAME_PAYLOAD);
            } catch (RuntimeException failed) {
                removeSendData(dataId);
                throw failed;
            }

            sendQuicData.setSendTime(System.currentTimeMillis());
            // 发送超时计算：结合最近RTT和数据分片数量，避免固定超时导致误重传。
            int sendTimeoutMillis = calculateSendTimeoutMillis(data.length);
            sendQuicData.setTimeout(sendTimeoutMillis);
            sendQuicData.setExpireTime(TRANSFER_LIFETIME_MS);

            //存入未确认数据映射（唯一存储位置）
            unAckedDataMap.put(dataId, sendQuicData);//存数据
            unAckedDataSet.offerLast(dataId); // 再存ID到队尾

            // 构建帧元数据列表（仅传元数据，不传完整帧）
            List<BoundedFrameSendQueue.FrameMeta> frameMetas = new ArrayList<>();
            for (QuicFrame frame : sendQuicData.getFrameArray()) {
                frameMetas.add(new BoundedFrameSendQueue.FrameMeta(
                        frame.getDataId(),
                        frame.getSequence(),
                        frame.getFrameTotalLength()));
            }
            // 批量入队元数据
            boolean enqueueSuccess = frameSendQueue.batchEnqueuePending(frameMetas, PRIORITY_NORMAL);
            if (!enqueueSuccess) {
                frameSendQueue.expireDataById(dataId);
                removeSendData(dataId);
                log.warn("[发送数据入队失败] dataId={} size={}B，已清理待发送数据", dataId, data.length);
                return;
            }
            shouldDispatch = true;
        } finally {
            senderLock.unlock();
        }
        if (shouldDispatch) {
            pickUnAckedFrames();
        }
    }

    /**
     * 计算发送方可发送的字节数（核心公式）
     * 可发送量 = 远程窗口 - 已发送未确认字节数
     */
    private int calculateSendTimeoutMillis(int dataBytes) {
        long rttMillis = lastRttMillis > 0 ? lastRttMillis : 200;
        long timeoutMillis = rttMillis * 3 + 100; // 超时时间包含接收方延迟发送 ACK 的预留时间。
        return (int) Math.max(300, Math.min(3000, timeoutMillis));
    }

    private int calculateAvailableSendBytes() {
        senderLock.lock(); // 仅加发送方锁
        try {
            int nextFrameBytes = frameSendQueue.peekNextPendingFrameSize();
            if (nextFrameBytes <= 0) {
                return 0;
            }

            int inflightBytes = Math.max(0, frameSendQueue.getSentUnAckedSize());
            int remoteWindowBytes = Math.max(0, remoteRwnd.get());
            int connectionWindowBytes = Math.min(remoteWindowBytes, congestionWindow.get());
            int availableBytes = Math.max(0, connectionWindowBytes - inflightBytes);
            if (availableBytes < nextFrameBytes) {
                return 0;
            }

            int pacingBytes = calculatePacingBytes(nextFrameBytes);
            int requestedBytes = Math.min(availableBytes, pacingBytes);
            int reservedBytes = reserveGlobalOutboundBytes(requestedBytes);
            if (reservedBytes >= nextFrameBytes) {
                return reservedBytes;
            }

            refundGlobalOutboundBytes(reservedBytes);
            return 0;
        } finally {
            senderLock.unlock();
        }
    }

    private int calculatePacingBytes(int nextFrameBytes) {
        int frameBudget = Math.max(nextFrameBytes, MAX_FRAME_PAYLOAD + QuicFrame.FIXED_HEADER_LENGTH);
        int halfCongestionWindow = Math.max(nextFrameBytes, congestionWindow.get() / 2);
        int burstLimit = safeMultiply(frameBudget, 32);
        return Math.max(nextFrameBytes, Math.min(halfCongestionWindow, burstLimit));
    }

    private int safeMultiply(int value, int multiplier) {
        if (value <= 0 || multiplier <= 0) {
            return 0;
        }
        if (value > Integer.MAX_VALUE / multiplier) {
            return Integer.MAX_VALUE;
        }
        return value * multiplier;
    }

    private void updateRemoteReceiveWindow(int advertisedWindowBytes) {
        int normalizedWindow = Math.max(0, Math.min(advertisedWindowBytes, INIT_WINDOW_SIZE));
        remoteRwnd.set(normalizedWindow);
    }

    public void pickUnAckedFrames() {
        List<QuicFrame> quicFrames;
        int reservedBytes;
        senderLock.lock();
        try {
            if (expired || frameSendQueue.isPendingEmpty()) {
                return;
            }
            reservedBytes = calculateAvailableSendBytes();
            if (reservedBytes <= 0) {
                return;
            }
            quicFrames = frameSendQueue.takePendingToSent(reservedBytes);
        } finally {
            senderLock.unlock();
        }
        int submittedBytes = 0;
        for (QuicFrame quicFrame : quicFrames) {
            if (sendFrameWithoutResponse(quicFrame)) {
                submittedBytes += quicFrame.getFrameTotalLength();
            }
        }
        if (reservedBytes > submittedBytes) {
            refundGlobalOutboundBytes(reservedBytes - submittedBytes);
        }
    }

    // 构建数据取消帧
    private QuicFrame buildCancelFrame(QuicFrame sourceFrame, int receiveWindow) {
        QuicFrame cancelFrame = new QuicFrame();
        cancelFrame.setConnectionId(sourceFrame.getConnectionId());
        cancelFrame.setDataId(sourceFrame.getDataId());
        cancelFrame.setFrameType(QuicFrameEnum.CANCEL_FRAME.getCode());
        cancelFrame.setTotal(0);
        cancelFrame.setSequence(0);
        cancelFrame.setRemoteAddress(sourceFrame.getRemoteAddress());
        cancelFrame.writeAckFrameWindowSize(receiveWindow);
        cancelFrame.setFrameTotalLength(QuicFrame.FIXED_HEADER_LENGTH + Integer.BYTES);
        return cancelFrame;
    }

    private QuicFrame buildUpdateWindow(QuicFrame sourceFrame) {
        QuicFrame updateFrame = new QuicFrame();
        updateFrame.setConnectionId(sourceFrame.getConnectionId());
        updateFrame.setDataId(sourceFrame.getDataId());
        updateFrame.setFrameType(QuicFrameEnum.UPDATE_WINDOW_FRAME.getCode());
        updateFrame.setTotal(0);
        updateFrame.setSequence(0);
        updateFrame.setRemoteAddress(sourceFrame.getRemoteAddress());
        updateFrame.writeAckFrameWindowSize(localRwnd.get());
        updateFrame.setFrameTotalLength(QuicFrame.FIXED_HEADER_LENGTH + Integer.BYTES);
        return updateFrame;
    }

    // 新增：窗口不足时的合法帧缓存队列（有界，防OOM）
    private final Deque<QuicFrame> windowWaitQueue = new ConcurrentLinkedDeque<>();
    // 新增：恶意帧计数（防攻击）
    private final AtomicInteger maliciousFrameCount = new AtomicInteger(0);
    private static final int WAIT_QUEUE_MAX_SIZE = 1024; // 窗口不足时的帧缓存队列上限

    /**
     * 窗口不足时的处理逻辑（缓存合法帧/拒绝恶意帧），返回待在锁外发送的控制帧
     */
    private QuicFrame handleWindowNotEnough(QuicFrame frame) {
        int currentLocal = localRwnd.get();
        int frameSize = frame.getFrameTotalLength();
        log.warn("[窗口不足] dataId={}，需要{}B，剩余{}B", frame.getDataId(), frameSize, currentLocal);

        if (frameSize > INIT_WINDOW_SIZE) {
            int maliciousCount = maliciousFrameCount.incrementAndGet();
            log.warn("[窗口不足] 单帧超过接收窗口，拒绝 dataId={} frameSize={}B limit={}B maliciousCount={}",
                    frame.getDataId(), frameSize, INIT_WINDOW_SIZE, maliciousCount);
            return buildCancelFrame(frame, currentLocal);
        }

        // 队列未满 → 缓存合法帧，后续重试
        if (windowWaitQueue.size() < WAIT_QUEUE_MAX_SIZE) {
            windowWaitQueue.offerLast(frame);
            log.debug("[缓存窗口不足帧] dataId={}，队列当前大小={}", frame.getDataId(), windowWaitQueue.size());
            // 发送“窗口不足”的ACK帧，让发送方限流
            return buildUpdateWindow(frame);
        } else {
            // 队列已满（可能是攻击）→ 直接拒绝
            maliciousFrameCount.incrementAndGet();
            log.warn("[队列已满] 拒绝窗口不足帧 | dataId={}，队列上限={}", frame.getDataId(), WAIT_QUEUE_MAX_SIZE);
            return buildCancelFrame(frame, currentLocal);
        }
    }

    /**
     * 消费窗口不足时缓存的帧（窗口回补后重试）
     */
    private void consumeWaitQueue() {
        if (windowWaitQueue.isEmpty()) {
            return;
        }
        // 每次最多消费10帧，避免窗口再次耗尽
        int consumeCount = 0;
        while (!windowWaitQueue.isEmpty() && consumeCount < 10) {
            QuicFrame cachedFrame = windowWaitQueue.pollFirst();
            if (cachedFrame == null) {
                break;
            }
            int frameSize = cachedFrame.getFrameTotalLength();
            // 检查窗口是否足够
            if (localRwnd.get() >= frameSize) {
                handleDataFrame(cachedFrame); // 递归处理缓存帧
                consumeCount++;
            } else {
                windowWaitQueue.offerFirst(cachedFrame);
                break; // 窗口再次不足，停止消费
            }
        }
        log.debug("[消费缓存队列] 处理{}帧，剩余队列大小={}", consumeCount, windowWaitQueue.size());
    }
}
