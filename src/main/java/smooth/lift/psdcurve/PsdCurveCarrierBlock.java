package smooth.lift.psdcurve;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * 【1.43.1204】弯曲屏蔽门的「碰撞载体方块」：无模型、无掉落、不可破坏，
 * 形状由 {@link PsdCurveShapes} 根据曲线门串现算（斜向门板 + 弯曲站台，1/16 格栅格化）。
 * 它同时带着方块实体，由客户端渲染器绘制对应的弯曲屏蔽门模块与弯曲站台段。
 */
public class PsdCurveCarrierBlock extends BaseEntityBlock {

    public static final ResourceLocation CARRIER_ID = new ResourceLocation("smoothlift", "psd_curve_carrier");

    /** 只有注册成功后才非空（ID 被占用时保持 null，不创建未注册的 intrusive holder）。 */
    public static volatile Block CARRIER;
    public static volatile BlockEntityType<PsdCurveCarrierBlockEntity> BE_TYPE;

    private static final MapCodec<PsdCurveCarrierBlock> CODEC = simpleCodec(PsdCurveCarrierBlock::new);

    public PsdCurveCarrierBlock(BlockBehaviour.Properties properties) {
        super(properties);
    }

    public static void register() {
        if (BuiltInRegistries.BLOCK.containsKey(CARRIER_ID)) {
            return;
        }
        Block block = new PsdCurveCarrierBlock(
                BlockBehaviour.Properties.of().strength(-1.0F, 3600000.0F).noOcclusion().noLootTable());
        Registry.register(BuiltInRegistries.BLOCK, CARRIER_ID, block);
        BE_TYPE = Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, CARRIER_ID,
                BlockEntityType.Builder.of(PsdCurveCarrierBlockEntity::new, block).build(null));
        CARRIER = block;
    }

    public static boolean isCarrier(BlockState state) {
        return CARRIER != null && state != null && state.is(CARRIER);
    }

    @Override
    protected MapCodec<? extends BaseEntityBlock> codec() {
        return CODEC;
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new PsdCurveCarrierBlockEntity(pos, state);
    }

    @Override
    public VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        return PsdCurveShapes.collisionShape(level, pos);
    }

    @Override
    public VoxelShape getCollisionShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        return PsdCurveShapes.collisionShape(level, pos);
    }

    @Override
    public VoxelShape getOcclusionShape(BlockState state, BlockGetter level, BlockPos pos) {
        return Shapes.empty();
    }

    @Override
    public RenderShape getRenderShape(BlockState state) {
        return RenderShape.ENTITYBLOCK_ANIMATED;
    }

    @Override
    public Item asItem() {
        return Items.AIR;
    }
}