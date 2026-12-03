package com.bit.coin.p2p.conn;

import com.bit.coin.p2p.protocol.P2PMessage;
import com.bit.coin.p2p.protocol.ProtocolEnum;
import com.bit.coin.p2p.protocol.ProtocolHandler;
import com.bit.coin.p2p.protocol.ProtocolRegistry;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.bit.coin.utils.SerializeUtils.bytesToHex;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QuicMessageDispatchTest {

    private static final long CONNECTION_ID = 72;
    private final byte[] sender = new byte[32];

    @Test
    void queuedRequestIsDecodedOnceAndDispatchedToItsHandler() throws Exception {
        byte[] wire = P2PMessage.newRequestMessage(sender, ProtocolEnum.TEXT_V1, new byte[131072]).serialize();
        var handler = mock(ProtocolHandler.class);
        var registry = mock(ProtocolRegistry.class);
        when(registry.getHandlerMap()).thenReturn(Map.of(ProtocolEnum.TEXT_V1, handler));
        var manager = new QuicConnectionManager();
        var state = manager.getTransportState();
        var processor = new QuicDataProcessor(registry, manager, state);
        var connection = new QuicConnection(manager);
        connection.setPeerId(bytesToHex(sender));
        connection.setConnectionId(CONNECTION_ID);
        manager.getConnectionMap().put(CONNECTION_ID, connection);
        var frames = QuicConnection.buildSendData(CONNECTION_ID, 1, wire,
                new InetSocketAddress("127.0.0.1", 8334), 1024).getFrameArray();

        try (var codec = mockStatic(P2PMessage.class, CALLS_REAL_METHODS)) {
            long before = state.queuedBytes();
            for (QuicFrame frame : frames) {
                connection.handleFrame(frame);
            }
            connection.handleFrame(frames[frames.length - 1]);
            assertEquals(before + wire.length, state.queuedBytes());
            QuicMsg incoming = state.pollMsg(1, TimeUnit.SECONDS);
            assertNotNull(incoming);
            processor.processSingleMsg(incoming, 1);
            assertEquals(before, state.queuedBytes());
            verify(handler).handle(same(incoming.message()));
            codec.verify(() -> P2PMessage.deserialize(any(byte[].class)), times(1));
        } finally {
            connection.release();
        }
    }

    @Test
    void onlyTheExpectedConnectionCompletesTheFutureWithTheDecodedResponse() throws Exception {
        P2PMessage request = P2PMessage.newRequestMessage(sender, ProtocolEnum.TEXT_V1, new byte[0]);
        P2PMessage reply = P2PMessage.newResponseMessage(sender, ProtocolEnum.TEXT_V1, request.getRequestId(),
                new byte[] { 7 });
        byte[] wire = reply.serialize();
        String id = bytesToHex(request.getRequestId());
        var future = new CompletableFuture<P2PMessage>();
        var manager = new QuicConnectionManager();
        var state = manager.getTransportState();
        state.getMsgExpectedConnections().put(id, CONNECTION_ID);
        state.getMsgResponseFutureCache().put(id, future);
        var connection = new QuicConnection(manager);
        connection.setPeerId(bytesToHex(sender));
        manager.getConnectionMap().put(CONNECTION_ID, connection);
        manager.getConnectionMap().put(CONNECTION_ID + 1, connection);
        try (var codec = mockStatic(P2PMessage.class, CALLS_REAL_METHODS)) {
            assertTrue(manager.completeResponse(QuicMsg.fromWire(CONNECTION_ID + 1, 2, wire)));
            assertFalse(future.isDone());
            QuicMsg incoming = QuicMsg.fromWire(CONNECTION_ID, 3, wire);
            connection.setPeerId("different peer");
            assertTrue(manager.completeResponse(incoming));
            assertFalse(future.isDone());
            connection.setPeerId(bytesToHex(sender));
            assertTrue(manager.completeResponse(incoming));
            assertSame(incoming.message(), future.getNow(null));
            codec.verify(() -> P2PMessage.deserialize(any(byte[].class)), times(2));
        } finally {
            state.clearTransientState();
        }
    }

    @Test
    void invalidEnvelopeIsRejectedBeforeQueueAdmission() throws Exception {
        byte[] wire = P2PMessage.newRequestMessage(sender, ProtocolEnum.TEXT_V1, new byte[0]).serialize();
        wire[1] = 2;
        assertThrows(IOException.class, () -> QuicMsg.fromWire(CONNECTION_ID, 1, wire));
    }

    @Test
    void transportShutdownClearsQueuesAndCompletesPendingRequestsWithoutAffectingOtherInstances() {
        QuicTransportState first = new QuicTransportState();
        QuicTransportState second = new QuicTransportState();
        String id = bytesToHex(new byte[16]);
        CompletableFuture<P2PMessage> firstResponse = new CompletableFuture<>();
        CompletableFuture<P2PMessage> secondResponse = new CompletableFuture<>();
        first.getMsgExpectedConnections().put(id, CONNECTION_ID);
        first.getMsgResponseFutureCache().put(id, firstResponse);
        second.getMsgExpectedConnections().put(id, CONNECTION_ID);
        second.getMsgResponseFutureCache().put(id, secondResponse);

        first.clearTransientState();

        assertTrue(firstResponse.isCompletedExceptionally());
        assertNull(first.getMsgExpectedConnections().getIfPresent(id));
        assertNull(first.getMsgResponseFutureCache().getIfPresent(id));
        assertEquals(0, first.getQueueSize());
        assertEquals(0, first.queuedBytes());

        assertFalse(secondResponse.isDone());
        assertEquals(CONNECTION_ID, second.getMsgExpectedConnections().getIfPresent(id));
    }
}
