package smooth.lift.client.psdcurve;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.phys.Vec3;
import smooth.lift.client.PsdDoorTracker;
import smooth.lift.client.PsdToneSetupScreen;
import smooth.lift.psdcurve.PsdCurveNet;
import smooth.lift.psdcurve.PsdCurvePreset;
import smooth.lift.psdcurve.PsdCurveRun;
import smooth.lift.psdcurve.PsdCurveShapes;

/**
 * 【1.43.1204】弯曲屏蔽门的客户端镜像：同步下来的门串/预设、每扇门的开合动画、上报给提示音系统。
 */
public final class ClientPsdCurve {

    public static final List<PsdCurveRun> RUNS = new ArrayList<>();
    /** 【性能】runId → run 的哈希索引（随 {@link #RUNS} 在 clear/applyTag 同步维护），渲染器每帧按 id 查找不再线性扫 RUNS。 */
    private static final Map<Long, PsdCurveRun> RUN_BY_ID = new HashMap<>();
    public static PsdCurvePreset PRESET = new PsdCurvePreset();

    /** runId → 每个模块的开合度。 */
    private static final Map<Long, float[]> OPEN = new HashMap<>();

    private static final float OPEN_STEP = 0.03125F; // 50ms / 3200ms * 2

    private ClientPsdCurve() {
    }

    public static void clear() {
        RUNS.clear();
        RUN_BY_ID.clear();
        OPEN.clear();
        PsdCurveShapes.CLIENT_RUNS.clear();
        PsdCurveShapes.invalidate();
    }

    public static void applyTag(CompoundTag tag) {
        RUNS.clear();
        RUN_BY_ID.clear();
        OPEN.clear();
        if (tag != null) {
            PRESET = PsdCurvePreset.fromTag(tag.getCompound("Preset"));
            ListTag list = tag.getList("Runs", Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size(); i++) {
                try {
                    PsdCurveRun run = PsdCurveRun.fromTag(list.getCompound(i));
                    RUNS.add(run);
                    RUN_BY_ID.putIfAbsent(run.id, run);
                } catch (Throwable ignored) {
                }
            }
        }
        PsdCurveShapes.CLIENT_RUNS.clear();
        PsdCurveShapes.CLIENT_RUNS.addAll(RUNS);
        PsdCurveShapes.invalidate();
    }

    /** 【性能】O(1) 按 runId 取门串；等价于原来对 {@link #RUNS} 的线性查找（同 id 取第一个）。 */
    public static PsdCurveRun findRun(long runId) {
        return RUN_BY_ID.get(runId);
    }

    public static float[] openArray(long runId, int size) {
        return OPEN.computeIfAbsent(runId, k -> new float[size]);
    }

    public static float[] peekOpen(long runId) {
        return OPEN.get(runId);
    }

    public static boolean isDoorOpen(long runId, int moduleIndex) {
        float[] arr = OPEN.get(runId);
        return arr != null && moduleIndex >= 0 && moduleIndex < arr.length && arr[moduleIndex] >= 0.02F;
    }

    /**
     * 【1.43.1204】石斧右键弯曲屏蔽门：找到命中的那扇弯曲门，并用与提示音播放端一致的身份
     * （runKey / runAnchor / platformId）打开本模组的屏蔽门提示音设置界面。
     */
    public static boolean openToneSetup(BlockPos hitPos, Vec3 hitLoc) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return false;
        }
        final String dim = mc.level.dimension().location().toString();
        final Vec3 loc = hitLoc != null ? hitLoc : new Vec3(hitPos.getX() + 0.5D, hitPos.getY() + 0.5D, hitPos.getZ() + 0.5D);
        PsdCurveRun bestRun = null;
        PsdCurveRun.Module bestMod = null;
        double bestDist = Double.MAX_VALUE;
        for (PsdCurveRun run : RUNS) {
            if (!run.dimension.equals(dim)) {
                continue;
            }
            for (PsdCurveRun.Module m : run.modules) {
                if (m.kind != PsdCurveRun.KIND_DOOR) {
                    continue;
                }
                // 竖向：门底在 m.y，高 3 格（半高门也覆盖），略微放宽
                if (loc.y < m.y - 0.75D || loc.y > m.y + 3.75D) {
                    continue;
                }
                double dx = loc.x - m.x;
                double dz = loc.z - m.z;
                double d = Math.sqrt(dx * dx + dz * dz);
                if (d < bestDist) {
                    bestDist = d;
                    bestRun = run;
                    bestMod = m;
                }
            }
        }
        if (bestRun == null || bestMod == null || bestDist > 4.0D) {
            return false;
        }
        long platformId = PsdDoorTracker.curvePlatformId(bestMod.x, bestMod.y + 1.0F, bestMod.z);
        long runAnchor = bestRun.nodeA.asLong();
        long runKey = PsdDoorTracker.curveRunKey(platformId, runAnchor);
        mc.setScreen(new PsdToneSetupScreen(hitPos, runKey, runAnchor, platformId));
        return true;
    }

    /**
     * 【修订】石斧右键弯曲屏蔽门碰撞载体时的界面分流（按命中的实际模块判断，而不是「附近有没有门」）：
     * - 命中点在 APG / PSD 玻璃（或尾端转角玻璃）位置 → 打开弯曲屏蔽门预设编辑界面，
     *   编辑的是**这一条**弯曲屏蔽门（run）自己的预设（右下角按钮为「修改」，点一下立刻改这条的 preset）；
     * - 命中点在门的位置 → 仍走原来的屏蔽门提示音界面 {@link #openToneSetup}（MTR 屏蔽门 UI）。
     *
     * <p>命中点先用模块自己的局部坐标（切向 along / 法向 perp，站台侧为正）判定属于哪一节模块：
     * 墙面厚度带 perp∈[-0.35, 0.42]、高度在模块顶以内、沿墙在模块半宽 ±0.35 以内。</p>
     */
    public static boolean openCarrierSetup(BlockPos hitPos, Vec3 hitLoc) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return false;
        }
        ModuleHit moduleHit = findModuleHit(hitPos, hitLoc);
        if (moduleHit == null) {
            return false;
        }
        final PsdCurveRun hitRun = moduleHit.run;
        final PsdCurveRun.Module hit = moduleHit.module;
        if (hit.kind == PsdCurveRun.KIND_DOOR) {
            return openToneSetup(hitPos, hitLoc);
        }
        // 【修订】单独修改这一条弯曲屏蔽门（run）的预设：用这条 run 自己的 preset 初始化界面
        final PsdCurvePreset runPreset = hitRun.preset == null ? new PsdCurvePreset() : hitRun.preset.copy();
        mc.setScreen(new PsdCurvePresetScreen(runPreset, hitRun.id));
        return true;
    }

    /**
     * 【修订】MTR 刷子 / 原版剪刀右键弯曲屏蔽门（不是石斧）：
     * - 刷子：高屏蔽门任意位置，或 APG 玻璃任意位置 → ARROW_DIRECTION 循环，整条门串一起变；
     * - 剪刀：高屏蔽门任意位置 → 普通形态 ↔ MTR PERSISTENT 吊板形态，再点恢复。
     * 与 MTR 一样只改服务端状态并同步，不弹任何界面。
     */
    public static boolean usePsdTool(BlockPos hitPos, Vec3 hitLoc, boolean shears) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return false;
        }
        ModuleHit moduleHit = findModuleHit(hitPos, hitLoc);
        if (moduleHit == null) {
            return false;
        }
        final PsdCurveRun run = moduleHit.run;
        final PsdCurveRun.Module module = moduleHit.module;
        final boolean half = module.kind == PsdCurveRun.KIND_END
                ? run.preset.cornerStyle == PsdCurvePreset.TYPE_APG
                : PsdCurvePreset.isHalfHeight(module.style);
        if (shears) {
            if (half) {
                return false;
            }
            try {
                FriendlyByteBuf buf = PacketByteBufs.create();
                buf.writeLong(run.id);
                ClientPlayNetworking.send(PsdCurveNet.TOGGLE_BEAM_FORM_CHANNEL, buf);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
        if (half && module.kind != PsdCurveRun.KIND_GLASS) {
            return false;
        }
        cycleDirection(run.id);
        return true;
    }

    private static final class ModuleHit {
        final PsdCurveRun run;
        final PsdCurveRun.Module module;

        ModuleHit(PsdCurveRun run, PsdCurveRun.Module module) {
            this.run = run;
            this.module = module;
        }
    }

    /** 石斧 / 刷子 / 剪刀共用的精确模块命中测试。 */
    private static ModuleHit findModuleHit(BlockPos hitPos, Vec3 hitLoc) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return null;
        }
        final String dim = mc.level.dimension().location().toString();
        final Vec3 loc = hitLoc != null ? hitLoc : new Vec3(hitPos.getX() + 0.5D, hitPos.getY() + 0.5D, hitPos.getZ() + 0.5D);
        PsdCurveRun.Module hit = null;
        PsdCurveRun hitRun = null;
        double bestScore = Double.MAX_VALUE;
        for (PsdCurveRun run : RUNS) {
            if (!run.dimension.equals(dim)) {
                continue;
            }
            for (PsdCurveRun.Module m : run.modules) {
                final double hw = Math.max(0.5D, m.width * 0.5D);
                final double dx = loc.x - m.x;
                final double dz = loc.z - m.z;
                final double along = dx * m.tx + dz * m.tz;
                final double perp = -dx * m.tz + dz * m.tx;
                if (perp < -0.35D || perp > 0.42D) {
                    continue;
                }
                final double top = m.height(run.preset.cornerStyle);
                if (loc.y < m.y - 0.15D || loc.y > m.y + top + 0.15D) {
                    continue;
                }
                final double outAlong = Math.max(0.0D, Math.abs(along) - hw);
                if (outAlong > 0.35D) {
                    continue;
                }
                final double score = outAlong + Math.abs(perp - 0.15D) * 0.01D;
                if (score < bestScore) {
                    bestScore = score;
                    hit = m;
                    hitRun = run;
                }
            }
        }
        return hit == null || hitRun == null ? null : new ModuleHit(hitRun, hit);
    }

    /** 【修订】请求服务端把这条门串的线路图 / 方向牌方向循环 +1（MTR 刷子右键吊板的 ARROW_DIRECTION 循环）。 */
    private static void cycleDirection(long runId) {
        try {
            FriendlyByteBuf buf = PacketByteBufs.create();
            buf.writeLong(runId);
            ClientPlayNetworking.send(PsdCurveNet.CYCLE_DIRECTION_CHANNEL, buf);
        } catch (Throwable ignored) {
        }
    }

    /** 客户端 tick：根据列车车门状态推进曲线屏蔽门的开合度，并上报提示音系统。 */
    public static void tick(Minecraft client) {
        if (client.level == null) {
            return;
        }
        final String dim = client.level.dimension().location().toString();
        // 【修订】检测范围改成和 MTR RenderVehicleHelper.canOpenDoors 一样：按节车厢的实际车身盒判定，
        // 不是车的地方（相邻股道、超出行车范围的门）不会开门。
        List<double[]> boxes = new ArrayList<>(); // {minX, minY, minZ, maxX, maxY, maxZ, doorValue}
        try {
            collectVehicleBoxes(boxes);
        } catch (Throwable ignored) {
        }
        for (PsdCurveRun run : RUNS) {
            if (!run.dimension.equals(dim)) {
                continue;
            }
            float[] arr = openArray(run.id, run.modules.size());
            double anchorX = run.nodeA.getX() + 0.5D;
            double anchorY = run.nodeA.getY() + 0.5D;
            double anchorZ = run.nodeA.getZ() + 0.5D;
            for (int i = 0; i < run.modules.size(); i++) {
                PsdCurveRun.Module m = run.modules.get(i);
                float target = 0.0F;
                if (m.kind == PsdCurveRun.KIND_DOOR) {
                    for (double[] b : boxes) {
                        if (doorInVehicleBox(m, b)) {
                            final float want = (float) Math.min(1.0D, b[6]);
                            if (want > target) {
                                target = want;
                            }
                        }
                    }
                    float cur = arr[i];
                    if (cur < target) {
                        cur = Math.min(target, cur + OPEN_STEP);
                    } else if (cur > target) {
                        cur = Math.max(target, cur - OPEN_STEP);
                    }
                    arr[i] = cur;
                    try {
                        PsdDoorTracker.acceptCurveDoor(m.x, m.y + 1.0D, m.z, cur, anchorX, anchorY, anchorZ);
                    } catch (Throwable ignored) {
                    }
                } else if (m.kind == PsdCurveRun.KIND_GLASS || m.kind == PsdCurveRun.KIND_END) {
                    try {
                        PsdDoorTracker.acceptCurveWall(m.x, m.y + 1.0D, m.z, anchorX, anchorY, anchorZ);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    /**
     * 门模块是否落在车厢检测盒内。对齐 MTR RenderVehicleHelper.canOpenDoors：
     * 把车厢盒（车身足迹世界 AABB）向 X/Z 各外扩 1 格、向 Y 外扩 2 格，取整到方块格范围，
     * 范围内的屏蔽门方块才会被打开（±1 格 XZ、±2 格 Y 的方块格扫描）。
     */
    private static boolean doorInVehicleBox(PsdCurveRun.Module m, double[] b) {
        final int x0 = (int) Math.floor(b[0] - 1.0D);
        final int x1 = (int) Math.floor(b[3] + 1.0D);
        final int y0 = (int) Math.floor(b[1] - 2.0D);
        final int y1 = (int) Math.floor(b[4] + 2.0D);
        final int z0 = (int) Math.floor(b[2] - 1.0D);
        final int z1 = (int) Math.floor(b[5] + 1.0D);
        // 门的两片门扇分别占模块中心 ±0.5 格（与 drawDoorLeaf 的 leafX=±0.5 一致）：任一片的方块柱在范围内即开门
        final double leaf = 0.5D;
        for (int s = -1; s <= 1; s += 2) {
            final int bx = (int) Math.floor(m.x + m.tx * s * leaf);
            final int bz = (int) Math.floor(m.z + m.tz * s * leaf);
            final int by0 = (int) Math.floor(m.y);
            for (int by = by0; by <= by0 + 2; by++) {
                if (bx >= x0 && bx <= x1 && by >= y0 && by <= y1 && bz >= z0 && bz <= z1) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 读 MTR 客户端列车：按节生成「车身盒」（世界 AABB）+ 开门值。
     * 中心与航向用转向架平滑位置（同旧逻辑），长宽取 VehicleCar 的 length / width（取不到时用 12 × 2.6 兜底），
     * 再绕中心取四角的世界 AABB —— 后续由 {@link #doorInVehicleBox} 按 MTR canOpenDoors 的 ±1 格 XZ、±2 格 Y 规则扫描。
     */
    private static void collectVehicleBoxes(List<double[]> out) {
        org.mtr.mod.client.MinecraftClientData data = org.mtr.mod.client.MinecraftClientData.getInstance();
        if (data == null) {
            return;
        }
        for (org.mtr.mod.data.VehicleExtension v : data.vehicles) {
            double dv;
            try {
                dv = v.persistentVehicleData.getDoorValue();
            } catch (Throwable t) {
                continue;
            }
            if (dv <= 0.001D) {
                continue;
            }
            // 与 MTR RenderVehicles 一致：传给 canOpenDoors 的开门值是 max(0, doorValue * 2)
            final double door = Math.max(0.0D, Math.min(1.0D, dv * 2.0D));
            if (door <= 0.0D) {
                continue;
            }
            var cars = v.getSmoothedVehicleCarsAndPositions(50L);
            for (var carPair : cars) {
                var positions = carPair.right();
                if (positions == null || positions.isEmpty()) {
                    continue;
                }
                double carLength = 12.0D;
                double carWidth = 2.6D;
                try {
                    carLength = carPair.left().getLength();
                    carWidth = carPair.left().getWidth();
                } catch (Throwable ignored) {
                }
                if (carLength <= 0.5D) {
                    carLength = 12.0D;
                }
                if (carWidth <= 0.5D) {
                    carWidth = 2.6D;
                }
                // getSmoothedVehicleCarsAndPositions 每节车返回的是 1~2 个「转向架」左右轨点对，
                // 用首尾转向架中点还原车身中心线（与旧逻辑一致）。
                org.mtr.core.tool.Vector firstL = positions.get(0).left();
                org.mtr.core.tool.Vector firstR = positions.get(0).right();
                double ax = (firstL.x() + firstR.x()) * 0.5D;
                double az = (firstL.z() + firstR.z()) * 0.5D;
                double cx;
                double cz;
                double ux;
                double uz;
                if (positions.size() >= 2) {
                    var last = positions.get(positions.size() - 1);
                    org.mtr.core.tool.Vector lastL = last.left();
                    org.mtr.core.tool.Vector lastR = last.right();
                    double bx = (lastL.x() + lastR.x()) * 0.5D;
                    double bz = (lastL.z() + lastR.z()) * 0.5D;
                    cx = (ax + bx) * 0.5D;
                    cz = (az + bz) * 0.5D;
                    double dx = bx - ax;
                    double dz = bz - az;
                    double d = Math.hypot(dx, dz);
                    if (d > 1.0E-6D) {
                        ux = dx / d;
                        uz = dz / d;
                    } else {
                        ux = 1.0D;
                        uz = 0.0D;
                    }
                } else {
                    // 单转向架车：用左右轨连线（横断面）的垂直方向当车长方向
                    cx = ax;
                    cz = az;
                    double dx = firstR.x() - firstL.x();
                    double dz = firstR.z() - firstL.z();
                    double d = Math.hypot(dx, dz);
                    if (d > 1.0E-6D) {
                        ux = -dz / d;
                        uz = dx / d;
                    } else {
                        ux = 1.0D;
                        uz = 0.0D;
                    }
                }
                final double halfLen = carLength * 0.5D;
                final double halfW = carWidth * 0.5D;
                final double px = -uz;
                final double pz = ux;
                double minX = Double.MAX_VALUE;
                double maxX = -Double.MAX_VALUE;
                double minZ = Double.MAX_VALUE;
                double maxZ = -Double.MAX_VALUE;
                for (int si = -1; si <= 1; si += 2) {
                    for (int wi = -1; wi <= 1; wi += 2) {
                        final double wx = cx + ux * si * halfLen + px * wi * halfW;
                        final double wz = cz + uz * si * halfLen + pz * wi * halfW;
                        minX = Math.min(minX, wx);
                        maxX = Math.max(maxX, wx);
                        minZ = Math.min(minZ, wz);
                        maxZ = Math.max(maxZ, wz);
                    }
                }
                double cy = 0.0D;
                int yn = 0;
                for (var pair : positions) {
                    cy += (pair.left().y() + pair.right().y()) * 0.5D;
                    yn++;
                }
                if (yn > 0) {
                    cy /= yn;
                }
                // 车身盒竖向范围（车底以下 0.5 ~ 车顶以上约 3 格），±2 格外扩在 doorInVehicleBox 里做
                out.add(new double[]{minX, cy - 0.5D, minZ, maxX, cy + 3.0D, maxZ, door});
            }
        }
    }
}