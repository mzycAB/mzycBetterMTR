package smooth.lift.client.slab;

import mtr.client.ClientData;
import mtr.data.Rail;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * 【1.41.11182】MTR 3 版的「这一段轨道是否落在半砖节点上」解析 —— 与 MTR 4 的
 * {@link SlabRailOffsets} 同一套思路，只是数据来源换成 MTR 3 的
 * {@code mtr.client.ClientData.RAILS}（{@code Map<起点, Map<终点, Rail>>}）。
 *
 * <p>MTR 3 没有 {@code RailMath}：轨道高度的唯一出口是 {@code mtr.data.Rail#getPositionY}，
 * 由 {@code Mtr3SlabRailMathMixin} 注入 -0.5 偏移。本类负责按方块算出两端各自的偏移写进去
 * （节点下面是半砖才下沉，否则保持原生高度），并做每秒一次的自愈重算。</p>
 */
public final class SlabRailOffsetsMtr3 {

    /** 自愈节拍：每 20 tick（= 1 秒）把编号 +1，下一次渲染 / tick 就会重新解析所有轨道。 */
    private static final int SELF_HEAL_TICKS = 20;

    private static long epoch = 1L;

    private static int ticks;

    private SlabRailOffsetsMtr3() {
    }

    /** 编号 +1：下一次解析时会重新计算所有轨道（区块加载、方块被替换等情况自愈）。 */
    public static void bumpEpoch() {
        epoch++;
    }

    /**
     * 每 tick 调一次（注册在 {@code SmoothLiftClient}）：满一秒就把编号 +1，
     * 再把新出现的（或编号过期的）轨道按当前方块状况重新算一遍。
     */
    public static void onClientTick(Minecraft client) {
        if (++ticks % SELF_HEAL_TICKS == 0) {
            bumpEpoch();
        }
        resolveAll();
    }

    /**
     * 遍历客户端已有轨道，把两端节点的偏移写进对应的 {@code Rail}。
     * 已经用当前编号处理过的轨道直接跳过，所以常态下只是一次哈希遍历。
     */
    public static void resolveAll() {
        final Level level = Minecraft.getInstance().level;
        if (level == null) {
            return;
        }
        final long current = epoch;
        ClientData.RAILS.forEach((start, railMap) -> railMap.forEach((end, rail) -> {
            if (!(rail instanceof SlabRailMath math)) {
                return;
            }
            if (math.mbm$epoch() == current) {
                return;
            }
            // MTR 3 的 Rail 里 yStart 对应构造时传入的起点，但客户端这张表的外层 key
            // 不一定是构造顺序的起点 —— 用 getPosition(0) 的实际 Y 反推哪一端是 yStart。
            final boolean reversed = isReversed(rail, start, end);
            final BlockPos from = reversed ? end : start;
            final BlockPos to = reversed ? start : end;
            math.mbm$setOffsets(
                    SlabNodeOffset.offsetAt(level, from),
                    SlabNodeOffset.offsetAt(level, to),
                    current);
        }));
    }

    /**
     * {@code rail.getPosition(0)} 就是参数化起点，谁离它更近谁就是起点。
     *
     * <p>★ 必须按 <b>X / Z / Y 三维</b>比较：只比 Y 的话，平轨两端 Y 相同，判定永远落到
     * 「没反向」，而客户端这张表的外层 key 并不保证是构造顺序的起点 —— 一旦猜错，两端偏移
     * 就会互换，同一段轨道会变成「一头 1 格高、一头半格高」的反向坡。</p>
     */
    private static boolean isReversed(Rail rail, BlockPos start, BlockPos end) {
        try {
            final Vec3 origin = rail.getPosition(0.0D);
            return distanceSquared(origin, end) < distanceSquared(origin, start);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 到方块中心的距离平方（方块坐标 → 中心就是 +0.5，Y 取整）。 */
    private static double distanceSquared(Vec3 position, BlockPos blockPos) {
        final double dx = position.x - (blockPos.getX() + 0.5D);
        final double dy = position.y - blockPos.getY();
        final double dz = position.z - (blockPos.getZ() + 0.5D);
        return dx * dx + dy * dy + dz * dz;
    }
}
