package smooth.lift.slab;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.RegisterEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Supplier;

/**
 * 【1.41.11201】半砖轨道节点的方块 / 物品注册（从 {@code mtrSlabNode} 模组移植）。
 *
 * <p>物品的展示位置由 {@code PictureBlocks} 的「MBM」物品组负责（收在这一组的最后一项）。</p>
 *
 * <h2>为什么注册要包一层「MTR 在不在」的判定</h2>
 * <p>本模组对 MTR 是 {@code suggests}（不是硬依赖），游戏完全可能没装 MTR。而半砖节点
 * 必须继承 MTR 的 {@code BlockNode} 才能被 MTR 的轨道工具认出来，那个类不在时
 * 连 {@code new SlabNodeBlock()} 都会 {@code NoClassDefFoundError}。</p>
 * <p>所以：先按**类路径资源**判断 {@code BlockNode} 在不在（不加载任何类，与
 * {@code Mtr3LiftMixinPlugin} 用的是同一套判据），不在就整块跳过。</p>
 *
 * <h2>★ MTR 3 与 MTR 4 是两套方块类</h2>
 * <p>MTR 4 的节点是 {@code org.mtr.mod.block.BlockNode}，MTR 3 的节点是
 * {@code mtr.block.BlockNode} —— 两个毫无关系的类。所以注册按「MTR4 优先、否则 MTR3」
 * 二选一，两套逻辑分别锁在 {@link Mtr4} / {@link Mtr3} 内部类里，
 * 避免 MTR3 那套在只装 MTR4 的环境里被链接（类加载时机问题，见 {@code Mtr3LiftMixinPlugin}）。</p>
 *
 * <h2>★ 为什么 MTR3 用另一个方块 ID</h2>
 * <p>两版 MTR 画连通节点的方块模型不同：MTR4 的 {@code rail} blockstate **没有**连通态模型
 * （连通节点由 {@code RenderRails#renderNode} 现画一根扁条），MTR3 的 {@code rail} blockstate
 * 连通态用 {@code mtr:block/rail_connection*} 模型。同一个 ID 只能挂一份 blockstate，
 * 硬塞连通模型会让 MTR4 下「模型 + 现画的扁条」叠成双份。所以 MTR3 走独立 ID
 * {@code mtrslab:slab_node3}（名称/图标/行为完全一样，玩家看不到 ID 区别）。</p>
 *
 * <h2>为什么走 {@link RegisterEvent} 而不是直接 {@code Registry.register}</h2>
 * <p>Forge 在模组构造期已经把原版注册表冻上了（与 {@code PictureBlocks} 同一个原因），
 * 直接 {@code Registry.register} 会抛「Registry is already frozen」。所以这里和
 * {@code PictureBlocks} 一样挂到 mod 事件总线的 {@link RegisterEvent} 上：BLOCK 段里现造方块，
 * ITEM 段里现造物品 —— 那时注册表由 Forge 临时解冻。</p>
 */
public final class SlabNodes {

    /** 与资源目录 {@code assets/mtrslab} 一致，也与旧模组 {@code mtrSlabNode} 的命名空间一致。 */
    public static final String MOD_ID = "mtrslab";

    /** MTR 4 用的方块 ID（资源见 {@code blockstates/slab_node.json}）。 */
    public static final ResourceLocation SLAB_NODE_ID = new ResourceLocation(MOD_ID, "slab_node");

    /** MTR 3 用的方块 ID（资源见 {@code blockstates/slab_node3.json}，连通态用模型画）。 */
    public static final ResourceLocation SLAB_NODE3_ID = new ResourceLocation(MOD_ID, "slab_node3");

    private static final Logger LOGGER = LoggerFactory.getLogger("smoothlift");

    private static Boolean mtr4;

    private static Boolean mtr3;

    /** BLOCK 段里现造出来的方块，留给 ITEM 段用（同一个注册循环内有序）。 */
    private static Block block;

    private SlabNodes() {
    }

    /**
     * 挂到 Forge 的 mod 事件总线（在 {@code SmoothLift} 构造期调用）。
     *
     * <p>没装 MTR 时连监听器都不挂：整条链路在启动日志里只留一行「跳过注册」。</p>
     */
    public static void register(IEventBus modEventBus) {
        if (mtr4Present()) {
            Mtr4.register(modEventBus);
            return;
        }
        if (mtr3Present()) {
            Mtr3.register(modEventBus);
            return;
        }
        LOGGER.info("[SmoothLift/SlabNode] 未检测到 MTR（org.mtr.mod.block.BlockNode / mtr.block.BlockNode）"
                + "—— 半砖轨道节点跳过注册");
    }

    /**
     * MTR 4 在不在 —— 只看类路径资源，**不加载类**。
     *
     * <p>用 {@code getResource} 而不 {@code Class.forName}：本方法可能在 Mixin 准备阶段之后、
     * 但仍是极早的初始化时机，把类提前定义进类加载器会让别的模组对同一个类的 mixin
     * 抛 {@code MixinTargetAlreadyLoadedException}（本工程踩过，见 {@code Mtr3LiftMixinPlugin}）。
     */
    public static boolean mtr4Present() {
        if (mtr4 == null) {
            mtr4 = classPresent("org.mtr.mod.block.BlockNode") || classPresent("org.mtr.block.BlockNode");
        }
        return mtr4;
    }

    /** MTR 3 在不在（{@code mtr.*} 包是 3.x 独有）；判据同样是读资源。 */
    public static boolean mtr3Present() {
        if (mtr3 == null) {
            mtr3 = classPresent("mtr.block.BlockNode");
        }
        return mtr3;
    }

    /** 任一大版本的 MTR 在不在（客户端注册半砖钢轨自愈 tick 前读它）。 */
    public static boolean mtrPresent() {
        return mtr4Present() || mtr3Present();
    }

    private static boolean classPresent(String name) {
        try {
            ClassLoader loader = SlabNodes.class.getClassLoader();
            return loader != null && loader.getResource(name.replace('.', '/') + ".class") != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 这个方块是不是半砖轨道节点（MTR4 版、MTR3 版、或旧模组 {@code mtrslab} 提供的都算）。
     *
     * <p>客户端算偏移时用它判定「这个节点要不要下沉半格」。用 ID 而不是
     * {@code instanceof SlabNodeBlock}：MTR3 版是另一个类，旧模组占着 ID 时更是别人的类。</p>
     */
    public static boolean isSlabNode(Block candidate) {
        if (candidate == null) {
            return false;
        }
        if (block != null && block == candidate) {
            return true;
        }
        try {
            final ResourceLocation id = BuiltInRegistries.BLOCK.getKey(candidate);
            return SLAB_NODE_ID.equals(id) || SLAB_NODE3_ID.equals(id);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 物品组里要不要放这一项（MTR 不在、或 ID 被占时是 false）。 */
    public static boolean available() {
        return block != null && BuiltInRegistries.BLOCK.getKey(block) != null;
    }

    /** 物品组里展示的那一格（调用前先问 {@link #available()}）。 */
    public static net.minecraft.world.item.ItemStack displayStack() {
        return available() ? new net.minecraft.world.item.ItemStack(block) : net.minecraft.world.item.ItemStack.EMPTY;
    }

    /** MTR 4 的注册（{@link SlabNodeBlock} 只在这个内部类里被触碰）。 */
    private static final class Mtr4 {

        private Mtr4() {
        }

        static void register(IEventBus modEventBus) {
            modEventBus.addListener(SlabNodes::onRegister4);
            LOGGER.info("[SmoothLift/SlabNode] 半砖轨道节点（MTR 4）注册已排队：{}", SLAB_NODE_ID);
        }
    }

    /** MTR 3 的注册（{@link SlabNodeBlockMtr3} 只在这个内部类里被触碰）。 */
    private static final class Mtr3 {

        private Mtr3() {
        }

        static void register(IEventBus modEventBus) {
            modEventBus.addListener(SlabNodes::onRegister3);
            LOGGER.info("[SmoothLift/SlabNode] 半砖轨道节点（MTR 3）注册已排队：{}", SLAB_NODE3_ID);
        }
    }

    private static void onRegister4(RegisterEvent event) {
        if (event.getRegistryKey().equals(Registries.BLOCK)) {
            registerBlock(event, SLAB_NODE_ID, SlabNodeBlock::new);
        } else if (event.getRegistryKey().equals(Registries.ITEM)) {
            registerItem(event, SLAB_NODE_ID);
        }
    }

    private static void onRegister3(RegisterEvent event) {
        if (event.getRegistryKey().equals(Registries.BLOCK)) {
            registerBlock(event, SLAB_NODE3_ID, SlabNodeBlockMtr3::new);
        } else if (event.getRegistryKey().equals(Registries.ITEM)) {
            registerItem(event, SLAB_NODE3_ID);
        }
    }

    private static void registerBlock(RegisterEvent event, ResourceLocation id, Supplier<Block> factory) {
        // ★ 第 0 步必须是「查 ID」，不能是「先 new 再查」。
        //   未注册的 Block 实例会留在 BuiltInRegistries 的 intrusive holder 里，启动末尾 freeze 时直接崩。
        if (BuiltInRegistries.BLOCK.containsKey(id)) {
            LOGGER.info("[SmoothLift/SlabNode] {} 已被占用（大概是还装着旧模组 mtrSlabNode）—— "
                    + "本模组不再创建第二份方块，跳过注册", id);
            return;
        }
        block = factory.get();
        event.register(Registries.BLOCK, helper -> helper.register(id, block));
        LOGGER.info("[SmoothLift/SlabNode] 半砖轨道节点方块已注册：{}", id);
    }

    private static void registerItem(RegisterEvent event, ResourceLocation id) {
        if (BuiltInRegistries.ITEM.containsKey(id)) {
            return;
        }
        final Block target = block != null ? block : BuiltInRegistries.BLOCK.get(id);
        // 物品就是普通 BlockItem：不带物品介绍（用户要求删掉那两行灰色说明）。
        event.register(Registries.ITEM, helper -> helper.register(id, new BlockItem(target, new Item.Properties())));
        LOGGER.info("[SmoothLift/SlabNode] 半砖轨道节点物品已注册：{}", id);
    }
}
