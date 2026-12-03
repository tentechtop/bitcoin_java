package com.bit.coin.p2p.conn;

import com.bit.coin.p2p.production.P2PErrorCode;
import com.bit.coin.p2p.production.P2PTransferErrorEvents;
import com.bit.coin.p2p.production.P2PTransferErrorRecord;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuicConnectionReceiveFailureTest {

    private static final InetSocketAddress REMOTE = new InetSocketAddress("127.0.0.1", 8334);

    @Test
    void sharedSecretMaterialMustBeNegotiated() {
        assertFalse(QuicConnectionManager.isValidSharedSecretMaterial(null));
        assertFalse(QuicConnectionManager.isValidSharedSecretMaterial(new byte[0]));
        assertFalse(QuicConnectionManager.isValidSharedSecretMaterial(new byte[32]));

        byte[] sharedSecret = new byte[32];
        Arrays.fill(sharedSecret, (byte) 7);
        assertTrue(QuicConnectionManager.isValidSharedSecretMaterial(sharedSecret));
    }

    @Test
    void malformedWirePayloadIsRecordedAndReleasesConnectionAfterThreshold() {
        byte[] malformed = "not-a-valid-p2p-message".getBytes(StandardCharsets.UTF_8);

        P2PTransferErrorEvents errorEvents = new P2PTransferErrorEvents();
        TransportMemoryBudget budget = new TransportMemoryBudget();
        QuicConnection connection = new QuicConnection(null, new QuicTransportState(), budget, errorEvents);
        connection.setPeerId("peer-a");
        connection.setConnectionId(1L);
        connection.setRemoteAddress(REMOTE);

        List<P2PTransferErrorRecord> records = new CopyOnWriteArrayList<>();
        try (AutoCloseable ignored = errorEvents.subscribe(records::add)) {
            connection.handleFrame(ReceiveQuicDataTest.dataFrame(1L, 2L, 0, 1, malformed));
            assertFalse(connection.isExpired());
            assertFalse(connection.getReceiveMap().containsKey(2L));

            // Third malformed payload triggers automatic connection release outside receiverLock
            connection.handleFrame(ReceiveQuicDataTest.dataFrame(1L, 3L, 0, 1, malformed));
            connection.handleFrame(ReceiveQuicDataTest.dataFrame(1L, 4L, 0, 1, malformed));
            assertTrue(connection.isExpired());
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            connection.release();
        }

        assertEqualsZero(budget.reservedBytes());
        assertTrue(records.stream().anyMatch(record -> record.errorCode() == P2PErrorCode.RECEIVE_DECRYPT_FAILED
                && record.dataId() == 2L
                && record.connectionId() == 1L
                && "peer-a".equals(record.peerId())));
    }

    private static void assertEqualsZero(long value) {
        assertTrue(value == 0L, "Expected zero reserved bytes, got " + value);
    }
}
