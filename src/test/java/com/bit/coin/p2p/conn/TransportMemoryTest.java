package com.bit.coin.p2p.conn;

import com.bit.coin.p2p.production.P2PTransferErrorEvents;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TransportMemoryTest {

    @Test
    void globalBudgetCannotBeMultipliedAcrossConnections() {
        TransportMemoryBudget budget = new TransportMemoryBudget();
        int available = Math.toIntExact(TransportMemoryBudget.DEFAULT_LIMIT);
        assertTrue(budget.reserve(available));
        try {
            assertFalse(budget.reserve(1));
            assertFalse(budget.reserve(-1));
        } finally {
            budget.release(available);
        }
        assertEquals(0, budget.reservedBytes());
    }

    @Test
    void partialReceiveAndPendingSendReleaseAllReservationsExactlyOnce() {
        TransportMemoryBudget budget = new TransportMemoryBudget();
        QuicConnection connection = new QuicConnection(null, new QuicTransportState(), budget,
                new P2PTransferErrorEvents());
        connection.setConnectionId(91);
        connection.setPeerId("memory-test");
        connection.setRemoteAddress(new java.net.InetSocketAddress("127.0.0.1", 18444));
        try {
            connection.handleFrame(ReceiveQuicDataTest.dataFrame(91, 2, 0, 2, new byte[] { 1, 2, 3 }));
            assertTrue(budget.reservedBytes() > 0);
            connection.sendData(new byte[1024]);
            assertFalse(connection.getUnAckedDataMap().isEmpty());
        } finally {
            connection.release();
        }
        assertEquals(0, budget.reservedBytes());
        assertTrue(connection.getReceiveDataMap().isEmpty());
        assertTrue(connection.getUnAckedDataMap().isEmpty());
        connection.release();
        assertEquals(0, budget.reservedBytes());
    }
}
