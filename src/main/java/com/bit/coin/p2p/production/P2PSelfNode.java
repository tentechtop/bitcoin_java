package com.bit.coin.p2p.production;

import com.bit.coin.config.SystemConfig;
import com.bit.coin.p2p.peer.Peer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

@Component
public final class P2PSelfNode {

    private final Supplier<Peer> selfPeerSupplier;

    @Autowired
    public P2PSelfNode(SystemConfig systemConfig) {
        this(Objects.requireNonNull(systemConfig, "systemConfig")::getSelfPeer);
    }

    public P2PSelfNode(Supplier<Peer> selfPeerSupplier) {
        this.selfPeerSupplier = Objects.requireNonNull(selfPeerSupplier, "selfPeerSupplier");
    }

    public static P2PSelfNode of(Peer selfPeer) {
        return new P2PSelfNode(() -> selfPeer);
    }

    public boolean isSelfAddress(P2PAddress address) {
        return address != null
                && (isSelfPeerId(address.peerIdHex()) || isSelfEndpoint(address.ipAddress(), address.port()));
    }

    public boolean isSelfPeerId(String peerId) {
        String selfPeerId = selfPeerIdHex();
        if (selfPeerId == null || peerId == null || peerId.isBlank()) {
            return false;
        }
        try {
            return selfPeerId.equals(P2PAddressValidator.normalizePeerId(peerId));
        } catch (RuntimeException e) {
            return selfPeerId.equals(peerId.trim().toLowerCase(Locale.ROOT));
        }
    }

    public boolean isSelfPeerId(byte[] peerId) {
        Peer self = selfPeerSupplier.get();
        return self != null
                && self.getId() != null
                && peerId != null
                && Arrays.equals(self.getId(), peerId);
    }

    public boolean isSelfEndpoint(String ipAddress, int port) {
        Peer self = selfPeerSupplier.get();
        if (self == null || port <= 0 || self.getPort() != port) {
            return false;
        }
        return isLocalAddress(ipAddress) || sameAddress(ipAddress, self.getAddress());
    }

    public String selfPeerIdHex() {
        Peer self = selfPeerSupplier.get();
        if (self == null || self.getId() == null) {
            return null;
        }
        return HexFormat.of().formatHex(self.getId());
    }

    private static boolean isLocalAddress(String ipAddress) {
        if (ipAddress == null || ipAddress.isBlank()) {
            return false;
        }
        try {
            InetAddress address = InetAddress.getByName(ipAddress);
            return address.isLoopbackAddress() || address.isAnyLocalAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static boolean sameAddress(String left, String right) {
        if (left == null || left.isBlank() || right == null || right.isBlank()) {
            return false;
        }
        try {
            return InetAddress.getByName(left).equals(InetAddress.getByName(right));
        } catch (UnknownHostException e) {
            return left.trim().equalsIgnoreCase(right.trim());
        }
    }
}
