package com.bit.coin.p2p.protocol.impl;

import com.bit.coin.blockchain.BlockChainServiceImpl;
import com.bit.coin.p2p.conn.QuicTransportState;
import com.bit.coin.p2p.protocol.P2PMessage;
import com.bit.coin.p2p.protocol.ProtocolHandler;
import com.bit.coin.structure.block.Block;
import com.bit.coin.structure.tx.Transaction;
import com.bit.coin.txpool.TxPool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;

import static com.bit.coin.utils.SerializeUtils.bytesToHex;

@Slf4j
@Component
public class P2PReceiveTxHandle implements ProtocolHandler.VoidProtocolHandler {

    @Autowired
    private TxPool txPool;

    @Autowired
    private BlockChainServiceImpl blockChainService;

    @Autowired
    private QuicTransportState transportState;

    @Override
    public void handleVoid(P2PMessage requestParams) throws IOException {
        byte[] data = requestParams.getData();
        byte[] senderId = requestParams.getSenderId();
        Transaction deserialize = Transaction.deserialize(data);
        if (deserialize != null) {
            String txId = bytesToHex(deserialize.getTxId());
            log.debug("收到交易信息 txId={}", txId);
            //是否已经存在
            Integer ifPresent = transportState.getExistResourceCache().getIfPresent(txId);
            if (ifPresent == null) {
                Transaction txByHash = blockChainService.getTxByHash(deserialize.getTxId());
                if (txByHash == null) {
                    txPool.addDecodedTx(deserialize);
                }
                transportState.getExistResourceCache().put(txId,
                        com.bit.coin.p2p.protocol.dto.BroadcastResource.TYPE_TRANSACTION);
            }
        }
    }
}
