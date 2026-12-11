package smooth.lift.client.mixin;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import smooth.lift.client.TrainTiltView;

/**
 * 【1.41.11182 刚性跟随】列车上下坡时，<b>相机的位置</b>也随车体一起偏转，
 * 而不是只把画面转一个角度（{@link RideTiltCameraRollMixin} 负责后者）。
 *
 * <h2>一、为什么光转画面会「视角歪了但人没动」</h2>
 * 玩家被 MTR 搬进车厢时，位置是按<b>车体坐标系</b>算的（{@code VehicleRidingMovement.movePlayer} →
 * {@code updatePosition}），所以脚底已经在倾斜地板上。问题出在**眼睛**：
 * Minecraft 的实体是「竖直的胶囊」，眼点 = 脚 + {@code 1.62·u}（{@code u} = 世界上方），
 * 而真正刚性贴在车厢里的乘客，眼点应该在 {@code 脚 + 1.62·n}（{@code n} = 车体法线）。
 * 两者差：
 * <pre>
 *   Δ = h·(n − u) = h·[ (cos p − 1)·u − sin p·f ] ，h = 眼高 ≈ 1.62，f = 车头方向
 *   |Δ| = 2h·sin(p/2) ≈ h·sin p  ⇒  8.5° 的坡 ≈ 0.24 m
 * </pre>
 * 只转画面（绕眼点乘 {@code R⁻¹}）时，这 0.24 m 的差就变成了「车厢/地板从脚下滑过去」的画面，
 * 也就是用户说的「视角倾斜了但是玩家位置没有跟着移动」。
 *
 * <h2>二、正解：把相机搬到刚性眼点 {@code C' = F + h·n}</h2>
 * 只改相机位置，不改玩家实体（碰撞、坐标、下车落点全都不动）：
 * <pre>
 *   C' = C + h·(n − u)          n = R·u = u·cos p − f·sin p
 *      ⇒ Δx = −h·sin p·sin yaw
 *         Δy =  h·(cos p − 1)
 *         Δz = −h·sin p·cos yaw
 * </pre>
 * 搬完之后，画面那条（绕新眼点乘 {@code R⁻¹}）与模型那条（绕脚底乘 {@code R}）用同一个枢轴体系，
 * 屏幕上就是：地板水平、脚底正对着你、车厢不再从脚下滑走 —— 人真的被车体带着偏了 0.24 m。
 *
 * <h2>三、为什么改相机位置，而不是在 poseStack 上补一个 translate</h2>
 * 数学上两者只差一个常数平移，<b>但 poseStack 那条会连第一人称的手一起挪</b>
 * （{@code renderItemInHand} 与整个世界共用同一个 poseStack），手会突然前后跑 0.24 m；
 * 改相机位置则天然正确：世界是按 {@code -camera.getPosition()} 平移的，手是在相机坐标系里画的，
 * 所以「世界动、手动、准星不动」。
 *
 * <h2>四、副作用与边界</h2>
 * <ul>
 *   <li>准星射线（{@code GameRenderer.pick}）用的是实体眼点，不是相机位置 ⇒ <b>判定完全不受影响</b>，
 *       只是视线与射线在坡上会有最多 ~0.24 m 的视觉偏移（坐在车里看，基本察觉不到）。</li>
 *   <li>视锥、雾、天空都跟着相机走，一起被搬到新位置 ⇒ 不会出现剔除错位。</li>
 *   <li>{@code Camera.setup} 每帧都会从实体重新算一次位置，所以本注入<b>不会累积</b>。</li>
 *   <li>功能关 / 没在车上 / 平道（pitch = 0）时 {@link TrainTiltView#renderTiltPitch()} 返回 NaN ⇒ 一个字节都不动。</li>
 * </ul>
 *
 * <h2>五、铁律</h2>
 * 注入体里只许出现「原语 + {@link TrainTiltView} + 原版类（Camera/Entity/Vec3）」——
 * 不许出现 MTR 类型（编译期没有 MTR 依赖）。MTR 的俯仰角/偏航角一律走 TrainTiltView 的只读接口。
 * 门禁在 {@code PsdDoorMixinPlugin}（借 MTR3/MTR4 任一骑乘链路判，一个采集端都没有就整条跳过）。
 */
@Mixin(Camera.class)
public abstract class RideTiltCameraCarryMixin {

    @Shadow
    public abstract Vec3 getPosition();

    /** {@code Camera.setPosition} 是 {@code protected}，用 @Shadow 才能调（注入体里不能直接访问）。 */
    @Shadow
    protected abstract void setPosition(double x, double y, double z);

    /**
     * 在 {@code Camera.setup} 的 TAIL 上把相机从「竖直眼点」搬到「车体法线上的刚性眼点」。
     *
     * <p>{@code require = 0}：原版哪天改了 {@code setup} 的签名就安静跳过（不崩），
     * 由 {@link TrainTiltView#noteCameraCarry} 的首帧日志 + 插件 {@code postApply} 的
     * 「mixin 已注入」给正面证据。
     */
    @Inject(method = "setup(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/world/entity/Entity;ZZF)V",
            at = @At("TAIL"), require = 0)
    private void smoothlift$carryCameraWithTrain(BlockGetter level, Entity entity, boolean detached,
                                                 boolean mirrored, float partialTick, CallbackInfo ci) {
        if (entity == null || entity != Minecraft.getInstance().player) {
            return; // 只认本地玩家（旁观/别的相机实体时不动）
        }
        double pitch = TrainTiltView.renderTiltPitch();
        if (Double.isNaN(pitch) || pitch == 0.0D) {
            return; // 功能关 / 没在车上 / 这段轨道是平的
        }
        double yaw = TrainTiltView.renderTiltYaw();
        if (Double.isNaN(yaw)) {
            return;
        }

        // 眼高：竖直眼点与脚底的差（≈1.62；蹲下时原版自己会小一点，这里照实取）
        double h = entity.getEyeY() - entity.getY();
        double sinPitch = Math.sin(pitch);
        double cosPitch = Math.cos(pitch);
        // 车头方向 f = (sin yaw, 0, cos yaw)；法线 n = u·cos p − f·sin p
        double dx = -h * sinPitch * Math.sin(yaw);
        double dy = h * (cosPitch - 1.0D);
        double dz = -h * sinPitch * Math.cos(yaw);

        final Vec3 position = getPosition();
        setPosition(position.x + dx, position.y + dy, position.z + dz);

        TrainTiltView.noteCameraCarry(dx, dy, dz);
    }
}

