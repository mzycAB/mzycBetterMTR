package smooth.lift.client.slab;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.data.RailMath;
import org.mtr.mod.client.MinecraftClientData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 【1.41.11182】负责判断「这一段轨道是否落在半砖节点上」，并把偏移量写进 MTR 的 {@code RailMath}。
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
 * <h2>★ 1.42 修「列车浮空」</h2>
 * <p>轨道渲染用的是 {@code MinecraftClientData.positionsToRail} 里的轨道对象，上面的偏移够用；
 * 但**列车取位不走它**：MTR 客户端每次收到列车数据包，都会用
 * {@code PathData.writePathCache(paths, new MinecraftClientData(), ...)} 重建列车路径 ——
 * 传进去的是一个空的 {@code Data}，查不到轨道，于是每个路径段都由 {@link PathData#defaultRail()}
 * 现造一条合成轨道。合成轨道不在 {@code positionsToRail} 里，{@link #resolveAll()} 永远碰不到它们，
 * 偏移恒为 0 —— 这就是「钢轨压到半砖面上了、列车还浮在半空」。</p>
 *
 * <p>修法：{@code SlabPathDataMixin} 在 {@code defaultRail()} 返回时，用同一套端点偏移写入合成轨道的
 * {@code RailMath}（{@link #applyToSyntheticRail}）。之后列车的 {@code getPosition}、转向架、
 * 车门 / 地板判定、乘车玩家位置全部跟着下沉，与钢轨严丝合缝。</p>
 */
public final class SlabRailOffsets {

    /** 半砖节点放在半砖上时，钢轨相对节点方块坐标要下沉的量（几何判定见 {@link SlabNodeOffset}）。 */
    public static final double SLAB_OFFSET = SlabNodeOffset.SLAB_OFFSET;

    /** 自愈节拍：每 20 tick（= 1 秒）把编号 +1，下一次渲染就会重新解析所有轨道。 */
    private static final int SELF_HEAL_TICKS = 20;

    private static long epoch = 1L;

    private static final Logger LOGGER = LoggerFactory.getLogger("smoothlift");

    /**
     * 节点坐标 → 偏移量 的缓存（键为 {@link BlockPos#asLong()}）。
     *
     * <p>【1.42】列车路径每收到一次数据包就会把所有 {@code PathData} 重建一遍，端点查询量按
     * 「列车数 × 路径段数」算；没有缓存的话每刻要查几千次方块状态。这里按秒清空
     * （跟随 {@link #bumpEpoch()}），和轨道本身 1 秒自愈的节奏一致。</p>
     */
    private static final Map<Long, Double> OFFSET_CACHE = new HashMap<>();

    /** 缓存所属的世界；换维度时整体作废（同一个坐标在两界含义不同）。 */
    private static Level cachedLevel;

    /** 只打一次「列车路径也套上了半砖偏移」的日志，方便实机确认补丁生效。 */
    private static boolean loggedSyntheticRail;

    /** 上一次做全表解析的游戏刻 —— 同一游戏刻只扫一遍，见 {@link #resolveAll()}。 */
    private static long resolvedGameTime = Long.MIN_VALUE;

    private static int ticks;

    private SlabRailOffsets() {
    }

    /** 编号 +1：下一次渲染时会重新解析所有轨道（用于区块加载、方块被替换等情况自愈）。 */
    public static void bumpEpoch() {
        epoch++;
        OFFSET_CACHE.clear();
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
     *
     * <p>实现见 {@link SlabNodeOffset}（MTR4 / MTR3 共用同一份几何判定）。</p>
     *
     * <p>【1.42】结果按秒缓存（见 {@link #OFFSET_CACHE}）：列车路径重建时会大面积重复查询同一批节点。</p>
     */
    public static double offsetAt(Level level, BlockPos nodePos) {
        if (level == null || nodePos == null || !level.hasChunkAt(nodePos)) {
            return 0.0D;
        }
        if (level != cachedLevel) {
            cachedLevel = level;
            OFFSET_CACHE.clear();
        }
        final long key = nodePos.asLong();
        final Double cached = OFFSET_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        // 下方区块还没加载时不缓存，等加载好下一帧就能立刻算对，而不是带着 0 等一秒自愈
        if (!level.hasChunkAt(nodePos.below())) {
            return 0.0D;
        }
        final double offset = SlabNodeOffset.offsetAt(level, nodePos);
        OFFSET_CACHE.put(key, offset);
        return offset;
    }

    public static double offsetAt(Level level, Position position) {
        return offsetAt(level, new BlockPos((int) position.getX(), (int) position.getY(), (int) position.getZ()));
    }

    /**
     * 【1.42】给 MTR 客户端替列车现造的「合成轨道」写入半砖偏移（由 {@code SlabPathDataMixin} 在
     * {@code PathData#defaultRail()} 返回时调用）。
     *
     * <p>为什么必须单独处理：列车取位用的是 {@code PathData}，而客户端收到列车数据包时会用
     * 一个**空的** {@code MinecraftClientData} 重建路径，查不到真实轨道，于是每个路径段都用
     * {@code defaultRail()} 新造一条轨道。这些轨道不在 {@code positionsToRail} 里，
     * {@link #resolveAll()} 永远碰不到它们 —— 只修真实轨道的话，就是「钢轨落下去、列车浮在半空」。</p>
     *
     * @param rail 刚造出来的合成轨道
     * @param path 该轨道所属的路径段，用它的两个端点位置决定两端偏移
     */
    public static void applyToSyntheticRail(Rail rail, PathData path) {
        if (rail == null || path == null || !(rail.railMath instanceof SlabRailMath math)) {
            return;
        }
        // 只在客户端世界读方块状态；服务端线程 / 主菜单不碰
        final Level level = Minecraft.getInstance().level;
        if (!(level instanceof ClientLevel)) {
            return;
        }
        // 合成轨道由 PathData 的起点/终点现造，RailMath 的起点同样是 compareTo 较小的一端
        final double startOffset = offsetAt(level, path.getOrderedPosition1());
        final double endOffset = offsetAt(level, path.getOrderedPosition2());
        math.mbm$setOffsets(startOffset, endOffset, epoch);
        if (!loggedSyntheticRail && (startOffset != 0.0D || endOffset != 0.0D)) {
            loggedSyntheticRail = true;
            LOGGER.info("[SmoothLift/Slab] 列车路径（PathData 合成轨道）已套用半砖偏移 {} 格", SLAB_OFFSET);
        }
    }
}
