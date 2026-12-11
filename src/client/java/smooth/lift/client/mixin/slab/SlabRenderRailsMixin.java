package smooth.lift.client.mixin.slab;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import smooth.lift.client.slab.SlabRailOffsets;

/**
 * 【1.41.1211】借 MTR 每帧的轨道渲染入口刷新「哪些轨道压在半砖节点上」。
 * （移植自 {@code mtrSlabNode} 的 {@code RenderRailsMixin}。）
 *
 * <p>放在渲染线程里做，是因为要读方块状态；已处理过的轨道只做一次字段比较，
 * 真正查方块的只有新出现（或编号刷新后）的轨道。</p>
 *
 * <p>{@link Pseudo}：没装 MTR 时目标类不存在，安静跳过。4.1 只是把包从
 * {@code org.mtr.mod.render} 搬到了 {@code org.mtr.render}，方法名 {@code render} 未变。</p>
 */
@Pseudo
@Mixin(targets = "org.mtr.render.RenderRails", remap = false)
public abstract class SlabRenderRailsMixin {

    @Inject(method = "render", at = @At("HEAD"), remap = false)
    private static void mbm$resolveSlabRailOffsets(CallbackInfo callback) {
        SlabRailOffsets.resolveAll();
    }
}
