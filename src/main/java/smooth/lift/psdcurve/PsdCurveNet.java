package smooth.lift.psdcurve;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.FriendlyByteBuf;

/**
 * 【1.43.1204】弯曲屏蔽门的网络通道：服务端把整份数据（预设 + 门串）推给客户端，客户端保存预设。
 */
public final class PsdCurveNet {

    public static final ResourceLocation SYNC_CHANNEL = new ResourceLocation("smoothlift", "psd_curve_sync");
    public static final ResourceLocation SAVE_PRESET_CHANNEL = new ResourceLocation("smoothlift", "psd_curve_save_preset");
    /** 【修订】单独修改某一条弯曲屏蔽门（run）自己的预设：long runId + CompoundTag(preset)。 */
    public static final ResourceLocation MODIFY_RUN_PRESET_CHANNEL = new ResourceLocation("smoothlift", "psd_curve_modify_run_preset");
    /** 【修订】刷子/石斧右键吊板循环线路图·方向牌方向（同 MTR BlockPSDTop.ARROW_DIRECTION）：long runId。 */
    public static final ResourceLocation CYCLE_DIRECTION_CHANNEL = new ResourceLocation("smoothlift", "psd_curve_cycle_direction");
    /** 【修订】剪刀右键高屏蔽门：切换 MTR PERSISTENT 吊板形态，long runId。 */
    public static final ResourceLocation TOGGLE_BEAM_FORM_CHANNEL = new ResourceLocation("smoothlift", "psd_curve_toggle_beam_form");
    /** 【修订】删除器右键曲线屏蔽门 → 确认弹窗点「是」后请求删除整串曲线屏蔽门：long runId。 */
    public static final ResourceLocation DELETE_RUN_CHANNEL = new ResourceLocation("smoothlift", "psd_curve_delete_run");
    /** /wqpbm clear：服务端让执行者客户端弹确认窗：String 维度 id。 */
    public static final ResourceLocation OPEN_CLEAR_CONFIRM_CHANNEL = new ResourceLocation("smoothlift", "psd_curve_open_clear_confirm");
    /** /wqpbm clear 确认后客户端请求删除该维度全部弯曲屏蔽门：String 维度 id。 */
    public static final ResourceLocation CLEAR_DIMENSION_CHANNEL = new ResourceLocation("smoothlift", "psd_curve_clear_dimension");

    private PsdCurveNet() {
    }

    public static void registerServerHandlers() {
        ServerPlayNetworking.registerGlobalReceiver(SAVE_PRESET_CHANNEL, (server, player, handler, buf, responseSender) -> {
            CompoundTag tag = buf.readNbt();
            server.execute(() -> {
                if (tag == null) {
                    return;
                }
                PsdCurveData data = PsdCurveData.get(server);
                data.preset = PsdCurvePreset.fromTag(tag);
                data.setDirty();
                broadcast(server);
            });
        });
        // 【修订】单独修改某一条弯曲屏蔽门（run）自己的预设：只改这条 run 的 preset 并按新预设重建这条门串，全局预置不动。
        ServerPlayNetworking.registerGlobalReceiver(MODIFY_RUN_PRESET_CHANNEL, (server, player, handler, buf, responseSender) -> {
            final long runId = buf.readLong();
            CompoundTag tag = buf.readNbt();
            server.execute(() -> {
                if (tag == null) {
                    return;
                }
                PsdCurve.modifyRunPreset(server, player, runId, PsdCurvePreset.fromTag(tag));
            });
        });
        // 【修订】刷子/石斧右键吊板：循环这条门串的线路图 / 方向牌方向（MTR BlockPSDTop 的刷子右键行为）。
        ServerPlayNetworking.registerGlobalReceiver(CYCLE_DIRECTION_CHANNEL, (server, player, handler, buf, responseSender) -> {
            final long runId = buf.readLong();
            server.execute(() -> PsdCurve.cycleRunDirection(server, player, runId));
        });
        // 【修订】剪刀右键高屏蔽门：普通形态 ↔ MTR PERSISTENT 吊板形态，整条门串立即同步。
        ServerPlayNetworking.registerGlobalReceiver(TOGGLE_BEAM_FORM_CHANNEL, (server, player, handler, buf, responseSender) -> {
            final long runId = buf.readLong();
            server.execute(() -> PsdCurve.toggleRunBeamForm(server, player, runId));
        });
        // 【修订】删除器右键曲线屏蔽门 → 确认弹窗点「是」后删除这串曲线屏蔽门。
        ServerPlayNetworking.registerGlobalReceiver(DELETE_RUN_CHANNEL, (server, player, handler, buf, responseSender) -> {
            final long runId = buf.readLong();
            server.execute(() -> PsdCurve.deleteRunById(server, player, runId));
        });
        // /wqpbm clear 确认后：删除执行者所在维度的全部弯曲屏蔽门（再次校验 OP 权限与维度）。
        ServerPlayNetworking.registerGlobalReceiver(CLEAR_DIMENSION_CHANNEL, (server, player, handler, buf, responseSender) -> {
            final String dimension = buf.readUtf();
            server.execute(() -> PsdCurve.clearDimension(server, player, dimension));
        });
    }

    public static void broadcast(MinecraftServer server) {
        if (server == null) {
            return;
        }
        CompoundTag tag = PsdCurveData.get(server).save(new CompoundTag());
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            sendTag(player, tag);
        }
    }

    public static void syncTo(ServerPlayer player) {
        if (player == null) {
            return;
        }
        try {
            CompoundTag tag = PsdCurveData.get(player.server).save(new CompoundTag());
            sendTag(player, tag);
        } catch (Throwable ignored) {
        }
    }

    private static void sendTag(ServerPlayer player, CompoundTag tag) {
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeNbt(tag);
        ServerPlayNetworking.send(player, SYNC_CHANNEL, buf);
    }
}