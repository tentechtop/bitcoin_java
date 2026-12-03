package com.bit.coin.config;

import com.bit.coin.database.DataBase;
import com.bit.coin.database.rocksDb.TableEnum;
import com.bit.coin.p2p.peer.Peer;
import com.bit.coin.utils.Ed25519Signer;
import com.bit.coin.utils.KeyInfo;
import jakarta.annotation.PostConstruct;
import lombok.Data;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import static com.bit.coin.utils.Ed25519HDWallet.generateMnemonic;
import static com.bit.coin.utils.Ed25519HDWallet.getSolanaKeyPair;

@Slf4j
@Data
@Component
@Order(0)
@ConfigurationProperties(prefix = "system")
public class SystemConfig {

    private boolean dbSyncWrites = true;  // RocksDB 提交写入时是否同步落盘
    private long minFreeDiskBytes = 256L * 1024 * 1024;  // 数据盘可用空间低于此字节数时拒绝写入
    private int readinessMinPeers = 0;  // 就绪检查要求的最少连接数，0 表示无最低要求
    private int readinessMaxSyncLag = 2;  // 就绪检查容许节点落后的区块数
    private boolean networkingEnabled = true;
    private String p2pBindAddress = "127.0.0.1";
    private String path;//保存路径
    private String username;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    private String password;
    private Integer maxSize;//最大内存占用大小 MB
    private Integer quicPort;
    private Boolean isStun;
    private Integer stunPort;
    private List<String> stunAddress;
    //引导节点
    private List<String> bootstrap;
    // 挖矿模板使用列表首个地址接收补贴和手续费。
    private List<String> minerAddressList;
    // 挖矿后端由此值选择，2 使用 CUDA，其余已配置值走 CPU。
    private Integer miningType;

    //网络参数 MainNetParams TestNet3Params RegressionNetParams
    private String netParams;

    /** Base64 encoded 256-bit key used to seal the node identity at rest. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    private String identityEncryptionKey;
    /** Production profile enables this fail-closed requirement. */
    private boolean requireIdentityEncryption;

    private static final byte[] IDENTITY_MAGIC = new byte[] { 'I', 'D', 'K', '1' };
    private static final int IDENTITY_IV_BYTES = 12;

    //网络参数配置
    private ParamsConfig.Params params;

    // PEER 表中存放本机身份和密钥的固定记录键。
    public static final byte[] PEER_KEY = "LOCAL_PEER".getBytes();

    // 网络参数映射
    private static final Map<String, ParamsConfig.Params> NETWORK_MAP = new HashMap<>();

    static {
        NETWORK_MAP.put("MainNetParams", ParamsConfig.MainNetParams);
        NETWORK_MAP.put("TestNet3Params", ParamsConfig.TestNet3Params);
        NETWORK_MAP.put("RegressionNetParams", ParamsConfig.RegressionNetParams);
    }

    // 节点自身身份信息（实例级持有，避免跨上下文共享静态状态）
    private volatile Peer selfPeer;

    @Autowired
    private DataBase dataBase;

    public static final DateTimeFormatter TX_TIME_FORMATTER = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));  // 交易时间按上海时区展示

    /** 打开数据库并恢复节点身份，首次启动时生成并保存密钥。 */
    @PostConstruct
    public void init() {
        initializeNetworkParams();
        if (minFreeDiskBytes < 0 || readinessMinPeers < 0 || readinessMinPeers > 100 || readinessMaxSyncLag < 0) {
            throw new IllegalArgumentException("Invalid readiness or storage thresholds");
        }
        if (quicPort == null || quicPort < 1 || quicPort > 65535 || path == null || path.isBlank()) {
            throw new IllegalArgumentException("Invalid node port or data directory");
        }
        if (requireIdentityEncryption) {
            identityKey(); // fail before opening the database when production is misconfigured
        }
        log.info("端口{}", quicPort);
        log.info("系统数据路径:{}", path);

        boolean database = dataBase.createDatabase(this);
        if (!database) {
            throw new RuntimeException("数据库创建失败");
        }

        byte[] peerData = dataBase.get(TableEnum.PEER, PEER_KEY);
        if (peerData == null) {
            Peer peer = new Peer();
            peer.setAddress("127.0.0.1");
            peer.setPort(getQuicPort());
            var keys = Ed25519Signer.generateKeyPair();
            byte[] alicePrivateKey = Ed25519Signer.extractPrivateKeyCore(keys.getPrivate());
            byte[] alicePublicKey = Ed25519Signer.extractPublicKeyCore(keys.getPublic());
            peer.setId(alicePublicKey);
            peer.setPrivateKey(alicePrivateKey);
            selfPeer = peer;
            //保存到本地数据库（persistIdentity seals the private key copy）
            persistIdentity();
        } else {
            //反序列化
            Peer peer = Peer.deserialize(peerData);
            if (peer != null) {
                peer.setPrivateKey(unsealIdentityKey(peer.getPrivateKey()));
                peer.setPort(getQuicPort());
                if (peer.getPrivateKey() == null || peer.getPrivateKey().length != 32
                        || !java.util.Arrays.equals(peer.getId(),
                                Ed25519Signer.derivePublicKeyFromPrivateKey(peer.getPrivateKey()))) {
                    throw new IllegalStateException("Stored node identity is invalid");
                }
                selfPeer = peer;
                persistIdentity();
            } else {
                //报异常
                throw new RuntimeException("节点信息反序列化失败");
            }
        }
        log.info("本地节点地址: {}", selfPeer.getMultiaddr());

    }

    private void persistIdentity() {
        Peer peer = selfPeer;
        byte[] privateKey = peer.getPrivateKey();
        byte[] sealed = sealIdentityKey(privateKey);
        byte[] encoded;
        try {
            // Keep the in-memory identity raw for signing; only the persisted
            // Peer record contains the sealed private-key field.
            peer.setPrivateKey(sealed);
            encoded = peer.serializeLocal();
        } finally {
            peer.setPrivateKey(privateKey);
            java.util.Arrays.fill(sealed, (byte) 0);
        }
        if (encoded == null) {
            throw new IllegalStateException("Node identity serialization failed");
        }
        var operation = new com.bit.coin.database.rocksDb.RocksDb.DbOperation(TableEnum.PEER, PEER_KEY, encoded,
                com.bit.coin.database.rocksDb.RocksDb.DbOperation.OpType.INSERT);
        if (!dataBase.dataTransaction(java.util.List.of(operation))) {
            throw new IllegalStateException("Cannot persist node identity");
        }
    }

    private byte[] identityKey() {
        if (identityEncryptionKey == null || identityEncryptionKey.isBlank()) {
            throw new IllegalStateException("NODE_IDENTITY_ENCRYPTION_KEY must be configured");
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(identityEncryptionKey);
            if (decoded.length != 32) {
                throw new IllegalArgumentException("Identity encryption key must decode to 32 bytes");
            }
            int nonZero = 0;
            for (byte value : decoded) {
                nonZero |= value & 0xff;
            }
            if (nonZero == 0) {
                java.util.Arrays.fill(decoded, (byte) 0);
                throw new IllegalArgumentException("Identity encryption key must not be all zero");
            }
            return decoded;
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("Invalid NODE_IDENTITY_ENCRYPTION_KEY", invalid);
        }
    }

    private byte[] sealIdentityKey(byte[] privateKey) {
        if (privateKey == null || privateKey.length != 32) {
            throw new IllegalStateException("Node identity private key is invalid");
        }
        if (identityEncryptionKey == null || identityEncryptionKey.isBlank()) {
            if (requireIdentityEncryption) {
                identityKey();
            }
            return privateKey.clone();
        }
        byte[] key = identityKey();
        byte[] iv = new byte[IDENTITY_IV_BYTES];
        new java.security.SecureRandom().nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            cipher.updateAAD(IDENTITY_MAGIC);
            byte[] ciphertext = cipher.doFinal(privateKey);
            byte[] result = new byte[IDENTITY_MAGIC.length + iv.length + ciphertext.length];
            System.arraycopy(IDENTITY_MAGIC, 0, result, 0, IDENTITY_MAGIC.length);
            System.arraycopy(iv, 0, result, IDENTITY_MAGIC.length, iv.length);
            System.arraycopy(ciphertext, 0, result, IDENTITY_MAGIC.length + iv.length, ciphertext.length);
            java.util.Arrays.fill(key, (byte) 0);
            java.util.Arrays.fill(iv, (byte) 0);
            java.util.Arrays.fill(ciphertext, (byte) 0);
            return result;
        } catch (GeneralSecurityException failure) {
            java.util.Arrays.fill(key, (byte) 0);
            java.util.Arrays.fill(iv, (byte) 0);
            throw new IllegalStateException("Unable to seal node identity", failure);
        }
    }

    private byte[] unsealIdentityKey(byte[] stored) {
        if (stored == null) {
            throw new IllegalStateException("Stored node identity is missing");
        }
        boolean sealed = stored.length >= IDENTITY_MAGIC.length
                && java.util.Arrays.equals(IDENTITY_MAGIC, java.util.Arrays.copyOf(stored, IDENTITY_MAGIC.length));
        if (!sealed) {
            if (stored.length != 32 || (requireIdentityEncryption
                    && (identityEncryptionKey == null || identityEncryptionKey.isBlank()))) {
                throw new IllegalStateException("Stored node identity is not encrypted");
            }
            return stored.clone();
        }
        if (stored.length != IDENTITY_MAGIC.length + IDENTITY_IV_BYTES + 32 + 16) {
            throw new IllegalStateException("Stored node identity has invalid sealed length");
        }
        byte[] key = identityKey();
        byte[] iv = java.util.Arrays.copyOfRange(stored, IDENTITY_MAGIC.length,
                IDENTITY_MAGIC.length + IDENTITY_IV_BYTES);
        byte[] ciphertext = java.util.Arrays.copyOfRange(stored, IDENTITY_MAGIC.length + IDENTITY_IV_BYTES,
                stored.length);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            cipher.updateAAD(IDENTITY_MAGIC);
            byte[] plaintext = cipher.doFinal(ciphertext);
            if (plaintext.length != 32) {
                throw new IllegalStateException("Stored node identity has invalid plaintext length");
            }
            return plaintext;
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Unable to unseal node identity", failure);
        } finally {
            java.util.Arrays.fill(key, (byte) 0);
            java.util.Arrays.fill(iv, (byte) 0);
            java.util.Arrays.fill(ciphertext, (byte) 0);
        }
    }

    /**
     * 根据 netParams 配置初始化网络参数
     */
    private void initializeNetworkParams() {
        if (netParams == null || netParams.isEmpty()) {
            throw new IllegalArgumentException("An explicit network configuration is required");
        } else {
            this.params = NETWORK_MAP.get(netParams);
            if (this.params == null) {
                log.error("未知的网络参数配置: {}，可选值: MainNetParams, TestNet3Params, RegressionNetParams", netParams);
                throw new IllegalArgumentException("不支持的netParams配置: " + netParams);
            }
        }
        log.info("已配置网络参数: {}", this.params.getName());
    }

    /**
     * 获取网络参数
     */
    public ParamsConfig.Params getParams() {
        if (this.params == null) {
            initializeNetworkParams();
            if (minFreeDiskBytes < 0 || readinessMinPeers < 0 || readinessMinPeers > 100 || readinessMaxSyncLag < 0) {
                throw new IllegalArgumentException("Invalid readiness or storage thresholds");
            }
        }
        return this.params;
    }

    /**
     * 快捷方法：获取当前网络的默认端口
     */
    public int getDefaultPort() {
        return Integer.parseInt(getParams().getDefaultPort());
    }

    /**
     * 检查是否是主网
     */
    public boolean isMainNet() {
        return "mainnet".equals(getParams().getName());
    }

}
