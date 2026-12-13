package smooth.lift.client.slab;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.mtr.client.MinecraftClientData;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.data.RailMath;
import org.mtr.core.tool.Vector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * <h2>★★ 1.41.1211a（2026-12-12）铁轨闪烁事故：不能再按编译期类型读那个字段</h2>
 * <p>官方 4.1.0 有 {@code Object2ObjectArrayMap railWrapperList}，但实际装的是第三方分支
 * {@code 4.1.0-beta-2.yanyang.23}；字段类型一变，JVM 的字段解析（名字 + 类型一起匹配）就失败：</p>
 * <pre>
 * java.lang.NoSuchFieldError: ... MinecraftClientData does not have member field
 *   'org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectArrayMap railWrapperList'
 *   at SlabRailOffsets.resolveAll(SlabRailOffsets.java:112)
 *   at org.mtr.render.RenderRails.render(RenderRails.java)
 * </pre>
 * <p>原来这段解析挂在 {@code RenderRails#render} 的 HEAD 上，异常直接把这整帧的铁轨绘制打断；
 * 而 {@code resolvedGameTime} 是在遍历<b>之前</b>就写死的，于是同一刻剩下的帧都提前 return、
 * 铁轨又正常画出来 —— 结果就是每个游戏刻第一帧缺铁轨，肉眼看到的是<b>约 20 次/秒的闪烁</b>。
 * 又因为 MTR 的 {@code runGuarded} 只报一次「further failures silenced」，日志里只看到一条。</p>
 *
 * <p>现在的三条硬规则：</p>
 * <ol>
 *   <li>取轨道集合一律走 {@link SlabRailAccess}（反射 + 形状探测），不再写死 fastutil 类型；</li>
 *   <li>{@link #resolveAll()} 对外<b>永不抛异常</b>，最坏情况只是偏移保持 0（原生高度）；</li>
 *   <li>解析同时挂在客户端 tick 上（{@link #onClientTick}），渲染入口那处注入退化成
 *       「更早一帧的加速通道」，即使哪天注入点失效，功能也照样工作。</li>
 * </ol>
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
 *
 * <h2>★ 1.42 修「列车浮空」（半砖轨道上钢轨落了、车还悬着 0.5 格）</h2>
 * <p>钢轨渲染用的是上面这套真实轨道，但**列车取位不走它**：MTR 客户端每次收到列车数据包，都会用
 * {@code PathData.writePathCache(paths, new MinecraftClientData(), ...)} 重建列车路径 ——
 * 传进去的是**空**的 {@code Data}，查不到轨道，于是每个路径段都由
 * {@link PathData#defaultRail()} 现造一条合成轨道。合成轨道不在客户端轨道集合里，
 * {@link #resolveAll()} 永远碰不到它们，偏移恒为 0 —— 这就是「钢轨压到半砖面上了、列车还浮在半空」。</p>
 *
 * <p>修法：{@code SlabPathDataMixin} 在 {@code defaultRail()} 返回时，用同一套端点偏移写入合成轨道的
 * {@code RailMath}（{@link #applyToSyntheticRail}）。之后列车的 {@code getPosition}、转向架、
 * 车门 / 地板判定、乘车玩家位置全部跟着下沉，与钢轨严丝合缝。</p>
 */
public final class SlabRailOffsets {

    /** 半砖节点放在半砖上时，钢轨相对节点方块坐标要下沉的量。 */
    public static final double SLAB_OFFSET = -0.5D;

    /** 自愈节拍：每 20 tick（= 1 秒）把编号 +1，下一次解析就会重新解析所有轨道。 */
    private static final int SELF_HEAL_TICKS = 20;

    /** 浮点坐标换算方块时的容差：避免 9.999999 被切成上一格。 */
    private static final double EPSILON = 1.0E-3D;

    /** 连续几次「整段解析都炸」之后彻底停用：宁可轨道不下沉，也不能每帧把 MTR 的绘制带崩。 */
    private static final int HARD_FAILURE_LIMIT = 3;

    private static final Logger LOGGER = LoggerFactory.getLogger("smoothlift");

    private static long epoch = 1L;

    /** 上一次做全表解析的游戏刻 —— 同一游戏刻只扫一遍，见 {@link #resolveAll()}。 */
    private static long resolvedGameTime = Long.MIN_VALUE;

    private static int ticks;

    /** 取不到 MTR 轨道集合（分支改了内部结构）时只提醒一次：功能降级为「不下沉」，不再反复报错。 */
    private static boolean collectionWarned;

    /** 整体解析连续失败的计数与熔断开关。 */
    private static boolean disabled;
    private static int hardFailures;

    /** 单条轨道解析失败只提醒一次（通常是某条轨道正在被替换）。 */
    private static boolean perRailWarned;

    /** 接入成功的摘要只打一次。 */
    private static boolean summaryLogged;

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

    /** 合成轨道这条链失败也只提醒一次（第三方分支改了成员时的情况）。 */
    private static boolean warnedSyntheticRail;

    private SlabRailOffsets() {
    }

    /** 编号 +1：下一次解析时会重新解析所有轨道（用于区块加载、方块被替换等情况自愈）。 */
    public static void bumpEpoch() {
        epoch++;
        OFFSET_CACHE.clear();
    }

    /**
     * 每 tick 调一次（注册在 {@code SmoothLiftClient}）。
     *
     * <p>【1.41.1211a】现在这里是解析的<b>主入口</b>：解析不再依赖 MTR 的轨道绘制入口，
     * 所以任何 MTR 分支的内部改动都伤不到铁轨渲染。同时保留每秒一次的编号自愈：
     * 区块刚加载、或者节点方块被别的模组 / 指令换成别的东西时，最多一秒内轨道高度就会重新对齐。</p>
     */
    public static void onClientTick(Minecraft client) {
        resolveAll();
        if (++ticks % SELF_HEAL_TICKS == 0) {
            bumpEpoch();
        }
    }

    /**
     * 把两端节点的偏移写进对应的 {@code RailMath}（同一游戏刻只扫一遍）。
     *
     * <p><b>硬约束：本方法对外永不抛异常。</b>它被 {@code RenderRails#render} 的 HEAD 调用，
     * 一旦有异常冒出去，MTR 会中断整帧的铁轨绘制（1.21.1 那次「铁轨闪烁」就是这么来的）。</p>
     */
    public static void resolveAll() {
        if (disabled) {
            return;
        }
        try {
            resolveAllUnsafe();
        } catch (Throwable throwable) {
            hardFailure(throwable);
        }
    }

    private static void resolveAllUnsafe() {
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
        final long gameTime = level.getGameTime();
        if (gameTime == resolvedGameTime) {
            return;
        }
        final List<Object> entries = SlabRailAccess.snapshot(data);
        if (entries == null) {
            // 这个 MTR 分支换了集合字段：功能降级（轨道保持原生高度），渲染完全不受影响。
            if (!collectionWarned) {
                collectionWarned = true;
                LOGGER.warn("[SmoothLift/SlabRail] 取不到 MTR 的客户端轨道集合（该分支改了内部字段，候选：{}）。"
                        + "半砖节点的钢轨会保持原生高度、不再下沉；铁轨渲染不受影响。", SlabRailAccess.candidates());
            }
            resolvedGameTime = gameTime;
            return;
        }
        final long current = epoch;
        int total = 0;
        int offsetCount = 0;
        for (Object entry : entries) {
            final Object rail = SlabRailAccess.railOf(entry);
            if (rail == null) {
                continue;
            }
            total++;
            try {
                // RailMath / Rail 的成员也走反射：分支改名只会让这条轨道跳过，不会连带崩掉整帧。
                final Object candidate = SlabRailAccess.railMathOf(rail);
                if (!(candidate instanceof RailMath railMath)) {
                    continue;
                }
                if (!(railMath instanceof SlabRailMath math)) {
                    continue;
                }
                if (math.mbm$epoch() == current) {
                    continue;
                }
                // 端点用轨道自己的参数化两端（见类注释：不能用 startVector/endVector 那两个角点）。
                final double length = railMath.getLength();
                final BlockPos startPos = nodeAt(railMath.getPosition(0.0D, false));
                final BlockPos endPos = nodeAt(railMath.getPosition(length, false));
                final double startOffset = offsetAt(level, startPos);
                final double endOffset = offsetAt(level, endPos);
                math.mbm$setOffsets(startOffset, endOffset, current);
                if (startOffset != 0.0D || endOffset != 0.0D) {
                    offsetCount++;
                }
            } catch (Throwable throwable) {
                if (!perRailWarned) {
                    perRailWarned = true;
                    LOGGER.warn("[SmoothLift/SlabRail] 单条轨道解析失败，已跳过（其余轨道照常）：{}", throwable.toString());
                }
            }
        }
        // ★ 只有真正扫完才落标记：万一半路抛了，下一帧还能重试（原来先落标记，正好是闪烁的成因）。
        resolvedGameTime = gameTime;
        if (!summaryLogged) {
            summaryLogged = true;
            LOGGER.info("[SmoothLift/SlabRail] 轨道集合已接入：{}（本轮 {} 条轨道，其中 {} 条下沉 {} 格）",
                    SlabRailAccess.collectionFieldName(), total, offsetCount, -SLAB_OFFSET);
        }
    }

    /** 整体解析失败：只记一次，连续失败到阈值就熔断，避免每帧刷异常。 */
    private static void hardFailure(Throwable throwable) {
        if (++hardFailures == 1) {
            LOGGER.warn("[SmoothLift/SlabRail] 半砖轨道偏移解析整体失败（不影响铁轨渲染）：{}", throwable.toString());
        }
        if (hardFailures >= HARD_FAILURE_LIMIT && !disabled) {
            disabled = true;
            LOGGER.warn("[SmoothLift/SlabRail] 连续 {} 次解析失败，已停用半砖轨道下沉；钢轨恢复 MTR 原生高度。",
                    HARD_FAILURE_LIMIT);
        }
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
        final double offset = computeOffsetAt(level, nodePos);
        OFFSET_CACHE.put(key, offset);
        return offset;
    }

    private static double computeOffsetAt(Level level, BlockPos nodePos) {
        if (!(level.getBlockState(nodePos).getBlock() instanceof SlabNodeBlock)) {
            return 0.0D;
        }
        final BlockPos belowPos = nodePos.below();
        final BlockState below = level.getBlockState(belowPos);
        final VoxelShape shape = below.getShape(level, belowPos);
        if (shape.isEmpty()) {
            return 0.0D;
        }
        final double top = shape.max(Direction.Axis.Y);
        return top > 0.25D && top < 0.75D ? SLAB_OFFSET : 0.0D;
    }

    public static double offsetAt(Level level, Position position) {
        if (position == null) {
            return 0.0D;
        }
        return offsetAt(level, new BlockPos((int) position.getX(), (int) position.getY(), (int) position.getZ()));
    }

    /**
     * 【1.42】给 MTR 客户端替列车现造的「合成轨道」写入半砖偏移（由 {@code SlabPathDataMixin} 在
     * {@code PathData#defaultRail()} 返回时调用）。
     *
     * <p>为什么必须单独处理：列车取位用的是 {@code PathData}，而客户端收到列车数据包时会用
     * 一个**空的** {@code MinecraftClientData} 重建路径，查不到真实轨道，于是每个路径段都用
     * {@code defaultRail()} 新造一条轨道。这些轨道不在客户端轨道集合里，
     * {@link #resolveAll()} 永远碰不到它们 —— 只修真实轨道的话，就是「钢轨落下去、列车浮在半空」。</p>
     *
     * <p><b>★ 本方法挂在 MTR 造轨道的路径上，所以整段包在 try/catch 里</b>：任何链接错误
     * （第三方分支改了 {@code Rail} / {@code PathData} 的成员）最多让偏移保持 0，绝不冒进
     * MTR 的列车路径构建。</p>
     *
     * @param rail 刚造出来的合成轨道
     * @param path 该轨道所属的路径段，用它的两个端点位置决定两端偏移
     */
    public static void applyToSyntheticRail(Rail rail, PathData path) {
        try {
            if (rail == null || path == null) {
                return;
            }
            // 与解析主链同一套容错：RailMath 走反射取（分支改名只会让这条跳过）。
            if (!(SlabRailAccess.railMathOf(rail) instanceof SlabRailMath math)) {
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
        } catch (Throwable throwable) {
            if (!warnedSyntheticRail) {
                warnedSyntheticRail = true;
                LOGGER.warn("[SmoothLift/Slab] 列车路径半砖偏移未生效（不影响列车与铁轨渲染）：{}",
                        throwable.toString());
            }
        }
    }
}
