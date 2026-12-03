package com.bit.coin.p2p.protocol.impl;

import com.bit.coin.blockchain.BlockChainServiceImpl;
import com.bit.coin.config.SystemConfig;
import com.bit.coin.database.rocksDb.RocksDb;
import com.bit.coin.p2p.protocol.P2PMessage;
import com.bit.coin.p2p.protocol.ProtocolEnum;
import com.bit.coin.p2p.protocol.ProtocolHandler;
import com.bit.coin.structure.block.Block;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import static com.bit.coin.p2p.protocol.P2PMessage.newResponseMessage;

@Slf4j
@Component
public class P2PQueryBlockByHeightHandle implements ProtocolHandler.ResultProtocolHandler {

    @Autowired
    private BlockChainServiceImpl blockChainService;

    @Autowired
    private SystemConfig systemConfig;

    @Override
    public byte[] handleResult(P2PMessage requestParams) throws Exception {
        byte[] data = requestParams.getData();
        Block block = blockChainService.getBlockByHeight(RocksDb.bytesToInt(data));
        log.info("Query block by height result {}", block == null ? "null" : block.toString());
        byte[] payload = block == null ? new byte[0] : block.serialize();
        P2PMessage response = newResponseMessage(
                systemConfig.getSelfPeer().getId(),
                ProtocolEnum.P2P_Query_Block_By_Height,
                requestParams.getRequestId(),
                payload);
        return response.serialize();
    }
}
