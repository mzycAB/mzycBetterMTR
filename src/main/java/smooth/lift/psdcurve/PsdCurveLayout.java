package smooth.lift.psdcurve;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import net.minecraft.core.BlockPos;

/**
 * 【1.43.1204】纯几何布局：把轨道采样点（沿点击方向）转成偏移 2 格的屏蔽门模块、
 * 弯曲站台带、以及碰撞载体格（1/16 格栅格）。不依赖任何 MTR 类，服务端 / 客户端通用。
 */
public final class PsdCurveLayout {

    /** 门板厚度的一半（碰撞栅格判定用）。 */
    public static final double HALF_THICK = 0.12D;
    /** 碰撞栅格精度：每格 16 等分（1/16 格）。 */
    public static final int RASTER = 16;

    private PsdCurveLayout() {
    }

    /**
     * 应用前后偏移。采样顺序始终是第一次点击 A → 第二次点击 B，但语义上 B=前端/车头、A=后端/车尾。
     * frontOffset 作用于 B（s=L），backOffset 作用于 A（s=0）；负值向线路内部收，正值伸出对应节点。
     */
    public static List<Sample> applyEndOffsets(List<Sample> samples, double frontOffset, double backOffset) {
        if (samples == null || samples.size() < 2) {
            return samples == null ? new ArrayList<>() : samples;
        }
        if (Math.abs(frontOffset) < 1.0E-6D && Math.abs(backOffset) < 1.0E-6D) {
            return samples;
        }
        final int n = samples.size();
        final double[] cum = new double[n];
        for (int i = 1; i < n; i++) {
            Sample a = samples.get(i - 1);
            Sample b = samples.get(i);
            cum[i] = cum[i - 1] + Math.hypot(b.x - a.x, b.z - a.z);
        }
        final double len = cum[n - 1];
        // A=后端：backOffset 正数向外越过 A -> s 为负；负数向内收 -> s 为正
        final double sStart = -backOffset;
        // B=前端：frontOffset 正数向外越过 B -> s 大于原长；负数向内收
        final double sEnd = len + frontOffset;
        final List<Sample> out = new ArrayList<>();
        if (sEnd - sStart < 1.0E-3D) {
            return out;
        }
        final Sample first = samples.get(0);
        final Sample last = samples.get(n - 1);
        final int count = (int) Math.max(2L, Math.min(20000L, (long) Math.ceil((sEnd - sStart) / 0.25D) + 1L));
        for (int i = 0; i < count; i++) {
            double s = sStart + (sEnd - sStart) * i / (count - 1);
            if (s <= 1.0E-6D) {
                out.add(new Sample(first.x + first.tx * s, first.y, first.z + first.tz * s, first.tx, first.tz));
            } else if (s >= len - 1.0E-6D) {
                double d = s - len;
                out.add(new Sample(last.x + last.tx * d, last.y, last.z + last.tz * d, last.tx, last.tz));
            } else {
                int seg = 0;
                while (seg < n - 2 && cum[seg + 1] < s) {
                    seg++;
                }
                Sample a = samples.get(seg);
                Sample b = samples.get(seg + 1);
                double segLen = cum[seg + 1] - cum[seg];
                double f = segLen <= 1.0E-6D ? 0.0D : (s - cum[seg]) / segLen;
                double x = a.x + (b.x - a.x) * f;
                double y = a.y + (b.y - a.y) * f;
                double z = a.z + (b.z - a.z) * f;
                double tx = a.tx + (b.tx - a.tx) * f;
                double tz = a.tz + (b.tz - a.tz) * f;
                double tl = Math.hypot(tx, tz);
                if (tl < 1.0E-6D) {
                    tx = a.tx;
                    tz = a.tz;
                } else {
                    tx /= tl;
                    tz /= tl;
                }
                out.add(new Sample(x, y, z, tx, tz));
            }
        }
        return out;
    }

    public static final class Sample {
        public double x;
        public double y;
        public double z;
        /** 沿点击方向（s 增大方向）的切线，水平单位向量。 */
        public double tx;
        public double tz;

        public Sample(double x, double y, double z, double tx, double tz) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.tx = tx;
            this.tz = tz;
        }
    }

    public static final class Result {
        public final List<PsdCurveRun.Module> modules = new ArrayList<>();
        /** 碰撞载体格（门板格 + 弯曲站台格）。 */
        public final List<Long> carriers = new ArrayList<>();
        /** 弯曲站台带中心线（y = 站台顶面高度）。 */
        public final List<PsdCurveRun.PlatformPoint> platformStrip = new ArrayList<>();
        public float platformWidth = 1.0F;
    }

    /**
     * @param samples 由 MTR RailMath 采出的轨道中心线（按点击顺序 A→B；内部弧长沿 A→B，语义上 B 为前端/车头）
     * @param preset  预设
     */
    public static Result build(List<Sample> samples, PsdCurvePreset preset) {
        Result result = new Result();
        if (samples == null || samples.size() < 2) {
            return result;
        }
        final int n = samples.size();
        // 【修订】MTR 轨道中心坐标在方块中心（整数+0.5）；先按 +0.5 对齐方块边界，再按需求整体向铁轨方向内移 1 格。
        // 最终偏移线落在方块边界上，站台带正好占满整格且离铁轨更近一格。
        final double off = preset.offset - 0.5D;
        // 1) 偏移曲线（右侧法线 = (-tz, tx)）
        final double[] ox = new double[n];
        final double[] oy = new double[n];
        final double[] oz = new double[n];
        for (int i = 0; i < n; i++) {
            Sample s = samples.get(i);
            double nx = -s.tz;
            double nz = s.tx;
            ox[i] = s.x + nx * off;
            oy[i] = s.y;
            oz[i] = s.z + nz * off;
        }
        final double[] cum = new double[n];
        for (int i = 1; i < n; i++) {
            cum[i] = cum[i - 1] + Math.hypot(ox[i] - ox[i - 1], oz[i] - oz[i - 1]);
        }
        final double total = cum[n - 1];
        if (total < 1.5D) {
            return result;
        }
        // 【修订】可用总长改为「最接近 total 的整格数」：原来取 floor(total-0.5) 会少掉终点节点前一整格，
        // 导致明明还够一扇门却排不进去（日志里 119 格站台只排出 23 扇门）。取整后尾端模块正好占满
        // 终点节点前最后一格，与 0.5 相位对齐。
        final double ARC_PHASE = 0.5D;
        final double usableTotal = Math.max(0.0D, Math.round(total));
        final int platformY = (int) Math.floor(samples.get(0).y + 1.0E-4D);
        // 下半砖站台的顶面在 platformY+0.5；整格/倒楼梯站台仍在 platformY+1。上下偏移正=向上。
        final double baseY = platformY + preset.platformTopHeight() + PsdCurvePreset.clampOffset(preset.verticalOffset);
        final int carrierBaseY = (int) Math.floor(baseY + 1.0E-6D);
        // 站台带所在的方块层（可能因上下偏移跨到相邻层），碰撞高度按带顶面的实际小数部分算。
        final int platformCellY = (int) Math.floor(baseY - 1.0E-4D);
        // 左右偏移：正=向前端(B)，负=向后端(A)。模块与站台带都沿各自切线平移同样的格数。
        // v15：可用总长补回终点前一格后整串会整体向前多出一格，这里把基准整体往后回退 1 格，
        //      使「左/右偏移=0」回到原来的对齐位置（想再往前可用 +1）。
        final float longitudinal = (float) PsdCurvePreset.clampOffset(preset.longitudinalOffset) - 1.0F;

        // 2) 模块排布：端点选择 左/右/双/无（单侧端点也占 1 格）
        boolean cornerOn = preset.cornerStyle != PsdCurvePreset.TYPE_NONE;
        boolean hasStartEnd = cornerOn
                && (preset.endType == PsdCurvePreset.END_LEFT || preset.endType == PsdCurvePreset.END_BOTH);
        boolean hasFarEnd = cornerOn
                && (preset.endType == PsdCurvePreset.END_RIGHT || preset.endType == PsdCurvePreset.END_BOTH);
        double start = hasStartEnd ? 1.0D : 0.0D;
        double limit = usableTotal - (hasFarEnd ? 1.0D : 0.0D);
        if (limit - start < 2.0D) {
            hasStartEnd = false;
            hasFarEnd = false;
            start = 0.0D;
            limit = usableTotal;
        }
        final int doorType = preset.doorType;
        final int glassType = preset.glassType;
        final int place = PsdCurvePreset.clampPlacement(preset.glassPlacement);
        // 「玻璃位置」端部玻璃 = 正常格 glassGap 块。统一方向：B（采样终点）=前端/车头，A（采样起点）=后端/车尾。
        final int endGlassCount = Math.max(0, Math.min(32, preset.glassGap));
        boolean backGlass = hasStartEnd && glassType != PsdCurvePreset.TYPE_NONE && endGlassCount > 0
                && (place == PsdCurvePreset.PLACE_BACK || place == PsdCurvePreset.PLACE_BOTH);
        boolean frontGlass = hasFarEnd && glassType != PsdCurvePreset.TYPE_NONE && endGlassCount > 0
                && (place == PsdCurvePreset.PLACE_FRONT || place == PsdCurvePreset.PLACE_BOTH);
        double contentStart = start + (backGlass ? endGlassCount : 0.0D);
        double contentLimit = limit;
        if (contentLimit - contentStart < 0.0D) {
            frontGlass = false;
            backGlass = false;
            contentStart = start;
            contentLimit = limit;
        }
        // 槽位先只记 {kind, (占位)centerArc, width, style, special}，最后统一按 A→B 弧长顺序重排 centerArc
        final List<double[]> slots = new ArrayList<>();
        // 后端 A：在 A 转角与第一节内容之间铺 endGlassCount 格正常玻璃；双端时这部分几何与旧实现保持一致。
        if (backGlass) {
            for (int k = 0; k < endGlassCount; k++) {
                slots.add(new double[]{PsdCurveRun.KIND_GLASS, 0.0D, 1.0D, glassType, 0.0D});
            }
        }
        double pos = contentStart;
        if (doorType != PsdCurvePreset.TYPE_NONE && glassType != PsdCurvePreset.TYPE_NONE) {
            // 【修订】门 / 玻璃排布改为「两端都以门收尾」的对称排布：
            //   [后端(A)插入玻璃] 门 [门间玻璃间隔] 门 … 门 [前端(B)插入玻璃]
            // 「玻璃位置」只决定两端是否在转角与门之间插一段正常格玻璃，不再把循环末尾的普通间隔
            // 留在最后一扇门与前端转角之间（修「无 / 后端」时前端多出一段玻璃、以及前端余量错位的 bug）。
            // 门间间隔的「特殊格」序号从 B（前端）端起数：若选了前端插入玻璃，它占序号 0（普通格），
            // 门间间隔从序号 1 起；没有前端插入玻璃时门间间隔从序号 0 起（与「从 B 端数」标签一致）。
            final int normalGap = Math.max(0, preset.glassGap);
            final int specialEvery = Math.max(0, preset.glassSpecialEvery);
            final int specialGap = Math.max(0, preset.glassSpecialGap);
            final boolean hasGaps = normalGap > 0 || specialEvery > 0;
            double budget = contentLimit - contentStart - (frontGlass ? endGlassCount : 0.0D);
            if (frontGlass && budget < 2.0D - 1.0E-6D) {
                // 扣掉前端插入玻璃后连一扇门都放不下：退回不插前端玻璃
                frontGlass = false;
                budget = contentLimit - contentStart;
            }
            final int firstOrdinal = frontGlass ? 1 : 0;
            final List<int[]> gapsFromB = new ArrayList<>(); // {gapCount, special}
            int doorCount = 0;
            double used = 0.0D;
            if (budget + 1.0E-6D >= 2.0D) {
                doorCount = 1;
                used = 2.0D;
                while (true) {
                    final int ordinal = firstOrdinal + gapsFromB.size();
                    final boolean special = specialEvery > 0 && ordinal % (specialEvery + 1) == specialEvery;
                    final int gapCount = special ? specialGap : normalGap;
                    if (used + gapCount + 2.0D > budget + 1.0E-6D) {
                        break;
                    }
                    gapsFromB.add(new int[]{gapCount, special ? 1 : 0});
                    used += gapCount + 2.0D;
                    doorCount++;
                }
            }
            if (doorCount <= 0) {
                // 极短轨道：放不下一扇门时退化为普通玻璃填满（与旧行为一致）
                if (hasGaps) {
                    double p = contentStart;
                    while (p + 1.0D <= contentLimit + 1.0E-6D) {
                        slots.add(new double[]{PsdCurveRun.KIND_GLASS, 0.0D, 1.0D, glassType, 0.0D});
                        p += 1.0D;
                    }
                }
            } else {
                final int remainder = (int) Math.round(Math.max(0.0D, budget - used));
                // 【修订】长度余量全部铺在后端（A）转角与第一扇门之间。
                //   后端已有的端玻璃也一起算进“后端玻璃池”：池子够「一扇正常门 + 一段正常间隔」时，
                //   就把这一整段换成正常门/玻璃，剩下的才继续当后端玻璃 —— 否则会出现后端堆了很多玻璃、
                //   却少一扇门的情况。
                final int frontEndGlass = frontGlass ? endGlassCount : 0;
                final int gapStep = Math.max(0, normalGap) + 2;
                final int baseBack = backGlass ? endGlassCount : 0;
                final int pool = baseBack + remainder;
                final int extraDoors = gapStep > 0 ? pool / gapStep : 0;
                final int backGlassFinal = pool - extraDoors * gapStep;
                // 此时 slots 里只有后端基础玻璃，先清掉按最终数量重排
                slots.clear();
                for (int k = 0; k < backGlassFinal; k++) {
                    slots.add(new double[]{PsdCurveRun.KIND_GLASS, 0.0D, 1.0D, glassType, 0.0D});
                }
                for (int k = 0; k < extraDoors; k++) {
                    slots.add(new double[]{PsdCurveRun.KIND_DOOR, 0.0D, 2.0D, doorType, 0.0D});
                    for (int g = 0; g < normalGap; g++) {
                        slots.add(new double[]{PsdCurveRun.KIND_GLASS, 0.0D, 1.0D, glassType, 0.0D});
                    }
                }
                // A→B 写入：gapsFromB 下标 0 是 B 端第一段，倒序即 A→B。
                for (int k = gapsFromB.size() - 1; k >= 0; k--) {
                    slots.add(new double[]{PsdCurveRun.KIND_DOOR, 0.0D, 2.0D, doorType, 0.0D});
                    final int gapCount = gapsFromB.get(k)[0];
                    for (int g = 0; g < gapCount; g++) {
                        slots.add(new double[]{PsdCurveRun.KIND_GLASS, 0.0D, 1.0D, glassType,
                                gapsFromB.get(k)[1] != 0 ? 1.0D : 0.0D});
                    }
                }
                slots.add(new double[]{PsdCurveRun.KIND_DOOR, 0.0D, 2.0D, doorType, 0.0D});
                for (int k = 0; k < frontEndGlass; k++) {
                    slots.add(new double[]{PsdCurveRun.KIND_GLASS, 0.0D, 1.0D, glassType, 0.0D});
                }
            }
        } else if (doorType != PsdCurvePreset.TYPE_NONE) {
            while (pos + 2.0D <= contentLimit + 1.0E-6D) {
                slots.add(new double[]{PsdCurveRun.KIND_DOOR, 0.0D, 2.0D, doorType, 0.0D});
                pos += 2.0D;
            }
        } else if (glassType != PsdCurvePreset.TYPE_NONE) {
            while (pos + 1.0D <= contentLimit + 1.0E-6D) {
                slots.add(new double[]{PsdCurveRun.KIND_GLASS, 0.0D, 1.0D, glassType, 0.0D});
                pos += 1.0D;
            }
        }
        // 按 A→B 弧长顺序重排中心：从 A 端 start 起逐节累加宽度（保证首尾相接、无空洞无重叠）。
        // 必须从 start 而不是 contentStart：slots 最前面可能有后端(A)玻璃，占 [start, start+endGlassCount]；
        // 第一段门才从 contentStart = start+endGlassCount 开始。
        double arc = start;
        for (double[] slot : slots) {
            final double w = slot[2];
            slot[1] = arc + w * 0.5D;
            arc += w;
        }
        // 【修订】轨道长度不能被模块整除时，尾部会剩 <1 格余量；尾端模块紧贴最后一节内容模块（不留空洞）。
        double contentEnd = Math.max(start, arc);
        double endArc;
        final int contentModuleCount = slots.size();
        if (hasStartEnd) {
            // 起点端固定用 MTR 左尾端样式
            slots.add(new double[]{PsdCurveRun.KIND_END, 0.5D, 1.0D, PsdCurvePreset.END_LEFT});
        }
        if (hasFarEnd) {
            // 终点端紧贴最后一节内容模块，固定用 MTR 右尾端样式
            endArc = Math.min(usableTotal, contentEnd + 1.0D);
            final double farCenter = Math.max(0.5D, endArc - 0.5D);
            slots.add(new double[]{PsdCurveRun.KIND_END, farCenter, 1.0D, PsdCurvePreset.END_RIGHT});
        } else {
            endArc = Math.min(usableTotal, contentEnd);
        }
        for (double[] slot : slots) {
            double[] p = pointAt(cum, ox, oy, oz, slot[1] + ARC_PHASE);
            PsdCurveRun.Module module = new PsdCurveRun.Module(
                    (int) slot[0], (int) slot[3],
                    (float) p[0], (float) baseY, (float) p[2],
                    (float) p[3], (float) p[4], (float) slot[2]);
            if (slot.length > 4 && slot[4] > 0.5D) {
                module.special = true;
            }
            module.x += module.tx * longitudinal;
            module.z += module.tz * longitudinal;
            result.modules.add(module);
        }
        // 【v16】所有样式的门模块保持直板不随曲线弯折：玻璃仍按各自采样切线沿曲线排布，
        // 门则摆在左右两边相邻玻璃中心点的连线上（中心取连线中点、朝向取连线方向）。
        placeDoorsOnGlassChord(result.modules, contentModuleCount, hasStartEnd, hasFarEnd,
                preset.cornerStyle);

        // 3) 碰撞载体格：门板矩形栅格化
        final LinkedHashSet<Long> carrierSet = new LinkedHashSet<>();
        for (PsdCurveRun.Module m : result.modules) {
            final double radius = m.width * 0.5D + HALF_THICK + 0.5D;
            final int minX = (int) Math.floor(m.x - radius);
            final int maxX = (int) Math.floor(m.x + radius);
            final int minZ = (int) Math.floor(m.z - radius);
            final int maxZ = (int) Math.floor(m.z + radius);
            final int moduleTopY = (int) Math.ceil(baseY + m.height(preset.cornerStyle) - 1.0E-6D);
            for (int bx = minX; bx <= maxX; bx++) {
                for (int bz = minZ; bz <= maxZ; bz++) {
                    if (!rasterHit(m, bx, bz)) {
                        continue;
                    }
                    // 半砖门底为 Y+0.5，不能再按整数底面和 ceil(height) 算层数；必须取实际底/顶跨过的方块格。
                    for (int by = carrierBaseY; by < moduleTopY; by++) {
                        carrierSet.add(new BlockPos(bx, by, bz).asLong());
                    }
                }
            }
        }

        // 3.1) 尾端插入站台内部的转角玻璃也要碰撞载体格：PSD 全高（1/2代，高 2 格）+ APG 半高（高 1.5 格），各占两层载体格
        if (preset.cornerStyle != PsdCurvePreset.TYPE_NONE) {
            for (PsdCurveRun.Module m : result.modules) {
                if (m.kind == PsdCurveRun.KIND_END) {
                    addCornerReturnCarriers(carrierSet, m, baseY, preset.cornerStyle);
                }
            }
        }

        // 4) 弯曲站台带：屏蔽门线外侧（站台侧，远离轨道）1 格宽，从 offset 往外铺到 offset+1。
        //    这样屏蔽门正好紧贴站台的轨道侧边缘，站台不会铺到轨道与屏蔽门之间的留空里。
        //    站台方块可以选「无」：此时只铺门/玻璃/转角，不生成站台带与站台载体格。
        if (preset.hasPlatform()) {
        final double lo = off;
        final double hi = off + 1.0D;
        final double centerLat = (lo + hi) * 0.5D;
        final float width = (float) Math.max(0.5D, hi - lo);
        result.platformWidth = width;
        final List<float[]> raw = new ArrayList<>(); // x,z,tx,tz
        for (int i = 0; i < n; i += 2) {
            addStripPoint(raw, samples.get(i), centerLat, baseY);
        }
        if ((n - 1) % 2 != 0) {
            addStripPoint(raw, samples.get(n - 1), centerLat, baseY);
        }
        if (raw.size() >= 2) {
            float s = 0.0F;
            for (int i = 0; i < raw.size(); i++) {
                float[] cur = raw.get(i);
                float[] prev = raw.get(Math.max(0, i - 1));
                float[] next = raw.get(Math.min(raw.size() - 1, i + 1));
                float dx = next[0] - prev[0];
                float dz = next[1] - prev[1];
                float len = (float) Math.hypot(dx, dz);
                if (len < 1.0E-6F) {
                    dx = 0.0F;
                    dz = -1.0F;
                    len = 1.0F;
                }
                if (i > 0) {
                    s += (float) Math.hypot(cur[0] - raw.get(i - 1)[0], cur[1] - raw.get(i - 1)[1]);
                }
                final PsdCurveRun.PlatformPoint point = new PsdCurveRun.PlatformPoint(
                        cur[0], (float) baseY, cur[1], dx / len, dz / len, s);
                point.x += point.tx * longitudinal;
                point.z += point.tz * longitudinal;
                result.platformStrip.add(point);
            }
            // 站台带两端先对齐到首 / 末门模块的外缘横截面，再按「深出站台」各向外延长 N 格。
            // 以前只裁尾端，首端从轨道采样起点开始（比首模块外缘多出约半格），两端各延长 N 格后
            // 实际看起来是 N+0.5 / N（设 4 时实测约 4.3 / 3.7）。统一裁齐后两端严格等于 N。
            alignPlatformStripEnds(result.platformStrip, result.modules, preset.deepPlatform);

            // 站台带碰撞载体格（平台底层 platformY 那一格）：按最终（裁切 + 深出延长后的）站台带逐段取格
            final LinkedHashSet<Long> platCells = new LinkedHashSet<>();
            for (int i = 0; i + 1 < result.platformStrip.size(); i++) {
                PsdCurveRun.PlatformPoint a = result.platformStrip.get(i);
                PsdCurveRun.PlatformPoint b = result.platformStrip.get(i + 1);
                final int cminX = (int) Math.floor(Math.min(a.x, b.x) - width * 0.5D - 1.0D);
                final int cmaxX = (int) Math.floor(Math.max(a.x, b.x) + width * 0.5D + 1.0D);
                final int cminZ = (int) Math.floor(Math.min(a.z, b.z) - width * 0.5D - 1.0D);
                final int cmaxZ = (int) Math.floor(Math.max(a.z, b.z) + width * 0.5D + 1.0D);
                for (int bx = cminX; bx <= cmaxX; bx++) {
                    for (int bz = cminZ; bz <= cmaxZ; bz++) {
                        long key = new BlockPos(bx, platformCellY, bz).asLong();
                        if (platCells.contains(key)) {
                            continue;
                        }
                        if (platformRasterHit(result.platformStrip, width, bx, bz)) {
                            platCells.add(key);
                        }
                    }
                }
            }
            carrierSet.addAll(platCells);
        }
        } // preset.hasPlatform()
        result.carriers.addAll(carrierSet);
        return result;
    }

    /** 尾端模块是否起点端（style=END_LEFT 或 modules 中前一个也是 END 的兼容情况按 style 判断）。 */
    public static boolean cornerReturnIsStart(PsdCurveRun.Module end) {
        return end.style != PsdCurvePreset.END_RIGHT;
    }

    /**
     * 点 (px,pz) 是否落在 APG 插入站台的转角玻璃薄板内：
     * 端头横截面 local x=xPlane（起点 -0.5 / 终点 +0.5，即尾端模块朝向线外的那条边），
     * 沿站台法线 local z∈[0,1]，厚度 ±(PANEL_HALF+0.03)；高 1.5 格由调用方按 y 处理。
     */
    public static boolean cornerReturnContains(PsdCurveRun.Module end, boolean isStart, double px, double pz) {
        final double dx = px - end.x;
        final double dz = pz - end.z;
        final double localX = dx * end.tx + dz * end.tz;
        final double localZ = dx * (-end.tz) + dz * end.tx;
        final double xPlane = isStart ? -0.5D : 0.5D;
        return Math.abs(localX - xPlane) <= HALF_THICK
                && localZ >= -0.02D && localZ <= 1.02D;
    }

    /** APG 转角玻璃在方块 (bx,bz) 里的 1/16 栅格命中测试。 */
    public static boolean cornerReturnRasterHit(PsdCurveRun.Module end, boolean isStart, int bx, int bz) {
        // 【性能】先用整格 AABB 快速剔除：与 addCornerReturnCarriers 同一组四角算世界 AABB，
        // 该格完全不沾薄板就直接返回，省掉 16×16 子格循环（纯预筛，不改变命中结果）。
        final double xPlane = isStart ? -0.5D : 0.5D;
        final double tx = end.tx;
        final double tz = end.tz;
        final double nx = -tz;
        final double nz = tx;
        double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE;
        double minZ = Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        for (double lx : new double[]{xPlane - HALF_THICK, xPlane + HALF_THICK}) {
            for (double lz : new double[]{-0.02D, 1.02D}) {
                double wx = end.x + tx * lx + nx * lz;
                double wz = end.z + tz * lx + nz * lz;
                if (wx < minX) minX = wx;
                if (wx > maxX) maxX = wx;
                if (wz < minZ) minZ = wz;
                if (wz > maxZ) maxZ = wz;
            }
        }
        if (maxX < bx - 1.0E-4D || minX > bx + 1.0D + 1.0E-4D
                || maxZ < bz - 1.0E-4D || minZ > bz + 1.0D + 1.0E-4D) {
            return false;
        }
        for (int i = 0; i < RASTER; i++) {
            double px = bx + (i + 0.5D) / RASTER;
            for (int j = 0; j < RASTER; j++) {
                double pz = bz + (j + 0.5D) / RASTER;
                if (cornerReturnContains(end, isStart, px, pz)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 把转角回折玻璃实际经过的载体格加入集合；半砖门底可为 Y+0.5，PSD 顶也可能落在第四个整格内。 */
    private static void addCornerReturnCarriers(java.util.Set<Long> carrierSet, PsdCurveRun.Module end,
                                                double baseY, int cornerStyle) {
        final boolean isStart = cornerReturnIsStart(end);
        final double xPlane = isStart ? -0.5D : 0.5D;
        double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, minZ = Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        final double tx = end.tx, tz = end.tz;
        final double nx = -tz, nz = tx;
        for (double lx : new double[]{xPlane - HALF_THICK, xPlane + HALF_THICK}) {
            for (double lz : new double[]{-0.02D, 1.02D}) {
                double wx = end.x + tx * lx + nx * lz;
                double wz = end.z + tz * lx + nz * lz;
                minX = Math.min(minX, wx);
                maxX = Math.max(maxX, wx);
                minZ = Math.min(minZ, wz);
                maxZ = Math.max(maxZ, wz);
            }
        }
        final int bx0 = (int) Math.floor(minX) - 1;
        final int bx1 = (int) Math.floor(maxX) + 1;
        final int bz0 = (int) Math.floor(minZ) - 1;
        final int bz1 = (int) Math.floor(maxZ) + 1;
        final int by0 = (int) Math.floor(baseY + 1.0E-6D);
        final int by1 = (int) Math.ceil(baseY + cornerReturnHeight(cornerStyle) - 1.0E-6D);
        for (int bx = bx0; bx <= bx1; bx++) {
            for (int bz = bz0; bz <= bz1; bz++) {
                if (cornerReturnRasterHit(end, isStart, bx, bz)) {
                    for (int by = by0; by < by1; by++) {
                        carrierSet.add(new BlockPos(bx, by, bz).asLong());
                    }
                }
            }
        }
    }

    /** 尾端嵌入站台内的转角玻璃高度：APG 半高 1.5 格，PSD1/PSD2 全高 2 格。 */
    public static double cornerReturnHeight(int cornerStyle) {
        return cornerStyle == PsdCurvePreset.TYPE_APG ? 1.5D : 2.0D;
    }

    /** 迁移/重建载体格时用：给所有带转角的尾端补上插入站台转角玻璃的载体格。 */
    public static void addCornerReturnCarriers(java.util.Set<Long> carrierSet, List<PsdCurveRun.Module> modules,
                                               double baseY, int cornerStyle) {
        if (modules == null) {
            return;
        }
        for (PsdCurveRun.Module m : modules) {
            if (m.kind == PsdCurveRun.KIND_END) {
                addCornerReturnCarriers(carrierSet, m, baseY, cornerStyle);
            }
        }
    }

    /**
     * 把弯曲站台带两端裁到首 / 末门模块的外缘横截面，再按 {@code deepPlatform} 各向外延长 N 格。
     *
     * <p>首模块外缘 = 中心 − 切向 × 半宽；末模块外缘 = 中心 + 切向 × 半宽。
     * 两端必须在延长<b>之前</b>统一裁到模块外缘：首端原来从轨道采样起点起算，比首模块外缘多出约半格，
     * 于是「深出站台」在两端各加 N 格后，看上去是一端 N+0.5、另一端 N（设 4 时实测约 4.3 / 3.7）。
     *
     * <p>旧存档迁移也复用它：先裁齐再重延长，结果与重新生成完全一致。
     */
    static void alignPlatformStripEnds(List<PsdCurveRun.PlatformPoint> strip,
                                       List<PsdCurveRun.Module> modules, int deepPlatform) {
        if (strip.size() < 2) {
            return;
        }
        PsdCurveRun.Module first = null;
        PsdCurveRun.Module last = null;
        float headX = 0.0F, headZ = 0.0F, headTx = 0.0F, headTz = 0.0F;
        float tailX = 0.0F, tailZ = 0.0F, tailTx = 0.0F, tailTz = 0.0F;
        if (modules != null && !modules.isEmpty()) {
            // 用「模块离站台带哪一段最近」定位首 / 末模块：
            // modules 列表里起点尾端是后追加的（不是按弧长排序），不能直接取 get(0) / get(size-1)。
            // 站台带本身严格按 A→B 排列，取最近点下标最小 / 最大的模块最稳（弯道、深出延长都不影响）。
            first = endModule(strip, modules, true);
            last = endModule(strip, modules, false);
            if (first != null) {
                headX = first.x - first.tx * (first.width * 0.5F);
                headZ = first.z - first.tz * (first.width * 0.5F);
                headTx = first.tx;
                headTz = first.tz;
                clipStripByPlaneStart(strip, headX, headZ, headTx, headTz);
            }
            if (last != null) {
                tailX = last.x + last.tx * (last.width * 0.5F);
                tailZ = last.z + last.tz * (last.width * 0.5F);
                tailTx = last.tx;
                tailTz = last.tz;
                clipStripByPlane(strip, tailX, tailZ, tailTx, tailTz);
            }
        }
        final int deep = PsdCurvePreset.clampDeepPlatform(deepPlatform);
        if (deep > 0) {
            extendPlatformStrip(strip, deep, first, last);
            // 延长后再按「模块外缘 ± N 格」硬裁一次：不管延长前基点是否精确落在模块外缘，
            // 两端最终都只会保留严格 N 格的深出站台，后端不会再残留多出的一小块。
            if (first != null) {
                clipStripByPlaneStart(strip, headX - headTx * deep, headZ - headTz * deep, headTx, headTz);
            }
            if (last != null) {
                clipStripByPlane(strip, tailX + tailTx * deep, tailZ + tailTz * deep, tailTx, tailTz);
            }
        }
    }

    /**
     * 找站台带首 / 末端的模块：对每个模块求离它最近的站台带点下标，
     * {@code head=true} 取下标最小（A 端），{@code head=false} 取下标最大（B 端）。
     */
    private static PsdCurveRun.Module endModule(List<PsdCurveRun.PlatformPoint> strip,
                                                List<PsdCurveRun.Module> modules, boolean head) {
        PsdCurveRun.Module best = null;
        int bestIndex = head ? Integer.MAX_VALUE : Integer.MIN_VALUE;
        for (PsdCurveRun.Module m : modules) {
            int nearest = 0;
            double nearestDist = Double.MAX_VALUE;
            for (int i = 0; i < strip.size(); i++) {
                PsdCurveRun.PlatformPoint p = strip.get(i);
                final double dx = p.x - m.x;
                final double dz = p.z - m.z;
                final double dist = dx * dx + dz * dz;
                if (dist < nearestDist) {
                    nearestDist = dist;
                    nearest = i;
                }
            }
            if (head ? nearest < bestIndex : nearest > bestIndex) {
                bestIndex = nearest;
                best = m;
            }
        }
        return best;
    }

    /**
     * 【1.45.1204】深出站台：把站台带在起点端与终点端各向外延长 {@code blocks} 格（直线沿端部切线）。
     * 只延长站台带（渲染 / 碰撞 / 载体格都从 platformStrip 派生），不添加任何门/玻璃/吊板模块。
     * 延长段按 0.5 格采样（与曲线段同密度），并用负/递增的 s 保证顶面贴图仍按格平铺。
     */
    private static void extendPlatformStrip(List<PsdCurveRun.PlatformPoint> strip, int blocks,
                                            PsdCurveRun.Module headModule, PsdCurveRun.Module tailModule) {
        if (strip.size() < 2 || blocks <= 0) {
            return;
        }
        final int steps = blocks * 2;
        final PsdCurveRun.PlatformPoint first = strip.get(0);
        final PsdCurveRun.PlatformPoint second = strip.get(1);
        final PsdCurveRun.PlatformPoint last = strip.get(strip.size() - 1);
        final PsdCurveRun.PlatformPoint prev = strip.get(strip.size() - 2);
        // 首 / 末模块存在时，严格沿模块切线（转角玻璃法线）向外延长，
        // 不再用站台带首尾两点连线——弯道上那段弦和切线有夹角，会让 N 格被“吃掉”一截。
        double sx, sz, sl;
        if (headModule != null) {
            sx = -headModule.tx; sz = -headModule.tz; sl = Math.hypot(sx, sz);
        } else {
            sx = first.x - second.x; sz = first.z - second.z; sl = Math.hypot(sx, sz);
            if (sl < 1.0E-6D) {
                sx = -first.tx; sz = -first.tz; sl = Math.hypot(sx, sz);
            }
        }
        if (sl > 1.0E-9D) { sx /= sl; sz /= sl; }
        double ex, ez, el;
        if (tailModule != null) {
            ex = tailModule.tx; ez = tailModule.tz; el = Math.hypot(ex, ez);
        } else {
            ex = last.x - prev.x; ez = last.z - prev.z; el = Math.hypot(ex, ez);
            if (el < 1.0E-6D) {
                ex = last.tx; ez = last.tz; el = Math.hypot(ex, ez);
            }
        }
        if (el > 1.0E-9D) { ex /= el; ez /= el; }
        final List<PsdCurveRun.PlatformPoint> head = new ArrayList<>(steps);
        for (int k = steps; k >= 1; k--) {
            float d = k * 0.5F;
            head.add(new PsdCurveRun.PlatformPoint(
                    (float) (first.x + sx * d), first.y, (float) (first.z + sz * d),
                    first.tx, first.tz, first.s - d));
        }
        final List<PsdCurveRun.PlatformPoint> tail = new ArrayList<>(steps);
        for (int k = 1; k <= steps; k++) {
            float d = k * 0.5F;
            tail.add(new PsdCurveRun.PlatformPoint(
                    (float) (last.x + ex * d), last.y, (float) (last.z + ez * d),
                    last.tx, last.tz, last.s + d));
        }
        strip.addAll(0, head);
        strip.addAll(tail);
    }

    /**
     * 与 {@link #clipStripByPlane} 对称：用首端模块外缘的横截面（过 (bx,bz)、法向 (tx,tz) 的平面）
     * 裁切站台带中心线，只保留平面内侧（沿切线前进方向 d ≥ 0）的部分，并在交点处插值补点。
     */
    private static void clipStripByPlaneStart(List<PsdCurveRun.PlatformPoint> strip,
                                              float bx, float bz, float tx, float tz) {
        if (strip.size() < 2) {
            return;
        }
        final List<PsdCurveRun.PlatformPoint> out = new ArrayList<>();
        for (int i = 0; i < strip.size(); i++) {
            PsdCurveRun.PlatformPoint p = strip.get(i);
            final double d = (p.x - bx) * tx + (p.z - bz) * tz;
            if (d >= -1.0E-4D) {
                if (out.isEmpty() && i > 0) {
                    PsdCurveRun.PlatformPoint prev = strip.get(i - 1);
                    final double prevD = (prev.x - bx) * tx + (prev.z - bz) * tz;
                    final double denom = prevD - d;
                    final double t = denom > 1.0E-9D ? Math.max(0.0D, Math.min(1.0D, -prevD / denom)) : 0.0D;
                    out.add(new PsdCurveRun.PlatformPoint(
                            (float) (prev.x + (p.x - prev.x) * t),
                            prev.y,
                            (float) (prev.z + (p.z - prev.z) * t),
                            p.tx, p.tz, prev.s + (p.s - prev.s) * (float) t));
                }
                out.add(p);
                continue;
            }
            if (!out.isEmpty()) {
                break;
            }
        }
        if (out.size() >= 2) {
            strip.clear();
            strip.addAll(out);
        }
    }

    /** 用尾端外缘的横截面（过 (bx,bz)、法向 (tx,tz) 的平面）裁切站台带中心线。 */
    private static void clipStripByPlane(List<PsdCurveRun.PlatformPoint> strip,
                                         float bx, float bz, float tx, float tz) {
        if (strip.size() < 2) {
            return;
        }
        final List<PsdCurveRun.PlatformPoint> out = new ArrayList<>();
        PsdCurveRun.PlatformPoint prev = null;
        double prevD = 0.0D;
        for (int i = 0; i < strip.size(); i++) {
            PsdCurveRun.PlatformPoint p = strip.get(i);
            final double d = (p.x - bx) * tx + (p.z - bz) * tz;
            if (d <= 1.0E-4D) {
                out.add(p);
                prev = p;
                prevD = d;
                continue;
            }
            if (prev != null && prevD <= 1.0E-4D) {
                final double denom = prevD - d;
                final double t = denom > 1.0E-9D ? Math.max(0.0D, Math.min(1.0D, prevD / denom)) : 0.0D;
                out.add(new PsdCurveRun.PlatformPoint(
                        (float) (prev.x + (p.x - prev.x) * t),
                        prev.y,
                        (float) (prev.z + (p.z - prev.z) * t),
                        p.tx, p.tz, prev.s + (p.s - prev.s) * (float) t));
            }
            break;
        }
        if (out.size() >= 2) {
            strip.clear();
            strip.addAll(out);
        }
    }

    private static void addStripPoint(List<float[]> raw, Sample s, double centerLat, double baseY) {
        double nx = -s.tz;
        double nz = s.tx;
        raw.add(new float[]{
                (float) (s.x + nx * centerLat),
                (float) (s.z + nz * centerLat),
                (float) s.tx,
                (float) s.tz
        });
    }

    /** 弧长处的偏移曲线点：{x, y, z, tx, tz}。 */
    private static double[] pointAt(double[] cum, double[] ox, double[] oy, double[] oz, double arc) {
        final int n = cum.length;
        double a = Math.max(0.0D, Math.min(cum[n - 1], arc));
        int i = 0;
        while (i < n - 2 && cum[i + 1] < a) {
            i++;
        }
        double seg = cum[i + 1] - cum[i];
        double f = seg <= 1.0E-6D ? 0.0D : (a - cum[i]) / seg;
        double x = ox[i] + (ox[i + 1] - ox[i]) * f;
        double y = oy[i] + (oy[i + 1] - oy[i]) * f;
        double z = oz[i] + (oz[i + 1] - oz[i]) * f;
        int i0 = Math.max(0, i - 1);
        int i1 = Math.min(n - 1, i + 2);
        double dx = ox[i1] - ox[i0];
        double dz = oz[i1] - oz[i0];
        double len = Math.hypot(dx, dz);
        if (len < 1.0E-6D) {
            dx = 1.0D;
            dz = 0.0D;
            len = 1.0D;
        }
        return new double[]{x, y, z, dx / len, dz / len};
    }

    /**
     * 【v16】所有样式的门模块保持直板：不跟随自身弧长切线，而是摆在左右两侧相邻玻璃中心点的连线上。
     * 玻璃模块继续按各自采样切线沿曲线弯曲排布。
     *
     * <p>墙面顺序是「起点尾端（若有）→ 内容模块 → 终点尾端（若有）」，与 {@code modules} 列表顺序不同
     * （尾端是后追加的）。门中心取左右相邻玻璃中心的连线中点，门方向（局部 +X）取左玻璃指向右玻璃的单位向量。
     * 任一侧没有相邻玻璃 / 转角玻璃（例如连续两扇门之间没有玻璃，或门在门串最外端）时保持原弧长切线摆放。</p>
     */
    private static void placeDoorsOnGlassChord(List<PsdCurveRun.Module> modules, int contentModuleCount,
                                               boolean hasStartEnd, boolean hasFarEnd, int cornerStyle) {
        if (modules == null || modules.isEmpty()) {
            return;
        }
        final List<Integer> wallOrder = new ArrayList<>(modules.size());
        final int startEndIdx = hasStartEnd ? contentModuleCount : -1;
        final int farEndIdx = hasFarEnd ? contentModuleCount + (hasStartEnd ? 1 : 0) : -1;
        if (startEndIdx >= 0 && startEndIdx < modules.size()) {
            wallOrder.add(startEndIdx);
        }
        for (int i = 0; i < contentModuleCount && i < modules.size(); i++) {
            wallOrder.add(i);
        }
        if (farEndIdx >= 0 && farEndIdx < modules.size()) {
            wallOrder.add(farEndIdx);
        }
        for (int k = 1; k + 1 < wallOrder.size(); k++) {
            final PsdCurveRun.Module door = modules.get(wallOrder.get(k));
            if (door.kind != PsdCurveRun.KIND_DOOR) {
                continue;
            }
            final PsdCurveRun.Module left = modules.get(wallOrder.get(k - 1));
            final PsdCurveRun.Module right = modules.get(wallOrder.get(k + 1));
            if (!isDoorChordGlassAnchor(left, cornerStyle) || !isDoorChordGlassAnchor(right, cornerStyle)) {
                continue;
            }
            final float dx = right.x - left.x;
            final float dz = right.z - left.z;
            final float len = (float) Math.hypot(dx, dz);
            if (len < 0.25F) {
                continue;
            }
            door.x = (left.x + right.x) * 0.5F;
            door.z = (left.z + right.z) * 0.5F;
            door.tx = dx / len;
            door.tz = dz / len;
        }
    }

    /** 能作为门两侧连线端点的「玻璃」：普通玻璃模块，或开启了的转角玻璃尾端模块。 */
    private static boolean isDoorChordGlassAnchor(PsdCurveRun.Module m, int cornerStyle) {
        if (m.kind == PsdCurveRun.KIND_GLASS) {
            return m.style != PsdCurvePreset.TYPE_NONE;
        }
        return m.kind == PsdCurveRun.KIND_END && cornerStyle != PsdCurvePreset.TYPE_NONE;
    }

    /** 某个模块在 (bx,bz) 这一格里的栅格化是否命中（子格中心落在模块矩形内）。 */
    public static boolean rasterHit(PsdCurveRun.Module m, int bx, int bz) {
        final double halfW = m.width * 0.5D + 0.03D;
        // 【性能】整格 AABB 快速剔除：模块矩形半宽 halfW（切向）、法向占 [-0.02, 0.27]，
        // 旋转后的世界 AABB 半宽 = |tx|*halfW + |tz|*0.27（Z 同理），不沾该格直接返回。
        final double atx = Math.abs(m.tx);
        final double atz = Math.abs(m.tz);
        final double ex = atx * halfW + atz * 0.28D + 1.0E-4D;
        final double ez = atz * halfW + atx * 0.28D + 1.0E-4D;
        if (m.x + ex < bx || m.x - ex > bx + 1.0D || m.z + ez < bz || m.z - ez > bz + 1.0D) {
            return false;
        }
        for (int i = 0; i < RASTER; i++) {
            double px = bx + (i + 0.5D) / RASTER;
            for (int j = 0; j < RASTER; j++) {
                double pz = bz + (j + 0.5D) / RASTER;
                if (moduleContains(m, px, pz, halfW)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 点 (px,pz) 是否落在模块矩形内（|沿切向| ≤ 半宽，|法向| ≤ HALF_THICK）。 */
    public static boolean moduleContains(PsdCurveRun.Module m, double px, double pz, double halfW) {
        double dx = px - m.x;
        double dz = pz - m.z;
        double along = dx * m.tx + dz * m.tz;
        if (Math.abs(along) > halfW) {
            return false;
        }
        double perp = dx * (-m.tz) + dz * m.tx;
        // 门板占站台侧 [0, 2/16]，玻璃占 [2/16, 4/16]；碰撞兜住整个 z∈[-0.02, 0.27] 区间（门/玻璃/余量都在内）
        return Math.abs(perp - 0.125D) <= 0.145D;
    }

    /** 站台带在 (bx,bz) 这一格里的栅格化是否命中。 */
    public static boolean platformRasterHit(List<PsdCurveRun.PlatformPoint> strip, float width, int bx, int bz) {
        final double half = width * 0.5D + 0.01D;
        // 【性能】先把站台带折线按「AABB 外扩 half 与本格相交」预筛出候选线段，256 个子格只测这几段，
        // 不再每个子格都全量扫整条折线（长站台 O(256×折线长) → O(256×附近几段)）。
        final int[] segs = stripSegmentsNear(strip, half, bx, bz);
        if (segs == null) {
            return false;
        }
        for (int i = 0; i < RASTER; i++) {
            double px = bx + (i + 0.5D) / RASTER;
            for (int j = 0; j < RASTER; j++) {
                double pz = bz + (j + 0.5D) / RASTER;
                if (stripContains(strip, segs, half, px, pz)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 【性能】站台带预筛：返回 AABB 外扩 {@code half} 后与方块 (bx,bz) 相交的线段起始下标（可传给
     * {@link #stripContains(List, int[], double, double, double)}）。没有候选线段时返回 {@code null}。
     * 只是「去掉不可能命中的线段」的保守预筛，和逐段全量测试结果完全一致。
     */
    public static int[] stripSegmentsNear(List<PsdCurveRun.PlatformPoint> strip, double half, int bx, int bz) {
        final int n = strip.size() - 1;
        if (n <= 0) {
            return null;
        }
        int[] out = null;
        int count = 0;
        final double minX = bx - 1.0E-4D;
        final double maxX = bx + 1.0D + 1.0E-4D;
        final double minZ = bz - 1.0E-4D;
        final double maxZ = bz + 1.0D + 1.0E-4D;
        for (int i = 0; i < n; i++) {
            PsdCurveRun.PlatformPoint a = strip.get(i);
            PsdCurveRun.PlatformPoint b = strip.get(i + 1);
            if (Math.max(a.x, b.x) + half < minX || Math.min(a.x, b.x) - half > maxX
                    || Math.max(a.z, b.z) + half < minZ || Math.min(a.z, b.z) - half > maxZ) {
                continue;
            }
            if (out == null) {
                out = new int[n];
            }
            out[count++] = i;
        }
        return count == 0 ? null : (count == n ? out : java.util.Arrays.copyOf(out, count));
    }

    /**
     * 点是否落在弯曲站台带「矩形」内部：每段只取 t∈[0,1] 的投影（不再用线段胶囊的圆弧端帽），
     * 因此站台两端的碰撞边界是垂直于线路的直线，四角为直角，不会出现圆弧/斜角。
     */
    public static boolean stripContains(List<PsdCurveRun.PlatformPoint> strip, double half, double px, double pz) {
        for (int i = 0; i + 1 < strip.size(); i++) {
            if (stripSegmentContains(strip.get(i), strip.get(i + 1), half, px, pz)) {
                return true;
            }
        }
        return false;
    }

    /** 同 {@link #stripContains(List, double, double, double)}，只测 {@link #stripSegmentsNear} 预筛出的候选线段。 */
    public static boolean stripContains(List<PsdCurveRun.PlatformPoint> strip, int[] segs,
                                        double half, double px, double pz) {
        if (segs == null) {
            return false;
        }
        for (int k = 0; k < segs.length; k++) {
            final int i = segs[k];
            if (i < 0 || i + 1 >= strip.size()) {
                continue;
            }
            if (stripSegmentContains(strip.get(i), strip.get(i + 1), half, px, pz)) {
                return true;
            }
        }
        return false;
    }

    private static boolean stripSegmentContains(PsdCurveRun.PlatformPoint a, PsdCurveRun.PlatformPoint b,
                                                double half, double px, double pz) {
        double dx = b.x - a.x;
        double dz = b.z - a.z;
        double len2 = dx * dx + dz * dz;
        if (len2 <= 1.0E-9D) {
            return false;
        }
        double t = ((px - a.x) * dx + (pz - a.z) * dz) / len2;
        if (t < 0.0D || t > 1.0D) {
            return false;
        }
        double qx = a.x + dx * t;
        double qz = a.z + dz * t;
        return Math.hypot(px - qx, pz - qz) <= half;
    }
}