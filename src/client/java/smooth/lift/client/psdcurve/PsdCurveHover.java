package smooth.lift.client.psdcurve;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.TooltipComponentCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.world.inventory.Slot;
import smooth.lift.client.mixin.AbstractContainerScreenAccessor;
import smooth.lift.psdcurve.PsdCurveItems;
import smooth.lift.psdcurve.PsdHoverTooltipComponent;

/**
 * 【1.43.1204】物品栏里悬停创建器 / 删除器并按住 Shift：提示文字下方进度条推进，满 1 秒进入预设编辑器。
 */
public final class PsdCurveHover {

    private static long startMs = 0L;
    private static float progress = 0.0F;
    private static Slot lastSlot;

    private PsdCurveHover() {
    }

    public static void init() {
        ClientTickEvents.END_CLIENT_TICK.register(PsdCurveHover::tick);
        TooltipComponentCallback.EVENT.register(component ->
                component instanceof PsdHoverTooltipComponent ? new HoverBarTooltip() : null);
    }

    private static void tick(Minecraft mc) {
        Screen screen = mc.screen;
        boolean active = false;
        Slot slot = null;
        if (screen instanceof AbstractContainerScreen<?> container) {
            slot = ((AbstractContainerScreenAccessor) container).smoothlift$getHoveredSlot();
            if (slot != null && slot.hasItem()
                    && (PsdCurveItems.isCreator(slot.getItem()) || PsdCurveItems.isDeleter(slot.getItem()))) {
                active = true;
            }
        }
        if (!active) {
            startMs = 0L;
            progress = 0.0F;
            lastSlot = null;
            return;
        }
        if (lastSlot != slot) {
            lastSlot = slot;
            startMs = 0L;
            progress = 0.0F;
        }
        if (!Screen.hasShiftDown()) {
            startMs = 0L;
            progress = 0.0F;
            return;
        }
        long now = System.currentTimeMillis();
        if (startMs == 0L) {
            startMs = now;
            progress = 0.0F;
            return;
        }
        progress = Math.min(1.0F, (now - startMs) / 1000.0F);
        if (progress >= 1.0F) {
            startMs = 0L;
            progress = 0.0F;
            mc.setScreen(new PsdCurvePresetScreen(ClientPsdCurve.PRESET.copy()));
        }
    }

    /** 物品提示「长按shift编辑」下方的进度条（随悬停 & Shift 实时推进）。 */
    private static final class HoverBarTooltip implements ClientTooltipComponent {
        private static final int W = 96;
        private static final int H = 5;

        @Override
        public int getHeight() {
            return H + 5;
        }

        @Override
        public int getWidth(Font font) {
            return W;
        }

        @Override
        public void renderImage(Font font, int x, int y, GuiGraphics g) {
            final int by = y + 2;
            // 外框 + 底槽 + 绿色进度
            g.fill(x - 1, by - 1, x + W + 1, by + H + 1, 0xFF000000);
            g.fill(x, by, x + W, by + H, 0xFF3A3A3A);
            final int fill = Math.max(0, Math.min(W, (int) (W * progress)));
            if (fill > 0) {
                g.fill(x, by, x + fill, by + H, 0xFF2BD46A);
            }
        }
    }
}