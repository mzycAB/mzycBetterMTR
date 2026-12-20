package smooth.lift.client.mixin;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 【1.43.1204】读取物品栏界面当前鼠标悬停的槽位（用于「悬停创建器/删除器 + 按住 Shift 1 秒」进度条）。
 */
@Mixin(AbstractContainerScreen.class)
public interface AbstractContainerScreenAccessor {

    @Accessor("hoveredSlot")
    Slot smoothlift$getHoveredSlot();
}