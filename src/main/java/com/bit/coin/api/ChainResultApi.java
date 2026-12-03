package com.bit.coin.api;

import com.bit.coin.structure.tx.transfer.TransferDTO;
import com.bit.coin.blockchain.BlockChainServiceImpl;
import com.bit.coin.cache.UTXOCache;
import com.bit.coin.database.rocksDb.PageResult;
import com.bit.coin.mining.MiningServiceImpl;
import com.bit.coin.structure.Result;
import com.bit.coin.structure.tx.Transaction;
import com.bit.coin.structure.tx.UTXO;
import com.bit.coin.txpool.TxPool;
import com.bit.coin.utils.Sha;
import lombok.extern.slf4j.Slf4j;
import org.bitcoinj.base.Base58;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.bit.coin.structure.tx.UTXOStatusResolver.CONFIRMED_UNSPENT;
import static com.bit.coin.structure.tx.UTXOStatusResolver.UNCONFIRMED_OUTPUT;
import static com.bit.coin.utils.SerializeUtils.bytesToHex;
import static com.bit.coin.utils.SerializeUtils.hexToBytes;

@Slf4j
@RestController
@RequestMapping("/bitcoin/chain")
public class ChainResultApi {

    @Autowired
    private BlockChainServiceImpl blockChainService;

    @Autowired
    private MiningServiceImpl miningService;

    @Autowired
    private UTXOCache utxoCache;

    @Autowired
    private TxPool txPool;

    /**
     * 查询地址下所有的UTXO
     */
    @GetMapping("/getAddressAllUTXO")
    public Result<List<UTXO>> getAddressAllUTXOByStatus(String address) {
        ArrayList<UTXO> utxos = new ArrayList<>();
        List<UTXO> addressAllUTXOByStatus = utxoCache.getAddressAllUTXOByStatus(address, CONFIRMED_UNSPENT);
        List<UTXO> addressAllUTXOByStatus1 = utxoCache.getAddressAllUTXOByStatus(address, UNCONFIRMED_OUTPUT);
        utxos.addAll(addressAllUTXOByStatus);
        utxos.addAll(addressAllUTXOByStatus1);
        return Result.OK(utxos);
    }

    //分页查询用户的交易
    @GetMapping("/getTxListByAddress")
    public Result<PageResult<Transaction>> getTxListByAddress(String address, int pageSize, String lastKey) {
        PageResult<Transaction> transactionsByPage = blockChainService.getTransactionsByPage(address, pageSize,
                lastKey);
        return Result.OK(transactionsByPage);
    }

    //进行中
    //查询用户交易池中的交易
    @GetMapping("/getTxListByAddressInTxPool")
    public Result<Transaction[]> getTxListByAddressInTxPool(String address) {
        Transaction[] txsByAddress = txPool.getTxsByAddress(address);
        return Result.OK(txsByAddress);
    }

    /** 查询单笔交易详情，供钱包和其他链上客户端使用。 */
    @GetMapping("/getTxByHash")
    public Result<Transaction> getTxByHash(String hash) {
        if (hash == null || !hash.matches("(?i)[0-9a-f]{64}")) {
            return Result.error("交易哈希格式无效");
        }
        Transaction transaction = blockChainService.getTxAndQueryInputByHash(hexToBytes(hash));
        return transaction == null ? Result.error("未找到交易") : Result.OK(transaction);
    }

    /**
     * 查询地址下所有的UTXO
     */
    @GetMapping("/getUTXOsByAddressAndCount")
    public Map<String, Object> getUTXOsByAddressAndCount(String address) {
        return utxoCache.getUTXOsByAddressAndCount(address);
    }

    /**
     * 查询地址下所有的UTXO
     */
    @GetMapping("/getUTXOsByAddressAndCountAndUTXO")
    public Map<String, Object> getUTXOsByAddressAndCountAndUTXO(String address) {
        return utxoCache.getUTXOsByAddressAndCountAndUTXO(address);
    }

    /**
     * 查询地址可以用于交易的UTXO
     */
    @GetMapping("/getUTXOsAvailableBalance")
    public Map<String, Object> getUTXOsAvailableBalance(String address) {
        return txPool.getUTXOsAvailableBalance(address);
    }

    //查询地址最近的交易
    @GetMapping("/getRecentTx")
    public Result<Transaction[]> getRecentTx(String address) {
        Transaction[] txByAddress = blockChainService.getRecentTxByAddress(address);
        return Result.OK(txByAddress);
    }

    //判断地址是否有交易
    @GetMapping("/hasTx")
    public boolean hasTx(String address) {
        return blockChainService.hasTx(address);
    }

    @PostMapping("/hasTx")
    public byte[] hasTx(@RequestBody List<String> addressList) {
        //地址到交易的索引
        return blockChainService.hasTx(addressList);
    }

    //点击进入钱包设置 实现地址间隙恢复 间隙限制”（gap limit） 默认为20 但可以设置
    //钱包从网络中扫描自己使用过的地址
    //0账户0地址是默认地址 创建钱包默认使用的就是这个 扫描资产也是必扫
    //先扫描0账户的1地址 如果有资产就保存并继续扫描知道连续20个地址都无资产就停止扫描
    //再扫描1账户的0地址 如果有资产就保存并继续扫描知道连续20个地址都无资产就停止扫描
    //再扫描2账户的0地址 如果0地址没有资产就停止扫描 并认为扫描完成了  空账户
    //
    //在创建钱包后 后台启动从网络中恢复钱包过去可能使用的地址
    //可以一次扫描1024个地址 节点返回128字节 1024位的数据 0表示无交易 1表示有交易
    //钱包能根据交易判断这笔交易对该钱包来说是支出还是收入
    //查询地址下已经确认的交易带出输入引用 分页
    //查询交易池中的交易带出输入引用

    //区块是否主链区块
    @GetMapping("/isMainChain")
    public boolean isMainChain(String hash) {
        return blockChainService.isMainBlock(hash);
    }

    //构建一笔交易给到区块链
    @PostMapping("/transfer")
    public Result<String> transfer(@RequestBody TransferDTO transferDTO) throws Exception {
        return txPool.addTx(transferDTO);
    }
}
