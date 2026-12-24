package smooth.lift.client.mixin.slab;

import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import smooth.lift.slab.SlabNodeBlock;

/**
 * 【1.47.1204】半砖轨道节点的选中/碰撞箱（outline shape）。
 *
 * <p>MTR 原生 {@code BlockNode} 的形状是 {@code (0.1, 0.1, 0.1) ~ (15.9, connected?1:15.9, 15.9)}（像素）；
 * 半砖节点的模型整体下移了 8 像素，所以碰撞/选中箱也必须同样下移 8 像素：
 * 未连接 {@code -7.9 ~ 7.9}，已连接（白色小方块标记）{@code -7.9 ~ -7.0}。
 * 实体碰撞仍保持和 MTR 节点一致为空。</p>
 *
 * <p>{@code BlockNode.getOutlineShape2} 是 final，无法在子类覆盖，只能 Mixin；
 * 目标类不存在（未装 MTR）时 was 需安静跳过，所以 require = 0。</p>
 */
@Pseudo
@Mixin(targets = "org.mtr.mod.block.BlockNode", remap = false)
public abstract class SlabNodeShapeMixin {

    @Inject(method = "getOutlineShape2", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void mbm$slabOutlineShape(org.mtr.mapping.holder.BlockState mappedState,
                                      org.mtr.mapping.holder.BlockView mappedView,
                                      org.mtr.mapping.holder.BlockPos mappedPos,
                                      org.mtr.mapping.holder.ShapeContext mappedContext,
                                      CallbackInfoReturnable<org.mtr.mapping.holder.VoxelShape> cir) {
        final BlockState state = mappedState.data;
        if (!(state.getBlock() instanceof SlabNodeBlock)) {
            return;
        }
        final boolean connected = state.getValue(org.mtr.mod.block.BlockNode.IS_CONNECTED.data);
        final double y1 = -7.9D;
        final double y2 = connected ? -7.0D : 7.9D;
        cir.setReturnValue(org.mtr.mapping.holder.Block.createCuboidShape(
                0.1D, y1, 0.1D, 15.9D, y2, 15.9D));
    }
}