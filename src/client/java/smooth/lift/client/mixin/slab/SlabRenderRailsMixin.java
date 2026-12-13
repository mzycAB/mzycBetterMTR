package smooth.lift.client.mixin.slab;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import smooth.lift.client.slab.SlabRailOffsets;

/**
 * 【1.41.1211】借 MTR 每帧的轨道渲染入口，把「哪些轨道压在半砖节点上」提前一帧刷出来。
 * （移植自 {@code mtrSlabNode} 的 {@code RenderRailsMixin}。）
 *
 * <p>【1.41.1211a】这里已经从「唯一入口」降级成<b>加速通道</b>：真正的解析主入口是
 * {@code SlabRailOffsets#onClientTick}（客户端 tick），需要读方块状态，已处理过的轨道只做一次
 * 字段比较，真正查方块的只有新出现（或编号刷新后）的轨道。</p>
 *
 * <p><b>★ 为什么必须 {@code require = 0}：</b>2026-12-12 那次「铁轨闪烁」的根因就在这条注入链上 ——
 * 注入体里抛出的 {@code NoSuchFieldError} 顺着 {@code RenderRails#render} 冒出去，MTR 的
 * {@code runGuarded} 就把<b>整帧的铁轨绘制</b>吞掉了。现在注入体调用的 {@code resolveAll()}
 * 对外永不抛异常；再加上 {@code require = 0}，即使将来 MTR 换了方法签名、注入点对不上，
 * 也只是「少提前一帧」，功能和铁轨渲染都不会受影响。</p>
 *
 * <p>{@link Pseudo}：没装 MTR 时目标类不存在，安静跳过。4.1 只是把包从
 * {@code org.mtr.mod.render} 搬到了 {@code org.mtr.render}，方法名 {@code render} 未变。</p>
 */
@Pseudo
@Mixin(targets = "org.mtr.render.RenderRails", remap = false)
public abstract class SlabRenderRailsMixin {

    @Inject(method = "render", at = @At("HEAD"), remap = false, require = 0)
    private static void mbm$resolveSlabRailOffsets(CallbackInfo callback) {
        SlabRailOffsets.resolveAll();
    }
}
