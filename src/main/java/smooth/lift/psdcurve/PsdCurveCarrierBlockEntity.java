package smooth.lift.psdcurve;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 【1.43.1204】碰撞载体方块的方块实体：记录这块载体负责渲染的模块下标与弯曲站台段下标，
 * 客户端由 {@code PsdCurveCarrierRenderer} 据此绘制（服务端不渲染）。
 */
public class PsdCurveCarrierBlockEntity extends BlockEntity {

    public long runId = -1L;
    public int[] modules = new int[0];
    public int[] platformSegs = new int[0];

    public PsdCurveCarrierBlockEntity(BlockPos pos, BlockState state) {
        super(PsdCurveCarrierBlock.BE_TYPE, pos, state);
    }

    public void setPayload(long runId, int[] modules, int[] platformSegs) {
        this.runId = runId;
        this.modules = modules == null ? new int[0] : modules;
        this.platformSegs = platformSegs == null ? new int[0] : platformSegs;
        setChanged();
    }

    @Override
    protected void saveAdditional(CompoundTag tag) {
        super.saveAdditional(tag);
        tag.putLong("RunId", runId);
        tag.putIntArray("Mods", modules);
        tag.putIntArray("Segs", platformSegs);
    }

    @Override
    public void load(CompoundTag tag) {
        super.load(tag);
        runId = tag.getLong("RunId");
        modules = tag.getIntArray("Mods");
        platformSegs = tag.getIntArray("Segs");
    }

    @Override
    public CompoundTag getUpdateTag() {
        return saveWithoutMetadata();
    }

    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}