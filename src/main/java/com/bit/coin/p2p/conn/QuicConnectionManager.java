package com.bit.coin.p2p.conn;

import com.bit.coin.blockchain.BlockChainServiceImpl;
import com.bit.coin.blockchain.ChainTipSnapshot;
import com.bit.coin.config.SystemConfig;
import com.bit.coin.p2p.kad.RoutingTable;
import com.bit.coin.p2p.peer.Peer;
import com.bit.coin.p2p.production.P2PAddressValidator;
import com.bit.coin.p2p.production.P2PErrorCode;
import com.bit.coin.p2p.production.P2PSelfNode;
import com.bit.coin.p2p.production.P2PTransferErrorEvents;
import com.bit.coin.p2p.production.P2PTransferErrorRecord;
import com.bit.coin.p2p.protocol.P2PMessage;
import com.bit.coin.p2p.protocol.ProtocolEnum;
import com.bit.coin.p2p.protocol.RequestConnect;
import com.bit.coin.utils.Ed25519Signer;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import io.netty.buffer.ByteBuf;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.DatagramPacket;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.bitcoinj.base.Base58;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static com.bit.coin.p2p.conn.QuicFrame.ALLOCATOR;
import static com.bit.coin.p2p.protocol.P2PMessage.newRequestMessage;
import static com.bit.coin.utils.ECCWithAESGCM.generateCurve25519KeyPair;
import static com.bit.coin.utils.ECCWithAESGCM.generateSharedSecret;
import static com.bit.coin.utils.SerializeUtils.bytesToHex;
import static com.bit.coin.utils.SerializeUtils.hexToBytes;

@Slf4j
@Component
public class QuicConnectionManager {

    private static final int X25519_KEY_LENGTH = 32;
    private static final long CONNECTION_EXPIRE_TIME = 60_000;  // 距最后活跃时间超过此毫秒数时清理连接
    private static final int MAX_GLOBAL_CONNECTIONS = 100;  // 连接总数上限，同时用于限制等待完成的握手数量
    private static final int MAX_REQUEST_PER_IP_PER_SECOND = 10;
    private static final int MAX_REQUEST_PER_PEER_PER_MINUTE = 5;
    private static final int IP_BLACKLIST_EXPIRE_MINUTES = 10;

    private final SystemConfig systemConfig;
    private final P2PSelfNode selfNode;
    private final QuicTransportState transportState;
    private final TransportMemoryBudget memoryBudget;
    private final P2PTransferErrorEvents transferErrorEvents;
    private final RelayTransport relayTransport;
    private final Supplier<RoutingTable> routingTableSupplier;
    private final Supplier<BlockChainServiceImpl> chainSupplier;

    private long handshakeSecond;
    private int handshakeCount;
    private volatile int network;

    private record PendingHandshake(RequestConnect request, InetSocketAddress remote, String expectedPeer,
            RelayPath route,
            CompletableFuture<VerifiedHandshake> reply) {}

    private record VerifiedHandshake(QuicFrame frame, RequestConnect response) {}

    private record HandshakeReply(byte[] request, InetSocketAddress remote, RelayPath route, QuicFrame response) {}

    private final com.github.benmanes.caffeine.cache.Cache<Long, HandshakeReply> handshakeReplies = com.github.benmanes.caffeine.cache.Caffeine
            .newBuilder().maximumSize(100)
            .expireAfterWrite(10, TimeUnit.SECONDS).build();

    private final Map<Long, PendingHandshake> pendingHandshakes = new ConcurrentHashMap<>();
    private final com.github.benmanes.caffeine.cache.Cache<String, Boolean> handshakeNonces = com.github.benmanes.caffeine.cache.Caffeine
            .newBuilder().maximumSize(10_000)
            .expireAfterWrite(125, TimeUnit.SECONDS).build();

    // 节点ID到连接ID
    private final Map<String, Long> peerConnection = new ConcurrentHashMap<>();
    // 按连接 ID 查找会话，节点 ID 则通过 peerConnection 反查。
    private final Map<Long, QuicConnection> connectionMap = new ConcurrentHashMap<>();

    /**
     * The Netty event loop publishes the bound channel while request and
     * maintenance threads read it. Volatile ensures immediate visibility.
     */
    private volatile DatagramChannel globalChannel;

    // 当前节点内所有连接共享同一出站流量预算。
    private final P2PGlobalTrafficController globalOutboundTraffic = P2PGlobalTrafficController
            .fromSystemProperties();

    // ===================== 定时任务线程池 =====================
    private final ScheduledExecutorService connectionHealthExecutor = Executors
            .newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "quic-connection-health-thread");
                thread.setDaemon(true);
                return thread;
            });

    private final ScheduledExecutorService connectionSendExecutor = new ScheduledThreadPoolExecutor(
            2,
            runnable -> {
                Thread thread = new Thread(runnable, "quic-connection-send-thread");
                thread.setDaemon(true);
                return thread;
            });

    // 握手回调独立排队，避免阻塞收包线程。
    private volatile ThreadPoolExecutor handshakeCallbackExecutor = newHandshakeCallbackExecutor();

    private final LoadingCache<String, AtomicInteger> ipRequestLimit = CacheBuilder.newBuilder()
            .expireAfterWrite(1, TimeUnit.SECONDS)
            .maximumSize(10_000)
            .concurrencyLevel(4)
            .build(new CacheLoader<>() {

                @Override
                public AtomicInteger load(String ip) {
                    return new AtomicInteger(0);
                }
            });

    private final LoadingCache<String, AtomicInteger> peerRequestLimit = CacheBuilder.newBuilder()
            .expireAfterWrite(1, TimeUnit.MINUTES)
            .maximumSize(10_000)
            .concurrencyLevel(4)
            .build(new CacheLoader<>() {

                @Override
                public AtomicInteger load(String peerId) {
                    return new AtomicInteger(0);
                }
            });

    private final LoadingCache<String, Boolean> ipBlacklist = CacheBuilder.newBuilder()
            .expireAfterWrite(IP_BLACKLIST_EXPIRE_MINUTES, TimeUnit.MINUTES)
            .maximumSize(10_000)
            .concurrencyLevel(4)
            .build(new CacheLoader<>() {

                @Override
                public Boolean load(String ip) {
                    return false;
                }
            });

    @Autowired
    public QuicConnectionManager(
            SystemConfig systemConfig,
            P2PSelfNode selfNode,
            QuicTransportState transportState,
            TransportMemoryBudget memoryBudget,
            P2PTransferErrorEvents transferErrorEvents,
            RelayTransport relayTransport,
            ObjectProvider<RoutingTable> routingTableProvider,
            ObjectProvider<BlockChainServiceImpl> blockChainServiceProvider) {
        this(systemConfig, selfNode, transportState, memoryBudget, transferErrorEvents, relayTransport,
                routingTableProvider::getIfAvailable, blockChainServiceProvider::getIfAvailable);
    }

    public QuicConnectionManager() {
        this(null, P2PSelfNode.of(null), new QuicTransportState(), new TransportMemoryBudget(),
                new P2PTransferErrorEvents(), null, () -> null, () -> null);
    }

    QuicConnectionManager(
            SystemConfig systemConfig,
            P2PSelfNode selfNode,
            QuicTransportState transportState,
            TransportMemoryBudget memoryBudget,
            P2PTransferErrorEvents transferErrorEvents,
            RelayTransport relayTransport,
            Supplier<RoutingTable> routingTableSupplier,
            Supplier<BlockChainServiceImpl> chainSupplier) {
        this.systemConfig = systemConfig;
        this.selfNode = selfNode == null ? P2PSelfNode.of(null) : selfNode;
        this.transportState = Objects.requireNonNull(transportState, "transportState");
        this.memoryBudget = Objects.requireNonNull(memoryBudget, "memoryBudget");
        this.transferErrorEvents = Objects.requireNonNull(transferErrorEvents, "transferErrorEvents");
        this.relayTransport = relayTransport != null ? relayTransport : new RelayTransport(this, this.transportState);
        this.routingTableSupplier = routingTableSupplier == null ? () -> null : routingTableSupplier;
        this.chainSupplier = chainSupplier == null ? () -> null : chainSupplier;
    }

    public void configureNetwork(int network) {
        this.network = network;
    }

    public DatagramChannel getGlobalChannel() {
        return globalChannel;
    }

    public void setGlobalChannel(DatagramChannel channel) {
        this.globalChannel = channel;
    }

    public boolean isTransportActive() {
        DatagramChannel channel = globalChannel;
        return channel != null && channel.isActive();
    }

    public QuicTransportState getTransportState() {
        return transportState;
    }

    public TransportMemoryBudget getMemoryBudget() {
        return memoryBudget;
    }

    public P2PTransferErrorEvents getTransferErrorEvents() {
        return transferErrorEvents;
    }

    Peer selfPeer() {
        return systemConfig == null ? null : systemConfig.getSelfPeer();
    }

    byte[] getSelfPeerId() {
        Peer self = selfPeer();
        return self == null ? null : self.getId();
    }

    Map<Long, QuicConnection> getConnectionMap() {
        return connectionMap;
    }

    Map<String, Long> getPeerConnectionMap() {
        return peerConnection;
    }

    private synchronized boolean allowInboundHandshake() {
        long second = System.nanoTime() / 1_000_000_000L;
        if (second != handshakeSecond) {
            handshakeSecond = second;
            handshakeCount = 0;
        }
        return ++handshakeCount <= 50;
    }

    private ChainTipSnapshot currentTip() {
        BlockChainServiceImpl chain = chainSupplier.get();
        return chain == null ? null : chain.getMainTipSnapshot();
    }

    /** 应答的来源、路径、身份和签名均匹配时，唤醒对应的握手请求。 */
    public void completeHandshakeResponse(QuicFrame frame) {
        PendingHandshake pending = pendingHandshakes.get(frame.getDataId());
        if (pending == null || !pending.remote().equals(frame.getRemoteAddress())
                || !Objects.equals(pending.route(), frame.getRelayPath())) {
            return;
        }
        if (pending.reply().isDone() || frame.getConnectionId() != pending.request().getConnectionId()) {
            return;
        }
        VerifiedHandshake verified = verifyHandshakeResponse(frame, pending.request());
        if (verified != null && pending.expectedPeer().equals(bytesToHex(verified.response().getPeerId()))) {
            pending.reply().complete(verified);
        }
    }

    private VerifiedHandshake verifyHandshakeResponse(QuicFrame frame, RequestConnect request) {
        if (frame.getFrameType() != QuicFrameEnum.CONNECT_RESPONSE_FRAME.getCode()) {
            return null;
        }
        RequestConnect response = RequestConnect.deserialize(frame.getPayload());
        if (!response.verifyContext(network, frame.getConnectionId(), frame.getDataId(),
                RequestConnect.RESPONSE, request.getNonce(), System.currentTimeMillis() / 1000)) {
            return null;
        }
        return new VerifiedHandshake(frame, response);
    }

    /** 响应直接交给等待请求的线程。 */
    public boolean completeResponse(QuicMsg msg) {
        P2PMessage response = msg.message();
        if (!response.isResponse()) {
            return false;
        }
        // 请求 ID 还需同时匹配连接和发送方，避免其他连接上的同 ID 响应完成本地 future。
        QuicConnection connection = getConnection(msg.connectionId());
        String id = bytesToHex(response.getRequestId());
        Long expected = transportState.getMsgExpectedConnections().getIfPresent(id);
        if (connection == null || !connection.getPeerId().equals(bytesToHex(response.getSenderId()))
                || expected == null || expected != msg.connectionId()) {
            return true;
        }
        CompletableFuture<P2PMessage> future = transportState.getMsgResponseFutureCache().asMap().remove(id);
        if (future != null) {
            future.complete(response);
        }
        return true;
    }

    private static ThreadPoolExecutor newHandshakeCallbackExecutor() {
        return new ThreadPoolExecutor(
                2,
                4,
                60,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1024),
                runnable -> {
                    Thread thread = new Thread(runnable, "quic-handshake-callback-thread");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    private synchronized ThreadPoolExecutor handshakeCallbackExecutor() {
        if (handshakeCallbackExecutor == null || handshakeCallbackExecutor.isShutdown()) {
            handshakeCallbackExecutor = newHandshakeCallbackExecutor();
        }
        return handshakeCallbackExecutor;
    }

    /**
     * 启动连接检查定时任务：每秒执行一次checkConnection
     */
    @PostConstruct
    public void initConnectionCheckTask() {
        if (systemConfig == null) {
            return;
        }
        network = systemConfig.getParams().getNet();
        if (!systemConfig.isNetworkingEnabled()) {
            return;
        }
        // 低频心跳清理
        connectionHealthExecutor.scheduleAtFixedRate(
                this::checkConnection,
                1,
                1,
                TimeUnit.SECONDS);

        // 高频：20ms/次发送检查
        connectionSendExecutor.scheduleAtFixedRate(
                this::checkConnectionSendData,
                0,
                20,
                TimeUnit.MILLISECONDS);
    }

    // 销毁方法
    @PreDestroy
    public void destroyConnectionCheckExecutor() {
        shutdownExecutor(connectionHealthExecutor, "connection-health");
        shutdownExecutor(connectionSendExecutor, "connection-send");
        ThreadPoolExecutor callbacks = handshakeCallbackExecutor;
        if (callbacks != null) {
            shutdownExecutor(callbacks, "handshake-callback");
            handshakeCallbackExecutor = null;
        }
        pendingHandshakes.values().forEach(pending ->
                pending.reply().completeExceptionally(new CancellationException("node shutting down")));
        pendingHandshakes.clear();
        handshakeNonces.invalidateAll();
        ipRequestLimit.invalidateAll();
        peerRequestLimit.invalidateAll();
        ipBlacklist.invalidateAll();
        clearAllConnections();
        transportState.clearTransientState();
        globalChannel = null;
    }

    private void shutdownExecutor(ExecutorService executor, String name) {
        log.info("开始关闭{}线程池", name);
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                log.warn("{}线程池未能在5秒内关闭，已执行强制关闭", name);
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
            log.error("关闭{}线程池时被中断", name, e);
        }
        log.info("{}线程池已关闭", name);
    }

    private void submitHandshakeCallback(Runnable task) {
        try {
            handshakeCallbackExecutor().execute(task);
        } catch (RejectedExecutionException e) {
            log.warn("[握手回调提交失败] 队列已满或线程池已关闭", e);
        }
    }

    public QuicConnection getConnection(long connectionId) {
        return connectionMap.get(connectionId);
    }

    public int getConnectionCount() {
        return connectionMap.size();
    }

    public QuicConnection getFirstConnection() {
        return connectionMap.values().stream().findFirst().orElse(null);
    }

    public boolean hasConnection(long connectionId) {
        return connectionMap.get(connectionId) != null;
    }

    public Set<QuicConnection> getAllConnections() {
        return new HashSet<>(connectionMap.values());
    }

    public Set<String> getAllPeers() {
        return Set.copyOf(peerConnection.keySet());
    }

    public static boolean isValidSharedSecretMaterial(byte[] keyMaterial) {
        if (keyMaterial == null || keyMaterial.length != X25519_KEY_LENGTH) {
            return false;
        }
        for (byte b : keyMaterial) {
            if (b != 0) {
                return true;
            }
        }
        return false;
    }

    private static byte[] negotiateSharedSecret(byte[] localPrivateKey,
            byte[] remotePublicKey,
            long connectionId,
            InetSocketAddress remoteAddress) {
        if (!isValidSharedSecretMaterial(remotePublicKey)) {
            log.warn("[reject connection] invalid sharedSecret public key, connectionId={}, remote={}",
                    connectionId, remoteAddress);
            return null;
        }

        byte[] sharedSecret;
        try {
            sharedSecret = generateSharedSecret(localPrivateKey, remotePublicKey);
        } catch (RuntimeException invalidPeerKey) {
            log.warn("[reject connection] invalid X25519 key, connectionId={}, remote={}",
                    connectionId, remoteAddress);
            return null;
        }
        if (!isValidSharedSecretMaterial(sharedSecret)) {
            log.warn("[reject connection] sharedSecret negotiation failed, connectionId={}, remote={}",
                    connectionId, remoteAddress);
            if (sharedSecret != null) {
                Arrays.fill(sharedSecret, (byte) 0);
            }
            return null;
        }
        return sharedSecret;
    }

    private synchronized void registerConnection(String peerId, long connectionId, QuicConnection connection) {
        if (connection == null || connection.getSessionCipher() == null) {
            if (connection != null) {
                connection.release();
            }
            peerConnection.remove(peerId);
            connectionMap.remove(connectionId);
            log.warn("[reject connection] sessionCipher negotiation not completed, peerId={} connectionId={}",
                    peerId, connectionId);
            return;
        }
        if (selfNode.isSelfPeerId(peerId)) {
            peerConnection.remove(peerId);
            connectionMap.remove(connectionId);
            connection.release();
            log.warn("[reject self connection] peerId={} connectionId={}", peerId, connectionId);
            return;
        }
        if (connectionMap.size() >= MAX_GLOBAL_CONNECTIONS && !peerConnection.containsKey(peerId)) {
            connection.release();
            throw new IllegalArgumentException("Connection limit reached");
        }
        Long oldConnectionId = peerConnection.put(peerId, connectionId);
        if (oldConnectionId != null && oldConnectionId != connectionId) {
            QuicConnection oldConnection = connectionMap.remove(oldConnectionId);
            if (oldConnection != null && oldConnection != connection) {
                oldConnection.release();
                log.info("[replace duplicate peer connection] peerId={} oldConnectionId={} newConnectionId={}",
                        peerId, oldConnectionId, connectionId);
            }
        }
        connectionMap.put(connectionId, connection);
        pruneStalePeerConnections();
    }

    private synchronized void pruneStalePeerConnections() {
        for (Map.Entry<Long, QuicConnection> entry : connectionMap.entrySet()) {
            Long connectionId = entry.getKey();
            QuicConnection connection = entry.getValue();
            if (connection == null) {
                connectionMap.remove(connectionId);
                continue;
            }
            String peerId = connection.getPeerId();
            if (peerId == null || peerId.isEmpty()) {
                continue;
            }
            Long activeConnectionId = peerConnection.get(peerId);
            if (selfNode.isSelfPeerId(peerId)) {
                peerConnection.remove(peerId);
                connectionMap.remove(connectionId, connection);
                connection.release();
                log.warn("[prune self connection] peerId={} connectionId={}", peerId, connectionId);
                continue;
            }
            if (connection.isExpired() || (activeConnectionId != null && !activeConnectionId.equals(connectionId))) {
                if (activeConnectionId != null && activeConnectionId.equals(connectionId)) {
                    peerConnection.remove(peerId, connectionId);
                }
                connectionMap.remove(connectionId, connection);
                connection.release();
                log.info("[prune stale peer connection] peerId={} connectionId={} activeConnectionId={}",
                        peerId, connectionId, activeConnectionId);
            }
        }
    }

    public Set<Long> getAllConnectionIds() {
        return Set.copyOf(connectionMap.keySet());
    }

    public List<QuicConnectionStats> getConnectionStats() {
        pruneStalePeerConnections();
        long now = System.currentTimeMillis();
        List<QuicConnectionStats> stats = new ArrayList<>();
        for (QuicConnection connection : connectionMap.values()) {
            if (connection != null) {
                stats.add(connection.snapshotStats(now));
            }
        }
        stats.sort(Comparator.comparing(QuicConnectionStats::peerId,
                Comparator.nullsLast(String::compareTo)));
        return stats;
    }

    public void clearAllConnections() {
        handshakeReplies.invalidateAll();
        peerConnection.clear();
        connectionMap.values().forEach(QuicConnection::release);
        connectionMap.clear();
    }

    public void removeConnection(long connectionId) {
        QuicConnection connection = connectionMap.remove(connectionId);
        if (connection != null) {
            connection.release();
            peerConnection.remove(connection.getPeerId(), connectionId);
        }
    }

    public String getPeerId(long connectionId) {
        QuicConnection connection = connectionMap.get(connectionId);
        return connection == null ? null : connection.getPeerId();
    }

    /**
     * 通过自解释型地址来连接节点，例如 /ip4/127.0.0.1/quic/8334/p2p/<Base58PeerId>
     */
    public QuicConnection connectRemoteByAddr(String multiAddressString) {
        if (multiAddressString == null || multiAddressString.isEmpty()) {
            return null;
        }
        var multiAddress = P2PAddressValidator.parseQuicAddress(multiAddressString);
        String peerIdHex = multiAddress.peerIdHex();
        String ipAddress = multiAddress.ipAddress();
        int port = multiAddress.port();
        if (selfNode.isSelfPeerId(peerIdHex) || selfNode.isSelfEndpoint(ipAddress, port)) {
            peerConnection.remove(peerIdHex);
            log.warn("拒绝连接本机节点，地址：{}，PeerId：{}", multiAddressString, peerIdHex);
            return null;
        }
        Long existingId = peerConnection.get(peerIdHex);
        if (existingId != null) {
            QuicConnection existing = getConnection(existingId);
            if (existing != null && !existing.isExpired()
                    && (existing.getRelayPath() == null || existing.getRelayPath().isAvailable(this))) {
                return existing;
            }
            peerConnection.remove(peerIdHex, existingId);
        }
        RelayPath route = null;
        if (multiAddress.isRelayed()) {
            var relay = P2PAddressValidator.parseQuicAddress(multiAddress.relayAddress());
            if (!relayTransport.isTrusted(relay.peerIdHex())) {
                return null;
            }
            QuicConnection hop = connectRemoteByAddr(multiAddress.relayAddress());
            if (hop == null || hop.getRelayPath() != null) {
                return null;
            }
            route = new RelayPath(hop.getConnectionId(), peerIdHex);
        }
        QuicConnection connection = connectRemote(ipAddress, port, peerIdHex, route);
        return connection != null ? connection : getConnectionByPeerId(peerIdHex);
    }

    // 根据节点ID获取连接 hexID
    public QuicConnection getConnectionByPeerId(String peerId) {
        if (selfNode.isSelfPeerId(peerId)) {
            peerConnection.remove(peerId);
            return null;
        }
        Long l = peerConnection.get(peerId);
        if (l != null) {
            QuicConnection connection = getConnection(l);
            if (connection != null && !connection.isExpired()
                    && (connection.getRelayPath() == null || connection.getRelayPath().isAvailable(this))) {
                return connection;
            }
            peerConnection.remove(peerId, l);
        }
        return null;
    }

    public QuicConnection connectRemoteByBase58Id(String base58Id) {
        byte[] decode = Base58.decode(base58Id);
        String s = bytesToHex(decode);
        return getConnectionByPeerId(s);
    }

    private QuicConnection connectRemote(String ipAddress, int port, String expectedPeer, RelayPath route) {
        long conId = -1L;
        long dataId = -1L;
        try {
            if (selfNode.isSelfEndpoint(ipAddress, port)) {
                log.warn("拒绝连接本机端点：{}:{}", ipAddress, port);
                return null;
            }
            Peer self = selfPeer();
            if (self == null) {
                return null;
            }
            InetSocketAddress remoteAddress = new InetSocketAddress(ipAddress, port);
            conId = transportState.nextId();
            dataId = transportState.nextId();
            QuicFrame reqQuicFrame = new QuicFrame();
            reqQuicFrame.setConnectionId(conId);
            reqQuicFrame.setDataId(dataId);
            reqQuicFrame.setTotal(0);
            reqQuicFrame.setFrameType(QuicFrameEnum.CONNECT_REQUEST_FRAME.getCode());
            RequestConnect requestConnect = new RequestConnect();
            requestConnect.setPeerId(self.getId());
            ChainTipSnapshot tip = currentTip();
            if (tip == null) {
                return null;
            }
            requestConnect.setLatestHash(tip.hash());
            requestConnect.setLatestHeight(tip.height());
            requestConnect.setChainWork(tip.chainWork());
            byte[][] aKeys = generateCurve25519KeyPair();
            byte[] aPrivateKey = aKeys[0];
            byte[] aPublicKey = aKeys[1];
            requestConnect.setVersion(RequestConnect.VERSION);
            requestConnect.bind(network, conId, dataId, RequestConnect.REQUEST, null);
            requestConnect.setSharedSecretPubKey(aPublicKey);
            byte[] signatureData = requestConnect.getSignatureData();
            byte[] signature = Ed25519Signer.fastSign(self.getPrivateKey(), signatureData);
            requestConnect.setSignature(signature);
            byte[] serialize = requestConnect.serialize();
            reqQuicFrame.setPayload(serialize);
            reqQuicFrame.setRemoteAddress(remoteAddress);
            reqQuicFrame.setRelayPath(route);
            reqQuicFrame.setFrameTotalLength(QuicFrame.FIXED_HEADER_LENGTH + serialize.length);

            CompletableFuture<VerifiedHandshake> responseFuture = new CompletableFuture<>();
            synchronized (pendingHandshakes) {
                if (pendingHandshakes.size() >= MAX_GLOBAL_CONNECTIONS) {
                    return null;
                }
                pendingHandshakes.put(dataId,
                        new PendingHandshake(requestConnect, remoteAddress, expectedPeer, route, responseFuture));
            }
            try {
                for (int attempt = 0; attempt < 5; attempt++) {
                    if (route != null && !route.isAvailable(this)) {
                        return null;
                    }
                    sendFrameWithoutResponse(reqQuicFrame);
                    try {
                        return establishConnection(responseFuture.get(1, TimeUnit.SECONDS), aPrivateKey,
                                requestConnect);
                    } catch (TimeoutException lostPacket) {
                        if (attempt == 4) {
                            throw lostPacket;
                        }
                    }
                }
                return null;
            } finally {
                pendingHandshakes.remove(dataId);
                Arrays.fill(aPrivateKey, (byte) 0);
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            transferErrorEvents.publish(P2PTransferErrorRecord.now(
                    null,
                    ipAddress + ":" + port,
                    P2PErrorCode.CONNECT_FAILED,
                    e.getMessage(),
                    dataId,
                    conId,
                    e));
            log.error("连接远程节点失败", e);
            return null;
        }
    }

    public QuicConnection handleConnectResponseFrame(QuicFrame quicFrame, byte[] aPrivateKey,
            RequestConnect request) {
        VerifiedHandshake verified = verifyHandshakeResponse(quicFrame, request);
        return verified == null ? null : establishConnection(verified, aPrivateKey, request);
    }

    private QuicConnection establishConnection(VerifiedHandshake verified, byte[] aPrivateKey,
            RequestConnect request) {
        QuicFrame quicFrame = verified.frame();
        RequestConnect response = verified.response();
        long connectionId = quicFrame.getConnectionId();
        InetSocketAddress remoteAddress = quicFrame.getRemoteAddress();
        if (remoteAddress == null || remoteAddress.getAddress() == null) {
            log.warn("连接响应缺少远程地址，连接ID：{}", connectionId);
            return null;
        }
        if (!allowInboundHandshake()) {
            return null;
        }
        if (hasConnection(connectionId)) {
            log.warn("连接响应中的连接ID已存在，连接ID：{}", connectionId);
            return null;
        }

        int version = response.getVersion();
        if (version != RequestConnect.VERSION) {
            log.warn("连接响应版本不支持，连接ID：{}，版本：{}", connectionId, version);
            return null;
        }

        byte[] peerIdBytes = response.getPeerId();
        if (peerIdBytes == null || peerIdBytes.length == 0) {
            log.warn("连接响应缺少PeerId，连接ID：{}，远程地址：{}", connectionId, remoteAddress);
            return null;
        }
        String peerIdHexString = bytesToHex(peerIdBytes);
        if (selfNode.isSelfPeerId(peerIdHexString)) {
            log.warn("拒绝连接响应中的本机PeerId，连接ID：{}，远程地址：{}", connectionId, remoteAddress);
            return null;
        }
        byte[] sharedSecretPubKey = response.getSharedSecretPubKey();
        byte[] sharedSecret = negotiateSharedSecret(aPrivateKey, sharedSecretPubKey, connectionId, remoteAddress);
        if (sharedSecret == null) {
            return null;
        }

        SessionCipher sessionCipher;
        try {
            sessionCipher = new SessionCipher(sharedSecret, request.getSignatureData(),
                    response.getSignatureData(), connectionId, true);
        } finally {
            Arrays.fill(sharedSecret, (byte) 0);
        }

        QuicConnection quicConnection = new QuicConnection(this);
        quicConnection.setPeerId(peerIdHexString);
        quicConnection.setRelayPath(quicFrame.getRelayPath());
        quicConnection.setConnectionId(connectionId);
        quicConnection.setRemoteAddress(remoteAddress);
        quicConnection.setLastSeen(System.currentTimeMillis());
        quicConnection.setOutbound(true);
        quicConnection.setSessionCipher(sessionCipher);

        registerConnection(peerIdHexString, connectionId, quicConnection);

        Peer self = selfPeer();
        byte[] selfId = self == null ? null : self.getId();
        submitHandshakeCallback(() -> {
            Peer peer = new Peer();
            peer.setInetSocketAddress(remoteAddress);
            peer.setId(hexToBytes(peerIdHexString));
            peer.setHeight(response.getLatestHeight());
            peer.setHashHex(bytesToHex(response.getLatestHash()));
            peer.setChainWork(response.getChainWork());

            P2PMessage p2PMessage = newRequestMessage(selfId, ProtocolEnum.Handshake_Success_V1,
                    peer.serialize());
            transportState.pushCompleteMsg(QuicMsg.local(connectionId, transportState.nextId(), p2PMessage));
        });
        return quicConnection;
    }

    /**
     * 收到连接请求帧后创建被动连接，并执行防攻击限流与重放校验。
     */
    public QuicConnection handleConnectRequestFrame(QuicFrame quicFrame) {
        QuicFrameEnum quicFrameEnum = QuicFrameEnum.fromCode(quicFrame.getFrameType());
        if (quicFrameEnum != QuicFrameEnum.CONNECT_REQUEST_FRAME) {
            log.warn("无效的连接请求帧类型：{}", quicFrame.getFrameType());
            return null;
        }

        long connectionId = quicFrame.getConnectionId();
        InetSocketAddress remoteAddress = quicFrame.getRemoteAddress();
        if (remoteAddress == null || remoteAddress.getAddress() == null) {
            log.warn("连接请求缺少远程地址，连接ID：{}", connectionId);
            return null;
        }
        if (!allowInboundHandshake()) {
            return null;
        }
        Peer self = selfPeer();
        if (self == null) {
            return null;
        }
        String remoteIp = remoteAddress.getAddress().getHostAddress();

        QuicFrame responseFrame = new QuicFrame();
        String rateKey = quicFrame.getRelayPath() == null ? remoteIp
                : "relay:" + quicFrame.getRelayPath().relayConnectionId() + ":" + quicFrame.getRelayPath().peerId();
        try {
            HandshakeReply cached = handshakeReplies.getIfPresent(connectionId);
            if (cached != null && cached.remote().equals(remoteAddress)
                    && Objects.equals(cached.route(), quicFrame.getRelayPath())
                    && Arrays.equals(cached.request(), quicFrame.getPayload())) {
                QuicConnection existing = getConnection(connectionId);
                if (existing != null && !existing.isExpired()) {
                    sendFrameWithoutResponse(cached.response());
                }
                return existing;
            }
            if (ipBlacklist.get(rateKey)) {
                log.warn("IP {} 处于黑名单，拒绝连接请求", remoteIp);
                return null;
            }
            if (connectionMap.size() >= MAX_GLOBAL_CONNECTIONS) {
                log.warn("全局连接数已达上限，拒绝连接请求，连接ID：{}，远程IP：{}，当前连接数：{}",
                        connectionId, remoteIp, connectionMap.size());
                return null;
            }

            AtomicInteger ipRequestCount = ipRequestLimit.get(rateKey);
            int currentIpCount = ipRequestCount.incrementAndGet();
            if (currentIpCount > MAX_REQUEST_PER_IP_PER_SECOND) {
                log.warn("IP请求频率超限，加入黑名单，IP：{}，当前请求数：{}，限制：{}",
                        remoteIp, currentIpCount, MAX_REQUEST_PER_IP_PER_SECOND);
                ipBlacklist.put(rateKey, true);
                return null;
            }

            if (hasConnection(connectionId)) {
                log.warn("连接请求中的连接ID已存在，连接ID：{}，远程IP：{}", connectionId, remoteIp);
                return null;
            }

            byte[] payload = quicFrame.getPayload();
            RequestConnect deserialize = RequestConnect.deserialize(payload);
            boolean b = deserialize.verifyContext(network, connectionId, quicFrame.getDataId(),
                    RequestConnect.REQUEST, null, System.currentTimeMillis() / 1000);
            if (!b) {
                log.warn("连接请求签名验证失败，连接ID：{}，远程IP：{}", connectionId, remoteIp);
                return null;
            }

            int version = deserialize.getVersion();
            if (version != RequestConnect.VERSION) {
                log.warn("连接请求版本不支持，连接ID：{}，远程IP：{}，版本：{}",
                        connectionId, remoteIp, version);
                return null;
            }

            byte[] peerIdBytes = deserialize.getPeerId();
            if (peerIdBytes == null || peerIdBytes.length == 0) {
                log.warn("连接请求缺少PeerId，连接ID：{}，远程IP：{}", connectionId, remoteIp);
                return null;
            }
            String peerIdHexString = bytesToHex(peerIdBytes);
            if (quicFrame.getRelayPath() != null && !peerIdHexString.equals(quicFrame.getRelayPath().peerId())) {
                return null;
            }
            if (selfNode.isSelfPeerId(peerIdHexString)) {
                log.warn("拒绝本机PeerId发起的连接请求，连接ID：{}，远程IP：{}", connectionId, remoteIp);
                return null;
            }
            AtomicInteger peerRequestCount = peerRequestLimit.get(peerIdHexString);
            int currentPeerCount = peerRequestCount.incrementAndGet();
            if (currentPeerCount > MAX_REQUEST_PER_PEER_PER_MINUTE) {
                log.warn("PeerId重复连接请求超限，PeerId：{}，远程IP：{}，当前请求数：{}，限制：{}",
                        peerIdHexString, remoteIp, currentPeerCount, MAX_REQUEST_PER_PEER_PER_MINUTE);
                return null;
            }

            synchronized (handshakeNonces) {
                handshakeNonces.cleanUp();
                if (handshakeNonces.estimatedSize() >= 10_000
                        || handshakeNonces.asMap().putIfAbsent(peerIdHexString + bytesToHex(deserialize.getNonce()),
                                true) != null) {
                    return null;
                }
            }

            byte[] aPublicKey = deserialize.getSharedSecretPubKey();
            byte[][] keyPair = generateCurve25519KeyPair();
            byte[] bPrivateKey = keyPair[0];
            byte[] bPublicKey = keyPair[1];
            byte[] sharedSecret = null;
            RequestConnect responseConnect;
            SessionCipher sessionCipher;
            try {
                sharedSecret = negotiateSharedSecret(bPrivateKey, aPublicKey, connectionId, remoteAddress);
                if (sharedSecret == null) {
                    return null;
                }

                responseConnect = new RequestConnect();
                responseConnect.setPeerId(self.getId());
                responseConnect.setVersion(RequestConnect.VERSION);
                responseConnect.bind(network, connectionId, quicFrame.getDataId(), RequestConnect.RESPONSE,
                        deserialize.getNonce());
                ChainTipSnapshot tip = currentTip();
                if (tip == null) {
                    return null;
                }
                responseConnect.setLatestHash(tip.hash());
                responseConnect.setLatestHeight(tip.height());
                responseConnect.setChainWork(tip.chainWork());
                responseConnect.setSharedSecretPubKey(bPublicKey);

                byte[] signatureData = responseConnect.getSignatureData();
                byte[] signature = Ed25519Signer.fastSign(self.getPrivateKey(), signatureData);
                responseConnect.setSignature(signature);

                sessionCipher = new SessionCipher(sharedSecret, deserialize.getSignatureData(),
                        responseConnect.getSignatureData(), connectionId, false);
            } finally {
                Arrays.fill(bPrivateKey, (byte) 0);
                if (sharedSecret != null) {
                    Arrays.fill(sharedSecret, (byte) 0);
                }
            }

            QuicConnection quicConnection = new QuicConnection(this);
            quicConnection.setPeerId(peerIdHexString);
            quicConnection.setRelayPath(quicFrame.getRelayPath());
            quicConnection.setConnectionId(connectionId);
            quicConnection.setRemoteAddress(remoteAddress);
            quicConnection.setLastSeen(System.currentTimeMillis());
            quicConnection.setOutbound(false);
            quicConnection.setSessionCipher(sessionCipher);

            registerConnection(peerIdHexString, connectionId, quicConnection);

            byte[] selfId = self.getId();
            submitHandshakeCallback(() -> {
                byte[] serialize = responseConnect.serialize();
                responseFrame.setConnectionId(connectionId);
                responseFrame.setDataId(quicFrame.getDataId());
                responseFrame.setTotal(1);
                responseFrame.setFrameType(QuicFrameEnum.CONNECT_RESPONSE_FRAME.getCode());
                responseFrame.setPayload(serialize);
                responseFrame.setFrameTotalLength(QuicFrame.FIXED_HEADER_LENGTH + serialize.length);
                responseFrame.setRemoteAddress(remoteAddress);
                responseFrame.setRelayPath(quicFrame.getRelayPath());
                handshakeReplies.put(connectionId, new HandshakeReply(quicFrame.getPayload().clone(),
                        remoteAddress, quicFrame.getRelayPath(), responseFrame));
                sendFrameWithoutResponse(responseFrame);
                log.info("成功为PeerId {}（IP：{}）创建连接，连接ID：{}", peerIdHexString, remoteIp, connectionId);

                Peer peer = new Peer();
                peer.setInetSocketAddress(remoteAddress);
                peer.setId(hexToBytes(peerIdHexString));
                peer.setHeight(deserialize.getLatestHeight());
                peer.setHashHex(bytesToHex(deserialize.getLatestHash()));
                peer.setChainWork(deserialize.getChainWork());

                P2PMessage p2PMessage = newRequestMessage(selfId, ProtocolEnum.Handshake_Success_V1,
                        peer.serialize());
                transportState.pushCompleteMsg(QuicMsg.local(connectionId, transportState.nextId(), p2PMessage));
            });

            return quicConnection;
        } catch (Exception e) {
            log.error("处理连接请求失败，连接ID：{}，远程地址：{}", quicFrame.getConnectionId(), quicFrame.getRemoteAddress(), e);
            return null;
        }
    }

    public void checkConnection() {
        long currentTime = System.currentTimeMillis();
        Iterator<Map.Entry<Long, QuicConnection>> iterator = connectionMap.entrySet().iterator();

        while (iterator.hasNext()) {
            Map.Entry<Long, QuicConnection> entry = iterator.next();
            long connectionId = entry.getKey();
            QuicConnection connection = entry.getValue();
            if (connection == null) {
                log.warn("发现空连接记录，已清理，连接ID：{}", connectionId);
                iterator.remove();
                continue;
            }
            if (connection.isExpired()
                    || (connection.getRelayPath() != null && !connection.getRelayPath().isAvailable(this))) {
                connection.release();
                peerConnection.remove(connection.getPeerId(), connectionId);
                connectionMap.remove(connectionId);
                continue;
            }

            try {
                String peerId = connection.getPeerId();
                long lastSeen = connection.getLastSeen();

                if (currentTime - lastSeen > CONNECTION_EXPIRE_TIME) {
                    log.info("连接已过期，开始清理，连接ID：{}，PeerId：{}，空闲时间：{}ms",
                            connectionId, peerId, currentTime - lastSeen);
                    connection.release();
                    if (peerId != null && !peerId.isEmpty()) {
                        peerConnection.remove(peerId, connectionId);
                    } else {
                        log.warn("过期连接缺少PeerId，仅清理连接ID索引，连接ID：{}", connectionId);
                    }
                    iterator.remove();
                    log.info("过期连接清理完成，连接ID：{}", connectionId);
                    continue;
                }

                connection.ping();
                log.debug("[connection ping] connectionId={} peerId={} outbound={}",
                        connectionId, peerId, connection.isOutbound());
                connection.cleanExpiredData();

            } catch (Exception e) {
                log.error("检查连接时发生异常，准备强制清理，连接ID：{}", connectionId, e);
                try {
                    connection.release();
                    String peerId = connection.getPeerId();
                    if (peerId != null && !peerId.isEmpty()) {
                        peerConnection.remove(peerId, connectionId);
                    }
                    iterator.remove();
                    log.warn("异常连接已强制清理，连接ID：{}", connectionId);
                } catch (Exception ex) {
                    log.error("强制清理异常连接失败，连接ID：{}", connectionId, ex);
                }
            }
        }
    }

    private void checkConnectionSendData() {
        if (connectionMap.isEmpty()) {
            return;
        }
        for (QuicConnection conn : connectionMap.values()) {
            if (conn.isExpired()) {
                continue;
            }
            conn.flushDelayedAcks();
            conn.pickUnAckedFrames();
        }
    }

    // 当前节点的出站流量预算
    public int reserveGlobalOutboundBytes(int requestedBytes) {
        return globalOutboundTraffic.reserve(requestedBytes);
    }

    public void refundGlobalOutboundBytes(int bytes) {
        globalOutboundTraffic.refund(bytes);
    }

    public long getGlobalOutboundAvailableBytes() {
        return globalOutboundTraffic.availableBytes();
    }

    public boolean sendFrameWithoutResponse(QuicFrame quicFrame) {
        if (quicFrame == null) {
            log.error("发送帧失败：QuicFrame为空");
            return false;
        }
        long dataId = quicFrame.getDataId();
        long connectionId = quicFrame.getConnectionId();
        ByteBuf buf = null;
        try {
            DatagramChannel channel = globalChannel;
            if (channel == null || !channel.isActive()) {
                throw new IllegalStateException("全局UDP通道不可用");
            }
            byte[] serializedFrame = quicFrame.serialize();
            boolean handshake = quicFrame.getFrameType() == QuicFrameEnum.CONNECT_REQUEST_FRAME.getCode()
                    || quicFrame.getFrameType() == QuicFrameEnum.CONNECT_RESPONSE_FRAME.getCode();
            QuicConnection activeConnection = getConnection(connectionId);
            byte[] datagram;
            if (handshake) {
                datagram = SessionCipher.handshake(connectionId, serializedFrame);
            } else {
                SessionCipher cipher = activeConnection == null ? null : activeConnection.getSessionCipher();
                if (cipher == null) {
                    throw new IllegalStateException("SessionCipher not initialized for connection " + connectionId);
                }
                datagram = cipher.encrypt(serializedFrame);
            }
            RelayPath route = quicFrame.getRelayPath() != null ? quicFrame.getRelayPath()
                    : activeConnection == null ? null : activeConnection.getRelayPath();
            if (route != null) {
                if (RelayTransport.isRelayFrame(quicFrame.getFrameType())) {
                    return false;
                }
                boolean sent = relayTransport.send(route, datagram);
                if (sent && activeConnection != null) {
                    activeConnection.recordFrameSent(datagram.length);
                }
                return sent;
            }
            if (datagram.length > PathMtuEstimator.MAX_DATAGRAM_BYTES || !channel.isWritable()) {
                return false;
            }
            buf = ALLOCATOR.buffer(datagram.length);
            buf.writeBytes(datagram);
            DatagramPacket packet = new DatagramPacket(buf, quicFrame.getRemoteAddress());
            channel.writeAndFlush(packet);
            QuicConnection connection = getConnection(connectionId);
            if (connection != null) {
                connection.recordFrameSent(quicFrame.getFrameTotalLength());
            }
            log.debug("[本地发送请求已提交] 数据ID:{} 连接ID:{}", dataId, connectionId);
            return true;
        } catch (Exception e) {
            log.error("[本地发送异常] 数据ID:{} 连接ID:{}，原因：{}",
                    dataId, connectionId, e.getMessage());
            QuicConnection connection = getConnection(connectionId);
            transferErrorEvents.publish(P2PTransferErrorRecord.now(
                    connection == null ? null : connection.getPeerId(),
                    quicFrame.getRemoteAddress() == null ? "" : quicFrame.getRemoteAddress().toString(),
                    P2PErrorCode.SEND_FRAME_FAILED,
                    e.getMessage(),
                    dataId,
                    connectionId,
                    e));
            if (buf != null) {
                buf.release();
            }
            return false;
        }
    }

    public boolean disConnectRemoteByPeerId(String peerId) {
        if (peerConnection.containsKey(peerId)) {
            Long conId = peerConnection.remove(peerId);
            if (conId != null) {
                QuicConnection connection = getConnection(conId);
                if (connection != null) {
                    QuicFrame quicFrame = new QuicFrame();
                    quicFrame.setConnectionId(conId);
                    quicFrame.setDataId(0);
                    quicFrame.setFrameType(QuicFrameEnum.OFF_FRAME.getCode());
                    quicFrame.setTotal(1);
                    quicFrame.setSequence(0);
                    quicFrame.setFrameTotalLength(QuicFrame.FIXED_HEADER_LENGTH);
                    quicFrame.setRemoteAddress(connection.getRemoteAddress());
                    sendFrameWithoutResponse(quicFrame);
                    connection.release();
                    connectionMap.remove(conId);
                }
            }
        }
        return true;
    }

    public byte[] sendSerializedRequest(String peerId, ProtocolEnum protocol, byte[] request, int time) {
        P2PMessage response = sendRequest(peerId, protocol, request, time);
        try {
            return response == null ? null : response.serialize();
        } catch (IOException e) {
            log.error("Could not encode response for {}", peerId, e);
            return null;
        }
    }

    public P2PMessage sendRequest(String peerId, ProtocolEnum protocol, byte[] request, int time) {
        String normalizedPeerId = normalizePeerIdForCleanup(peerId);
        QuicConnection peerConnectionObj = null;
        String requestId = null;
        try {
            peerConnectionObj = getConnectionByPeerId(normalizedPeerId);
            if (peerConnectionObj == null || peerConnectionObj.isExpired()) {
                cleanupFailedPeer(normalizedPeerId, protocol, P2PErrorCode.PEER_NOT_CONNECTED,
                        "peer not connected", null, peerConnectionObj);
                return null;
            }

            Peer self = selfPeer();
            if (self == null) {
                return null;
            }
            P2PMessage p2PMessage = newRequestMessage(self.getId(), protocol, request);
            byte[] serialize = p2PMessage.serialize();
            CompletableFuture<P2PMessage> responseFuture = null;
            requestId = bytesToHex(p2PMessage.getRequestId());
            if (protocol.isHasResponse()) {
                responseFuture = new CompletableFuture<>();
                transportState.getMsgExpectedConnections().put(requestId, peerConnectionObj.getConnectionId());
                transportState.getMsgResponseFutureCache().put(requestId, responseFuture);
            }

            peerConnectionObj.sendData(serialize);
            if (!protocol.isHasResponse()) {
                return null;
            }
            P2PMessage response = responseFuture.get(time, TimeUnit.MILLISECONDS);
            if (response == null || response.getData() == null) {
                cleanupFailedPeer(normalizedPeerId, protocol, P2PErrorCode.SEND_MESSAGE_FAILED,
                        "empty response", null, peerConnectionObj);
                return null;
            }
            return response;
        } catch (Exception e) {
            P2PErrorCode errorCode = e instanceof TimeoutException
                    ? P2PErrorCode.CONGESTION_TIMEOUT
                    : P2PErrorCode.SEND_MESSAGE_FAILED;
            cleanupFailedPeer(normalizedPeerId, protocol, errorCode, e.getMessage(), e, peerConnectionObj);
            log.error("发送数据失败，PeerId：{}，协议：{}", normalizedPeerId, protocol, e);
            return null;
        } finally {
            if (requestId != null) {
                transportState.getMsgResponseFutureCache().invalidate(requestId);
                transportState.getMsgExpectedConnections().invalidate(requestId);
            }
        }
    }

    private static String normalizePeerIdForCleanup(String peerId) {
        try {
            return P2PAddressValidator.normalizePeerId(peerId);
        } catch (RuntimeException e) {
            return peerId == null ? "" : peerId.trim().toLowerCase();
        }
    }

    private void cleanupFailedPeer(String peerId,
            ProtocolEnum protocol,
            P2PErrorCode errorCode,
            String message,
            Throwable cause,
            QuicConnection connection) {
        if (peerId == null || peerId.isBlank()) {
            return;
        }
        QuicConnection activeConnection = connection == null ? getConnectionByPeerId(peerId) : connection;
        long connectionId = activeConnection == null ? 0 : activeConnection.getConnectionId();
        String remoteAddress = activeConnection == null || activeConnection.getRemoteAddress() == null
                ? ""
                : activeConnection.getRemoteAddress().toString();
        String errorMessage = message == null || message.isBlank()
                ? "send failed: " + protocol
                : message;

        transferErrorEvents.publish(P2PTransferErrorRecord.now(
                peerId,
                remoteAddress,
                errorCode,
                errorMessage,
                0,
                connectionId,
                cause));
        disConnectRemoteByPeerId(peerId);

        RoutingTable routingTable = routingTableSupplier.get();
        if (routingTable != null) {
            routingTable.removeFailedPeer(peerId, errorMessage);
        }
    }

    public Set<String> getOnlinePeerIds() {
        Set<String> onlinePeers = new HashSet<>();

        for (Map.Entry<String, Long> entry : peerConnection.entrySet()) {
            String peerId = entry.getKey();
            Long connectionIds = entry.getValue();
            if (connectionIds != null) {
                QuicConnection connection = getConnection(connectionIds);
                if (connection != null && !connection.isExpired()) {
                    onlinePeers.add(peerId);
                } else {
                    peerConnection.remove(peerId);
                }
            } else {
                peerConnection.remove(peerId);
            }
        }

        log.debug("[获取在线节点] 共找到{}个在线节点", onlinePeers.size());
        return onlinePeers;
    }
}
