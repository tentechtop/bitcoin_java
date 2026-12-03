package com.bit.coin.mining;

import com.bit.coin.blockchain.BlockChainServiceImpl;
import com.bit.coin.blockchain.ChainTipSnapshot;
import com.bit.coin.config.ParamsConfig;
import com.bit.coin.config.SystemConfig;
import com.bit.coin.structure.block.BlockHeader;
import com.bit.coin.structure.tx.Transaction;
import com.bit.coin.utils.Ed25519Signer;
import com.bit.coin.utils.UInt256;
import org.bitcoinj.base.Base58;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MiningServiceTest {

    @Test
    void throttleCalculationScalesWithMiningPerformance() {
        long tenMs = TimeUnit.MILLISECONDS.toNanos(10);
        assertEquals(0L, MiningServiceImpl.computeThrottleParkNanos(tenMs, 100));
        assertEquals(0L, MiningServiceImpl.computeThrottleParkNanos(tenMs, 120));
        assertEquals(0L, MiningServiceImpl.computeThrottleParkNanos(0L, 50));
        assertEquals(tenMs, MiningServiceImpl.computeThrottleParkNanos(tenMs, 50));
        assertTrue(MiningServiceImpl.computeThrottleParkNanos(tenMs, 85) > 0);
        assertTrue(MiningServiceImpl.computeThrottleParkNanos(tenMs, 85) < tenMs);
        assertEquals(TimeUnit.MILLISECONDS.toNanos(50),
                MiningServiceImpl.computeThrottleParkNanos(tenMs, 1));
    }

    @Test
    void miningPerformanceDefaultsTo85AndClampsBounds() {
        MiningServiceImpl service = new MiningServiceImpl();
        assertEquals(85, service.getMiningPerformance());
        service.setMiningPerformance(0);
        assertEquals(1, service.getMiningPerformance());
        service.setMiningPerformance(250);
        assertEquals(100, service.getMiningPerformance());
        service.setMiningPerformance(60);
        assertEquals(60, service.getMiningPerformance());
    }

    @Test
    void coinbaseTemplatesRollExtraNonceWhilePreservingHeightPrefix() {
        byte[] pubKey = Ed25519Signer.derivePublicKeyFromPrivateKey(new byte[32]);
        String address = Base58.encode(pubKey);
        SystemConfig config = new SystemConfig();
        config.setNetParams("RegressionNetParams");
        ParamsConfig.Params params = config.getParams();
        int height = 0x01020304;

        Transaction tx1 = BlockChainServiceImpl.createCoinBaseTransaction(address, height, 1000L, params);
        Transaction tx2 = BlockChainServiceImpl.createCoinBaseTransaction(address, height, 1000L, params);

        byte[] sig1 = tx1.getInputs().getFirst().getScriptSig();
        byte[] sig2 = tx2.getInputs().getFirst().getScriptSig();
        assertTrue(sig1.length >= 4 && sig2.length >= 4);
        assertEquals((byte) 0x04, sig1[0]);
        assertEquals((byte) 0x03, sig1[1]);
        assertEquals((byte) 0x02, sig1[2]);
        assertEquals((byte) 0x01, sig1[3]);
        assertFalse(Arrays.equals(sig1, sig2), "rolling templates must generate distinct extraNonce values");
        assertNotEquals(Arrays.toString(tx1.getTxId()), Arrays.toString(tx2.getTxId()));
    }

    @Test
    void cpuMineBlockStopsPromptlyWhenTipChanges() throws Exception {
        MiningServiceImpl service = new MiningServiceImpl();
        BlockChainServiceImpl chain = mock(BlockChainServiceImpl.class);
        SystemConfig config = new SystemConfig();
        config.setMiningType(1);
        inject(service, "blockChainService", chain);
        inject(service, "systemConfig", config);
        service.initAllResources();

        byte[] oldTip = new byte[32];
        oldTip[0] = 1;
        byte[] newTip = new byte[32];
        newTip[0] = 2;
        AtomicReference<ChainTipSnapshot> tip = new AtomicReference<>(
                new ChainTipSnapshot(1, oldTip, UInt256.ONE));
        when(chain.getMainTipSnapshot()).thenAnswer(inv -> tip.get());

        // Impossible difficulty target so CPU workers cannot accidentally hit a solution
        int hardBits = BlockHeader.convertTargetToBits(BigInteger.ONE);
        BlockHeader header = new BlockHeader(1, oldTip, new byte[32], 1_700_000_010L, hardBits, 0);

        Thread tipSwitcher = new Thread(() -> {
            try {
                Thread.sleep(60);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            tip.set(new ChainTipSnapshot(2, newTip, UInt256.fromLong(2)));
        });
        tipSwitcher.start();
        long startNanos = System.nanoTime();
        try {
            MiningServiceImpl.MiningResult result = service.cpuMineBlock(header);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertFalse(result.found);
            assertTrue(elapsedMs < 3_000, "mining should stop promptly after tip change, elapsed=" + elapsedMs + "ms");
        } finally {
            tipSwitcher.join(1_000);
            service.destroy();
        }
    }

    private static void inject(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }
}
