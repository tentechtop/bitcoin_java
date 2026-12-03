package com.bit.coin.p2p.conn;

import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TransportRecoveryTest {

    @Test
    void staleRelayCleanupPreservesReplacementAndReleasesDependentCircuit() {
        QuicConnectionManager manager = spy(new QuicConnectionManager());
        doReturn(true).when(manager).sendFrameWithoutResponse(any());
        QuicConnection old = new QuicConnection(manager), replacement = new QuicConnection(manager),
                circuit = new QuicConnection(manager);
        old.setConnectionId(1);
        old.setPeerId("relay");
        old.setExpired(true);
        replacement.setConnectionId(2);
        replacement.setPeerId("relay");
        circuit.setConnectionId(3);
        circuit.setPeerId("target");
        circuit.setRelayPath(new RelayPath(1, "target"));
        manager.getConnectionMap().put(1L, old);
        manager.getConnectionMap().put(2L, replacement);
        manager.getConnectionMap().put(3L, circuit);
        manager.getPeerConnectionMap().put("relay", 2L);
        manager.getPeerConnectionMap().put("target", 3L);
        try {
            manager.checkConnection(); // 本单元测试未启动调度器，因此手动触发检查。
            assertEquals(2L, manager.getPeerConnectionMap().get("relay"));
            assertNull(manager.getConnection(3));
            assertTrue(circuit.isExpired());
        } finally {
            manager.clearAllConnections();
        }
    }

    @Test
    void independentConnectionManagersDoNotShareConnectionsOrPeerIndices() {
        QuicConnectionManager first = new QuicConnectionManager();
        QuicConnectionManager second = new QuicConnectionManager();
        QuicConnection conn = new QuicConnection(first);
        conn.setConnectionId(10L);
        conn.setPeerId("peer-alpha");
        first.getConnectionMap().put(10L, conn);
        first.getPeerConnectionMap().put("peer-alpha", 10L);

        assertEquals(1, first.getConnectionCount());
        assertEquals(0, second.getConnectionCount());
        assertNull(second.getConnection(10L));
        assertNull(second.getConnectionByPeerId("peer-alpha"));

        first.clearAllConnections();
    }

    @Test
    void exactSendBudgetDoesNotRemoveTheNextUnsentFrame() {
        var map = new ConcurrentHashMap<Long, SendQuicData>();
        SendQuicData data = data();
        map.put(2L, data);
        BoundedFrameSendQueue queue = new BoundedFrameSendQueue(map);
        for (QuicFrame frame : data.getFrameArray()) {
            assertTrue(queue.enqueuePending(2, frame.getSequence(), frame.getFrameTotalLength(), 1));
        }
        Set<Integer> taken = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            var frames = queue.takePendingToSent(30);
            assertEquals(1, frames.size());
            taken.add(frames.getFirst().getSequence());
        }
        assertEquals(Set.of(0, 1, 2), taken);
        assertTrue(queue.isPendingEmpty());
        assertEquals(90, queue.getSentUnAckedSize());
        assertEquals(90, queue.ackAllFramesByDataId(2));
    }

    @Test
    void retriesAreBoundedPerFrameSoLatePacketsRetainTheirRecoveryBudget() {
        var map = new ConcurrentHashMap<Long, SendQuicData>();
        SendQuicData data = data();
        map.put(2L, data);
        var now = new AtomicLong(1);
        BoundedFrameSendQueue queue = new BoundedFrameSendQueue(map, now::get);
        queue.enqueuePending(2, 0, 30, 1);
        queue.takePendingToSent(30);
        for (int i = 0; i < SendQuicData.MAX_FRAME_RETRIES; i++) {
            now.addAndGet(4000);
            assertEquals(1, queue.retransmitFrame(2, 300));
            assertEquals(1, queue.takePendingToSent(30).size());
            data.incrementRetryCount();
        }
        now.addAndGet(4000);
        assertEquals(0, queue.retransmitFrame(2, 300));
        queue.enqueuePending(2, 1, 30, 1);
        queue.takePendingToSent(30);
        now.addAndGet(4000);
        assertEquals(1, queue.retransmitFrame(2, 300));
        assertEquals(1, queue.takePendingToSent(30).getFirst().getSequence());
        data.setSendTime(System.currentTimeMillis() - 6000);
        now.addAndGet(4000);
        assertEquals(0, queue.retransmitFrame(2, 300));
    }

    @Test
    void deliveredDuplicateGetsAllAckWhileExpiredTransferGetsCancel() {
        QuicConnectionManager manager = spy(new QuicConnectionManager());
        List<QuicFrame> replies = new ArrayList<>();
        doAnswer(call -> {
            replies.add(call.getArgument(0));
            return true;
        }).when(manager).sendFrameWithoutResponse(any());
        QuicConnection connection = new QuicConnection(manager);
        connection.setConnectionId(1);
        try {
            byte[] message = com.bit.coin.p2p.protocol.P2PMessage.newRequestMessage(new byte[32],
                    com.bit.coin.p2p.protocol.ProtocolEnum.TEXT_V1, new byte[] { 1, 2, 3 }).serialize();
            QuicFrame frame = ReceiveQuicDataTest.dataFrame(1, 2, 0, 1, message);
            connection.handleFrame(frame);
            connection.handleFrame(frame);
            assertEquals(2, replies.size());
            assertTrue(replies.stream().allMatch(f -> f.getFrameType() == QuicFrameEnum.ALL_ACK_FRAME.getCode()));
            assertEquals(1, manager.getTransportState().drainAllMsg().size());
            connection.getReceiveMap().put(3L, -System.currentTimeMillis());
            frame.setDataId(3);
            connection.handleFrame(frame);
            assertEquals(QuicFrameEnum.CANCEL_FRAME.getCode(), replies.getLast().getFrameType());
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            connection.release();
            manager.getTransportState().clearTransientState();
        }
    }

    @Test
    void concurrentSendReceiveAndReleaseOnConnectionIsDeadlockFreeAndLeaksNoBudget() throws Exception {
        QuicConnectionManager manager = spy(new QuicConnectionManager());
        doReturn(true).when(manager).sendFrameWithoutResponse(any());
        QuicConnection connection = new QuicConnection(manager);
        connection.setConnectionId(77);
        connection.setPeerId("concurrent-peer");
        connection.setRemoteAddress(new java.net.InetSocketAddress("127.0.0.1", 18444));
        byte[] wire = com.bit.coin.p2p.protocol.P2PMessage.newRequestMessage(new byte[32],
                com.bit.coin.p2p.protocol.ProtocolEnum.TEXT_V1, new byte[] { 9, 8, 7 }).serialize();

        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            var sender = pool.submit(() -> {
                for (int i = 0; i < 40 && !connection.isExpired(); i++) {
                    try {
                        connection.sendData(wire);
                    } catch (IllegalArgumentException ignored) {
                        // per-connection send queue limit reached before acks/release
                    }
                    connection.pickUnAckedFrames();
                }
            });
            var receiver = pool.submit(() -> {
                for (int i = 1; i <= 40 && !connection.isExpired(); i++) {
                    connection.handleFrame(ReceiveQuicDataTest.dataFrame(77, i, 0, 1, wire));
                    connection.flushDelayedAcks();
                }
            });
            var maintenance = pool.submit(() -> {
                for (int i = 0; i < 40 && !connection.isExpired(); i++) {
                    connection.snapshotStats(System.currentTimeMillis());
                    connection.cleanExpiredData();
                }
            });
            var releaser = pool.submit(() -> {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                connection.release();
            });
            sender.get(5, java.util.concurrent.TimeUnit.SECONDS);
            receiver.get(5, java.util.concurrent.TimeUnit.SECONDS);
            maintenance.get(5, java.util.concurrent.TimeUnit.SECONDS);
            releaser.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(connection.isExpired());
            assertEquals(0, manager.getMemoryBudget().reservedBytes());
        } finally {
            pool.shutdownNow();
            connection.release();
            manager.getTransportState().clearTransientState();
        }
    }

    @Test
    void partialBitmapAckReleasesOnlyNewInFlightBytes() {
        QuicConnection connection = new QuicConnection();
        SendQuicData data = data();
        connection.getUnAckedDataMap().put(2L, data);
        BoundedFrameSendQueue queue = connection.getFrameSendQueue();
        for (int sequence = 0; sequence < 3; sequence++) {
            assertTrue(queue.enqueuePending(2, sequence, 30, FrameQueueElement.PRIORITY_NORMAL));
        }
        assertEquals(3, queue.takePendingToSent(90).size());
        QuicFrame ack = new QuicFrame();
        ack.setDataId(2);
        ack.setFrameType(QuicFrameEnum.BITMAP_ACK_FRAME.getCode());
        // 只确认序号 0 和 2，末字节的填充位忽略。
        ack.setPayload(new byte[] { (byte) 0xbf, 0, 0, 4, 0 });
        connection.handleFrame(ack);
        connection.handleFrame(ack);
        assertEquals(Set.of(0, 2), data.getAckedSequences());
        assertEquals(30, queue.getSentUnAckedSize());
        assertEquals(1024, connection.getRemoteRwnd().get());
        ack.setPayload(new byte[] { (byte) 0xe0, 0, 0, 4, 0 });
        connection.handleFrame(ack);
        assertTrue(queue.isSentUnAckedEmpty());
        assertTrue(data.isCompleted());
    }

    private static SendQuicData data() {
        SendQuicData data = new SendQuicData();
        data.setConnectionId(1);
        data.setDataId(2);
        data.setTotal(3);
        data.setFrameArray(new QuicFrame[] { ReceiveQuicDataTest.dataFrame(1, 2, 0, 3, new byte[1]),
                ReceiveQuicDataTest.dataFrame(1, 2, 1, 3, new byte[1]),
                ReceiveQuicDataTest.dataFrame(1, 2, 2, 3, new byte[1]) });
        return data;
    }
}
