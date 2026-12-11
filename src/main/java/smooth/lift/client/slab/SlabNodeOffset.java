package smooth.lift.client.slab;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import smooth.lift.slab.SlabNodes;

/**
 * 【1.41.11182】半砖节点「竖向偏移」的几何判定 —— **MTR 无关**，MTR 4 与 MTR 3 两套解析
 * （{@link SlabRailOffsets} / {@link SlabRailOffsetsMtr3}）共用这一份，保证两版行为完全一致。
 *
 * <p>规则：节点方块下面是半格高的面（顶面在 y+0.25～y+0.75 之间，即半砖等）就下沉 0.5 格，
 * 否则保持 MTR 原生高度 —— 所以节点下面是一整块方块或空气时钢轨不会被埋进方块里。</p>
 */
public final class SlabNodeOffset {

    /** 半砖节点放在半砖上时，钢轨相对节点方块坐标要下沉的量。 */
    public static final double SLAB_OFFSET = -0.5D;

    private SlabNodeOffset() {
    }

    /**
     * 某个节点方块对应的竖向偏移：它下面是半格高的面就返回 -0.5，否则返回 0。
     */
    public static double offsetAt(Level level, BlockPos nodePos) {
        if (level == null || nodePos == null || !level.hasChunkAt(nodePos)) {
            return 0.0D;
        }
        if (!SlabNodes.isSlabNode(level.getBlockState(nodePos).getBlock())) {
            return 0.0D;
        }
        final BlockPos belowPos = nodePos.below();
        if (!level.hasChunkAt(belowPos)) {
            return 0.0D;
        }
        final BlockState below = level.getBlockState(belowPos);
        final VoxelShape shape = below.getShape(level, belowPos);
        if (shape.isEmpty()) {
            return 0.0D;
        }
        final double top = shape.max(Direction.Axis.Y);
        return top > 0.25D && top < 0.75D ? SLAB_OFFSET : 0.0D;
    }
}
