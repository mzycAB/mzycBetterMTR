package smooth.lift.slab;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 【1.41.1211】半砖轨道节点的方块 / 物品注册（从 {@code mtrSlabNode} 模组移植）。
 *
 * <p>注册在 {@link smooth.lift.SmoothLift#onInitialize} 里调用。物品的展示位置由
 * {@code PictureBlocks} 的「MBM」物品组负责（收在这一组的最后一项）。</p>
 *
 * <h2>为什么注册要包一层「MTR 在不在」的判定</h2>
 * <p>本模组对 MTR 是 {@code suggests}（不是硬依赖），游戏完全可能没装 MTR。而半砖节点
 * 必须继承 MTR 的 {@code BlockNode} 才能被 MTR 的轨道工具认出来，那个类不在时
 * 连 {@code new SlabNodeBlock()} 都会 {@code NoClassDefFoundError}。</p>
 * <p>所以：先按**类路径资源**判断 {@code BlockNode} 在不在（不加载任何类，与
 * {@code PsdDoorMixinPlugin} 用的是同一套判据），不在就整块跳过；真正碰 MTR 类型的代码
 * 全部锁在 {@link Holder} 这个内部类里，只有判定通过才会被首次访问。</p>
 *
 * <h2>★ 1.21.1 的判据与 4.0.5 不同</h2>
 * <p>MTR 4.1 把包结构整个换了：没有 {@code org.mtr.mod.*}、也没有 {@code org.mtr.mapping} 映射层，
 * 节点方块直接是 {@code org.mtr.block.BlockNode}（收原版 {@code Properties}）。所以本版本探测的是
 * {@code org/mtr/block/BlockNode.class}，不是 1.20.x 那个 {@code org/mtr/mod/block/BlockNode.class}。</p>
 *
 * <h2>★ 命名空间为什么是 {@code mtrslab}，以及「ID 已占用时连实例都不能创建」</h2>
 * <p>方块/物品 ID 与旧模组 {@code mtrslab:slab_node} **完全一致**：这样已经用过旧模组的存档里
 * 那些节点不会变成「未知方块」。</p>
 *
 * <p><b>实测事故（2026-12-11，用户报「启动即闪退」）</b>：整合包里同时装着旧模组
 * {@code mtrslab 1.0.0}，它先占掉了 {@code mtrslab:slab_node}；原来的写法是
 * 「先把方块 new 出来，再 containsKey 判断要不要注册」——方块留在手里没注册，游戏启动末尾
 * {@code Registry.freeze()} 直接抛：</p>
 *
 * <pre>
 * java.lang.IllegalStateException: Some intrusive holders were not registered:
 *     [Reference{null=Block{minecraft:air}}]
 * </pre>
 *
 * <p>原因在原版 {@code Block} 构造器（{@code Item} 同理）：它一创建就把自己登记成
 * {@code BuiltInRegistries.BLOCK} 的 <b>intrusive holder</b>，只有真正 {@code Registry.register}
 * 之后才会消掉。没注册的实例 = 一个没人认领的 holder ⇒ freeze 时必崩。名字显示成
 * {@code Block{minecraft:air}} 是因为 {@code BLOCK} 是 DefaultedRegistry，未注册的方块取 key
 * 会回落到默认值 {@code air}，并不是说崩在空气上。</p>
 *
 * <p>所以现在的顺序是：<b>先查 ID，确认两个 ID 都空着，才 new 方块和物品并立刻注册</b>。
 * 旧模组在时本模组安静跳过（日志会写明），存档继续由旧模组提供那个方块。</p>
 */
public final class SlabNodes {

    /** 与资源目录 {@code assets/mtrslab} 一致，也与旧模组 {@code mtrSlabNode} 的命名空间一致。 */
    public static final String MOD_ID = "mtrslab";

    public static final ResourceLocation SLAB_NODE_ID = ResourceLocation.fromNamespaceAndPath(MOD_ID, "slab_node");

    private static final Logger LOGGER = LoggerFactory.getLogger("smoothlift");

    private static Boolean mtrPresent;

    private SlabNodes() {
    }

    public static void register() {
        if (!mtrPresent()) {
            LOGGER.info("[SmoothLift/SlabNode] 未检测到 MTR（org.mtr.block.BlockNode）—— 半砖轨道节点跳过注册");
            return;
        }
        Holder.register();
    }

    /**
     * MTR 在不在 —— 只看类路径资源，**不加载类**。
     *
     * <p>用 {@code getResource} 而不 {@code Class.forName}：本方法可能在 Mixin 准备阶段之后、
     * 但仍是极早的初始化时机，把类提前定义进类加载器会让别的模组对同一个类的 mixin
     * 抛 {@code MixinTargetAlreadyLoadedException}（本工程踩过，见 {@code PsdDoorMixinPlugin}）。</p>
     *
     * <p>客户端注册半砖钢轨自愈 tick 前也读它：没装 MTR 时连
     * {@code SlabRailOffsets} 都不去碰。</p>
     */
    public static boolean mtrPresent() {
        if (mtrPresent == null) {
            boolean present;
            try {
                ClassLoader loader = SlabNodes.class.getClassLoader();
                present = loader != null && loader.getResource("org/mtr/block/BlockNode.class") != null;
            } catch (Throwable ignored) {
                present = false;
            }
            mtrPresent = present;
        }
        return mtrPresent;
    }

    /** 只有 MTR 存在时才会被访问的内部类：所有 MTR 类型的引用都锁在这里。 */
    private static final class Holder {

        private Holder() {
        }

        static void register() {
            // ★ 第 0 步必须是「查 ID」，不能是「先 new 再查」：见类注释里那次启动闪退。
            //   （旧模组 mtrSlabNode 同时安装时会走到这个分支。）
            if (BuiltInRegistries.BLOCK.containsKey(SLAB_NODE_ID) || BuiltInRegistries.ITEM.containsKey(SLAB_NODE_ID)) {
                LOGGER.info("[SmoothLift/SlabNode] {} 已被占用（大概是还装着旧模组 mtrSlabNode）—— "
                        + "本模组不再创建第二份方块/物品，跳过注册；存档里的节点仍由旧模组提供", SLAB_NODE_ID);
                return;
            }

            // 4.1 起 BlockNode 就是原版 Block 的子类，不再需要映射层的 holder 包装。
            final Block block = new SlabNodeBlock();

            // 【1.41.1211】物品就是普通 BlockItem：不再带那两行灰色说明（用户要求删掉物品介绍），
            // 所以也不需要专门的 SlabNodeItem 子类。
            final Item item = new BlockItem(block, new Item.Properties());

            // 创建完立刻注册：中间不留「拿在手里没注册」的窗口。
            Registry.register(BuiltInRegistries.BLOCK, SLAB_NODE_ID, block);
            Registry.register(BuiltInRegistries.ITEM, SLAB_NODE_ID, item);

            // 不再单开物品组：这个物品由 PictureBlocks 的「MBM」标签收进**最后一项**
            // （那边按注册表查 SLAB_NODE_ID，查不到就跳过）。这里只负责方块与物品本身。

            LOGGER.info("[SmoothLift/SlabNode] 半砖轨道节点已注册：{}", SLAB_NODE_ID);
        }
    }
}
