package smooth.lift.client.slab;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.mtr.client.MinecraftClientData;
import org.mtr.core.data.RailMath;
import org.mtr.core.tool.Vector;
import smooth.lift.slab.SlabNodeBlock;

/**
 * 【1.41.1211】负责判断「这一段轨道是否落在半砖节点上」，并把偏移量写进 MTR 的 {@code RailMath}。
 * （移植自 {@code mtrSlabNode} 的 {@code SlabRailOffsets}。）
 *
 * <p>MTR 的轨道高度 = 节点方块坐标的整数 Y，数据模型里没有半格。半砖节点是放在半砖
 * <b>上方那一格</b>的，所以它的钢轨要往下走 0.5 格、正好落在半砖顶面。做法是：数据保持原样
 * （列车、信号、道岔全部按原坐标参与逻辑），只在渲染与取位共用的唯一出口
 * {@code RailMath#getPositionY} 上叠加偏移，让钢轨落在半砖面上。</p>
 *
 * <p>偏移量按端点各自计算：节点下面真的是半格高的面（半砖等）才下沉 0.5 格，
 * 下面是一整块方块或者空气就保持原生高度 —— 所以任何摆法都不会出现钢轨被埋进方块里。</p>
 *
 * <h2>★ 1.21.1（MTR 4.1）取「客户端已有轨道」的方式变了</h2>
 * <p>4.0.5 是 {@code MinecraftClientData#positionsToRail}（按两端 {@code Position} 索引的
 * {@code Object2ObjectArrayMap}）；4.1 换成了 {@code railWrapperList}
 * （{@code Object2ObjectArrayMap<String, RailWrapper>}）。</p>
 *
 * <h2>★★ 端点坐标只能从 {@code railMath.getPosition} 反算（踩过的坑）</h2>
 * <p>第一版用了 {@code RailWrapper.startVector / endVector}，以为它们就是两端节点。实际它们只是
 * <b>{@code RailMath} 的包围盒角点</b>（{@code startVector = (minX, minY, minZ)}、
 * {@code endVector = (maxX, maxY, maxZ)}），跟「参数化起点」没有固定关系：</p>
 * <ul>
 *   <li>{@code RailMath} 的 {@code t = 0} 对应 {@code yStart}，而 {@code minY} 只是两端 Y 的较小值
 *       —— 下坡轨道直接反了；</li>
 *   <li>45° 斜轨上 {@code (minX, minY, minZ)} 会拼成一个<b>根本不存在的虚拟角点</b>
 *       （X 取自一端、Z 取自另一端），于是那两个角点上都不是半砖节点，偏移归零。</li>
 * </ul>
 * <p>症状就是用户实测到的：同一段半砖轨道，一半还停在 1 格高、另一半才下沉到半格 ——
 * 因为两端偏移被算错/算丢，线性插值就把轨道拧成了一段反向的坡。</p>
 *
 * <p>现在改为：直接取轨道自己的参数化两端
 * {@code railMath.getPosition(0)} 与 {@code railMath.getPosition(length)}，再把坐标换算成方块位置。
 * 这两个点从定义上就是两端节点（X / Z 一定落在节点方块内，Y 要么是整数、要么被我们自己的
 * 偏移压低了 0.5），所以用 {@code floor(x/z)} + {@code round(y)} 取方块，斜轨、坡道、反向
 * 轨道全部正确。</p>
 */
public final class SlabRailOffsets {

    /** 半砖节点放在半砖上时，钢轨相对节点方块坐标要下沉的量。 */
    public static final double SLAB_OFFSET = -0.5D;

    /** 自愈节拍：每 20 tick（= 1 秒）把编号 +1，下一次渲染就会重新解析所有轨道。 */
    private static final int SELF_HEAL_TICKS = 20;

    /** 浮点坐标换算方块时的容差：避免 9.999999 被切成上一格。 */
    private static final double EPSILON = 1.0E-3D;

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
        final MinecraftClientData data = MinecraftClientData.getInstance();
        if (data == null) {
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
        data.railWrapperList.forEach((hexId, wrapper) -> {
            if (wrapper == null) {
                return;
            }
            final RailMath railMath;
            try {
                final org.mtr.core.data.Rail rail = wrapper.getRail();
                if (rail == null) {
                    return;
                }
                railMath = rail.railMath;
            } catch (Throwable ignored) {
                return; // 轨道正在被替换 / 还没构造完 —— 下一帧再来
            }
            if (railMath == null || !(railMath instanceof SlabRailMath math)) {
                return;
            }
            if (math.mbm$epoch() == current) {
                return;
            }
            // 端点用轨道自己的参数化两端（见类注释：不能用 startVector/endVector 那两个角点）。
            final double length;
            final BlockPos startPos;
            final BlockPos endPos;
            try {
                length = railMath.getLength();
                startPos = nodeAt(railMath.getPosition(0.0D, false));
                endPos = nodeAt(railMath.getPosition(length, false));
            } catch (Throwable ignored) {
                return;
            }
            math.mbm$setOffsets(offsetAt(level, startPos), offsetAt(level, endPos), current);
        });
    }

    /**
     * MTR 的轨道坐标换算成方块位置：X / Z 落在节点方块的范围内（整数或 +0.5 的块中心），
     * Y 要么是整数（原生高度）、要么被我们自己的偏移压低了 0.5 —— 所以 X / Z 取 floor、
     * Y 取 round，两种情况都能落回节点方块。
     */
    private static BlockPos nodeAt(Vector position) {
        if (position == null) {
            return null;
        }
        return new BlockPos(
                (int) Math.floor(position.x() + EPSILON),
                (int) Math.round(position.y()),
                (int) Math.floor(position.z() + EPSILON));
    }

    /**
     * 某个节点方块对应的竖向偏移：它下面是半格高的面（顶面在 y+0.25～y+0.75 之间）就返回 -0.5，
     * 否则返回 0，让钢轨保持 MTR 原生高度。
     */
    public static double offsetAt(Level level, BlockPos nodePos) {
        if (level == null || nodePos == null || !level.hasChunkAt(nodePos)) {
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
}
