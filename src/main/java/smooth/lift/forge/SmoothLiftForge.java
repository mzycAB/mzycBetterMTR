package smooth.lift.forge;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.api.distmarker.Dist;
import smooth.lift.PictureBlocks;
import smooth.lift.SmoothLift;
import smooth.lift.net.SLNet;
import smooth.lift.slab.SlabNodes;

/**
 * Forge 1.18.2 的模组入口。
 *
 * <p>1.20.4 那边是 Fabric 的 {@code ModInitializer}/{@code ClientModInitializer}，
 * 这里把两者接到 Forge 的生命周期上：
 * <ul>
 *   <li>构造期：初始化网络层、注册方块/物品/物品组、挂上通用事件桥；</li>
 *   <li>客户端：额外跑 {@code SmoothLiftClient.onInitializeClient()} 并挂客户端事件桥。</li>
 * </ul>
 */
@Mod(SmoothLiftForge.MOD_ID)
public class SmoothLiftForge {

    public static final String MOD_ID = "smooth_lift";

    public SmoothLiftForge() {
        org.slf4j.LoggerFactory.getLogger("smoothlift").info(
                "[SmoothLift/Build] 1.39.11182 · 严格按 MTR3 班次表版 · build 2026-11-14f"
                        + "（进站播报只认 SCHEDULES_FOR_PLATFORM，不做任何预测）");
        SLNet.init();

        MinecraftForge.EVENT_BUS.register(new ForgeEventBridge());

        // 方块/物品走 Forge 的 DeferredRegister，必须挂到 mod 事件总线，
        // 让构造与注册发生在 RegistryEvent 窗口内（此时注册表才被解冻）。
        IEventBus modEventBus = FMLJavaModLoadingContext.get().getModEventBus();
        PictureBlocks.init(modEventBus);
        // 【1.41.11182】半砖轨道节点（mtrslab 命名空间）：没装 MTR4 时内部自己跳过。
        SlabNodes.register(modEventBus);

        new SmoothLift().onInitialize();

        if (FMLEnvironment.dist.isClient()) {
            DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> ClientBootstrap::init);
        }
    }
}