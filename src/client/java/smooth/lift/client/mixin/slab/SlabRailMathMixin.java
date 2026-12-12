package smooth.lift.client.mixin.slab;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import smooth.lift.client.slab.SlabRailMath;

/**
 * 【1.41.1204】在 MTR 计算轨道高度的唯一出口 {@code RailMath#getPositionY} 上叠加半砖偏移。
 * （移植自 {@code mtrSlabNode} 的 {@code RailMathMixin}。）
 *
 * <p>这个方法同时被 {@code getPosition}（列车取位、玩家乘车位置、车门/地板判定）和
 * {@code render}（轨道、信号、箭头绘制）调用，所以只改这里就能保证「轨道、列车、人」
 * 三者始终在同一个高度上，不会出现列车浮空或人陷进车底。</p>
 *
 * <p><b>注意（1.42.1204 修「列车浮空」）：</b>客户端列车取位用的并不是
 * {@code MinecraftClientData.positionsToRail} 里的这些轨道，而是 MTR 自己用
 * {@code PathData#defaultRail()} 现造的合成轨道 —— 那份偏移由
 * {@code SlabPathDataMixin} 单独补，两个 mixin 缺一不可。</p>
 *
 * <p>偏移量沿轨道线性插值：两端都是半砖节点就是整体下沉 0.5 格；一端普通一端半砖，
 * 就是一段 0.5 格的缓坡。</p>
 *
 * <p>{@link Pseudo}：本模组不硬依赖 MTR，没装 MTR 时这个目标类不存在，
 * 让 Mixin 安静跳过而不是抛「目标类不存在」。</p>
 */
@Pseudo
@Mixin(targets = "org.mtr.core.data.RailMath", remap = false)
public abstract class SlabRailMathMixin implements SlabRailMath {

    @Unique
    private double mbm$startOffset;

    @Unique
    private double mbm$endOffset;

    @Unique
    private long mbm$epoch = Long.MIN_VALUE;

    @Shadow
    public abstract double getLength();

    @Inject(method = "getPositionY", at = @At("RETURN"), cancellable = true, remap = false)
    private void mbm$applySlabOffset(double value, CallbackInfoReturnable<Double> callback) {
        if (this.mbm$startOffset == 0.0D && this.mbm$endOffset == 0.0D) {
            return;
        }
        final double length = this.getLength();
        final double ratio = length <= 1.0E-6D ? 0.0D : Math.max(0.0D, Math.min(1.0D, value / length));
        callback.setReturnValue(callback.getReturnValueD() + this.mbm$startOffset + (this.mbm$endOffset - this.mbm$startOffset) * ratio);
    }

    @Override
    public void mbm$setOffsets(double startOffset, double endOffset, long epoch) {
        this.mbm$startOffset = startOffset;
        this.mbm$endOffset = endOffset;
        this.mbm$epoch = epoch;
    }

    @Override
    public long mbm$epoch() {
        return this.mbm$epoch;
    }
}
