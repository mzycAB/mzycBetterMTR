package smooth.lift.client.slab;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.mtr.core.data.Position;
import org.mtr.core.data.RailMath;
import org.mtr.mod.client.MinecraftClientData;
import smooth.lift.slab.SlabNodeBlock;

/**
 * 【1.41.1204】负责判断「这一段轨道是否落在半砖节点上」，并把偏移量写进 MTR 的 {@code RailMath}。
 * （移植自 {@code mtrSlabNode} 的 {@code SlabRailOffsets}。）
 *
 * <p>MTR 的轨道高度 = 节点方块坐标的整数 Y，数据模型里没有半格。半砖节点是放在半砖
 * <b>上方那一格</b>的，所以它的钢轨要往下走 0.5 格、正好落在半砖顶面。做法是：数据保持原样
 * （列车、信号、道岔全部按原坐标参与逻辑），只在渲染与取位共用的唯一出口
 * {@code RailMath#getPositionY} 上叠加偏移，让钢轨落在半砖面上。</p>
 *
 * <p>偏移量按端点各自计算：节点下面真的是半格高的面（半砖等）才下沉 0.5 格，
 * 下面是一整块方块或者空气就保持原生高度 —— 所以任何摆法都不会出现钢轨被埋进方块里。</p>
 */
public final class SlabRailOffsets {

    /** 半砖节点放在半砖上时，钢轨相对节点方块坐标要下沉的量。 */
    public static final double SLAB_OFFSET = -0.5D;

    /** 自愈节拍：每 20 tick（= 1 秒）把编号 +1，下一次渲染就会重新解析所有轨道。 */
    private static final int SELF_HEAL_TICKS = 20;

    private static long epoch = 1L;

    /** 上一次做全表解析的游戏刻 —— 同一游戏刻只扫一遍，见 {@link #resolveAll()}。 */
    private static long resolvedGameTime = Long.MIN_VALUE;

    private static int ticks;

    private SlabRailOffsets() {
    }

    /** 编号 +1：下一次渲染时会重新解析所有轨道（用于区块加载、方块被替换等情况自愈）。 */
    public static void bumpEpoch() {
        epoch++;
    }

    /**
     * 每 tick 调一次（注册在 {@code SmoothLiftClient}）：满一秒就把解析编号 +1。
     *
     * <p>作用只是「自愈」—— 区块刚加载、或者节点方块被别的模组 / 指令换成别的东西时，
     * 最多一秒内轨道高度就会重新对齐。新建轨道不需要等这一秒，
     * 因为新的轨道对象第一次渲染时就会被解析。</p>
     */
    public static void onClientTick(Minecraft client) {
        if (++ticks % SELF_HEAL_TICKS == 0) {
            bumpEpoch();
        }
    }

    /**
     * 每个游戏刻遍历一次客户端已有的轨道，把两端节点的偏移写进对应的 {@code RailMath}（同一刻只扫一遍）。
     * 已经用当前编号处理过的轨道会直接跳过，所以常态下只是一次哈希遍历。
     */
    public static void resolveAll() {
        final Level level = Minecraft.getInstance().level;
        if (level == null) {
            return;
        }
        // ★ 性能：MTR 一帧里可能多次进 render（多个渲染层 / 阴影遍），而「哪些轨道压在半砖上」
        //   一刻之内不会变 —— 同一游戏刻只做一遍全表遍历，省掉重复扫描。
        //   新出现的轨道最多等 1 刻（≈50ms，肉眼不可见）就会解析；这与原来「每 20 刻自愈」
        //   是同一套惰性语义，不改变任何可见行为。
        final long gameTime = level.getGameTime();
        if (gameTime == resolvedGameTime) {
            return;
        }
        resolvedGameTime = gameTime;
        final long current = epoch;
        MinecraftClientData.getInstance().positionsToRail.forEach((start, railMap) -> railMap.forEach((end, rail) -> {
            final RailMath railMath = rail.railMath;
            if (!(railMath instanceof SlabRailMath math)) {
                return;
            }
            if (math.mbm$epoch() == current) {
                return;
            }
            // RailMath 的起点固定是 compareTo 较小的一端，和 Rail 内部构造时一致
            final boolean reversed = start.compareTo(end) > 0;
            final Position from = reversed ? end : start;
            final Position to = reversed ? start : end;
            math.mbm$setOffsets(offsetAt(level, from), offsetAt(level, to), current);
        }));
    }

    /**
     * 某个节点方块对应的竖向偏移：它下面是半格高的面（顶面在 y+0.25～y+0.75 之间）就返回 -0.5，
     * 否则返回 0，让钢轨保持 MTR 原生高度。
     */
    public static double offsetAt(Level level, BlockPos nodePos) {
        if (level == null || !level.hasChunkAt(nodePos)) {
            return 0.0D;
        }
        if (!(level.getBlockState(nodePos).getBlock() instanceof SlabNodeBlock)) {
            return 0.0D;
        }
        final BlockPos belowPos = nodePos.below();
        if (!level.hasChunkAt(belowPos)) {
            return 0.0D;
        }
        final BlockState below = level.getBlockState(belowPos);
        final VoxelShape shape = below.getShape(level, belowPos);
        if (shape.isEmpty()) {
            return 0.0D;
        }
        final double top = shape.max(Direction.Axis.Y);
        return top > 0.25D && top < 0.75D ? SLAB_OFFSET : 0.0D;
    }

    public static double offsetAt(Level level, Position position) {
        return offsetAt(level, new BlockPos((int) position.getX(), (int) position.getY(), (int) position.getZ()));
    }
}
