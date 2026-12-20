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
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import smooth.lift.client.PsdDoorTracker;
import smooth.lift.psdcurve.PsdCurveCarrierBlock;
import smooth.lift.psdcurve.PsdCurveCarrierBlockEntity;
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
        PsdRouteMap.clear();
        PsdCurveShapes.CLIENT_RUNS.clear();
        PsdCurveShapes.invalidate();
    }

    public static void applyTag(CompoundTag tag) {
        RUNS.clear();
        RUN_BY_ID.clear();
        OPEN.clear();
        PsdRouteMap.clear();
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

    /**
     * 【修订】删除器右键曲线屏蔽门：弹出与 MTR 仪表板「删除线路」相同样式的确认弹窗
     * （直接复用 MTR 的 {@code DeleteConfirmationScreen}：标题 + 是/否按钮，文案"确定要删除弯曲屏蔽门吗？"）。
     * 点击「是」才把 runId 发给服务端删除；点「否」/Esc 直接关闭。
     * 返回 false 表示命中的不是带 runId 的载体方块（交回原流程）。
     */
    public static boolean openDeleteConfirm(net.minecraft.world.level.Level level, BlockPos pos) {
        return openDeleteConfirm(level, pos, null);
    }

    /**
     * 【修订】删除器右键弯曲屏蔽门：只有真正指到站台 / 屏蔽门 / 屏蔽玻璃 / 转角玻璃时才触发。
     * 先取命中方块自己的 runId；取不到时用视线射线与这些部件的几何体求交，
     * 且交点必须在命中方块之前（或与之几乎重合），所以右键空气、右键屏蔽门后面的墙都不会触发。
     */
    public static boolean openDeleteConfirm(net.minecraft.world.level.Level level, BlockPos pos, Vec3 hitLoc) {
        if (level == null) {
            return false;
        }
        try {
            long runId = carrierRunId(level, pos);
            if (runId < 0L) {
                final Minecraft mc = Minecraft.getInstance();
                if (mc.player == null || mc.level == null) {
                    return false;
                }
                double maxDist = 6.0D;
                if (hitLoc != null) {
                    maxDist = Math.min(6.5D, mc.gameRenderer.getMainCamera().getPosition().distanceTo(hitLoc) + 0.6D);
                }
                final PsdCurveRun aimed = findRunAlongRay(maxDist);
                if (aimed == null) {
                    return false;
                }
                runId = aimed.id;
            }
            return showDeleteScreen(runId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** /wqpbm clear：打开「删除当前维度全部弯曲屏蔽门」确认弹窗，确认后发包给服务端。 */
    public static void openClearConfirm(String dimension) {
        try {
            final org.mtr.mod.screen.DeleteConfirmationScreen screen =
                    new org.mtr.mod.screen.DeleteConfirmationScreen(
                            () -> {
                                try {
                                    final FriendlyByteBuf buf = PacketByteBufs.create();
                                    buf.writeUtf(dimension == null ? "" : dimension);
                                    ClientPlayNetworking.send(PsdCurveNet.CLEAR_DIMENSION_CHANNEL, buf);
                                } catch (Throwable ignored) {
                                }
                            },
                            org.mtr.mod.data.IGui.formatStationName("删除当前维度全部弯曲屏蔽门"),
                            null);
            Minecraft.getInstance().setScreen(screen);
        } catch (Throwable ignored) {
        }
    }

    private static boolean showDeleteScreen(long id) {
        try {
            final org.mtr.mod.screen.DeleteConfirmationScreen screen =
                    new org.mtr.mod.screen.DeleteConfirmationScreen(
                            () -> {
                                try {
                                    final FriendlyByteBuf buf = PacketByteBufs.create();
                                    buf.writeLong(id);
                                    ClientPlayNetworking.send(PsdCurveNet.DELETE_RUN_CHANNEL, buf);
                                } catch (Throwable ignored) {
                                }
                            },
                            org.mtr.mod.data.IGui.formatStationName("弯曲屏蔽门"),
                            null);
            Minecraft.getInstance().setScreen(screen);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 视线射线与「站台 / 门 / 玻璃 / 转角玻璃」求交，返回最近的一串。
     * 只用于命中方块不是载体时的兜底，且调用方限制了射线长度（不超过命中方块 + 0.6 格）。
     */
    private static PsdCurveRun findRunAlongRay(double maxDist) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return null;
        }
        final String dim = mc.level.dimension().location().toString();
        // 用相机位置/朝向，保证第三人称下也和准星一致
        final var camera = mc.gameRenderer.getMainCamera();
        final Vec3 eye = camera.getPosition();
        final Vec3 dir = Vec3.directionFromRotation(camera.getXRot(), camera.getYRot());
        PsdCurveRun best = null;
        double bestT = Double.MAX_VALUE;
        for (PsdCurveRun run : RUNS) {
            if (!run.dimension.equals(dim)) {
                continue;
            }
            for (PsdCurveRun.Module m : run.modules) {
                final double hw = Math.max(0.5D, m.width * 0.5D) + 0.1D;
                final double ox = eye.x - m.x;
                final double oz = eye.z - m.z;
                final double oa = ox * m.tx + oz * m.tz;
                final double op = -ox * m.tz + oz * m.tx;
                final double oy = eye.y - m.y;
                final double da = dir.x * m.tx + dir.z * m.tz;
                final double dp = -dir.x * m.tz + dir.z * m.tx;
                final double dy = dir.y;
                final double top = m.height(run.preset.cornerStyle);
                // 屏蔽门 / 屏蔽玻璃的墙面
                double t = rayBox(oa, oy, op, da, dy, dp,
                        -hw, hw, 0.0D, top, -0.35D, 0.45D, maxDist);
                // 屏蔽玻璃转角：贴着模块端面、朝站台侧伸出 1 格的那块回折玻璃
                if (m.kind == PsdCurveRun.KIND_END && run.preset.cornerStyle != PsdCurvePreset.TYPE_NONE) {
                    for (int side = -1; side <= 1; side += 2) {
                        final double cx = side * 0.5D;
                        final double ct = rayBox(oa, oy, op, da, dy, dp,
                                cx - 0.18D, cx + 0.18D, 0.0D, top, -0.05D, 1.05D, maxDist);
                        if (!Double.isNaN(ct) && (Double.isNaN(t) || ct < t)) {
                            t = ct;
                        }
                    }
                }
                if (!Double.isNaN(t) && t < bestT) {
                    bestT = t;
                    best = run;
                }
            }
            // 站台带：只认顶面，且交点必须落在带中心线半宽以内
            final List<PsdCurveRun.PlatformPoint> strip = run.platformStrip;
            if (strip.size() >= 2 && Math.abs(dir.y) > 1.0E-6D) {
                final double topY = strip.get(0).y;
                final double t = (topY - eye.y) / dir.y;
                if (t >= 0.0D && t <= maxDist) {
                    final Vec3 p = eye.add(dir.scale(t));
                    final double half = Math.max(0.5D, run.platformWidth * 0.5D) + 0.06D;
                    double nearest = Double.MAX_VALUE;
                    for (int i = 0; i + 1 < strip.size(); i++) {
                        nearest = Math.min(nearest, distanceToSegment(p, strip.get(i), strip.get(i + 1)));
                    }
                    if (nearest <= half && t < bestT) {
                        bestT = t;
                        best = run;
                    }
                }
            }
        }
        return best;
    }

    /** 射线与轴对齐盒求交，返回进入距离；无交点返回 NaN。 */
    private static double rayBox(double ox, double oy, double oz,
                                 double dx, double dy, double dz,
                                 double minX, double maxX, double minY, double maxY,
                                 double minZ, double maxZ, double maxT) {
        double tmin = 0.0D;
        double tmax = maxT;
        final double[] t = new double[2];
        if (!slab(ox, dx, minX, maxX, t)) {
            return Double.NaN;
        }
        tmin = Math.max(tmin, t[0]);
        tmax = Math.min(tmax, t[1]);
        if (tmin > tmax) {
            return Double.NaN;
        }
        if (!slab(oy, dy, minY, maxY, t)) {
            return Double.NaN;
        }
        tmin = Math.max(tmin, t[0]);
        tmax = Math.min(tmax, t[1]);
        if (tmin > tmax) {
            return Double.NaN;
        }
        if (!slab(oz, dz, minZ, maxZ, t)) {
            return Double.NaN;
        }
        tmin = Math.max(tmin, t[0]);
        tmax = Math.min(tmax, t[1]);
        return tmin <= tmax ? tmin : Double.NaN;
    }

    private static boolean slab(double o, double d, double lo, double hi, double[] out) {
        if (Math.abs(d) < 1.0E-9D) {
            if (o < lo || o > hi) {
                return false;
            }
            out[0] = -Double.MAX_VALUE;
            out[1] = Double.MAX_VALUE;
            return true;
        }
        double t1 = (lo - o) / d;
        double t2 = (hi - o) / d;
        if (t1 > t2) {
            final double tmp = t1;
            t1 = t2;
            t2 = tmp;
        }
        out[0] = t1;
        out[1] = t2;
        return true;
    }

    /** 命中方块是弯曲屏蔽门载体时返回它的 runId，否则 -1。 */
    private static long carrierRunId(net.minecraft.world.level.Level level, BlockPos pos) {
        if (pos == null || !PsdCurveCarrierBlock.isCarrier(level.getBlockState(pos))) {
            return -1L;
        }
        final BlockEntity be = level.getBlockEntity(pos);
        return be instanceof PsdCurveCarrierBlockEntity carrier ? carrier.runId : -1L;
    }

    /** 点到站台带中心线段的水平距离（删除器射线兜底用）。 */
    private static double distanceToSegment(Vec3 p, PsdCurveRun.PlatformPoint a, PsdCurveRun.PlatformPoint b) {
        final double abx = b.x - a.x;
        final double abz = b.z - a.z;
        final double apx = p.x - a.x;
        final double apz = p.z - a.z;
        final double len2 = abx * abx + abz * abz;
        final double t = len2 <= 1.0E-9D ? 0.0D : Math.max(0.0D, Math.min(1.0D, (apx * abx + apz * abz) / len2));
        final double dx = p.x - (a.x + abx * t);
        final double dz = p.z - (a.z + abz * t);
        return Math.hypot(dx, dz);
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
        List<VehicleCarBox> boxes = new ArrayList<>();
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
            final double wallOffset = Math.max(0.5D, run.preset.offset - 0.5D);
            for (int i = 0; i < run.modules.size(); i++) {
                PsdCurveRun.Module m = run.modules.get(i);
                float target = 0.0F;
                if (m.kind == PsdCurveRun.KIND_DOOR) {
                    for (VehicleCarBox b : boxes) {
                        if (b.coversDoor(m, wallOffset)) {
                            final float want = (float) Math.min(1.0D, b.door);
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
     * 一节车厢的朝向几何：中心、车长方向/横向单位向量、半长半宽、车门开度。
     * 弯曲屏蔽门不能用世界 AABB 的「距离」判断：斜向停靠时轴对齐包围盒会膨胀成一个十几格见方的大方块，
     * 把对向站台、甚至线路另一侧的门也包进去，导致远处门误开。这里改成按车体局部坐标的精确矩形判定。
     */
    private static final class VehicleCarBox {
        final double cx;
        final double cz;
        final double ux;
        final double uz;
        final double px;
        final double pz;
        final double halfLen;
        final double halfW;
        final double cy;
        final double door;

        VehicleCarBox(double cx, double cz, double ux, double uz,
                      double halfLen, double halfW, double cy, double door) {
            this.cx = cx;
            this.cz = cz;
            this.ux = ux;
            this.uz = uz;
            this.px = -uz;
            this.pz = ux;
            this.halfLen = halfLen;
            this.halfW = halfW;
            this.cy = cy;
            this.door = door;
        }

        /**
         * 这扇弯曲屏蔽门是否与这节车厢相邻且列车就在门的轨道侧（不能只靠直线距离）：
         * 1) 竖向：门模块高度范围与车身高度范围有交集（同旧规则）；
         * 2) 走向：门墙与车体走向大致平行（余弦 ≥ 0.25），排除横向/垂直方向的其它墙；
         * 3) 沿线路：门模块中心沿车长投影落在车身长度内（含门模块半宽与 0.5 格容差）；
         * 4) 横向：门模块中心到车体中线的横向距离不超过车侧间距（半车宽 + 1 格，轨道外移更大时按门墙位置放宽）；
         * 5) 侧别：车体中心必须位于这扇门墙的轨道侧（门墙局部 +Z 是站台侧）。
         */
        boolean coversDoor(PsdCurveRun.Module m, double wallOffset) {
            final int by0 = (int) Math.floor(m.y);
            if (by0 > (int) Math.floor(cy + 5.0D) || by0 + 2 < (int) Math.floor(cy - 2.5D)) {
                return false;
            }
            final double align = Math.abs(m.tx * ux + m.tz * uz);
            if (align < 0.25D) {
                return false;
            }
            final double dx = m.x - cx;
            final double dz = m.z - cz;
            final double along = dx * ux + dz * uz;
            if (Math.abs(along) > halfLen + m.width * 0.5 + 0.5D) {
                return false;
            }
            final double lat = dx * px + dz * pz;
            final double sideReach = Math.max(halfW + 1.0D, wallOffset + 0.5D);
            if (Math.abs(lat) > sideReach) {
                return false;
            }
            // 门墙局部 +Z（站台侧）法向 n = (-tz, tx)：车体中心必须在墙的轨道侧（点积为负）
            final double nx = -m.tz;
            final double nz = m.tx;
            return (cx - m.x) * nx + (cz - m.z) * nz < 0.0D;
        }
    }

    /**
     * 读 MTR 客户端列车：按节生成带朝向的车厢几何 + 开门值。
     * 中心与航向用转向架平滑位置（同旧逻辑），长宽取 VehicleCar 的 length / width（取不到时用 12 × 2.6 兜底）。
     */
    private static void collectVehicleBoxes(List<VehicleCarBox> out) {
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
                double cy = 0.0D;
                int yn = 0;
                for (var pair : positions) {
                    cy += (pair.left().y() + pair.right().y()) * 0.5D;
                    yn++;
                }
                if (yn > 0) {
                    cy /= yn;
                }
                out.add(new VehicleCarBox(cx, cz, ux, uz, carLength * 0.5D, carWidth * 0.5D, cy, door));
            }
        }
    }
}
