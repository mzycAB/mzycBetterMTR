package smooth.lift.client.psdcurve;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderers;
import net.minecraft.nbt.CompoundTag;
import smooth.lift.psdcurve.PsdCurveCarrierBlock;
import smooth.lift.psdcurve.PsdCurveNet;
import smooth.lift.psdcurve.PsdCurveShapes;

/**
 * 【1.43.1204】弯曲屏蔽门的客户端初始化。
 */
public final class PsdCurveClient {

    private PsdCurveClient() {
    }

    public static void init() {
        PsdCurveShapes.openQuery = ClientPsdCurve::isDoorOpen;

        ClientPlayNetworking.registerGlobalReceiver(PsdCurveNet.SYNC_CHANNEL, (client, handler, buf, responseSender) -> {
            CompoundTag tag = buf.readNbt();
            client.execute(() -> ClientPsdCurve.applyTag(tag));
        });
        // /wqpbm clear：服务端发来确认请求，客户端弹窗；确认后再发包回服务端执行删除。
        ClientPlayNetworking.registerGlobalReceiver(PsdCurveNet.OPEN_CLEAR_CONFIRM_CHANNEL, (client, handler, buf, responseSender) -> {
            final String dimension = buf.readUtf();
            client.execute(() -> ClientPsdCurve.openClearConfirm(dimension));
        });

        ClientTickEvents.END_CLIENT_TICK.register(ClientPsdCurve::tick);
        if (PsdCurveCarrierBlock.BE_TYPE != null) {
            BlockEntityRenderers.register(PsdCurveCarrierBlock.BE_TYPE, PsdCurveCarrierRenderer::new);
        }
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> ClientPsdCurve.clear());
        PsdCurveHover.init();
    }
}