package smooth.lift.psdcurve;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * 【1.43.1204】弯曲屏蔽门 + 弯曲站台的碰撞/选中形状：按 1/16 格栅格化成小 AABB。
 * 门打开（开合度 &gt; 0）时该门模块不提供碰撞——照原版屏蔽门的规则；站台始终有碰撞。
 */
public final class PsdCurveShapes {

    /** 客户端同步下来的门串（由客户端网络包写入）；服务端不用。 */
    public static final List<PsdCurveRun> CLIENT_RUNS = new ArrayList<>();

    /** 客户端设置的开门查询：runId + 模块下标 → 是否已打开。 */
    public static volatile OpenQuery openQuery = (runId, moduleIndex) -> false;

    public interface OpenQuery {
        boolean isOpen(long runId, int moduleIndex);
    }

    private static final class Entry {
        VoxelShape closed;
        List<long[]> hits = new ArrayList<>();       // {runId, moduleIndex}
        List<Long> doorRunIds = new ArrayList<>();
        List<Integer> doorHits = new ArrayList<>();
        float[][] platformMask; // 0=无站台；0.5=下半砖；1=整格/倒楼梯站台
        boolean hasPlatform;
        /** 门打开时的形状缓存：按各门 hit 的开合位掩码缓存（上限 32 种组合，防极端开关组合无限增长）。 */
        final Map<Long, VoxelShape> openShapes = new HashMap<>();
    }

    /** 分维度缓存：避免不同维度同一坐标共用一个 Entry 串碰撞形状。 */
    private static final Map<ResourceLocation, Map<Long, Entry>> CACHE = new HashMap<>();

    private PsdCurveShapes() {
    }

    public static void invalidate() {
        synchronized (CACHE) {
            CACHE.clear();
        }
    }

    /** 某个方块位置上的碰撞/选中形状。 */
    public static VoxelShape collisionShape(BlockGetter access, BlockPos pos) {
        if (!(access instanceof Level level)) {
            return Shapes.empty();
        }
        final ResourceLocation dimLoc = level.dimension().location();
        final long key = pos.asLong();
        Entry entry;
        synchronized (CACHE) {
            Map<Long, Entry> byPos = CACHE.get(dimLoc);
            entry = byPos == null ? null : byPos.get(key);
        }
        if (entry == null) {
            List<PsdCurveRun> runs = runsOf(level);
            if (runs.isEmpty()) {
                return Shapes.empty();
            }
            entry = buildEntry(level, runs, pos);
            if (entry == null) {
                return Shapes.empty();
            }
            synchronized (CACHE) {
                Map<Long, Entry> byPos = CACHE.computeIfAbsent(dimLoc, k -> new HashMap<>());
                byPos.put(key, entry);
            }
        }
        boolean anyOpenDoor = false;
        for (int i = 0; i < entry.doorHits.size(); i++) {
            if (openQuery.isOpen(entry.doorRunIds.get(i), entry.doorHits.get(i))) {
                anyOpenDoor = true;
                break;
            }
        }
        if (!anyOpenDoor) {
            return entry.closed;
        }
        // 门开着时按开合掩码复用已合并好的 VoxelShape，避免每次物理碰撞查询都做 256 子格 Shapes.or 合并。
        if (entry.doorHits.size() < 62) {
            long mask = 0L;
            for (int i = 0; i < entry.doorHits.size(); i++) {
                if (openQuery.isOpen(entry.doorRunIds.get(i), entry.doorHits.get(i))) {
                    mask |= (1L << i);
                }
            }
            synchronized (entry) {
                VoxelShape cached = entry.openShapes.get(mask);
                if (cached != null) {
                    return cached;
                }
            }
            List<PsdCurveRun> openRuns = runsOf(level);
            if (openRuns.isEmpty()) {
                return entry.closed;
            }
            VoxelShape built = buildShape(openRuns, entry.hits, entry.platformMask, pos, true);
            synchronized (entry) {
                if (entry.openShapes.size() >= 32) {
                    entry.openShapes.clear();
                }
                entry.openShapes.put(mask, built);
            }
            return built;
        }
        List<PsdCurveRun> openRuns = runsOf(level);
        if (openRuns.isEmpty()) {
            return entry.closed;
        }
        return buildShape(openRuns, entry.hits, entry.platformMask, pos, true);
    }

    private static List<PsdCurveRun> runsOf(Level level) {
        if (level.isClientSide) {
            return CLIENT_RUNS;
        }
        try {
            if (level.getServer() != null) {
                return PsdCurveData.get(level.getServer()).runs;
            }
        } catch (Throwable ignored) {
        }
        return CLIENT_RUNS;
    }

    private static Entry buildEntry(Level level, List<PsdCurveRun> runs, BlockPos pos) {
        final String dim = level.dimension().location().toString();
        final int bx = pos.getX();
        final int by = pos.getY();
        final int bz = pos.getZ();
        final int r = PsdCurveLayout.RASTER;
        Entry e = new Entry();
        for (PsdCurveRun run : runs) {
            if (!run.dimension.equals(dim)) {
                continue;
            }
            for (int i = 0; i < run.modules.size(); i++) {
                PsdCurveRun.Module m = run.modules.get(i);
                final float moduleHeight = m.height(run.preset.cornerStyle);
                // 分离吊板形态：下方墙体隐藏。按实际顶板起点判断，兼容半砖门底 Y+0.5 和跨格顶板。
                final boolean hiddenLowerWall = run.beamForm && moduleHeight > 2.0F && by + 1.0D <= m.y + 2.0D + 1.0E-6D;
                if (!hiddenLowerWall && by >= Math.floor(m.y - 1.0E-4D) && by < m.y + moduleHeight - 1.0E-4D
                        && PsdCurveLayout.rasterHit(m, bx, bz)) {
                    e.hits.add(new long[]{run.id, i});
                    if (m.kind == PsdCurveRun.KIND_DOOR) {
                        // buildShape 只移除实际门扇高度，顶部吊板仍保留；门底在半路时也按实际 Y 切分。
                        e.doorRunIds.add(run.id);
                        e.doorHits.add(i);
                    }
                }
                // 尾端插入站台内部的转角玻璃（PSD 全高 2 格 / APG 半高 1.5 格）的碰撞/选中
                final double cornerH = PsdCurveLayout.cornerReturnHeight(run.preset.cornerStyle);
                if (!run.beamForm && run.preset.cornerStyle != PsdCurvePreset.TYPE_NONE && m.kind == PsdCurveRun.KIND_END
                        && by >= Math.floor(m.y - 1.0E-4D) && by < m.y + cornerH - 1.0E-4D
                        && PsdCurveLayout.cornerReturnRasterHit(m, PsdCurveLayout.cornerReturnIsStart(m), bx, bz)) {
                    // 负数下标编码：-(moduleIndex+1)，buildShape 里识别为尾端回折玻璃
                    e.hits.add(new long[]{run.id, -(i + 1L)});
                }
            }
            if (!run.platformStrip.isEmpty()) {
                // 站台带顶面可能因「上下偏移」落在任意小数高度：先取顶面所在方块层，再按实际小数部分做碰撞高度。
                final float topY = run.platformStrip.get(0).y;
                int platformY = (int) Math.floor(topY - 1.0E-4F);
                if (by == platformY && e.platformMask == null) {
                    e.platformMask = new float[r][r];
                }
                if (by == platformY && e.platformMask != null) {
                    final double half = 0.5D + 0.01D;
                    // 【性能】按格预筛站台带候选线段，256 个子格复用同一份候选，不再每个子格全量扫整条折线。
                    final int[] platformSegs = PsdCurveLayout.stripSegmentsNear(run.platformStrip, half, bx, bz);
                    final float platformHeight = (float) Math.max(0.0625D, topY - platformY);
                    if (platformSegs != null) {
                        for (int i = 0; i < r; i++) {
                            double px = bx + (i + 0.5D) / r;
                            for (int j = 0; j < r; j++) {
                                if (e.platformMask[i][j] >= platformHeight) {
                                    continue;
                                }
                                double pz = bz + (j + 0.5D) / r;
                                if (PsdCurveLayout.stripContains(run.platformStrip, platformSegs, half, px, pz)) {
                                    e.platformMask[i][j] = Math.max(e.platformMask[i][j], platformHeight);
                                    e.hasPlatform = true;
                                }
                            }
                        }
                    }
                }
            }
        }
        if (e.hits.isEmpty() && !e.hasPlatform) {
            return null;
        }
        e.closed = buildShape(runs, e.hits, e.platformMask, pos, false);
        return e;
    }

    private static VoxelShape buildShape(List<PsdCurveRun> runs, List<long[]> hits, float[][] platformMask,
                                         BlockPos pos, boolean skipOpenDoors) {
        final int bx = pos.getX();
        final int by = pos.getY();
        final int bz = pos.getZ();
        final int r = PsdCurveLayout.RASTER;
        VoxelShape shape = Shapes.empty();
        // 【性能】hits 对应的 run 只解析一次，避免 256 个子格 × 每条 hit 重复线性 findRun。
        final PsdCurveRun[] hitRuns = new PsdCurveRun[hits.size()];
        final boolean[] openByHit = new boolean[hits.size()];
        for (int h = 0; h < hits.size(); h++) {
            hitRuns[h] = findRun(runs, hits.get(h)[0]);
            int code = (int) hits.get(h)[1];
            if (skipOpenDoors && code >= 0 && hitRuns[h] != null
                    && code < hitRuns[h].modules.size()
                    && hitRuns[h].modules.get(code).kind == PsdCurveRun.KIND_DOOR) {
                // 开门判定每 hit 只做一次，不再放进 256 子格内层循环重复调用 openQuery。
                openByHit[h] = openQuery.isOpen(hitRuns[h].id, code);
            }
        }
        for (int i = 0; i < r; i++) {
            for (int j = 0; j < r; j++) {
                final double px = bx + (i + 0.5D) / r;
                final double pz = bz + (j + 0.5D) / r;
                double y0 = 2.0D;
                double y1 = -1.0D;
                if (platformMask != null && platformMask[i][j] > 0.0F) {
                    y0 = 0.0D;
                    y1 = platformMask[i][j];
                }
                for (int h = 0; h < hits.size(); h++) {
                    long[] hit = hits.get(h);
                    PsdCurveRun run = hitRuns[h];
                    if (run == null) {
                        continue;
                    }
                    int idxCode = (int) hit[1];
                    if (idxCode < 0) {
                        // APG 插入站台的转角玻璃：高 1.5 格，不随门开合消失
                        int endIdx = -idxCode - 1;
                        if (endIdx < 0 || endIdx >= run.modules.size()) {
                            continue;
                        }
                        PsdCurveRun.Module end = run.modules.get(endIdx);
                        if (run.preset.cornerStyle == PsdCurvePreset.TYPE_NONE || end.kind != PsdCurveRun.KIND_END) {
                            continue;
                        }
                        if (!PsdCurveLayout.cornerReturnContains(end, PsdCurveLayout.cornerReturnIsStart(end), px, pz)) {
                            continue;
                        }
                        final double cornerH = PsdCurveLayout.cornerReturnHeight(run.preset.cornerStyle);
                        double lo = Math.max(0.0D, end.y - by);
                        double hi = Math.min(1.0D, end.y + cornerH - by);
                        if (hi > lo) {
                            y0 = Math.min(y0, lo);
                            y1 = Math.max(y1, hi);
                        }
                        continue;
                    }
                    int idx = idxCode;
                    PsdCurveRun.Module m = run.modules.get(idx);
                    final float moduleHeight = m.height(run.preset.cornerStyle);
                    final boolean openDoor = openByHit[h];
                    if (!PsdCurveLayout.moduleContains(m, px, pz, m.width * 0.5D + 0.03D)) {
                        continue;
                    }
                    double lo = Math.max(0.0D, m.y - by);
                    double hi = Math.min(1.0D, m.y + moduleHeight - by);
                    if (openDoor) {
                        // 门扇实际高度：PSD=2，APG=1.5。开门只删除这一段；若同格还含吊板，保留门扇顶以上的形状。
                        final double leafTop = m.y + Math.min(2.0D, moduleHeight);
                        final double topLo = leafTop - by;
                        if (hi <= topLo + 1.0E-6D) {
                            continue;
                        }
                        lo = Math.max(lo, topLo);
                    }
                    // 分离吊板使用 MTR PERSISTENT 的顶部碰撞形状；按世界 Y 与每个方块求交，兼容半砖造成的跨格顶板。
                    if (run.beamForm && moduleHeight > 2.0F) {
                        lo = Math.max(lo, m.y + 2.0D + 7.5D / 16.0D - by);
                        hi = Math.min(hi, m.y + moduleHeight - by);
                    }
                    if (hi > lo) {
                        y0 = Math.min(y0, lo);
                        y1 = Math.max(y1, hi);
                    }
                }
                if (y1 > y0) {
                    shape = Shapes.or(shape, Shapes.box(
                            (double) i / r, y0, (double) j / r,
                            (double) (i + 1) / r, y1, (double) (j + 1) / r));
                }
            }
        }
        return shape;
    }

    private static PsdCurveRun findRun(List<PsdCurveRun> runs, long id) {
        for (PsdCurveRun run : runs) {
            if (run.id == id) {
                return run;
            }
        }
        return null;
    }
}