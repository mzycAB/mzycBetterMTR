package smooth.lift.client.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.mtr.mapping.holder.Box;
import org.mtr.mapping.holder.Vector3d;
import org.mtr.mod.render.PositionAndRotation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import smooth.lift.psdcurve.PsdCurveCarrierBlock;

/**
 * 【1.45.1204 修订】让 MTR 4 的列车在弯曲/斜向站台上也能开门。
 *
 * <h2>根因</h2>
 * MTR 客户端 {@code RenderVehicleHelper.canOpenDoors(Box, PositionAndRotation, double)}
 * 只认两种方块（4.0.5 字节码逐条核过）：
 * <ul>
 *   <li>{@code block instanceof org.mtr.mod.block.PlatformHelper}（MTR 原版站台方块）；</li>
 *   <li>未锁定的 {@code BlockPSDAPGDoorBase}（MTR 原版屏蔽门）。</li>
 * </ul>
 * 本模组弯曲站台 / 弯曲屏蔽门用的是 {@code PsdCurveCarrierBlock}（动态碰撞载体，不是上述任何一类），
 * 所以列车停靠在斜向/弯曲站台时，服务端已经把门目标置为开启（{@code VehicleExtraData.openDoors()}），
 * 但客户端 {@code RenderVehicles} 的 {@code canOpenDoors} 找不到站台方块返回 false，车身不进
 * {@code openDoors} 列表 ⇒ 列车自己的门永远保持关闭。弯曲屏蔽门的开合走本模组自己的
 * {@code ClientPsdCurve}（直接读 {@code PersistentVehicleData.doorValue}），所以会出现
 * 「弯曲屏蔽门开了、列车门不开」或斜向站台列车停稳后门不动。
 *
 * <h2>修法</h2>
 * 注入 {@code canOpenDoors} 的 RETURN：MTR 原本判定为 false 时，按与 MTR 完全相同的角点变换
 * （{@code rotateX(pitch) → rotateY(yaw) → add(position)}）把传入的车身盒转成世界轴对齐包围盒，
 * 再按 MTR 相同的扫描范围（X/Z ±1 格、Y ±2 格）检查是否碰到任何 {@code PsdCurveCarrierBlock}；
 * 命中就返回 true，让列车门在弯曲/斜向站台上与 MTR 原版站台一样正常打开。
 *
 * <p>只在 MTR4 的 {@code RenderVehicleHelper} 存在时由 {@code PsdDoorMixinPlugin} 放行加载，
 * 没装 MTR 时安静跳过（同 {@link Mtr4PsdDoorMixin} 的门禁约定）。</p>
 *
 * <p>【1.46.1204】命中载体时还必须校验侧别：doorway 盒在模型局部偏向车的某一侧，
 * 只用这一侧的载体格作为开门依据；对向站台 / 另一串门的载体不再让另一侧车门也打开。</p>
 */
@Pseudo
@Mixin(targets = "org.mtr.mod.render.RenderVehicleHelper")
public abstract class Mtr4CanOpenDoorsMixin {

    @Inject(method = "canOpenDoors", at = @At("RETURN"), cancellable = true, remap = false)
    private static void smoothlift$allowDoorsAtCurvedPlatform(Box box, PositionAndRotation positionAndRotation,
                                                                double doorValue, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) {
            return;
        }
        // 门完全闭合、也不在开合冷却里时，openDoors 列表不会被消费，无需扫描（省每帧开销）
        if (doorValue <= 1.0E-4D || PsdCurveCarrierBlock.CARRIER == null) {
            return;
        }
        try {
            final Minecraft minecraft = Minecraft.getInstance();
            final Level level = minecraft == null ? null : minecraft.level;
            if (level == null) {
                return;
            }
            // 与 MTR canOpenDoors 完全一致的四个 world 角点（盒上表面四角，FACING/位置由 PositionAndRotation 变换）
            final double pitch = (float) positionAndRotation.pitch;
            final double yaw = (float) positionAndRotation.yaw;
            final Vector3d p0 = transform(box.getMinXMapped(), box.getMaxYMapped(), box.getMinZMapped(),
                    pitch, yaw, positionAndRotation);
            final Vector3d p1 = transform(box.getMaxXMapped(), box.getMaxYMapped(), box.getMinZMapped(),
                    pitch, yaw, positionAndRotation);
            final Vector3d p2 = transform(box.getMaxXMapped(), box.getMaxYMapped(), box.getMaxZMapped(),
                    pitch, yaw, positionAndRotation);
            final Vector3d p3 = transform(box.getMinXMapped(), box.getMaxYMapped(), box.getMaxZMapped(),
                    pitch, yaw, positionAndRotation);
            final double minX = Math.min(Math.min(p0.getXMapped(), p1.getXMapped()), Math.min(p2.getXMapped(), p3.getXMapped()));
            final double maxX = Math.max(Math.max(p0.getXMapped(), p1.getXMapped()), Math.max(p2.getXMapped(), p3.getXMapped()));
            final double minY = Math.min(Math.min(p0.getYMapped(), p1.getYMapped()), Math.min(p2.getYMapped(), p3.getYMapped()));
            final double maxY = Math.max(Math.max(p0.getYMapped(), p1.getYMapped()), Math.max(p2.getYMapped(), p3.getYMapped()));
            final double minZ = Math.min(Math.min(p0.getZMapped(), p1.getZMapped()), Math.min(p2.getZMapped(), p3.getZMapped()));
            final double maxZ = Math.max(Math.max(p0.getZMapped(), p1.getZMapped()), Math.max(p2.getZMapped(), p3.getZMapped()));
            final int x0 = (int) Math.floor(minX - 1.0D);
            final int x1 = (int) Math.floor(maxX + 1.0D);
            final int y0 = (int) Math.floor(minY - 2.0D);
            final int y1 = (int) Math.floor(maxY + 2.0D);
            final int z0 = (int) Math.floor(minZ - 1.0D);
            final int z1 = (int) Math.floor(maxZ + 1.0D);
            // 【1.46.1204 修订】车门 doorway 盒在车体模型局部坐标里偏向车的某一侧（左/右）。
            // 扫到的载体格必须和这扇门在同一侧，否则对向站台 / 旁边另一串门的载体也会被判成「可以开门」，
            // 列车停靠弯曲站台时就会两侧车门一起开。
            final double localCenterX = (box.getMinXMapped() + box.getMaxXMapped()) * 0.5D;
            // 旧式（模型里没定义 doorway 部件）的兜底 doorway 盒横跨整个车宽，左右两侧共用同一个盒，
            // 本身无法区分侧别，保持原样（这种车在 MTR 原版站台上也是两侧一起开）。
            final boolean sided = Math.abs(localCenterX) > 0.05D
                    && box.getMaxXMapped() - box.getMinXMapped() < 1.0D;
            final double sideSign = localCenterX < 0.0D ? -1.0D : 1.0D;
            double lateralX = 1.0D;
            double lateralZ = 0.0D;
            if (sided) {
                // 模型局部 +X 经同一套 rotateX/rotateY 变换到世界后的水平方向
                final Vector3d origin = transform(0.0D, 0.0D, 0.0D, pitch, yaw, positionAndRotation);
                final Vector3d xAxis = transform(1.0D, 0.0D, 0.0D, pitch, yaw, positionAndRotation);
                double lx = xAxis.getXMapped() - origin.getXMapped();
                double lz = xAxis.getZMapped() - origin.getZMapped();
                double len = Math.hypot(lx, lz);
                if (len > 1.0E-6D) {
                    lateralX = lx / len;
                    lateralZ = lz / len;
                }
            }
            final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            for (int bx = x0; bx <= x1; bx++) {
                for (int by = y0; by <= y1; by++) {
                    for (int bz = z0; bz <= z1; bz++) {
                        if (sided) {
                            final double ox = bx + 0.5D - positionAndRotation.position.x;
                            final double oz = bz + 0.5D - positionAndRotation.position.z;
                            if ((ox * lateralX + oz * lateralZ) * sideSign <= 0.0D) {
                                continue;
                            }
                        }
                        cursor.set(bx, by, bz);
                        final BlockState state = level.getBlockState(cursor);
                        if (PsdCurveCarrierBlock.isCarrier(state)) {
                            cir.setReturnValue(Boolean.TRUE);
                            return;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Vector3d transform(double x, double y, double z, double pitch, double yaw,
                                      PositionAndRotation positionAndRotation) {
        return new Vector3d(x, y, z)
                .rotateX((float) pitch)
                .rotateY((float) yaw)
                .add(positionAndRotation.position.x, positionAndRotation.position.y, positionAndRotation.position.z);
    }
}
