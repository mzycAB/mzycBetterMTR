package smooth.lift.client.mixin.slab;

import org.mtr.core.data.PathData;
import org.mtr.core.data.Rail;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import smooth.lift.client.slab.SlabRailOffsets;

/**
 * 【1.42.11182】把半砖偏移补到「列车自己的轨道」上（移植自 1.20.4）。
 *
 * <p>钢轨渲染用的是 {@code MinecraftClientData.positionsToRail} 里的真实轨道，
 * {@code SlabRailMathMixin} 已经能把它们压到半砖面；但列车取位不走那份数据：客户端每次收到
 * 列车数据包，都会用 {@code PathData.writePathCache(paths, new MinecraftClientData(), ...)}
 * 重建列车路径，传进去的是**空**的 {@code Data}，查不到轨道，于是每个路径段都由
 * {@link PathData#defaultRail()} 现造一条合成轨道。合成轨道不在 {@code positionsToRail} 里，
 * 半砖偏移永远是 0，结果就是「钢轨落到了半砖上，列车还浮在上面 0.5 格」。</p>
 *
 * <p>这里在 {@code defaultRail()} 返回的瞬间把同一套端点偏移（{@link SlabRailOffsets#applyToSyntheticRail}）
 * 写进这条合成轨道的 {@code RailMath}。之后列车的 {@code PathData#getPosition}、转向架、
 * 车门 / 地板判定、乘车玩家位置都会跟着下沉，和钢轨严丝合缝。</p>
 *
 * <p>{@code require = 0}：万一 MTR 后续版本改了这个私有方法，最坏只是回到「列车浮空」，
 * 不会让整个 {@code PathData} 类加载失败而拖垮列车渲染。</p>
 *
 * <p>{@link Pseudo}：本模组不硬依赖 MTR，没装 MTR 时目标类不存在，让 Mixin 安静跳过。</p>
 */
@Pseudo
@Mixin(targets = "org.mtr.core.data.PathData", remap = false)
public abstract class SlabPathDataMixin {

    @Inject(method = "defaultRail", at = @At("RETURN"), remap = false, require = 0)
    private void mbm$applySlabOffsetToSyntheticRail(CallbackInfoReturnable<Rail> callback) {
        SlabRailOffsets.applyToSyntheticRail(callback.getReturnValue(), (PathData) (Object) this);
    }
}
