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
 * 【1.41.11182】**MTR 3 版**的半砖偏移注入：目标 {@code mtr.data.Rail#getPositionY}。
 *
 * <p>MTR 3 没有 {@code RailMath}，整段轨道的数学都在 {@code mtr.data.Rail} 里，
 * 而高度只从 {@code private double getPositionY(double value)} 出来 ——
 * {@code getPosition}（列车取位、玩家乘车、车门/地板判定）和 {@code render}（轨道、信号、箭头）
 * 都调它，所以在它的 RETURN 上叠加偏移，轨道 / 列车 / 人自动保持同一高度。</p>
 *
 * <p>与 MTR 4 版（{@link SlabRailMathMixin}，目标 {@code org.mtr.core.data.RailMath}）
 * 是两条独立注入，同时只可能有一条生效：装 MTR3 时没有 {@code org.mtr.core.data.RailMath}，
 * 装 MTR4 时没有 {@code mtr.data.Rail}。</p>
 *
 * <p>{@link Pseudo}：本模组不硬依赖 MTR，没装 MTR3 时这个目标类不存在，
 * 让 Mixin 安静跳过而不是抛「目标类不存在」。</p>
 */
@Pseudo
@Mixin(targets = "mtr.data.Rail", remap = false)
public abstract class Mtr3SlabRailMathMixin implements SlabRailMath {

    @Unique
    private double mbm$startOffset3;

    @Unique
    private double mbm$endOffset3;

    @Unique
    private long mbm$epoch3 = Long.MIN_VALUE;

    @Shadow
    public abstract double getLength();

    @Inject(method = "getPositionY", at = @At("RETURN"), cancellable = true, remap = false)
    private void mbm$applySlabOffset(double value, CallbackInfoReturnable<Double> callback) {
        if (this.mbm$startOffset3 == 0.0D && this.mbm$endOffset3 == 0.0D) {
            return;
        }
        final double length = this.getLength();
        final double ratio = length <= 1.0E-6D ? 0.0D : Math.max(0.0D, Math.min(1.0D, value / length));
        callback.setReturnValue(callback.getReturnValueD() + this.mbm$startOffset3
                + (this.mbm$endOffset3 - this.mbm$startOffset3) * ratio);
    }

    @Override
    public void mbm$setOffsets(double startOffset, double endOffset, long epoch) {
        this.mbm$startOffset3 = startOffset;
        this.mbm$endOffset3 = endOffset;
        this.mbm$epoch3 = epoch;
    }

    @Override
    public long mbm$epoch() {
        return this.mbm$epoch3;
    }
}
