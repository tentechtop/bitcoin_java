package com.bit.coin.api;

import lombok.extern.slf4j.Slf4j;
import org.bitcoinj.core.*;
import org.bitcoinj.base.*;
import org.bitcoinj.crypto.ECKey;
import org.bitcoinj.crypto.TransactionSignature;
import org.bitcoinj.params.MainNetParams;
import org.bitcoinj.script.Script;
import org.bitcoinj.script.ScriptBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

@Slf4j
@org.springframework.context.annotation.Profile("dev & !prod")
@RestController
@RequestMapping("/mock")
public class MockApi {

    @GetMapping("/sendMock")
    public Transaction sendMock() {
        NetworkParameters params = MainNetParams.get();

        // 1. 创建密钥对
        ECKey key = new ECKey();
        log.debug("公钥(HEX): {}", java.util.HexFormat.of().formatHex(key.getPubKey()));

        // 2. 创建P2PKH锁定脚本
        Address address = LegacyAddress.fromKey(params, key);
        Script lockingScript = ScriptBuilder.createOutputScript(address);

        log.debug("锁定脚本 address={}, bytes={}, script={}",
                address, java.util.HexFormat.of().formatHex(lockingScript.getProgram()), lockingScript);

        // 3. 创建模拟的UTXO（前一笔交易的输出）
        Transaction previousTx = new Transaction(params);
        previousTx.addOutput(Coin.valueOf(100_000), lockingScript);

        // 创建UTXO引用
        Sha256Hash prevTxHash = previousTx.getTxId();
        int outputIndex = 0;  // 第一个输出
        TransactionOutput utxoOutput = previousTx.getOutput(outputIndex); // 获取要花费的UTXO输出

        // 4. 创建要签名的交易（花费UTXO）
        Transaction spendingTx = new Transaction(params);

        // 添加输入，指向之前的UTXO
        TransactionInput input = spendingTx.addInput(
                prevTxHash,
                outputIndex,
                new Script(new byte[0])  // 初始为空脚本
        );

        // !!! 关键修复：将输入连接到对应的UTXO输出 !!!
        // 这是解决"Not connected"错误的核心步骤
        input.connect(previousTx.getOutput(outputIndex));

        // 添加输出（发送到新地址）
        ECKey receiverKey = new ECKey();
        Address receiverAddress = LegacyAddress.fromKey(params, receiverKey);
        spendingTx.addOutput(Coin.valueOf(90_000), receiverAddress);

        // 5. 创建签名哈希
        Sha256Hash sigHash = spendingTx.hashForSignature(
                0,
                lockingScript,
                Transaction.SigHash.ALL,
                false);

        log.debug("签名哈希: {}", sigHash);

        // 6. 使用私钥签名
        ECKey.ECDSASignature ecdsaSig = key.sign(sigHash);
        TransactionSignature txSig = new TransactionSignature(
                ecdsaSig,
                Transaction.SigHash.ALL,
                false);

        byte[] bytes = txSig.encodeToBitcoin();
        log.debug("签名编码长度: {}", bytes.length);

        // 7. 创建解锁脚本 (包含签名和公钥)
        Script unlockingScript = new ScriptBuilder()
                .data(bytes)
                .data(key.getPubKey())
                .build();

        log.debug("解锁脚本 bytes={}, script={}, sig={}, pubKey={}",
                java.util.HexFormat.of().formatHex(unlockingScript.getProgram()),
                unlockingScript,
                java.util.HexFormat.of().formatHex(bytes),
                java.util.HexFormat.of().formatHex(key.getPubKey()));

        // 8. 设置输入的解锁脚本
        input = input.withScriptSig(unlockingScript);
        spendingTx.replaceInput(0, input);

        Sha256Hash txId = spendingTx.getTxId();
        log.debug("模拟交易ID: {}", txId);

        // 9. 测试脚本执行
        try {
            input.verify(utxoOutput); // 显式传入对应的UTXO进行验证
            log.debug("脚本验证成功，P2PKH模拟交易有效: txId={}", txId);
        } catch (Exception e) {
            log.warn("脚本验证失败: {}", e.getMessage(), e);
        }

        return spendingTx;
    }

}
