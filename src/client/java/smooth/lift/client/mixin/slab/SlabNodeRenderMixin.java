package smooth.lift.client.mixin.slab;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.mtr.block.BlockNode;
import org.mtr.render.MainRenderer;
import org.mtr.render.QueuedRenderLayer;
import org.mtr.render.RenderPSDAPGDoor;
import org.mtr.render.StoredMatrixTransformations;
import org.mtr.tool.Drawing;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import smooth.lift.client.slab.SlabRailOffsets;
import smooth.lift.slab.SlabNodeBlock;

/**
 * 【1.41.1211】已连接（下方有轨道）的节点不走 blockstate 模型，而是由 MTR 在这里画一个白色小方块标记。
 * （移植自 {@code mtrSlabNode} 的 {@code SlabNodeRenderMixin}。）
 *
 * <p>原生标记画在节点方块的底面，和钢轨的相对位置是「标记压在轨道上方一点」。半砖节点放在半砖上时
 * 钢轨整体下沉了 0.5 格，所以这里按同一规则（{@link SlabRailOffsets#offsetAt}）把这套变换一起下移，
 * 保持和钢轨的相对关系；其余方块仍然交给 MTR 原逻辑处理。</p>
 *
 * <h2>★ 4.1 与 4.0.5 的差别（这段代码为什么要重写）</h2>
 * <p>4.0.5 里 {@code renderNode} 的参数是 MTR 映射层的 {@code org.mtr.mapping.holder.BlockState/BlockPos}，
 * 标记方块是 {@code org.mtr.mod.model.ModelSmallCube}；4.1 去掉映射层后参数直接是原版
 * {@code BlockState/BlockPos}，标记也变成「{@code MainRenderer.scheduleRender(...)}
 * 里用 {@code RenderPSDAPGDoor.MODEL_SMALL_CUBE}（原版 {@code ModelPart}）画一个长方体」。</p>
 *
 * <p>所以这里<b>逐条照抄 4.1 {@code RenderRails#renderNode} 自己那套绘制</b>，只把初始平移的 Y
 * 换成「方块 Y + 偏移」：{@code StoredMatrixTransformations(x+0.5, y+偏移, z+0.5)}
 * → {@code rotateYDegrees(角度)} → {@code scale(4, 0.5, 0.5)} → {@code translate(-0.5, 0, -0.5)}
 * → {@code scheduleRender("mtr:textures/block/white.png", false, LIGHT, 画小方块再 popPose)}。</p>
 *
 * <p><b>为什么整体包 try/catch</b>：注入体里出现的是 MTR 4.1 的 beta 接口，万一哪个版本签名变了，
 * 最坏也只是「白色标记不画」，绝不能让 {@code RenderRails} 的渲染线程崩掉（那会变成所有轨道都不渲染）。
 * 同理 {@code require = 0}：注入点对不上时安静跳过；{@code defaults} 仍由 MTR 原逻辑负责普通节点。</p>
 */
@Pseudo
@Mixin(targets = "org.mtr.render.RenderRails", remap = false)
public abstract class SlabNodeRenderMixin {

    /** 4.1 的原版标记纹理（与 MTR 自己在 {@code renderNode} 里写死的完全一致）。 */
    private static final ResourceLocation MBM$WHITE_TEXTURE =
            ResourceLocation.fromNamespaceAndPath("mtr", "textures/block/white.png");

    @Inject(method = "renderNode", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private static void mbm$renderSlabNode(BlockState blockState, BlockPos blockPos, BooleanSupplier shouldRender,
                                           int light, CallbackInfo callback) {
        if (!(blockState.getBlock() instanceof SlabNodeBlock)) {
            return;
        }
        callback.cancel();
        if (!shouldRender.getAsBoolean()) {
            return;
        }
        try {
            final double yOffset = SlabRailOffsets.offsetAt(Minecraft.getInstance().level, blockPos);
            final float rotationY = (blockState.getValue(BlockNode.FACING) ? -90.0F : 0.0F)
                    + (blockState.getValue(BlockNode.IS_45) ? -45.0F : 0.0F)
                    + (blockState.getValue(BlockNode.IS_22_5) ? -22.5F : 0.0F);
            final StoredMatrixTransformations transformations = new StoredMatrixTransformations(
                    (double) blockPos.getX() + 0.5D,
                    (double) blockPos.getY() + yOffset,
                    (double) blockPos.getZ() + 0.5D
            );
            transformations.add(poseStack -> {
                Drawing.rotateYDegrees(poseStack, rotationY);
                poseStack.scale(4.0F, 0.5F, 0.5F);
                poseStack.translate(-0.5D, 0.0D, -0.5D);
            });
            MainRenderer.scheduleRender(MBM$WHITE_TEXTURE, false, QueuedRenderLayer.LIGHT,
                    (PoseStack poseStack, VertexConsumer vertexConsumer, Vec3 offset) -> {
                        transformations.transform(poseStack, offset);
                        RenderPSDAPGDoor.MODEL_SMALL_CUBE.render(poseStack, vertexConsumer, light, OverlayTexture.NO_OVERLAY);
                        poseStack.popPose();
                    });
        } catch (Throwable ignored) {
            // 标记画不出来也不能崩渲染线程
        }
    }
}
