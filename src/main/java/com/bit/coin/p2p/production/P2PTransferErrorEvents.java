package com.bit.coin.p2p.production;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

@Slf4j
@Component
public final class P2PTransferErrorEvents {

    private final CopyOnWriteArrayList<Consumer<P2PTransferErrorRecord>> listeners = new CopyOnWriteArrayList<>();

    public P2PTransferErrorEvents() {}

    public AutoCloseable subscribe(Consumer<P2PTransferErrorRecord> listener) {
        Objects.requireNonNull(listener, "listener");
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    public void publish(P2PTransferErrorRecord record) {
        if (record == null) {
            return;
        }
        for (Consumer<P2PTransferErrorRecord> listener : listeners) {
            try {
                listener.accept(record);
            } catch (RuntimeException e) {
                log.warn("[p2p-error-event] listener failed", e);
            }
        }
    }
}
