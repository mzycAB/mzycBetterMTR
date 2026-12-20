package smooth.lift.psdcurve;

import java.util.List;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.context.UseOnContext;
import java.util.Optional;
import net.minecraft.world.inventory.tooltip.TooltipComponent;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/**
 * 【1.43.1204】弯曲屏蔽门的两个物品：创建器 / 删除器（放进 MBM 标签）。
 * 贴图分别用 MTR 的高屏蔽门贴图与叠加红叉的贴图（见 assets/smoothlift/models/item）。
 */
public final class PsdCurveItems {

    public static final ResourceLocation CREATOR_ID = new ResourceLocation("smoothlift", "psd_creator");
    public static final ResourceLocation DELETER_ID = new ResourceLocation("smoothlift", "psd_deleter");

    public static volatile Item CREATOR;
    public static volatile Item DELETER;

    private PsdCurveItems() {
    }

    public static void register() {
        if (!BuiltInRegistries.ITEM.containsKey(CREATOR_ID)) {
            Item item = new CreatorItem(new Item.Properties());
            Registry.register(BuiltInRegistries.ITEM, CREATOR_ID, item);
            CREATOR = item;
        }
        if (!BuiltInRegistries.ITEM.containsKey(DELETER_ID)) {
            Item item = new DeleterItem(new Item.Properties());
            Registry.register(BuiltInRegistries.ITEM, DELETER_ID, item);
            DELETER = item;
        }
    }

    public static boolean isCreator(ItemStack stack) {
        return stack != null && !stack.isEmpty() && CREATOR != null && stack.is(CREATOR);
    }

    public static boolean isDeleter(ItemStack stack) {
        return stack != null && !stack.isEmpty() && DELETER != null && stack.is(DELETER);
    }

    /** 创建器 / 删除器共用的提示文字与使用逻辑。 */
    public abstract static class CurveItem extends Item {
        private final boolean creator;

        protected CurveItem(Properties properties, boolean creator) {
            super(properties);
            this.creator = creator;
        }

        @Override
        public InteractionResult useOn(UseOnContext ctx) {
            if (!ctx.getLevel().isClientSide) {
                try {
                    PsdCurve.onItemUse(ctx, creator);
                } catch (Throwable ignored) {
                }
            }
            return InteractionResult.sidedSuccess(ctx.getLevel().isClientSide);
        }

        @Override
        public Component getName(ItemStack stack) {
            return Component.literal(creator ? "曲线屏蔽门建造器" : "曲线屏蔽门删除器");
        }

        @Override
        public void appendHoverText(ItemStack stack, @Nullable Level level, List<Component> tooltip, TooltipFlag flag) {
            super.appendHoverText(stack, level, tooltip, flag);
            tooltip.add(Component.literal("长按shift编辑"));
        }

        @Override
        public Optional<TooltipComponent> getTooltipImage(ItemStack stack) {
            return Optional.of(new PsdHoverTooltipComponent());
        }
    }

    public static final class CreatorItem extends CurveItem {
        public CreatorItem(Properties properties) {
            super(properties, true);
        }
    }

    public static final class DeleterItem extends CurveItem {
        public DeleterItem(Properties properties) {
            super(properties, false);
        }
    }
}