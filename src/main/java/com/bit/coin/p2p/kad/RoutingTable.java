package com.bit.coin.p2p.kad;

import com.bit.coin.config.SystemConfig;
import com.bit.coin.database.DataBase;
import com.bit.coin.database.rocksDb.TableEnum;

import com.bit.coin.p2p.peer.Peer;
import com.bit.coin.p2p.protocol.P2PMessage;
import com.bit.coin.p2p.protocol.ProtocolEnum;
import com.bit.coin.p2p.protocol.dto.BroadcastResource;
import com.bit.coin.p2p.conn.QuicConnection;
import com.bit.coin.p2p.conn.QuicConnectionManager;
import com.bit.coin.p2p.conn.QuicTransportState;

import com.bit.coin.utils.Ed25519Signer;
import com.bit.coin.utils.KeyInfo;
import com.bit.coin.utils.MultiAddress;
import com.bit.coin.utils.UInt256;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bitcoinj.base.Base58;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import static com.bit.coin.config.SystemConfig.PEER_KEY;
import static com.bit.coin.database.rocksDb.RocksDb.intToBytes;
import static com.bit.coin.utils.Ed25519HDWallet.generateMnemonic;
import static com.bit.coin.utils.Ed25519HDWallet.getSolanaKeyPair;
import static com.bit.coin.utils.SerializeUtils.bytesToHex;
import static com.bit.coin.utils.SerializeUtils.hexToBytes;

@Slf4j
@NoArgsConstructor
@Component
@Data
@Order(1)
public class RoutingTable {

    private static final int MAX_PEER_RECORD_BYTES = 4096;
    private static final int MAX_PEER_HINT_BYTES = 1_000_000;
    private static final int MAX_PEERS_PER_RESPONSE = 1024;

    private int bucketSize = 20;
    private int findNodeSize = 20;
    private int identifierSize = 256;//256位 256个桶 32*8

    // 增量触发阈值：累计新增/删除节点数达到50，触发一次持久化
    private int persistThreshold = 50;
    // 节点变动计数器（原子类保证线程安全）
    private AtomicInteger nodeChangeCount = new AtomicInteger(0);
    // 定时任务线程池（单线程即可，避免并发冲突）
    private ScheduledExecutorService persistScheduler;
    // 定时检查周期：1分钟（单位：毫秒）
    private static final long PERSIST_CHECK_PERIOD = 60 * 1000L;
    private static final byte[] ROUTING_TABLE_PEERS_KEY = "ROUTING_TABLE_PEERS".getBytes(StandardCharsets.UTF_8);

    // 路由表刷新相关配置
    // 后台检查路由桶是否需要刷新的间隔，单位为毫秒。
    private static final long ROUTING_TABLE_REFRESH_PERIOD = 10 * 60 * 1000L;
    // 每个桶刷新时的并发查询数
    private static final int REFRESH_PARALLELISM = 3;
    // 单次刷新查询最多等待的毫秒数。
    private static final int REFRESH_QUERY_TIMEOUT = 3000;
    // 路由表刷新定时任务
    private ScheduledFuture<?> refreshTask;
    // 避免并发刷新的锁
    private final ReentrantLock refreshLock = new ReentrantLock();
    // 标记是否正在刷新
    private final AtomicBoolean isRefreshing = new AtomicBoolean(false);

    @Autowired
    private SystemConfig config;

    @Autowired
    private QuicConnectionManager connectionManager = new QuicConnectionManager();

    @Autowired
    private QuicTransportState transportState = new QuicTransportState();

    /* 路由表所有者的ID（节点ID）32字节公钥 */
    private byte[] localNodeId;

    /* 存储桶列表 */
    private CopyOnWriteArrayList<Bucket> buckets;//读多写少场景

    // 最后访问时间，用于刷新桶
    private final com.github.benmanes.caffeine.cache.Cache<Integer, Long> lastBucketAccessTime =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(256).build();

    private DataBase dataBase;

    private final ExecutorService executor = new ThreadPoolExecutor(
            10, 10, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(CANDIDATE_POOL_LIMIT),
            runnable -> {
                Thread thread = new Thread(runnable, "routing-table-worker");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());
    private final Map<String, Future<List<Peer>>> pendingQueries = new ConcurrentHashMap<>();
    private final ReentrantLock queryLock = new ReentrantLock();

    private static final int CANDIDATE_POOL_LIMIT = 512;  // 待验证节点数上限，池满时先移除最久未见的候选
    private static final int MAX_DISCOVERED_PEERS = 512;
    private static final int CANDIDATE_VALIDATION_BATCH_SIZE = 8;  // 每轮最多提交验证的候选节点数
    private static final int PEER_HINT_BATCH_SIZE = 8;  // 一次向一个对端推荐的节点数上限
    private static final int MAX_CANDIDATE_ATTEMPTS = 3;  // 候选验证失败达到此次数后移出候选池
    private static final long CANDIDATE_VALIDATION_PERIOD = 15 * 1000L;  // 扫描到期候选节点的间隔，单位为毫秒
    private static final long PEER_HINT_PERIOD = 60 * 1000L;  // 扫描可接收节点推荐的在线对端的间隔，单位为毫秒
    private static final long PEER_HINT_MIN_INTERVAL_PER_PEER = 2 * 60 * 1000L;  // 向同一对端再次推荐节点前的最短间隔，单位为毫秒

    private final Map<String, CandidatePeer> candidatePeers = new ConcurrentHashMap<>();
    private final com.github.benmanes.caffeine.cache.Cache<String, PeerScore> peerScores =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(4096).build();
    private final com.github.benmanes.caffeine.cache.Cache<String, Long> lastHintSentAt =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(4096).build();
    private final AtomicLong lookupSuccessCount = new AtomicLong();
    private final AtomicLong lookupFailureCount = new AtomicLong();
    private ScheduledFuture<?> candidateValidationTask;
    private ScheduledFuture<?> peerHintTask;
    private volatile int lastAdaptiveAlpha = REFRESH_PARALLELISM;

    /**
     * Spring初始化方法（替代构造方法）
     * 当依赖注入完成后，Spring会自动调用此方法
     */
    @PostConstruct
    public void init() throws Exception {
        dataBase = config.getDataBase();

        Peer selfPeer = config.getSelfPeer();
        MultiAddress address = MultiAddress.build(
                "ip4",
                "127.0.0.1",
                MultiAddress.Protocol.QUIC,
                selfPeer.getPort(),
                Base58.encode(selfPeer.getId()));
        log.info("解释地址: {}", address.toRawAddress());
        log.info("地址: {}", address.getPeerIdHex());

        localNodeId = selfPeer.getId();
        buckets = new CopyOnWriteArrayList<>();
        for (int i = 0; i < identifierSize + 1; i++) {
            buckets.add(createBucketOfId(i));
        }

        if (!config.isNetworkingEnabled()) {
            return;
        }
        // ========== 新增：初始化时恢复路由表节点 ==========
        initPersistScheduler();
        restoreFromDatabase();

        // ========== 新增：启动定时持久化检查任务 ==========

        // ========== 新增：启动路由表刷新任务 ==========
        initRefreshScheduler();
        initCandidateValidationScheduler();
        initPeerHintScheduler();
    }

    /**
     * 初始化路由表定时刷新任务
     */
    private void initRefreshScheduler() {
        // 复用持久化的定时线程池（单线程避免并发冲突）
        refreshTask = persistScheduler.scheduleAtFixedRate(
                this::refreshRoutingTable,
                ROUTING_TABLE_REFRESH_PERIOD, // 首次执行延迟10分钟
                ROUTING_TABLE_REFRESH_PERIOD, // 之后每10分钟执行一次
                TimeUnit.MILLISECONDS);
        log.info("路由表定时刷新任务已启动，刷新周期：{}分钟", ROUTING_TABLE_REFRESH_PERIOD / 60000);
    }

    /**
     * 初始化定时持久化任务：每10分钟检查一次，有变动则持久化
     */
    private void initPersistScheduler() {
        // 单线程定时任务池，避免并发持久化冲突
        persistScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "routing-table-persist-scheduler");
            thread.setDaemon(true); // 守护线程，应用关闭时自动退出
            return thread;
        });

        persistScheduler.scheduleAtFixedRate(
                this::checkAndPersist,
                PERSIST_CHECK_PERIOD,
                PERSIST_CHECK_PERIOD,
                TimeUnit.MILLISECONDS);
        log.info("路由表定时持久化任务已启动，检查周期：{}分钟", PERSIST_CHECK_PERIOD / 60000);
    }

    /**
     * 定时检查并执行持久化（有变动才执行）
     */
    void checkAndPersist() {
        try {
            int changeCount = nodeChangeCount.get();
            if (changeCount > 0) {
                log.info("定时检查发现{}个节点变动，执行持久化", changeCount);
                persistToDatabase();
            } else {
                log.debug("定时检查无节点变动，跳过持久化");
            }
        } catch (Exception e) {
            log.error("定时持久化检查执行失败", e);
        }
    }

    private Bucket createBucketOfId(int id) {
        return new Bucket(id);
    }

    /**
     * 计算两个节点ID的异或距离（Kad协议核心）
     * @param nodeId1 节点1 ID（32字节）
     * @param nodeId2 节点2 ID（32字节）
     * @return 异或结果（32字节），距离越大表示节点越远
     */
    public byte[] calculateDistance(byte[] nodeId1, byte[] nodeId2) {
        if (nodeId1 == null || nodeId2 == null || nodeId1.length != 32 || nodeId2.length != 32) {
            throw new IllegalArgumentException("节点ID必须是32字节的非空数组");
        }
        byte[] distance = new byte[32];
        for (int i = 0; i < 32; i++) {
            distance[i] = (byte) (nodeId1[i] ^ nodeId2[i]);
        }
        return distance;
    }

    /**
     * 计算目标节点ID对应的K桶索引
     * @param targetNodeId 目标节点ID（32字节）
     * @return 桶索引（0-255），索引越大表示距离越近
     */
    public int getBucketIndex(byte[] targetNodeId) {
        byte[] distance = calculateDistance(localNodeId, targetNodeId);
        // 找到异或结果中最高有效位的位置
        for (int i = 0; i < 32; i++) {
            byte b = distance[i];
            if (b == 0) {
                continue;
            }
            // 计算当前字节内的最高位
            for (int j = 7; j >= 0; j--) {
                if ((b & (1 << j)) != 0) {
                    return 255 - (i * 8 + j); // 转换为0-255的桶索引
                }
            }
        }
        // 异或结果为0（目标节点是本地节点），返回0号桶
        return 0;
    }

    /**
     * 添加一个节点到路由表（遵循Kad协议规则）
     * 规则：
     * 1. 若节点是本地节点，忽略
     * 2. 若桶中已存在该节点，移到桶头部（更新活跃度）
     * 3. 若桶未满，添加到桶头部
     * 4. 若桶已满，移除桶尾部最不活跃节点，添加新节点到头部
     * @param peer 要添加的节点
     */
    public void addPeer(Peer peer) {
        if (!isValidPeer(peer)) {
            log.warn("尝试添加空节点，忽略");
            return;
        }
        peer.setLastSeen(System.currentTimeMillis());
        byte[] peerId = peer.getId();
        // 跳过本地节点
        if (Arrays.equals(peerId, localNodeId)) {
            return;
        }
        boolean isNodeChanged = false; // 标记是否发生节点变动
        String peerIdHex = bytesToHex(peerId);
        candidatePeers.remove(peerIdHex);
        recordPeerSuccess(peerIdHex, peer, -1, false);
        try {
            int bucketIndex = getBucketIndex(peerId);
            Bucket bucket = buckets.get(bucketIndex);

            // 更新桶最后访问时间
            lastBucketAccessTime.put(bucketIndex, System.currentTimeMillis());

            synchronized (bucket) { // 桶级别加锁，保证操作原子性
                if (bucket.contains(peerIdHex)) {
                    // 节点已存在，移到头部（更新活跃度）
                    bucket.pushToFront(peer);
                    log.debug("节点{}已存在，更新活跃度并移到桶{}头部", peerIdHex, bucketIndex);
                    isNodeChanged = true; // 新增节点，标记变动
                } else {
                    if (bucket.size() < bucketSize) {
                        // 桶未满，直接添加到头部
                        bucket.add(peer);
                        log.info("桶{}未满，添加节点{}到头部", bucketIndex, peerIdHex);
                        isNodeChanged = true; // 新增节点，标记变动
                    } else {
                        isNodeChanged = handleFullBucket(bucket, peer, bucketIndex, peerIdHex);
                    }
                }
            }
        } catch (Exception e) {
            log.error("添加节点{}失败", bytesToHex(peerId), e);
        }

        // ========== 新增：节点变动时更新计数器，达到阈值则立即持久化 ==========
        if (isNodeChanged) {
            int currentCount = nodeChangeCount.incrementAndGet();
            log.debug("节点变动计数：{}", currentCount);
            // 累计达到50次变动，立即持久化
            if (currentCount >= persistThreshold) {
                log.info("累计节点变动达到{}次，触发立即持久化", persistThreshold);
                persistToDatabase();
            }
        }
    }

    private boolean handleFullBucket(Bucket bucket, Peer peer, int bucketIndex, String peerIdHex) {
        Peer evictionCandidate = selectEvictionCandidate(bucket);
        if (shouldReplacePeer(evictionCandidate, peer)) {
            if (evictionCandidate != null) {
                String removedPeerId = bytesToHex(evictionCandidate.getId());
                bucket.remove(evictionCandidate);
                recordPeerFailure(removedPeerId, "evicted from full bucket");
                log.debug("bucket {} evicted low-score peer {}", bucketIndex, removedPeerId);
            }
            bucket.add(peer);
            log.debug("bucket {} accepted peer {}", bucketIndex, peerIdHex);
            return true;
        } else {
            rememberCandidatePeer(peer, "bucket-full");
            log.debug("bucket {} kept existing peers; candidate {} was deferred", bucketIndex, peerIdHex);
            return false;
        }
    }

    private Peer selectEvictionCandidate(Bucket bucket) {
        Peer selected = null;
        double selectedScore = Double.MAX_VALUE;
        long selectedLastSeen = Long.MAX_VALUE;
        for (Peer existingPeer : bucket.getNodesArrayList()) {
            if (!isValidPeer(existingPeer)) {
                return existingPeer;
            }
            String existingPeerId = bytesToHex(existingPeer.getId());
            double score = scorePeer(existingPeerId, existingPeer);
            long lastSeen = Math.max(0, existingPeer.getLastSeen());
            if (score < selectedScore || (Double.compare(score, selectedScore) == 0 && lastSeen < selectedLastSeen)) {
                selected = existingPeer;
                selectedScore = score;
                selectedLastSeen = lastSeen;
            }
        }
        return selected;
    }

    private boolean shouldReplacePeer(Peer oldPeer, Peer newPeer) {
        if (oldPeer == null) {
            return true;
        }
        String oldPeerId = bytesToHex(oldPeer.getId());
        String newPeerId = bytesToHex(newPeer.getId());
        PeerScore oldScore = peerScores.getIfPresent(oldPeerId);
        double oldValue = scorePeer(oldPeerId, oldPeer);
        double newValue = scorePeer(newPeerId, newPeer);
        if (oldScore != null && oldScore.state() == PeerQualityState.BAD) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (oldPeer.getLastSeen() > 0 && now - oldPeer.getLastSeen() > TimeUnit.HOURS.toMillis(6)) {
            return true;
        }
        return newValue >= oldValue + 5;
    }

    private boolean isValidPeer(Peer peer) {
        return peer != null && peer.getId() != null && peer.getId().length == 32;
    }

    //仅仅更新最后访问时间
    public void updateLastSeenByBucket(byte[] peerId) {
        if (peerId == null || peerId.length != 32) {
            log.warn("节点ID格式错误，忽略");
            return;
        }
        //找到该节点所在的桶子
        int bucketIndex = getBucketIndex(peerId);
        Bucket bucket = buckets.get(bucketIndex);
        //更新节点最后访问时间
        bucket.updateLastSeen(peerId);
    }

    /**
     * 找到与目标ID最近的一个节点
     * @param targetId 目标节点ID（32字节）
     * @return 最近的节点，无则返回null
     */
    public Peer findClosestPeer(byte[] targetId) {
        List<Peer> closestPeers = findClosestPeers(targetId, 1);
        return closestPeers.isEmpty() ? null : closestPeers.get(0);
    }

    /**
     * 找到与目标ID最近的N个节点（Kad协议find_node）
     * @param targetId 目标节点ID（32字节）
     * @param count 要查找的节点数量（最大为findNodeSize=20）
     * @return 按距离升序排列的节点列表
     */
    /**
     * 找到与目标ID最近的N个节点（Kad协议find_node）
     * @param targetId 目标节点ID（32字节）
     * @param count 要查找的节点数量（最大为findNodeSize=20）
     * @return 按距离升序排列的节点列表
     */
    public List<Peer> findClosestPeers(byte[] targetId, int count) {
        if (targetId == null || targetId.length != 32) {
            log.warn("目标ID格式错误，返回空列表");
            return Collections.emptyList();
        }

        // ===================== 新增逻辑：在线节点<20则返回全部 =====================
        int onlineCount = getOnlinePeerCount();
        int maxCount;
        if (onlineCount < 20) {
            maxCount = Integer.MAX_VALUE; // 不限制数量，返回所有节点
            log.debug("在线节点数{} < 20，查询最近节点时返回全部节点", onlineCount);
        } else {
            maxCount = Math.min(count, findNodeSize); // 正常逻辑，限制20个
        }

        // 收集所有桶中的节点，并计算与目标ID的距离
        Map<Peer, byte[]> peerDistanceMap = new HashMap<>();
        for (Bucket bucket : buckets) {
            for (Peer peer : bucket.getNodesArrayList()) {
                if (peer != null) {
                    peerDistanceMap.put(peer, calculateDistance(peer.getId(), targetId));
                }
            }
        }

        // 按距离升序排序（异或结果越小，距离越近）
        return peerDistanceMap.entrySet().stream()
                .sorted((e1, e2) -> {
                    int distanceCompare = compareDistance(e1.getValue(), e2.getValue());
                    if (distanceCompare != 0) {
                        return distanceCompare;
                    }
                    double s1 = scorePeer(bytesToHex(e1.getKey().getId()), e1.getKey());
                    double s2 = scorePeer(bytesToHex(e2.getKey().getId()), e2.getKey());
                    return Double.compare(s2, s1);
                })
                .map(Map.Entry::getKey)
                .limit(maxCount) // 在线<20时无限制，正常则限制20
                .collect(Collectors.toList());
    }

    /**
     * 比较两个异或距离的大小（用于排序）
     * @param d1 距离1
     * @param d2 距离2
     * @return d1 < d2 返回-1，d1 > d2 返回1，相等返回0
     */
    private int compareDistance(byte[] d1, byte[] d2) {
        for (int i = 0; i < 32; i++) {
            int b1 = d1[i] & 0xFF;
            int b2 = d2[i] & 0xFF;
            if (b1 != b2) {
                return Integer.compare(b1, b2);
            }
        }
        return 0;
    }

    /**
     * 根据节点ID（Base58格式）获取节点
     * @param nodeId Base58编码的节点ID
     * @return 节点信息，无则返回null
     */
    public Peer getNodeByBase58Id(String nodeId) {
        if (nodeId == null || nodeId.isEmpty()) {
            return null;
        }
        try {
            byte[] nodeIdBytes = Base58.decode(nodeId);
            return getNode(nodeIdBytes);
        } catch (Exception e) {
            log.error("解码Base58节点ID{}失败", nodeId, e);
            return null;
        }
    }

    /**
     * 根据节点ID（字节数组）获取节点
     * @param nodeId 32字节的节点ID
     * @return 节点信息，无则返回null
     */
    public Peer getNode(byte[] nodeId) {
        if (nodeId == null || nodeId.length != 32) {
            return null;
        }
        try {
            int bucketIndex = getBucketIndex(nodeId);
            Bucket bucket = buckets.get(bucketIndex);
            String nodeIdHex = bytesToHex(nodeId);
            return bucket.getNode(nodeIdHex);
        } catch (Exception e) {
            log.error("获取节点{}失败", bytesToHex(nodeId), e);
            return null;
        }
    }

    public Peer getNodeByHexId(String hexId) {
        return getNode(hexToBytes(hexId));
    }

    /**
     * 检查是否包含指定节点
     * @param nodeId 32字节的节点ID
     * @return 包含返回true，否则false
     */
    public boolean contains(byte[] nodeId) {
        if (nodeId == null || nodeId.length != 32) {
            return false;
        }
        try {
            int bucketIndex = getBucketIndex(nodeId);
            Bucket bucket = buckets.get(bucketIndex);
            String nodeIdHex = bytesToHex(nodeId);
            return bucket.contains(nodeIdHex);
        } catch (Exception e) {
            log.error("检查节点{}是否存在失败", bytesToHex(nodeId), e);
            return false;
        }
    }

    /**
     * 检查是否包含指定节点（Base58格式ID）
     * @param nodeId Base58编码的节点ID
     * @return 包含返回true，否则false
     */
    public boolean contains(String nodeId) {
        if (nodeId == null || nodeId.isEmpty()) {
            return false;
        }
        try {
            byte[] nodeIdBytes = Base58.decode(nodeId);
            return contains(nodeIdBytes);
        } catch (Exception e) {
            log.error("检查节点{}是否存在失败", nodeId, e);
            return false;
        }
    }

    /**
     * 从路由表中删除指定节点
     * @param peer 要删除的节点
     */
    public void delete(Peer peer) {
        if (peer == null) {
            log.warn("尝试删除空节点，忽略");
            return;
        }
        delete(peer.getId());
    }

    /**
     * 从路由表中删除指定ID的节点
     * @param nodeId 32字节的节点ID
     */
    public void delete(byte[] nodeId) {
        if (nodeId == null || nodeId.length != 32) {
            log.warn("节点ID格式错误，忽略删除操作");
            return;
        }
        boolean isNodeChanged = false; // 标记是否发生节点变动
        try {
            int bucketIndex = getBucketIndex(nodeId);
            Bucket bucket = buckets.get(bucketIndex);
            String nodeIdHex = bytesToHex(nodeId);

            synchronized (bucket) {
                Peer peer = bucket.getNode(nodeIdHex);
                if (peer != null) {
                    bucket.remove(peer);
                    log.debug("从桶{}中删除节点{}", bucketIndex, nodeIdHex);
                    isNodeChanged = true; // 删除节点，标记变动
                }
            }
        } catch (Exception e) {
            log.error("删除节点{}失败", bytesToHex(nodeId), e);
        }

        // ========== 新增：节点变动时更新计数器，达到阈值则立即持久化 ==========
        if (isNodeChanged) {
            int currentCount = nodeChangeCount.incrementAndGet();
            log.debug("节点变动计数：{}", currentCount);
            // 累计达到50次变动，立即持久化
            if (currentCount >= persistThreshold) {
                log.info("累计节点变动达到{}次，触发立即持久化", persistThreshold);
                persistToDatabase();
            }
        }
    }

    /**
     * 从路由表中删除指定ID的节点（Base58格式）
     * @param nodeId Base58编码的节点ID
     */
    public void delete(String nodeId) {
        if (nodeId == null || nodeId.isEmpty()) {
            return;
        }
        try {
            byte[] nodeIdBytes = Base58.decode(nodeId);
            delete(nodeIdBytes);
        } catch (Exception e) {
            log.error("删除节点{}失败", nodeId, e);
        }
    }

    /**
     * 获取 K桶
     */
    private void initCandidateValidationScheduler() {
        candidateValidationTask = persistScheduler.scheduleAtFixedRate(
                this::validateCandidatePeers,
                CANDIDATE_VALIDATION_PERIOD,
                CANDIDATE_VALIDATION_PERIOD,
                TimeUnit.MILLISECONDS);
        log.info("DHT candidate validation task started, period={}ms", CANDIDATE_VALIDATION_PERIOD);
    }

    private void initPeerHintScheduler() {
        peerHintTask = persistScheduler.scheduleAtFixedRate(
                this::sharePeerHintsWithOnlinePeers,
                PEER_HINT_PERIOD,
                PEER_HINT_PERIOD,
                TimeUnit.MILLISECONDS);
        log.info("DHT peer hint task started, period={}ms", PEER_HINT_PERIOD);
    }

    public void receivePeerHints(byte[] data, byte[] senderId) throws Exception {
        if (data == null || data.length == 0) {
            return;
        }
        String sourcePeerId = senderId == null || senderId.length != 32 ? "" : bytesToHex(senderId);
        receivePeerHints(deserializePeers(data), sourcePeerId);
    }

    public void receivePeerHints(List<Peer> peers, String sourcePeerId) {
        if (peers == null || peers.isEmpty()) {
            return;
        }
        int accepted = 0;
        for (Peer peer : peers) {
            if (rememberCandidatePeer(peer, sourcePeerId)) {
                accepted++;
            }
        }
        log.debug("accepted {} DHT peer hints from {}", accepted, sourcePeerId);
    }

    public List<CandidatePeerSnapshot> getCandidatePeerSnapshots() {
        return candidatePeers.values().stream()
                .map(CandidatePeer::snapshot)
                .sorted(Comparator.comparing(CandidatePeerSnapshot::peerId))
                .toList();
    }

    public List<PeerScoreSnapshot> getPeerScoreSnapshots() {
        return peerScores.asMap().entrySet().stream()
                .map(entry -> entry.getValue().snapshot(entry.getKey()))
                .sorted(Comparator.comparingDouble(PeerScoreSnapshot::score).reversed()
                        .thenComparing(PeerScoreSnapshot::peerId))
                .toList();
    }

    public Map<Integer, Integer> getBucketCoverage() {
        Map<Integer, Integer> coverage = new LinkedHashMap<>();
        for (Bucket bucket : buckets) {
            coverage.put(bucket.getId(), bucket.size());
        }
        return Collections.unmodifiableMap(coverage);
    }

    public RoutingTableHealthSnapshot getHealthSnapshot() {
        int totalPeers = getAll().size();
        int onlinePeers = getOnlinePeerCount();
        int good = 0;
        int questionable = 0;
        int bad = 0;
        for (PeerScore score : peerScores.asMap().values()) {
            switch (score.state()) {
                case GOOD -> good++;
                case QUESTIONABLE -> questionable++;
                case BAD -> bad++;
            }
        }
        int nonEmpty = 0;
        int sparse = 0;
        int totalBucketEntries = 0;
        for (Bucket bucket : buckets) {
            int size = bucket.size();
            totalBucketEntries += size;
            if (size > 0) {
                nonEmpty++;
            }
            if (size < Math.max(1, bucketSize / 4)) {
                sparse++;
            }
        }
        double averageFill = buckets.isEmpty() ? 0 : (double) totalBucketEntries / buckets.size();
        return new RoutingTableHealthSnapshot(
                totalPeers,
                onlinePeers,
                candidatePeers.size(),
                good,
                questionable,
                bad,
                buckets.size(),
                nonEmpty,
                sparse,
                averageFill,
                lookupSuccessCount.get(),
                lookupFailureCount.get(),
                lastAdaptiveAlpha);
    }

    public void triggerRefreshNow() {
        executor.submit(this::refreshRoutingTable);
    }

    public void triggerPeerHintShareNow() {
        executor.submit(this::sharePeerHintsWithOnlinePeers);
    }

    private boolean rememberCandidatePeer(Peer peer, String sourcePeerId) {
        if (!isValidPeer(peer) || Arrays.equals(peer.getId(), localNodeId)) {
            return false;
        }
        String peerIdHex = bytesToHex(peer.getId());
        if (contains(peer.getId())) {
            return false;
        }
        if (candidatePeers.size() >= CANDIDATE_POOL_LIMIT && !candidatePeers.containsKey(peerIdHex)) {
            evictOldestCandidate();
        }
        candidatePeers.compute(peerIdHex, (ignored, existing) -> {
            if (existing == null) {
                return new CandidatePeer(peerIdHex, peer, sourcePeerId);
            }
            existing.observe(peer, sourcePeerId);
            return existing;
        });
        return true;
    }

    private void evictOldestCandidate() {
        candidatePeers.values().stream()
                .min(Comparator.comparingLong(CandidatePeer::lastSeenMillis))
                .ifPresent(candidate -> candidatePeers.remove(candidate.peerId));
    }

    private void validateCandidatePeers() {
        try {
            long now = System.currentTimeMillis();
            List<CandidatePeer> dueCandidates = candidatePeers.values().stream()
                    .filter(candidate -> candidate.ready(now))
                    .sorted(Comparator.comparingInt(CandidatePeer::attempts)
                            .thenComparingLong(CandidatePeer::lastSeenMillis))
                    .limit(CANDIDATE_VALIDATION_BATCH_SIZE)
                    .toList();
            for (CandidatePeer candidate : dueCandidates) {
                if (candidate.startValidation(now)) {
                    executor.submit(() -> validateCandidatePeer(candidate));
                }
            }
        } catch (Exception e) {
            log.error("DHT candidate validation failed", e);
        }
    }

    /** 复用或新建连接验证候选节点，可达后加入路由表。 */
    private void validateCandidatePeer(CandidatePeer candidate) {
        boolean success = false;
        String failureReason = "connect failed";
        try {
            if (contains(candidate.peer.getId())) {
                candidatePeers.remove(candidate.peerId);
                return;
            }
            QuicConnection connection = connectionManager.getConnectionByPeerId(candidate.peerId);
            if (connection == null || connection.isExpired()) {
                String multiAddress = candidate.peer.getMultiaddr();
                if (multiAddress == null || multiAddress.isBlank()) {
                    failureReason = "missing multiaddr";
                } else {
                    connection = connectionManager.connectRemoteByAddr(multiAddress);
                }
            }
            if (connection != null && !connection.isExpired()) {
                candidate.peer.setOnline(true);
                addPeer(candidate.peer);
                recordPeerSuccess(candidate.peerId, candidate.peer, connection.getLastRttMillis(), false);
                candidatePeers.remove(candidate.peerId);
                success = true;
            }
        } catch (Exception e) {
            failureReason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.debug("candidate peer validation failed for {}: {}", candidate.peerId, failureReason);
        } finally {
            if (!success) {
                recordPeerFailure(candidate.peerId, failureReason);
                if (candidate.fail(failureReason) >= MAX_CANDIDATE_ATTEMPTS) {
                    candidatePeers.remove(candidate.peerId);
                }
            }
            candidate.finishValidation();
        }
    }

    private void sharePeerHintsWithOnlinePeers() {
        try {
            List<Peer> onlineNodes = getOnlineNodes();
            if (onlineNodes.isEmpty()) {
                return;
            }
            long now = System.currentTimeMillis();
            for (Peer target : onlineNodes) {
                if (!isValidPeer(target)) {
                    continue;
                }
                String targetPeerId = bytesToHex(target.getId());
                long lastSent = Optional.ofNullable(lastHintSentAt.getIfPresent(targetPeerId)).orElse(0L);
                if (now - lastSent < PEER_HINT_MIN_INTERVAL_PER_PEER) {
                    continue;
                }
                List<Peer> hints = selectPeerHintsFor(target.getId(), PEER_HINT_BATCH_SIZE);
                if (hints.isEmpty()) {
                    continue;
                }
                connectionManager.sendSerializedRequest(targetPeerId, ProtocolEnum.P2P_Peer_Hints,
                        serializePeers(hints), 1000);
                lastHintSentAt.put(targetPeerId, now);
                log.debug("sent {} DHT peer hints to {}", hints.size(), targetPeerId);
            }
        } catch (Exception e) {
            log.debug("DHT peer hint share failed: {}", e.getMessage());
        }
    }

    private List<Peer> selectPeerHintsFor(byte[] targetPeerId, int limit) {
        if (targetPeerId == null || targetPeerId.length != 32) {
            return Collections.emptyList();
        }
        return getAll().stream()
                .filter(this::isValidPeer)
                .filter(peer -> !Arrays.equals(peer.getId(), targetPeerId))
                .filter(peer -> qualityState(bytesToHex(peer.getId())) != PeerQualityState.BAD)
                .sorted((left, right) -> {
                    double leftScore = scorePeer(bytesToHex(left.getId()), left);
                    double rightScore = scorePeer(bytesToHex(right.getId()), right);
                    int scoreCompare = Double.compare(rightScore, leftScore);
                    if (scoreCompare != 0) {
                        return scoreCompare;
                    }
                    return compareDistance(calculateDistance(left.getId(), targetPeerId),
                            calculateDistance(right.getId(), targetPeerId));
                })
                .limit(Math.max(0, limit))
                .toList();
    }

    private int adaptiveParallelism(int requestedParallelism) {
        int requested = Math.max(1, requestedParallelism);
        long successes = lookupSuccessCount.get();
        long failures = lookupFailureCount.get();
        long total = successes + failures;
        double failureRate = total == 0 ? 0 : (double) failures / total;
        int alpha = requested;
        if (failureRate > 0.35) {
            alpha = Math.max(2, requested - 1);
        } else if (failureRate < 0.10 && successes > 5) {
            alpha = Math.min(6, requested + 1);
        }
        RoutingTableHealthSnapshot health = getHealthSnapshotWithoutOnlineLookup(alpha);
        if (health.totalPeers() < bucketSize || health.sparseBuckets() > health.bucketCount() * 0.70) {
            alpha = Math.max(alpha, Math.min(6, requested + 2));
        }
        lastAdaptiveAlpha = alpha;
        return alpha;
    }

    private RoutingTableHealthSnapshot getHealthSnapshotWithoutOnlineLookup(int alpha) {
        int totalPeers = getAll().size();
        int good = 0;
        int questionable = 0;
        int bad = 0;
        for (PeerScore score : peerScores.asMap().values()) {
            switch (score.state()) {
                case GOOD -> good++;
                case QUESTIONABLE -> questionable++;
                case BAD -> bad++;
            }
        }
        int nonEmpty = 0;
        int sparse = 0;
        int totalBucketEntries = 0;
        for (Bucket bucket : buckets) {
            int size = bucket.size();
            totalBucketEntries += size;
            if (size > 0) {
                nonEmpty++;
            }
            if (size < Math.max(1, bucketSize / 4)) {
                sparse++;
            }
        }
        double averageFill = buckets.isEmpty() ? 0 : (double) totalBucketEntries / buckets.size();
        return new RoutingTableHealthSnapshot(totalPeers, 0, candidatePeers.size(), good, questionable, bad,
                buckets.size(), nonEmpty, sparse, averageFill, lookupSuccessCount.get(), lookupFailureCount.get(),
                alpha);
    }

    private double scorePeer(String peerIdHex, Peer peer) {
        PeerScore score = peerScores.get(peerIdHex, ignored -> new PeerScore());
        boolean online = peer != null && peer.isOnline();
        return score.value(peer, online);
    }

    private PeerQualityState qualityState(String peerIdHex) {
        PeerScore score = peerScores.getIfPresent(peerIdHex);
        return score == null ? PeerQualityState.QUESTIONABLE : score.state();
    }

    private void recordPeerSuccess(String peerIdHex, Peer peer, long rttMillis, boolean lookupHelp) {
        peerScores.get(peerIdHex, ignored -> new PeerScore())
                .success(peer, rttMillis, lookupHelp);
    }

    private void recordPeerFailure(String peerIdHex, String reason) {
        if (peerIdHex == null || peerIdHex.isBlank()) {
            return;
        }
        peerScores.get(peerIdHex, ignored -> new PeerScore()).failure(reason);
    }

    private static final class CandidatePeer {

        private final String peerId;
        private volatile Peer peer;
        private volatile String sourcePeerId;
        private final long firstSeenMillis;
        private volatile long lastSeenMillis;
        private volatile int attempts;
        private volatile long nextAttemptAtMillis;
        private volatile String lastFailureReason = "";
        private volatile boolean validating;

        private CandidatePeer(String peerId, Peer peer, String sourcePeerId) {
            this.peerId = peerId;
            this.peer = peer;
            this.sourcePeerId = sourcePeerId == null ? "" : sourcePeerId;
            this.firstSeenMillis = System.currentTimeMillis();
            this.lastSeenMillis = firstSeenMillis;
            this.nextAttemptAtMillis = firstSeenMillis;
        }

        private synchronized void observe(Peer peer, String sourcePeerId) {
            this.peer = peer;
            if (sourcePeerId != null && !sourcePeerId.isBlank()) {
                this.sourcePeerId = sourcePeerId;
            }
            this.lastSeenMillis = System.currentTimeMillis();
        }

        private boolean ready(long now) {
            return !validating && nextAttemptAtMillis <= now;
        }

        private synchronized boolean startValidation(long now) {
            if (validating || nextAttemptAtMillis > now) {
                return false;
            }
            validating = true;
            attempts++;
            return true;
        }

        private synchronized int fail(String reason) {
            this.lastFailureReason = reason == null ? "" : reason;
            long backoff = Math.min(TimeUnit.MINUTES.toMillis(5),
                    TimeUnit.SECONDS.toMillis(5) * (1L << Math.min(attempts, 5)));
            this.nextAttemptAtMillis = System.currentTimeMillis() + backoff;
            return attempts;
        }

        private synchronized void finishValidation() {
            validating = false;
        }

        private int attempts() {
            return attempts;
        }

        private long lastSeenMillis() {
            return lastSeenMillis;
        }

        private CandidatePeerSnapshot snapshot() {
            return new CandidatePeerSnapshot(
                    peerId,
                    peer == null ? null : peer.getMultiaddr(),
                    sourcePeerId,
                    firstSeenMillis,
                    lastSeenMillis,
                    attempts,
                    nextAttemptAtMillis,
                    lastFailureReason);
        }
    }

    private static final class PeerScore {

        private long successCount;
        private long failureCount;
        private long lookupHelpCount;
        private int consecutiveFailures;
        private long avgRttMillis = -1;
        private long lastSeenMillis;
        private long lastSuccessMillis;
        private long lastFailureMillis;
        private String lastFailureReason = "";

        private synchronized void success(Peer peer, long rttMillis, boolean lookupHelp) {
            successCount++;
            consecutiveFailures = 0;
            long now = System.currentTimeMillis();
            lastSuccessMillis = now;
            lastSeenMillis = now;
            if (peer != null && peer.getLastSeen() > 0) {
                lastSeenMillis = Math.max(lastSeenMillis, peer.getLastSeen());
            }
            if (lookupHelp) {
                lookupHelpCount++;
            }
            if (rttMillis >= 0) {
                avgRttMillis = avgRttMillis < 0 ? rttMillis : (avgRttMillis * 7 + rttMillis) / 8;
            }
        }

        private synchronized void failure(String reason) {
            failureCount++;
            consecutiveFailures++;
            lastFailureMillis = System.currentTimeMillis();
            lastFailureReason = reason == null ? "" : reason;
        }

        private synchronized PeerQualityState state() {
            if (consecutiveFailures >= 3 || failureCount >= successCount + 5) {
                return PeerQualityState.BAD;
            }
            if (successCount >= 2 && consecutiveFailures == 0) {
                return PeerQualityState.GOOD;
            }
            return PeerQualityState.QUESTIONABLE;
        }

        private synchronized double value(Peer peer, boolean online) {
            long now = System.currentTimeMillis();
            double value = 50;
            value += Math.min(25, successCount * 4);
            value += Math.min(10, lookupHelpCount * 2);
            value -= Math.min(35, failureCount * 7);
            value -= Math.min(25, consecutiveFailures * 10);
            if (online) {
                value += 10;
            }
            if (avgRttMillis >= 0) {
                if (avgRttMillis <= 100) {
                    value += 8;
                } else if (avgRttMillis > 1000) {
                    value -= 8;
                }
            }
            long seenAt = peer != null && peer.getLastSeen() > 0 ? peer.getLastSeen() : lastSeenMillis;
            if (seenAt > 0) {
                long age = now - seenAt;
                if (age < TimeUnit.MINUTES.toMillis(30)) {
                    value += 8;
                } else if (age > TimeUnit.DAYS.toMillis(1)) {
                    value -= 15;
                }
            }
            if (lastFailureMillis > 0 && now - lastFailureMillis < TimeUnit.MINUTES.toMillis(5)) {
                value -= 10;
            }
            return Math.max(0, Math.min(100, value));
        }

        private synchronized PeerScoreSnapshot snapshot(String peerId) {
            return new PeerScoreSnapshot(
                    peerId,
                    state(),
                    value(null, false),
                    successCount,
                    failureCount,
                    lookupHelpCount,
                    consecutiveFailures,
                    avgRttMillis,
                    lastSeenMillis,
                    lastSuccessMillis,
                    lastFailureMillis);
        }
    }

    /**
     * 移除通信失败的节点，并立即持久化路由表，避免失败节点从数据库恢复回来。
     */
    public void removeFailedPeer(String nodeId, String reason) {
        byte[] nodeIdBytes = parseNodeId(nodeId);
        if (nodeIdBytes == null) {
            return;
        }
        delete(nodeIdBytes);
        log.warn("移除通信失败节点{}，原因：{}", bytesToHex(nodeIdBytes), reason);
        persistToDatabase();
    }

    private byte[] parseNodeId(String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            return null;
        }
        String trimmed = nodeId.trim();
        try {
            if (trimmed.matches("(?i)^[0-9a-f]{64}$")) {
                return hexToBytes(trimmed);
            }
            byte[] decoded = Base58.decode(trimmed);
            if (decoded.length != 32) {
                log.warn("节点ID长度错误，忽略删除：{}", nodeId);
                return null;
            }
            return decoded;
        } catch (Exception e) {
            log.error("解析节点ID{}失败", nodeId, e);
            return null;
        }
    }

    public List<Bucket> getBuckets() {
        return buckets;
    }

    /**
     * 持久化路由表中的所有节点到数据库
     */
    public synchronized void persistToDatabase() {
        try {
            // 快照遍历期间的变更留给下一轮持久化
            int changesAtSnapshotStart = nodeChangeCount.get();
            List<Peer> allPeers = new ArrayList<>();
            for (Bucket bucket : buckets) {
                allPeers.addAll(bucket.getNodesArrayList());
            }
            if (allPeers.isEmpty()) {
                dataBase.delete(TableEnum.PEER, ROUTING_TABLE_PEERS_KEY);
                log.info("路由表为空，已删除数据库中的路由表节点快照");
            } else {
                byte[] serializedPeers = serializePeers(allPeers);
                dataBase.insert(TableEnum.PEER, ROUTING_TABLE_PEERS_KEY, serializedPeers);
                log.info("成功持久化{}个节点到路由表", allPeers.size());
            }
            nodeChangeCount.addAndGet(-changesAtSnapshotStart);
        } catch (Exception e) {
            log.error("持久化路由表失败", e);
        }
    }

    /**
     * 从数据库恢复路由表节点
     */
    public void restoreFromDatabase() {
        log.info("从数据库回复节点");
        try {
            byte[] serializedPeers = dataBase.get(TableEnum.PEER, ROUTING_TABLE_PEERS_KEY);
            if (serializedPeers == null || serializedPeers.length == 0) {
                log.info("无持久化的路由表节点数据");
                return;
            }

            // 反序列化节点列表
            List<Peer> peers = deserializePeers(serializedPeers);
            log.info("从数据库恢复{}个节点", peers.size());

            // 逐个添加到路由表
            restoreFromPeerList(peers);
        } catch (Exception e) {
            log.error("恢复路由表失败", e);
        }
    }

    /**
     * 从节点列表重新加载到路由表（恢复方法）
     * @param peerList 待加载的节点列表
     */
    public void restoreFromPeerList(List<Peer> peerList) {
        if (peerList == null || peerList.isEmpty()) {
            return;
        }
        log.info("开始从节点列表恢复路由表，共{}个节点", peerList.size());
        for (Peer peer : peerList) {
            try {
                //打印节点最后访问时间 转yyyy-mm-ss
                log.info("最后访问时间:{}", new SimpleDateFormat("yyyy-MM-dd").format(new Date(peer.getLastSeen())));
                //只添加3天内活跃的节点
                if (peer.getLastSeen() > System.currentTimeMillis() - 3 * 24 * 60 * 60 * 1000) {
                    log.info("活跃");
                    addPeer(peer);
                } else {
                    log.info("不活跃");
                }
            } catch (Exception e) {
                log.error("恢复节点{}失败", bytesToHex(peer.getId()), e);
            }
        }
        log.info("路由表恢复完成");

        persistScheduler.schedule(new Runnable() {

            @Override
            public void run() {
                int onlineCount = getOnlinePeerCount();
                List<Peer> peersToConnect;

                // ===================== 核心逻辑：在线<20则连接所有节点 =====================
                if (onlineCount < 20) {
                    peersToConnect = getAll();
                    log.info("在线节点数{} < 20，自动连接路由表中所有节点", onlineCount);
                } else {
                    peersToConnect = getAll(); // 原逻辑保留
                    log.info("在线节点数≥20，正常执行节点连接");
                }

                // 遍历连接节点
                for (Peer peer : peersToConnect) {
                    log.info("连接节点：{}", peer.getMultiaddr());
                    try {
                        QuicConnection quicConnection = connectionManager.connectRemoteByAddr(peer.getMultiaddr());
                        if (quicConnection != null) {
                            peer.setOnline(true);
                            findNodeIterative(peer.getId(), localNodeId);
                        } else {
                            peer.setOnline(false);
                        }
                    } catch (Exception e) {
                        peer.setOnline(false);
                        log.error("连接节点{}失败", peer.getMultiaddr(), e);
                    }
                }
            }
        }, 5000, TimeUnit.MILLISECONDS);
    }

    // ===================== 序列化/反序列化工具方法（需根据Peer类调整） =====================

    /**
     * 序列化节点列表（示例实现，需根据实际Peer序列化逻辑调整）
     * @param peers 节点列表
     * @return 序列化后的字节数组
     */
    public byte[] serializePeers(List<Peer> peers) throws Exception {
        if (peers == null || peers.isEmpty()) {
            return new byte[0];
        }
        ByteArrayOutputStream byteStream = new ByteArrayOutputStream(peers.size() * 128);
        DataOutputStream dataStream = new DataOutputStream(byteStream);
        for (Peer peer : peers) {
            if (peer == null) {
                continue;
            }
            byte[] peerBytes = peer.serialize();
            if (peerBytes == null || peerBytes.length == 0) {
                continue;
            }
            dataStream.writeInt(peerBytes.length);
            dataStream.write(peerBytes);
        }
        dataStream.flush();
        return byteStream.toByteArray();
    }

    /**
     * 反序列化节点列表（示例实现，需与serializePeers对应）
     * @param bytes 序列化后的字节数组
     * @return 节点列表
     */
    public List<Peer> deserializePeers(byte[] bytes) throws Exception {
        if (bytes == null || bytes.length == 0) {
            return List.of();
        }
        if (bytes.length > MAX_PEER_HINT_BYTES) {
            throw new IllegalArgumentException("Peer hint payload exceeds the size limit");
        }
        List<Peer> peers = new ArrayList<>();
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.remaining() >= 4) {
            // 先读取长度
            int len = buffer.getInt();
            if (len <= 0 || len > MAX_PEER_RECORD_BYTES || buffer.remaining() < len) {
                throw new IllegalArgumentException("Invalid peer record length");
            }
            // 读取节点数据
            byte[] peerBytes = new byte[len];
            buffer.get(peerBytes);
            Peer peer = Peer.deserialize(peerBytes);
            if (peer != null) {
                peers.add(peer);
            }
            if (peers.size() > MAX_PEERS_PER_RESPONSE) {
                throw new IllegalArgumentException("Peer hint payload contains too many records");
            }
        }
        if (buffer.hasRemaining()) {
            throw new IllegalArgumentException("Trailing peer hint bytes");
        }
        return peers;
    }

    /**
     * 获取路由表中所有的有效 Peer 节点
     * @return 包含所有有效节点的列表（过滤 null 和本地节点）
     */
    public List<Peer> getAll() {
        // 初始化线程安全的列表
        List<Peer> allValidPeers = new ArrayList<>();
        // 遍历所有K桶
        for (Bucket bucket : buckets) {
            if (bucket == null) {
                continue;
            }
            // 直接遍历nodeMap的values（ConcurrentHashMap的values是线程安全的）
            for (Peer peer : bucket.getNodeMap().values()) {
                if (peer == null || Arrays.equals(peer.getId(), localNodeId)) {
                    continue;
                }
                // 基于equals判断（已实现），避免重复
                if (!allValidPeers.contains(peer)) {
                    allValidPeers.add(peer);
                }
            }
        }
        // 返回不可修改的列表，避免外部修改
        return Collections.unmodifiableList(allValidPeers);
    }

    public void BroadcastResource(int i, byte[] hash) {
        UInt256 chainWork = UInt256.ZERO;
        int height = BroadcastResource.UNKNOWN_HEIGHT;
        if (i == BroadcastResource.TYPE_BLOCK && hash != null) {
            byte[] heightBytes = dataBase.get(TableEnum.HASH_TO_HEIGHT, hash);
            if (heightBytes != null && heightBytes.length == 4) {
                height = ByteBuffer.wrap(heightBytes).getInt();
            }
            chainWork = UInt256.fromBytes(dataBase.get(TableEnum.HASH_TO_CHAIN_WORK, hash));
        }
        BroadcastResource(i, hash, height, chainWork);
    }

    public void BroadcastResource(int i, byte[] hash, int height, UInt256 chainWork) {
        BroadcastResource broadcastResource = new BroadcastResource();
        broadcastResource.setHash(hash);
        broadcastResource.setType(i);
        broadcastResource.setHeight(height);
        broadcastResource.setChainWork(chainWork == null ? UInt256.ZERO : chainWork);
        broadcastResource.setTimestampMillis(System.currentTimeMillis());
        // 广播只需要在线连接的节点ID，避免每次消息都扫描完整路由表。
        Set<String> onlinePeerIds = connectionManager.getOnlinePeerIds();
        byte[] payload = broadcastResource.toBytes();
        if (payload == null) {
            return;
        }
        log.debug("广播消息{}", onlinePeerIds.size());
        for (String peerId : onlinePeerIds) {
            log.debug("发送消息给节点{}", peerId);
            connectionManager.sendSerializedRequest(peerId, ProtocolEnum.P2P_Broadcast_Simple_Resource, payload, 5000);
        }
        log.debug("全部发送完毕");
        //将资源加入到已经存在的列表 保持
        if (hash != null) {
            transportState.getExistResourceCache().put(bytesToHex(hash), i);
        }
    }

    public List<Peer> getOnlineNodes() {
        List<Peer> all = getAll();
        Set<String> onlinePeerIds = connectionManager.getOnlinePeerIds();//all的id一定要在onlinePeerIds中
        List<Peer> onlineNodes = all.stream()
                .filter(peer -> {
                    String peerId = bytesToHex(peer.getId());
                    boolean online = onlinePeerIds.contains(peerId);
                    peer.setOnline(online);
                    return online;
                })
                .toList();
        return onlineNodes;
    }

    //获取路由表 且按照桶排序 返回list<list<peer>>
    /**
     * 获取路由表 且按照桶排序 返回list<list<peer>>
     * 外层List：按桶ID从小到大排序的所有K桶
     * 内层List：对应K桶中的所有有效节点（过滤本地节点，保证线程安全）
     * @return 按桶排序的节点列表，空桶对应空的内层List
     */
    public List<List<Peer>> getRoutingTable() {
        // 1. 初始化结果列表，容量与桶数量一致，保证顺序
        List<List<Peer>> routingTable = new ArrayList<>(buckets.size());

        // 2. 遍历所有桶（CopyOnWriteArrayList遍历天然线程安全）
        for (Bucket bucket : buckets) {
            if (bucket == null) {
                // 空桶添加空列表
                routingTable.add(Collections.emptyList());
                continue;
            }

            // 3. 线程安全地获取桶内节点，并过滤本地节点
            List<Peer> bucketPeers = new ArrayList<>();
            // 加锁保证桶内节点读取的原子性（与add/delete操作的锁对齐）
            synchronized (bucket) {
                for (Peer peer : bucket.getNodesArrayList()) {
                    // 过滤null节点和本地节点，避免返回无效数据
                    if (peer != null && !Arrays.equals(peer.getId(), localNodeId)) {
                        bucketPeers.add(peer);
                    }
                }
            }

            // 4. 转为不可修改列表，防止外部修改内部数据
            routingTable.add(Collections.unmodifiableList(bucketPeers));
        }

        // 5. 返回不可修改的外层列表，保证数据安全性
        return Collections.unmodifiableList(routingTable);
    }

    public void updateLatest(String peerId, String hashHex, int height, UInt256 chainWork) {
        Peer peer = getNodeByHexId(peerId);
        if (peer != null && chainWork != null) {
            peer.updateChainTip(new Peer.ChainTip(hashHex, height, chainWork));
            addPeer(peer);
        }
    }

    //更新节点的最后访问时间
    public void updateLastSeen(String peerId) {
        Peer peer = getNodeByHexId(peerId);
        if (peer != null) {
            peer.setLastSeen(System.currentTimeMillis());
            addPeer(peer);
        }
    }

    /**
     * 辅助类：存储节点和距离
     */
    private static class PeerDistance implements Comparable<PeerDistance> {

        final Peer peer;
        final byte[] distance;
        final String distanceHex; // 用于比较

        PeerDistance(Peer peer, byte[] distance) {
            this.peer = peer;
            this.distance = distance;
            this.distanceHex = bytesToHex(distance);
        }

        @Override
        public int compareTo(PeerDistance other) {
            // 距离越小，优先级越高
            for (int i = 0; i < distance.length; i++) {
                int cmp = (distance[i] & 0xFF) - (other.distance[i] & 0xFF);
                if (cmp != 0) {
                    return cmp;
                }
            }
            return 0;
        }
    }

    /**
     * 向目标节点发起节点查询请求
     * @param targetId
     * @param searchId
     */
    public List<Peer> sendFindNode(byte[] targetId, byte[] searchId) {
        try {
            int count = 20;
            byte[] data = new byte[36];
            //[32字节查询节点][4字节数量]
            System.arraycopy(searchId, 0, data, 0, 32);
            System.arraycopy(intToBytes(count), 0, data, 32, 4);
            log.info("请求sendFindNode");
            P2PMessage response = connectionManager.sendRequest(bytesToHex(targetId), ProtocolEnum.P2P_Find_Node_Req,
                    data, 5000);
            byte[] res = response == null ? null : response.getData();
            if (res != null) {
                List<Peer> peers = deserializePeers(res);
                //通过返回的节点迭代查询
                log.info("返回的数据长度{}", peers.size());
                for (Peer peer : peers) {
                    log.info("返回的节点{}", peer.getAddress());
                    byte[] id = peer.getId();
                    log.info("节点ID{}", Base58.encode(id));
                    log.info("Hex节点ID{}", bytesToHex(id));
                    //如果不是本地节点就迭代查询
                    return peers;
                }
            }
            return null;
        } catch (Exception e) {
            log.error("发送失败{}", e.getMessage());
            return null;
        }
    }

    /**
     * 执行Kademlia迭代查询查找节点
     * @param searchIdHex 查找节点ID的Hex字符串
     * @return 查找到的最近节点列表
     */
    public List<Peer> iterativeFindNode(String searchIdHex) {
        return iterativeFindNode(hexToBytes(searchIdHex), 20, 3, 2000);
    }

    public List<Peer> iterativeFindNode(byte[] searchId) {
        return iterativeFindNode(searchId, 20, 3, 2000);
    }

    /**
     * 执行Kademlia迭代查询查找节点
     * @param searchId 查询节点ID字节数组
     * @param k 每次查询返回的节点数量
     * @param parallelism 并发查询的节点数
     * @param timeoutMillis 单次查询超时时间(毫秒)
     * @return 查找到的最近节点列表
     */
    public List<Peer> iterativeFindNode(byte[] searchId, int k, int parallelism, int timeoutMillis) {
        if (searchId == null || searchId.length != 32) {
            log.warn("目标节点ID格式错误");
            return Collections.emptyList();
        }
        parallelism = adaptiveParallelism(parallelism);

        // 1. 初始化最近节点列表
        List<Peer> closestPeers = new CopyOnWriteArrayList<>();
        Set<String> queriedNodes = ConcurrentHashMap.newKeySet();
        Set<String> contactedNodes = ConcurrentHashMap.newKeySet();
        PriorityQueue<PeerDistance> alphaNodes = new PriorityQueue<>();

        // 2. 从本地路由表中获取初始的α个最近节点
        List<Peer> initialPeers = findClosestPeers(searchId, parallelism);
        for (Peer peer : initialPeers) {
            if (peer != null) {
                byte[] distance = calculateDistance(peer.getId(), searchId);
                alphaNodes.offer(new PeerDistance(peer, distance));
            }
        }

        // 3. 迭代查询
        int maxRounds = 10; // 最大迭代轮数
        for (int round = 0; round < maxRounds; round++) {
            if (alphaNodes.isEmpty()) {
                break;
            }

            // 3.1 从α节点中选择parallelism个节点并发查询
            List<CompletableFuture<List<Peer>>> futures = new ArrayList<>();
            int queriesInRound = 0;

            while (!alphaNodes.isEmpty() && queriesInRound < parallelism) {
                PeerDistance peerDist = alphaNodes.poll();
                Peer peer = peerDist.peer;
                String peerIdHex = bytesToHex(peer.getId());

                if (queriedNodes.contains(peerIdHex)) {
                    continue;
                }

                queriedNodes.add(peerIdHex);
                contactedNodes.add(peerIdHex);

                // 异步发送查询请求
                CompletableFuture<List<Peer>> future = CompletableFuture.supplyAsync(() -> {
                    try {
                        return sendFindNodeToPeer(peer, searchId, k, timeoutMillis);
                    } catch (Exception e) {
                        log.debug("查询节点{}失败: {}", peerIdHex, e.getMessage());
                        return Collections.<Peer>emptyList();
                    }
                }, executor);

                futures.add(future);
                queriesInRound++;
            }

            // 3.2 等待所有查询完成
            try {
                CompletableFuture<Void> allFutures = CompletableFuture.allOf(
                        futures.toArray(new CompletableFuture[0]));
                allFutures.get(timeoutMillis + 1000, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                log.debug("等待查询结果超时: {}", e.getMessage());
            }

            // 3.3 收集查询结果
            Set<Peer> discoveredPeers = new HashSet<>();
            for (CompletableFuture<List<Peer>> future : futures) {
                try {
                    if (future.isDone() && !future.isCompletedExceptionally()) {
                        List<Peer> result = future.get();
                        discoveredPeers.addAll(result);
                    }
                } catch (Exception e) {
                    // 忽略异常
                }
            }

            // 3.4 更新最近节点列表
            for (Peer peer : discoveredPeers) {
                if (peer == null || Arrays.equals(peer.getId(), localNodeId)) {
                    continue;
                }

                String peerIdHex = bytesToHex(peer.getId());
                if (contactedNodes.contains(peerIdHex)) {
                    continue;
                }

                byte[] distance = calculateDistance(peer.getId(), searchId);
                contactedNodes.add(peerIdHex);

                // 添加到最近节点列表
                synchronized (closestPeers) {
                    // 如果列表未满，直接添加
                    if (closestPeers.size() < k) {
                        closestPeers.add(peer);
                        addToPriorityQueue(alphaNodes, new PeerDistance(peer, distance), k);
                    } else {
                        // 如果列表已满，比较距离
                        Peer farthest = getFarthestPeer(closestPeers, searchId);
                        byte[] farthestDist = calculateDistance(farthest.getId(), searchId);

                        if (compareDistance(distance, farthestDist) < 0) {
                            closestPeers.remove(farthest);
                            closestPeers.add(peer);
                            addToPriorityQueue(alphaNodes, new PeerDistance(peer, distance), k);
                        }
                    }
                }
            }

            // 3.5 检查收敛条件
            if (isConverged(alphaNodes, closestPeers, searchId)) {
                log.debug("迭代查询在第{}轮收敛", round + 1);
                break;
            }

            // 3.6 准备下一轮查询
            List<PeerDistance> remainingNodes = new ArrayList<>();
            while (!alphaNodes.isEmpty()) {
                remainingNodes.add(alphaNodes.poll());
            }

            // 添加新发现的节点到优先级队列
            synchronized (closestPeers) {
                for (Peer peer : closestPeers) {
                    String peerIdHex = bytesToHex(peer.getId());
                    if (!queriedNodes.contains(peerIdHex)) {
                        byte[] distance = calculateDistance(peer.getId(), searchId);
                        remainingNodes.add(new PeerDistance(peer, distance));
                    }
                }
            }

            // 排序并重新填充alphaNodes
            remainingNodes.sort(Comparator.comparing(pd -> pd.distanceHex));
            for (int i = 0; i < Math.min(parallelism, remainingNodes.size()); i++) {
                alphaNodes.offer(remainingNodes.get(i));
            }

            log.debug("第{}轮查询完成，发现{}个节点，最近节点列表: {}",
                    round + 1, discoveredPeers.size(), closestPeers.size());
        }

        // 4. 对最终结果排序
        closestPeers.sort((p1, p2) -> {
            byte[] d1 = calculateDistance(p1.getId(), searchId);
            byte[] d2 = calculateDistance(p2.getId(), searchId);
            return compareDistance(d1, d2);
        });

        return closestPeers;
    }

    /**
     * 向指定的targetId节点发起针对searchId的迭代查询（递归迭代直到无新节点返回）
     * @param targetId 初始查询的目标节点ID（32字节）
     * @param searchId 要查找的目标节点ID（32字节）
     * @param k 每次查询返回的节点数量
     * @param parallelism 并发查询数
     * @param timeoutMillis 单次查询超时时间(毫秒)
     * @return 所有找到的节点列表（按与searchId的距离升序排列）
     */
    public List<Peer> findNodeIterative(byte[] targetId, byte[] searchId, int k, int parallelism, int timeoutMillis) {
        // 1. 参数校验
        if (targetId == null || targetId.length != 32 || searchId == null || searchId.length != 32) {
            log.warn("targetId或searchId格式错误（必须32字节）");
            return Collections.emptyList();
        }
        parallelism = adaptiveParallelism(parallelism);

        // 2. 初始化核心容器（线程安全）
        // 待查询的节点队列（初始放入指定的targetId节点）
        ArrayDeque<Peer> toQueryQueue = new ArrayDeque<>(MAX_DISCOVERED_PEERS);
        // 已查询过的节点ID（去重，避免重复查询）
        Set<String> queriedNodeIds = ConcurrentHashMap.newKeySet();
        // 最终收集到的所有有效节点
        Map<String, Peer> discoveredPeers = new LinkedHashMap<>();

        // 3. 初始化队列：获取初始targetId对应的节点并加入队列
        Peer initialPeer = getNode(targetId);
        if (initialPeer != null) {
            String initialPeerIdHex = bytesToHex(initialPeer.getId());
            queriedNodeIds.add(initialPeerIdHex);
            toQueryQueue.offer(initialPeer);
            log.info("初始查询节点加入队列: {}", initialPeerIdHex.substring(0, 8) + "...");
        } else {
            log.warn("初始目标节点{}不存在于路由表，无法发起迭代查询", bytesToHex(targetId).substring(0, 8) + "...");
            return Collections.emptyList();
        }

        // 4. 核心迭代逻辑：直到队列为空（无新节点可查）
        while (!toQueryQueue.isEmpty()) {
            // 取出队列头部的节点进行查询
            Peer currentPeer = toQueryQueue.poll();
            if (currentPeer == null) {
                continue;
            }

            String currentPeerIdHex = bytesToHex(currentPeer.getId());
            try {
                // 5. 向当前节点发送FindNode请求
                List<Peer> responsePeers = sendFindNodeToPeer(currentPeer, searchId, k, timeoutMillis);

                // 6. 处理返回结果：过滤+去重+加入队列
                if (responsePeers != null && !responsePeers.isEmpty()) {
                    log.debug("从节点{}获取到{}个新节点", currentPeerIdHex.substring(0, 8) + "...", responsePeers.size());

                    for (Peer peer : responsePeers) {
                        // 过滤无效节点、本地节点
                        if (peer == null || Arrays.equals(peer.getId(), localNodeId)) {
                            continue;
                        }

                        String peerIdHex = bytesToHex(peer.getId());
                        // 过滤已查询/已发现的节点
                        if (queriedNodeIds.contains(peerIdHex) || discoveredPeers.containsKey(peerIdHex)) {
                            continue;
                        }

                        if (discoveredPeers.size() >= MAX_DISCOVERED_PEERS) {
                            break;
                        }

                        // 7. 新增节点处理：加入发现列表+待查询队列+路由表
                        discoveredPeers.put(peerIdHex, peer);
                        addPeer(peer); // 加入本地路由表
                        queriedNodeIds.add(peerIdHex); // 标记为待查询（避免重复加入队列）
                        toQueryQueue.offer(peer); // 加入查询队列，继续迭代

                        log.debug("新增节点{}加入迭代队列", peerIdHex.substring(0, 8) + "...");
                    }
                } else {
                    log.debug("节点{}无有效返回，停止该分支迭代", currentPeerIdHex.substring(0, 8) + "...");
                }
            } catch (Exception e) {
                log.error("查询节点{}失败: {}", currentPeerIdHex.substring(0, 8) + "...", e.getMessage());
                // 单个节点查询失败不终止整体迭代，继续处理队列中下一个节点
                continue;
            }
        }

        // 8. 迭代结束：对结果按与searchId的距离升序排序
        List<Peer> resultList = new ArrayList<>(discoveredPeers.values());
        resultList.sort((p1, p2) -> {
            byte[] d1 = calculateDistance(p1.getId(), searchId);
            byte[] d2 = calculateDistance(p2.getId(), searchId);
            return compareDistance(d1, d2);
        });

        log.info("迭代查询完成，共发现{}个有效节点（已按距离排序）", resultList.size());
        return resultList;
    }

    // 重载方法：简化调用（使用默认参数）
    public List<Peer> findNodeIterative(byte[] targetId, byte[] searchId) {
        log.info("迭代查询");
        // 默认参数：k=20，并发数=3，超时=2000ms
        return findNodeIterative(targetId, searchId, 20, 3, 2000);
    }

    /**
     * 向指定节点发送FindNode请求
     */
    private List<Peer> sendFindNodeToPeer(Peer peer, byte[] searchId, int count, int timeoutMillis) {
        return sendFindNodeToPeer(bytesToHex(peer.getId()), searchId, count, timeoutMillis);
    }

    /**
     * 向指定节点发送FindNode请求
     */
    public List<Peer> sendFindNodeToPeer(String peerIdHex, byte[] searchId, int count, int timeoutMillis) {
        long startTime = System.currentTimeMillis();
        try {
            // 构造查询数据
            byte[] data = new byte[36];
            System.arraycopy(searchId, 0, data, 0, 32);
            System.arraycopy(intToBytes(count), 0, data, 32, 4);

            // 发送查询请求
            P2PMessage response = connectionManager.sendRequest(peerIdHex, ProtocolEnum.P2P_Find_Node_Req, data,
                    timeoutMillis);
            if (response == null) {
                lookupFailureCount.incrementAndGet();
                recordPeerFailure(peerIdHex, "find_node no response");
                log.debug("节点{}无响应", peerIdHex);
                return Collections.emptyList();
            }

            // 解析响应
            if (response.getData() == null) {
                lookupFailureCount.incrementAndGet();
                recordPeerFailure(peerIdHex, "find_node empty response");
                return Collections.emptyList();
            }

            List<Peer> peers = deserializePeers(response.getData());
            if (peers == null) {
                lookupFailureCount.incrementAndGet();
                recordPeerFailure(peerIdHex, "find_node invalid peers");
                return Collections.emptyList();
            }

            lookupSuccessCount.incrementAndGet();
            recordPeerSuccess(peerIdHex, null, System.currentTimeMillis() - startTime, !peers.isEmpty());

            // 新发现的节点先进入候选池，后台验证成功后再进入路由表
            for (Peer discoveredPeer : peers) {
                if (discoveredPeer != null && !Arrays.equals(discoveredPeer.getId(), localNodeId)) {
                    rememberCandidatePeer(discoveredPeer, peerIdHex);
                } else {
                    log.info("节点是自己");
                }
            }

            log.debug("从节点{}获取到{}个节点", peerIdHex, peers.size());
            return peers;

        } catch (Exception e) {
            lookupFailureCount.incrementAndGet();
            recordPeerFailure(peerIdHex, e.getMessage());
            log.debug("查询节点{}失败: {}", peerIdHex, e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * 检查迭代查询是否收敛
     */
    private boolean isConverged(PriorityQueue<PeerDistance> alphaNodes, List<Peer> closestPeers, byte[] targetId) {
        if (alphaNodes.isEmpty()) {
            return true;
        }

        // 如果最近节点列表已满，且alphaNodes中的节点都比列表中最远的节点远
        if (closestPeers.size() >= 20) { // 使用Kademlia的k值
            Peer farthest = getFarthestPeer(closestPeers, targetId);
            byte[] farthestDist = calculateDistance(farthest.getId(), targetId);

            for (PeerDistance pd : alphaNodes) {
                if (compareDistance(pd.distance, farthestDist) < 0) {
                    return false;
                }
            }
            return true;
        }

        return false;
    }

    /**
     * 获取最远的节点
     */
    private Peer getFarthestPeer(List<Peer> peers, byte[] targetId) {
        Peer farthest = null;
        byte[] maxDistance = null;

        for (Peer peer : peers) {
            byte[] dist = calculateDistance(peer.getId(), targetId);
            if (maxDistance == null || compareDistance(dist, maxDistance) > 0) {
                maxDistance = dist;
                farthest = peer;
            }
        }

        return farthest;
    }

    /**
     * 添加节点到优先级队列
     */
    private void addToPriorityQueue(PriorityQueue<PeerDistance> queue,
            PeerDistance peerDist, int maxSize) {
        queue.offer(peerDist);
        if (queue.size() > maxSize) {
            // 移除最远的节点
            queue.poll();
        }
    }

    /**
     * 启动Kademlia DHT迭代查询
     * @param searchNodeIdHex 目标节点ID的Hex字符串
     * @return 查询到的最近节点列表
     */
    public List<Peer> findNodeIterative(String searchNodeIdHex) {
        log.info("开始迭代查询节点: {}", searchNodeIdHex);

        try {
            byte[] targetId = hexToBytes(searchNodeIdHex);
            List<Peer> closestNodes = iterativeFindNode(targetId, 20, 3, 2000);

            log.info("迭代查询完成，找到{}个最近节点", closestNodes.size());
            for (Peer peer : closestNodes) {
                log.info("节点: {}, 距离: {}",
                        bytesToHex(peer.getId()).substring(0, 8) + "...",
                        bytesToHex(calculateDistance(peer.getId(), targetId)).substring(0, 8) + "...");
            }

            return closestNodes;
        } catch (Exception e) {
            log.error("迭代查询失败", e);
            return Collections.emptyList();
        }
    }

    // ========== 新增：应用关闭时销毁定时任务池，防止资源泄漏 ==========
    @PreDestroy
    public void destroy() {
        // 关闭定时任务池
        if (persistScheduler != null && !persistScheduler.isShutdown()) {
            persistScheduler.shutdown();
            try {
                // 等待10秒，若仍未关闭则强制终止
                if (!persistScheduler.awaitTermination(10, TimeUnit.SECONDS)) {
                    persistScheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                persistScheduler.shutdownNow();
            }
            log.info("路由表定时持久化任务池已关闭");
        }

        // 关闭业务线程池
        if (executor != null && !executor.isShutdown()) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
            }
            log.info("路由表业务线程池已关闭");
        }
    }

    /**
     * 执行路由表全量刷新（Kademlia 标准流程）
     * 1. 遍历所有 K 桶
     * 2. 为每个桶生成随机目标 ID（落在桶的距离区间）
     * 3. 对目标 ID 执行迭代查找
     * 4. 用新节点更新桶，淘汰失效节点
     */
    private void refreshRoutingTable() {
        // 防止并发刷新
        if (!refreshLock.tryLock()) {
            log.debug("路由表刷新任务已在执行，跳过本次");
            return;
        }

        if (isRefreshing.get()) {
            refreshLock.unlock();
            return;
        }

        isRefreshing.set(true);

        try {
            log.info("开始执行路由表刷新任务");
            long startTime = System.currentTimeMillis();

            int refreshedBuckets = 0;
            int maxBucketsPerCycle = 32;
            // 遍历所有 K 桶，优先刷新空桶、稀疏桶和长期未访问的桶
            for (int bucketIndex = 0; bucketIndex < buckets.size(); bucketIndex++) {
                if (refreshedBuckets >= maxBucketsPerCycle) {
                    break;
                }
                if (bucketIndex >= identifierSize) {
                    continue;
                }
                Bucket bucket = buckets.get(bucketIndex);
                if (bucket == null) {
                    continue;
                }

                boolean sparseBucket = bucket.size() < Math.max(1, bucketSize / 4);
                Long lastAccessTime = lastBucketAccessTime.getIfPresent(bucketIndex);
                boolean staleBucket = lastAccessTime == null ||
                        System.currentTimeMillis() - lastAccessTime > 30 * 60 * 1000;
                if (!sparseBucket && !staleBucket) {
                    log.debug("桶{}覆盖健康，跳过刷新", bucketIndex);
                    continue;
                }

                // 为当前桶生成随机目标 ID（核心：目标 ID 落在该桶的距离区间）
                byte[] randomTargetId = generateRandomTargetIdForBucket(bucketIndex);
                if (randomTargetId == null) {
                    log.warn("桶{}生成随机目标ID失败，跳过刷新", bucketIndex);
                    continue;
                }

                log.debug("开始刷新桶{}，随机目标ID：{}",
                        bucketIndex, bytesToHex(randomTargetId).substring(0, 8) + "...");

                // 对随机目标 ID 执行迭代查找（复用现有迭代查找逻辑）
                List<Peer> newPeers = iterativeFindNode(
                        randomTargetId,
                        bucketSize,       // 返回20个节点（与桶大小一致）
                        REFRESH_PARALLELISM, // 并发查询数
                        REFRESH_QUERY_TIMEOUT // 超时时间
                );

                // 用新节点更新当前桶
                updateBucketWithNewPeers(bucketIndex, newPeers);
                refreshedBuckets++;

                //TODO
                // 清理桶内失效节点（PING 检测）

                log.debug("桶{}刷新完成，新增/更新{}个节点", bucketIndex, newPeers.size());
            }

            long costTime = System.currentTimeMillis() - startTime;
            log.info("路由表刷新任务执行完成，耗时{}ms", costTime);

        } catch (Exception e) {
            log.error("路由表刷新任务执行失败", e);
        } finally {
            isRefreshing.set(false);
            refreshLock.unlock();
        }
    }

    /**
     * 为指定桶生成随机目标 ID（落在该桶的距离区间）
     * Kademlia 核心：目标 ID 与本地节点的异或距离，刚好落在该桶的区间
     * @param bucketIndex 桶索引（0-255）
     * @return 随机目标 ID（32字节）
     */
    private byte[] generateRandomTargetIdForBucket(int bucketIndex) {
        try {
            // 1. 生成随机32字节ID
            byte[] randomId = new byte[32];
            new SecureRandom().nextBytes(randomId);

            // 2. 计算本地节点ID与随机ID的异或距离
            byte[] distance = calculateDistance(localNodeId, randomId);

            // 3. 调整距离，使其落在目标桶的区间
            // 桶索引越大 → 距离越近 → 最高有效位越靠后
            int targetBitPosition = 255 - bucketIndex; // 目标最高有效位的位置
            int byteIndex = targetBitPosition / 8;     // 目标字节索引（0-31）
            int bitIndex = targetBitPosition % 8;      // 目标位索引（0-7）

            // 重置所有更高位为0，确保最高有效位是目标位
            for (int i = 0; i < byteIndex; i++) {
                distance[i] = 0;
            }
            // 清空当前字节的更高位
            byte mask = (byte) (0xFF >> (8 - bitIndex));
            distance[byteIndex] = (byte) (distance[byteIndex] & mask);
            // 设置目标位为1（确保最高有效位是目标位）
            distance[byteIndex] |= (byte) (1 << bitIndex);

            // 4. 异或回去得到目标ID：targetId = localNodeId XOR distance
            byte[] targetId = new byte[32];
            for (int i = 0; i < 32; i++) {
                targetId[i] = (byte) (localNodeId[i] ^ distance[i]);
            }

            // 验证：目标ID对应的桶索引是否正确
            int verifyIndex = getBucketIndex(targetId);
            if (verifyIndex != bucketIndex) {
                log.warn("桶{}生成的目标ID验证失败，实际桶{}", bucketIndex, verifyIndex);
            }

            return targetId;
        } catch (Exception e) {
            log.error("生成桶{}的随机目标ID失败", bucketIndex, e);
            return null;
        }
    }

    /**
     * 用迭代查找返回的新节点更新指定桶
     * @param bucketIndex 桶索引
     * @param newPeers 新发现的节点列表
     */
    private void updateBucketWithNewPeers(int bucketIndex, List<Peer> newPeers) {
        if (newPeers == null || newPeers.isEmpty()) {
            return;
        }

        Bucket bucket = buckets.get(bucketIndex);
        if (bucket == null) {
            return;
        }

        synchronized (bucket) {
            for (Peer newPeer : newPeers) {
                if (newPeer == null || Arrays.equals(newPeer.getId(), localNodeId)) {
                    continue;
                }

                rememberCandidatePeer(newPeer, "refresh");
            }
        }

        log.debug("桶{}已更新，新增{}个有效节点", bucketIndex, newPeers.size());
    }

    /**
     * 获取当前在线节点数量
     */
    private int getOnlinePeerCount() {
        return connectionManager.getOnlinePeerIds().size();
    }

}
