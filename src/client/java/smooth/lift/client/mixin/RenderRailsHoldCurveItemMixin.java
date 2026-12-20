package smooth.lift.client.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import smooth.lift.psdcurve.PsdCurveItems;

/**
 * 【1.43.1204】手持曲线屏蔽门建造器/删除器时，让 MTR 的 RenderRails 把当前手持物当成「轨道相关物品」，
 * 从而像拿 MTR 刷子/节点连接器一样显示附近铁轨、节点的预览与高亮细节。
 */
@Pseudo
@Mixin(targets = "org.mtr.mod.render.RenderRails")
public abstract class RenderRailsHoldCurveItemMixin {

    @Inject(method = "isHoldingRailRelated", at = @At("RETURN"), cancellable = true, remap = false)
    private static void smoothlift$holdCurveItemShowsRails(CallbackInfoReturnable<Boolean> cir) {
        try {
            if (Boolean.TRUE.equals(cir.getReturnValue())) {
                return;
            }
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = mc == null ? null : mc.player;
            if (player != null && (PsdCurveItems.isCreator(player.getMainHandItem())
                    || PsdCurveItems.isDeleter(player.getMainHandItem())
                    || PsdCurveItems.isCreator(player.getOffhandItem())
                    || PsdCurveItems.isDeleter(player.getOffhandItem()))) {
                cir.setReturnValue(true);
            }
        } catch (Throwable ignored) {
        }
    }
}