package smooth.lift.client.mixin.slab;

import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import smooth.lift.client.slab.SlabRailOffsets;
import smooth.lift.slab.SlabNodeBlock;

/**
 * 【1.41.11182】已连接（下方有轨道）的节点不走 blockstate 模型，而是由 MTR 在这里画一个白色小方块标记。
 * （移植自 {@code mtrSlabNode} 的 {@code SlabNodeRenderMixin}。）
 *
 * <p>原生标记画在节点方块的底面，和钢轨的相对位置是「标记压在轨道上方一点」。半砖节点放在半砖上时
 * 钢轨整体下沉了 0.5 格，所以这里按同一规则（{@link SlabRailOffsets#offsetAt}）把这套变换一起下移，
 * 保持和钢轨的相对关系；其余方块仍然交给 MTR 原逻辑处理。</p>
 *
 * <p>注意：MTR 这个方法的参数用的是它自己的 mapping 包装类型（{@code org.mtr.mapping.holder.*}），
 * 不是原版的 {@code net.minecraft.*}。签名必须完全一致，否则注入失败会让整个 {@code RenderRails}
 * 类加载失败 —— 表现出来就是所有轨道都不渲染。所以这里 {@code require = 0}：万一没注入上，
 * 最多少一个白色标记，绝不会影响轨道本身的渲染。</p>
 */
@Pseudo
@Mixin(targets = "org.mtr.mod.render.RenderRails", remap = false)
public abstract class SlabNodeRenderMixin {

    @Shadow
    @Final
    private static org.mtr.mod.model.ModelSmallCube MODEL_SMALL_CUBE;

    @Inject(method = "renderNode", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private static void mbm$renderSlabNode(org.mtr.mapping.holder.BlockState mappedState, org.mtr.mapping.holder.BlockPos mappedPos, BooleanSupplier shouldRender, int light, CallbackInfo callback) {
        final BlockState blockState = mappedState.data;
        final BlockPos blockPos = mappedPos.data;
        if (!(blockState.getBlock() instanceof SlabNodeBlock)) {
            return;
        }
        callback.cancel();
        if (!shouldRender.getAsBoolean()) {
            return;
        }
        final double yOffset = SlabRailOffsets.offsetAt(Minecraft.getInstance().level, blockPos);
        final float rotationY = (float) (
            (blockState.getValue(org.mtr.mod.block.BlockNode.FACING.data) ? -90 : 0)
                + (blockState.getValue(org.mtr.mod.block.BlockNode.IS_45.data) ? -45 : 0)
        ) + (blockState.getValue(org.mtr.mod.block.BlockNode.IS_22_5.data) ? -22.5F : 0.0F);
        final org.mtr.mod.render.StoredMatrixTransformations transformations = new org.mtr.mod.render.StoredMatrixTransformations(
            (double) blockPos.getX() + 0.5D,
            (double) blockPos.getY() + yOffset,
            (double) blockPos.getZ() + 0.5D
        );
        transformations.add(graphicsHolder -> {
            graphicsHolder.rotateYDegrees(rotationY);
            graphicsHolder.scale(4.0F, 0.5F, 0.5F);
            graphicsHolder.translate(-0.5D, 0.0D, -0.5D);
        });
        MODEL_SMALL_CUBE.render(transformations, light);
    }
}
