package smooth.lift.psdcurve;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 【1.43.1204】弯曲屏蔽门：服务端逻辑（创建器 / 删除器 / 随轨自动清理 / 同步）。
 */
public final class PsdCurve {

    private static final Map<UUID, BlockPos> CREATOR_START = new HashMap<>();
    private static final Map<UUID, BlockPos> DELETER_START = new HashMap<>();
    /** v13 旧门串自动按当前排布算法重建时，防止同一条门串重复发起查询。 */
    private static final java.util.Set<Long> AUTO_REBUILDING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private PsdCurve() {
    }

    /** 在 {@code SmoothLift.onInitialize} 里调用。 */
    public static void init() {
        PsdCurveCarrierBlock.register();
        PsdCurveItems.register();
        PsdCurveNet.registerServerHandlers();

        ServerTickEvents.END_SERVER_TICK.register(PsdCurve::serverTick);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            try {
                PsdCurveNet.syncTo(handler.player);
            } catch (Throwable ignored) {
            }
        });
    }

    // ------------------------------------------------------------------
    // 物品点击
    // ------------------------------------------------------------------

    public static void onItemUse(UseOnContext ctx, boolean creator) {
        Level level = ctx.getLevel();
        if (!(level instanceof ServerLevel serverLevel) || !(ctx.getPlayer() instanceof ServerPlayer player)) {
            return;
        }
        BlockPos clicked = ctx.getClickedPos();
        // 【修订】删除器右键曲线屏蔽门由客户端确认弹窗 + DELETE_RUN_CHANNEL 处理，服务端这里静默忽略载体格上的物品点击。
        if (!creator && PsdCurveCarrierBlock.isCarrier(serverLevel.getBlockState(clicked))) {
            return;
        }
        if (!PsdCurveMtr.isRailNode(serverLevel.getBlockState(clicked))) {
            player.displayClientMessage(Component.literal("请点击 MTR 轨道节点"), true);
            return;
        }
        Map<UUID, BlockPos> starts = creator ? CREATOR_START : DELETER_START;
        BlockPos first = starts.get(player.getUUID());
        if (first == null) {
            starts.put(player.getUUID(), clicked.immutable());
            player.displayClientMessage(Component.literal("已选择节点A（后端），请点击节点B（前端）"), true);
            return;
        }
        starts.remove(player.getUUID());
        if (first.equals(clicked)) {
            player.displayClientMessage(Component.literal("已取消选择"), true);
            return;
        }
        final BlockPos start = first;
        final BlockPos end = clicked.immutable();
        try {
            PsdCurveMtr.lookupRail(serverLevel, start, end, player, handle -> serverLevel.getServer().execute(() -> {
                if (handle == null) {
                    player.displayClientMessage(Component.literal("未找到这两个节点之间的轨道"), true);
                    return;
                }
                if (creator) {
                    generate(serverLevel, player, start, end, handle);
                } else {
                    remove(serverLevel, player, start, end);
                }
            }));
        } catch (Throwable t) {
            player.displayClientMessage(Component.literal("未找到这两个节点之间的轨道"), true);
        }
    }

    private static void generate(ServerLevel level, ServerPlayer player, BlockPos start, BlockPos end,
                                 PsdCurveMtr.RailHandle handle) {
        MinecraftServer server = level.getServer();
        if (server == null) {
            return;
        }
        PsdCurveData data = PsdCurveData.get(server);
        PsdCurvePreset preset = data.preset.copy();
        if (preset.doorType == PsdCurvePreset.TYPE_NONE && preset.glassType == PsdCurvePreset.TYPE_NONE
                && preset.endType == PsdCurvePreset.END_NONE) {
            player.displayClientMessage(Component.literal("预设里门、玻璃、尾端都为空，无法生成"), true);
            return;
        }
        // 站台方块选「无」时不校验、不铺站台；只铺门/玻璃/转角
        if (preset.hasPlatform()) {
            Block platformBlock = resolveBlock(preset.platformBlock);
            if (platformBlock == null) {
                player.displayClientMessage(Component.literal("站台方块类型无效：" + preset.platformBlock), true);
                return;
            }
        }
        List<PsdCurveLayout.Sample> samples = (List<PsdCurveLayout.Sample>) PsdCurveLayout.applyEndOffsets(
                handle.sampleFrom(start), preset.frontOffset, preset.backOffset);
        PsdCurveLayout.Result layout = PsdCurveLayout.build(samples, preset);
        if (layout.modules.isEmpty() && layout.carriers.isEmpty()) {
            player.displayClientMessage(Component.literal("轨道太短或预设为空，未生成任何内容"), true);
            return;
        }

        // 规范方向：nodeA.asLong <= nodeB.asLong；side 相对 nodeA→nodeB
        boolean forward = start.asLong() <= end.asLong();
        BlockPos nodeA = forward ? start : end;
        BlockPos nodeB = forward ? end : start;
        int side = forward ? 1 : -1;
        String dim = level.dimension().location().toString();
        PsdCurveRun old = data.findByRail(dim, nodeA, nodeB, side);
        if (old != null) {
            deleteRun(server, data, old);
        }

        PsdCurveRun run = new PsdCurveRun();
        run.id = data.nextId++;
        run.dimension = dim;
        run.nodeA = nodeA;
        run.nodeB = nodeB;
        run.side = side;
        run.preset = preset;
        // 布局已按 v11 规则生成（站台带两端先裁到模块外缘，再按 deepPlatform 延长）
        run.version = 12;
        run.modules.addAll(layout.modules);

        // 【1.43.1204 修订】站台不再放实体方块：站台带数据随门串保存，由客户端渲染成弯曲站台
        run.platformStrip.addAll(layout.platformStrip);
        run.platformWidth = layout.platformWidth;

        // 1) 碰撞载体方块（门板 + 弯曲站台），并在每格方块实体上登记它负责渲染的模块 / 站台段
        final java.util.LinkedHashSet<Long> placed = new java.util.LinkedHashSet<>();
        if (PsdCurveCarrierBlock.CARRIER != null) {
            BlockState carrierState = PsdCurveCarrierBlock.CARRIER.defaultBlockState();
            for (long packed : layout.carriers) {
                BlockPos p = BlockPos.of(packed);
                if (!level.isLoaded(p)) {
                    continue;
                }
                BlockState cur = level.getBlockState(p);
                if (cur.isAir() || cur.canBeReplaced()) {
                    level.setBlock(p, carrierState, 3);
                }
                // 【修订】不管这格是不是本次新放的（可能是之前残留的同款载体），只要现在是载体就纳入本串并参与模块分配；
                // 旧逻辑只把「本次新放的」记进 placed，压在已有载体格上的模块找不到锚点 → 整节不渲染，墙上缺一块。
                if (PsdCurveCarrierBlock.isCarrier(level.getBlockState(p))) {
                    run.carriers.add(p.asLong());
                    placed.add(p.asLong());
                }
            }
            Map<Long, List<Integer>> modAssign = new HashMap<>();
            for (int mi = 0; mi < run.modules.size(); mi++) {
                PsdCurveRun.Module m = run.modules.get(mi);
                long anchor = findAnchorCell(placed, (int) Math.floor(m.x), (int) Math.floor(m.y), (int) Math.floor(m.z));
                if (anchor != Long.MIN_VALUE) {
                    modAssign.computeIfAbsent(anchor, k -> new ArrayList<>()).add(mi);
                }
            }
            Map<Long, List<Integer>> segAssign = new HashMap<>();
            List<PsdCurveRun.PlatformPoint> strip = run.platformStrip;
            for (int si = 0; si + 1 < strip.size(); si++) {
                PsdCurveRun.PlatformPoint a = strip.get(si);
                PsdCurveRun.PlatformPoint b = strip.get(si + 1);
                int mx = (int) Math.floor((a.x + b.x) * 0.5D);
                int mz = (int) Math.floor((a.z + b.z) * 0.5D);
                int my = (int) Math.floor(a.y - 1.0E-4F);
                long anchor = findAnchorCell(placed, mx, my, mz);
                if (anchor != Long.MIN_VALUE) {
                    segAssign.computeIfAbsent(anchor, k -> new ArrayList<>()).add(si);
                }
            }
            java.util.LinkedHashSet<Long> anchors = new java.util.LinkedHashSet<>();
            anchors.addAll(modAssign.keySet());
            anchors.addAll(segAssign.keySet());
            for (long a : anchors) {
                BlockPos p = BlockPos.of(a);
                if (level.getBlockEntity(p) instanceof PsdCurveCarrierBlockEntity be) {
                    be.setPayload(run.id, toIntArray(modAssign.get(a)), toIntArray(segAssign.get(a)));
                    level.sendBlockUpdated(p, be.getBlockState(), be.getBlockState(), 3);
                }
            }
        }
        data.runs.add(run);
        data.setDirty();
        PsdCurveShapes.invalidate();
        PsdCurveNet.broadcast(server);
        player.displayClientMessage(Component.literal("已生成弯曲屏蔽门（" + run.modules.size() + " 节）"), true);
    }

    /**
     * 【修订】「修改」某条弯曲屏蔽门自己的预设（石斧右键玻璃 → 预设界面右下角「修改」）：
     * 先更新 run.preset，再按新预设从轨道重新采样、重新排布并重建这条门串（模块 / 载体方块 / 方块实体负载 / 站台带全部立刻重算），
     * 最后广播同步给客户端，墙面立即按新预设变化。
     */
    public static void modifyRunPreset(MinecraftServer server, ServerPlayer player, long runId, PsdCurvePreset newPreset) {
        if (server == null || newPreset == null) {
            return;
        }
        PsdCurveData data = PsdCurveData.get(server);
        PsdCurveRun run = data.findById(runId);
        if (run == null) {
            return;
        }
        final ServerLevel level = levelOf(server, run.dimension);
        if (level == null) {
            return;
        }
        run.preset = newPreset;
        final boolean allNone = newPreset.doorType == PsdCurvePreset.TYPE_NONE
                && newPreset.glassType == PsdCurvePreset.TYPE_NONE
                && newPreset.cornerStyle == PsdCurvePreset.TYPE_NONE;
        if (allNone) {
            data.setDirty();
            PsdCurveShapes.invalidate();
            PsdCurveNet.broadcast(server);
            return;
        }
        // 与生成时相同的采样方向：第一次点击的节点 = side>0 时的 nodeA / side<0 时的 nodeB
        final BlockPos start = run.side < 0 ? run.nodeB : run.nodeA;
        final BlockPos end = run.side < 0 ? run.nodeA : run.nodeB;
        try {
            PsdCurveMtr.lookupRail(level, start, end, player, handle -> server.execute(() -> {
                if (handle != null) {
                    try {
                        rebuildRun(level, run, handle, start);
                    } catch (Throwable ignored) {
                    }
                }
                data.setDirty();
                PsdCurveShapes.invalidate();
                PsdCurveNet.broadcast(server);
            }));
        } catch (Throwable t) {
            data.setDirty();
            PsdCurveShapes.invalidate();
            PsdCurveNet.broadcast(server);
        }
    }

    /**
     * 【修订】刷子/石斧右键吊板：循环线路图 / 方向牌方向（0→1→2→3→0，整条门串一起变）。
     * 同 MTR BlockPSDTop.onUse2 + ARROW_DIRECTION(propagate_property)：bit0 = 方向箭头朝左、bit1 = 朝右（双向），
     * 玻璃上方的线路图在 bit1 置位时反向镜像。
     */
    public static void cycleRunDirection(MinecraftServer server, ServerPlayer player, long runId) {
        if (server == null) {
            return;
        }
        PsdCurveData data = PsdCurveData.get(server);
        PsdCurveRun run = data.findById(runId);
        if (run == null) {
            return;
        }
        run.arrowDirection = (run.arrowDirection + 1) & 3;
        data.setDirty();
        PsdCurveShapes.invalidate();
        PsdCurveNet.broadcast(server);
    }

    /**
     * 【修订】剪刀右键高屏蔽门：普通顶板 ↔ MTR PERSISTENT 吊板形态（再次右键恢复），整条门串立即生效。
     * 对应 MTR BlockPSDTop.setState：门→ARROW、玻璃→ROUTE、尾端→BLANK；本模组由模块 kind 自动决定显示内容。
     */
    public static void toggleRunBeamForm(MinecraftServer server, ServerPlayer player, long runId) {
        if (server == null) {
            return;
        }
        PsdCurveData data = PsdCurveData.get(server);
        PsdCurveRun run = data.findById(runId);
        if (run == null) {
            return;
        }
        run.beamForm = !run.beamForm;
        data.setDirty();
        PsdCurveShapes.invalidate();
        PsdCurveNet.broadcast(server);
    }

    /** 按 run.preset 从轨道重新排布这条门串：更新 modules / 站台带 / 载体方块并重新分配方块实体负载。 */
    private static boolean rebuildRun(ServerLevel level, PsdCurveRun run, PsdCurveMtr.RailHandle handle, BlockPos start) {
        final PsdCurvePreset preset = run.preset;
        List<PsdCurveLayout.Sample> samples = (List<PsdCurveLayout.Sample>) PsdCurveLayout.applyEndOffsets(
                handle.sampleFrom(start), preset.frontOffset, preset.backOffset);
        PsdCurveLayout.Result layout = PsdCurveLayout.build(samples, preset);
        if (layout.modules.isEmpty() && layout.carriers.isEmpty()) {
            return false; // 预算不出内容：保留原布局
        }
        final java.util.LinkedHashSet<Long> newCells = new java.util.LinkedHashSet<>(layout.carriers);
        // 先确认新旧载体所在的区块都已加载，避免改一半
        for (long packed : run.carriers) {
            if (!level.isLoaded(BlockPos.of(packed))) {
                return false;
            }
        }
        for (long packed : newCells) {
            if (!level.isLoaded(BlockPos.of(packed))) {
                return false;
            }
        }
        final int platformY = layout.platformStrip.isEmpty()
                ? (int) Math.floor(run.nodeA.getY())
                : (int) Math.floor(layout.platformStrip.get(0).y - 1.0E-4F);
        if (PsdCurveCarrierBlock.CARRIER != null) {
            BlockState carrierState = PsdCurveCarrierBlock.CARRIER.defaultBlockState();
            // 1) 清掉不再属于新布局的旧载体方块
            for (long packed : new ArrayList<>(run.carriers)) {
                if (!newCells.contains(packed)) {
                    BlockPos p = BlockPos.of(packed);
                    if (PsdCurveCarrierBlock.isCarrier(level.getBlockState(p))) {
                        level.setBlock(p, Blocks.AIR.defaultBlockState(), 2);
                    }
                }
            }
            // 2) 换上新的模块 / 站台带数据
            run.modules.clear();
            run.modules.addAll(layout.modules);
            run.platformStrip.clear();
            run.platformStrip.addAll(layout.platformStrip);
            run.platformWidth = layout.platformWidth;
            run.version = 15;
            run.platform.clear();
            // 3) 补齐 / 重列载体方块（已有同款载体的格子直接复用）
            run.carriers.clear();
            for (long packed : newCells) {
                BlockPos p = BlockPos.of(packed);
                BlockState cur = level.getBlockState(p);
                if (!PsdCurveCarrierBlock.isCarrier(cur) && (cur.isAir() || cur.canBeReplaced())) {
                    level.setBlock(p, carrierState, 3);
                }
                if (PsdCurveCarrierBlock.isCarrier(level.getBlockState(p))) {
                    run.carriers.add(packed);
                }
            }
            // 4) 重新分配每个载体方块实体负责的模块 / 站台段（不再用到的 BE 负载会被清空）
            reassignCarriers(level, run, platformY);
        }
        return true;
    }

    private static void remove(ServerLevel level, ServerPlayer player, BlockPos start, BlockPos end) {
        MinecraftServer server = level.getServer();
        if (server == null) {
            return;
        }
        PsdCurveData data = PsdCurveData.get(server);
        boolean forward = start.asLong() <= end.asLong();
        BlockPos nodeA = forward ? start : end;
        BlockPos nodeB = forward ? end : start;
        int side = forward ? 1 : -1;
        PsdCurveRun run = data.findByRail(level.dimension().location().toString(), nodeA, nodeB, side);
        if (run == null) {
            player.displayClientMessage(Component.literal("这一侧没有可删除的弯曲屏蔽门"), true);
            return;
        }
        deleteRun(server, data, run);
        data.setDirty();
        PsdCurveShapes.invalidate();
        PsdCurveNet.broadcast(server);
        player.displayClientMessage(Component.literal("已删除弯曲屏蔽门"), true);
    }

    /** 删除一条门串：只清回它自己生成的载体方块和没被改动过的站台方块。 */
    public static void deleteRun(MinecraftServer server, PsdCurveData data, PsdCurveRun run) {
        ServerLevel lvl = levelOf(server, run.dimension);
        if (lvl != null) {
            for (long packed : run.carriers) {
                BlockPos p = BlockPos.of(packed);
                if (lvl.isLoaded(p) && PsdCurveCarrierBlock.isCarrier(lvl.getBlockState(p))) {
                    lvl.setBlock(p, Blocks.AIR.defaultBlockState(), 2);
                }
            }
            for (PsdCurveRun.PlacedBlock pb : run.platform) {
                BlockPos p = BlockPos.of(pb.pos);
                if (!lvl.isLoaded(p)) {
                    continue;
                }
                BlockState cur = lvl.getBlockState(p);
                String curId = BuiltInRegistries.BLOCK.getKey(cur.getBlock()).toString();
                if (curId.equals(pb.blockId)) {
                    lvl.setBlock(p, Blocks.AIR.defaultBlockState(), 2);
                }
            }
        }
        data.runs.remove(run);
    }

    /**
     * /wqpbm clear：删除执行者所在维度的全部弯曲屏蔽门（方块 + 数据 + 客户端同步）。
     * 客户端确认弹窗点「是」后才会调用；这里再校验一次 OP 权限和维度，防止伪造包。
     */
    public static void clearDimension(MinecraftServer server, ServerPlayer player, String dimension) {
        if (server == null || player == null || dimension == null) {
            return;
        }
        if (!player.hasPermissions(2)) {
            player.displayClientMessage(Component.literal("只有 OP 才能删除弯曲屏蔽门"), false);
            return;
        }
        if (!player.serverLevel().dimension().location().toString().equals(dimension)) {
            return;
        }
        try {
            PsdCurveData data = PsdCurveData.get(server);
            int count = 0;
            for (PsdCurveRun run : new ArrayList<>(data.runs)) {
                if (dimension.equals(run.dimension)) {
                    deleteRun(server, data, run);
                    count++;
                }
            }
            if (count > 0) {
                data.setDirty();
                PsdCurveShapes.invalidate();
                PsdCurveNet.broadcast(server);
            }
            player.displayClientMessage(Component.literal("已删除当前维度 " + count + " 条弯曲屏蔽门"), false);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 【修订】删除器右键曲线屏蔽门 → 确认弹窗点「是」：按 runId 删除整串曲线屏蔽门（载体方块 + 数据 + 客户端同步）。
     */
    public static void deleteRunById(MinecraftServer server, ServerPlayer player, long runId) {
        if (server == null) {
            return;
        }
        try {
            PsdCurveData data = PsdCurveData.get(server);
            PsdCurveRun run = data.findById(runId);
            if (run == null) {
                return;
            }
            deleteRun(server, data, run);
            data.setDirty();
            PsdCurveShapes.invalidate();
            PsdCurveNet.broadcast(server);
        } catch (Throwable ignored) {
        }
    }

    /** 每秒检查一次旧数据版本迁移（不再因宿主轨道节点被拆而自动删除曲线屏蔽门）。 */    private static void serverTick(MinecraftServer server) {
        if (server == null || server.getTickCount() % 20 != 0) {
            return;
        }
        try {
            PsdCurveData data = PsdCurveData.get(server);
            if (data.runs.isEmpty()) {
                return;
            }
            boolean changed = false;
            List<PsdCurveRun> snapshot = new ArrayList<>(data.runs);
            for (PsdCurveRun run : snapshot) {
                ServerLevel lvl = levelOf(server, run.dimension);
                if (lvl == null) {
                    continue;
                }
                if (run.platformStrip.isEmpty() && (run.preset == null || run.preset.hasPlatform())) {
                    // 旧版（没有弯曲站台带数据）的门串：直接清掉，等玩家用新版本重新生成。
                    // 站台方块选「无」的新门串本来就没有站台带，不能删。
                    deleteRun(server, data, run);
                    changed = true;
                    continue;
                }
                if (run.version < 2) {
                    // 旧版站台带铺在轨道与屏蔽门之间（错误侧）：自动挪到屏蔽门外的站台侧
                    if (migratePlatformSide(server, lvl, run)) {
                        changed = true;
                    } else {
                        continue;
                    }
                }
                if (run.version < 3) {
                    // v2 的站台带曾按错误弧长裁短：按尾端模块外缘横截面把站台带补到端头
                    if (migrateStripTail(lvl, run)) {
                        changed = true;
                    } else {
                        continue;
                    }
                }
                if (run.version < 4) {
                    // v3 旧档可能存了半格宽（0.5）的站台带：统一恢复成 1 格并补齐站台载体格
                    if (migratePlatformWidth(lvl, run)) {
                        changed = true;
                    } else {
                        continue;
                    }
                }
                if (run.version < 5) {
                    // v4 及更早：整体沿站台侧法线外移 0.5 格，让门/站台带与方块网格边界对齐
                    if (migrateShift(lvl, run, 0.5F, 5)) {
                        changed = true;
                    } else {
                        continue;
                    }
                }
                if (run.version < 6) {
                    // v5：整体向铁轨方向内移 1 整格（保持方块格对齐）
                    if (migrateShift(lvl, run, -1.0F, 6)) {
                        changed = true;
                    } else {
                        continue;
                    }
                }
                if (run.version < 7) {
                    // v6：门/玻璃面板改为站台侧内缩、门齐平台边缘，按新碰撞范围重建载体格（位置不变）
                    if (migrateShift(lvl, run, 0.0F, 7)) {
                        changed = true;
                    } else {
                        continue;
                    }
                }
                if (run.version < 8) {
                    // v7：APG 插入站台的半高转角玻璃补碰撞载体格（位置不变，只重建载体）
                    if (migrateShift(lvl, run, 0.0F, 8)) {
                        changed = true;
                    } else {
                        continue;
                    }
                }
                if (run.version < 9) {
                    // v8：PSD1/PSD2 全高插入站台转角玻璃也补碰撞载体格（位置不变，只重建载体）
                    if (migrateShift(lvl, run, 0.0F, 9)) {
                        changed = true;
                    } else {
                        continue;
                    }
                }
                if (run.version < 10) {
                    // v9：APG 尾端被 END_LEFT/END_RIGHT 样式误判为全高，多生成了一整格载体；按真实 1.5 格高度重建并清掉多余载体
                    if (migrateShift(lvl, run, 0.0F, 10)) {
                        changed = true;
                    } else {
                        continue;
                    }
                }
                if (run.version < 11) {
                    // v10：站台带首端比首模块外缘多出半格，深出站台两端不相等；统一裁到模块外缘后重延长
                    if (migrateStripEnds(lvl, run, 11)) {
                        changed = true;
                    } else {
                        continue;
                    }
                }
                if (run.version < 12) {
                    // v11：延长后再按「模块外缘 ± 深出站台格数」硬裁一次，修掉后端仍残留的一小块
                    if (migrateStripEnds(lvl, run, 12)) {
                        changed = true;
                    } else {
                        continue;
                    }
                }
                if (run.version < 15 && server.getTickCount() % 100 == 0) {
                    // v14→v15：基准整体回退 1 格，旧门串自动按新算法重建一次；每 5 秒尝试，区块/轨道未就绪则下次再试。
                    autoRebuildRun(server, lvl, run);
                }
            }
            if (changed) {
                data.setDirty();
                PsdCurveShapes.invalidate();
                PsdCurveNet.broadcast(server);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * v15：按当前预设与排布算法重建一条旧门串（异步查轨道，回到主线程重建）。
     * 成功后版本升到 15；查不到轨道或区块未加载则保持旧版本，5 秒后重试。
     */
    private static void autoRebuildRun(MinecraftServer server, ServerLevel lvl, PsdCurveRun run) {
        if (run.preset == null || !AUTO_REBUILDING.add(run.id)) {
            return;
        }
        ServerPlayer player = null;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (p.level() == lvl) {
                player = p;
                break;
            }
        }
        if (player == null) {
            AUTO_REBUILDING.remove(run.id);
            return;
        }
        final ServerPlayer who = player;
        final BlockPos start = run.side < 0 ? run.nodeB : run.nodeA;
        final BlockPos end = run.side < 0 ? run.nodeA : run.nodeB;
        try {
            PsdCurveMtr.lookupRail(lvl, start, end, who, handle -> server.execute(() -> {
                try {
                    if (handle != null && rebuildRun(lvl, run, handle, start)) {
                        run.version = 15;
                        PsdCurveData data = PsdCurveData.get(server);
                        data.setDirty();
                        PsdCurveShapes.invalidate();
                        PsdCurveNet.broadcast(server);
                    }
                } catch (Throwable ignored) {
                } finally {
                    AUTO_REBUILDING.remove(run.id);
                }
            }));
        } catch (Throwable t) {
            AUTO_REBUILDING.remove(run.id);
        }
    }

    /**
     * 【修订】门串整体沿站台侧法线平移 delta 格（v4→v5 用 +0.5 对齐方块格；v5→v6 用 -1.0 向铁轨方向内移一整格）。
     * 平移后按「模块栅格 + 站台带」重建全部载体格并重新分配 BE 段索引。
     */
    private static boolean migrateShift(ServerLevel lvl, PsdCurveRun run, float delta, int targetVersion) {
        try {
            if (run.platformStrip.size() < 2) {
                run.version = targetVersion;
                return true;
            }
            final int platformY = (int) Math.floor(run.platformStrip.get(0).y - 1.0E-4F);
            // 先在副本上算平移后的载体格，确认区块都加载后再真正修改，避免半途失败
            List<PsdCurveRun.Module> shiftedModules = new ArrayList<>(run.modules.size());
            for (PsdCurveRun.Module m : run.modules) {
                PsdCurveRun.Module c = m.copy();
                c.x += -m.tz * delta;
                c.z += m.tx * delta;
                shiftedModules.add(c);
            }
            List<PsdCurveRun.PlatformPoint> shiftedStrip = new ArrayList<>(run.platformStrip.size());
            for (PsdCurveRun.PlatformPoint pp : run.platformStrip) {
                shiftedStrip.add(new PsdCurveRun.PlatformPoint(
                        pp.x + (-pp.tz) * delta, pp.y, pp.z + pp.tx * delta, pp.tx, pp.tz, pp.s));
            }
            final float platW = Math.abs(run.platformWidth - 1.0F) < 1.0E-3F ? 1.0F : 1.0F;
            java.util.LinkedHashSet<Long> newCells = computeCarrierCells(shiftedModules, shiftedStrip, platW, platformY,
                    run.preset == null ? PsdCurvePreset.TYPE_NONE : run.preset.cornerStyle);
            for (long packed : newCells) {
                if (!lvl.isLoaded(BlockPos.of(packed))) {
                    return false;
                }
            }
            // 应用平移
            run.modules.clear();
            run.modules.addAll(shiftedModules);
            for (int i = 0; i < run.platformStrip.size(); i++) {
                PsdCurveRun.PlatformPoint dst = run.platformStrip.get(i);
                PsdCurveRun.PlatformPoint src = shiftedStrip.get(i);
                dst.x = src.x;
                dst.z = src.z;
            }
            run.platformWidth = 1.0F;
            // 重放载体方块
            List<Long> oldCarriers = new ArrayList<>(run.carriers);
            if (PsdCurveCarrierBlock.CARRIER != null) {
                for (long packed : oldCarriers) {
                    if (!newCells.contains(packed)) {
                        BlockPos p = BlockPos.of(packed);
                        if (lvl.isLoaded(p) && PsdCurveCarrierBlock.isCarrier(lvl.getBlockState(p))) {
                            lvl.setBlock(p, Blocks.AIR.defaultBlockState(), 2);
                        }
                    }
                }
                BlockState carrierState = PsdCurveCarrierBlock.CARRIER.defaultBlockState();
                run.carriers.clear();
                for (long packed : newCells) {
                    BlockPos p = BlockPos.of(packed);
                    BlockState cur = lvl.getBlockState(p);
                    if (!PsdCurveCarrierBlock.isCarrier(cur) && (cur.isAir() || cur.canBeReplaced())) {
                        lvl.setBlock(p, carrierState, 3);
                    }
                    if (PsdCurveCarrierBlock.isCarrier(lvl.getBlockState(p))) {
                        run.carriers.add(packed);
                    }
                }
                reassignCarriers(lvl, run, platformY);
            }
            run.version = targetVersion;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * v10→v11：站台带两端统一裁到首 / 末门模块外缘，再按 {@code deepPlatform} 重新向外延长。
     *
     * <p>v10 及更早只裁尾端，首端从轨道采样起点起算、比首模块外缘多出约半格，
     * 于是「深出站台」设 N 时一端是 N+0.5、另一端是 N（设 4 时实测约 4.3 / 3.7）。
     * 裁齐后重延长，结果与重新生成完全一致。
     */
    private static boolean migrateStripEnds(ServerLevel lvl, PsdCurveRun run, int targetVersion) {
        try {
            if (run.platformStrip.size() < 2) {
                run.version = targetVersion;
                return true;
            }
            final int deep = run.preset == null ? 0 : PsdCurvePreset.clampDeepPlatform(run.preset.deepPlatform);
            PsdCurveLayout.alignPlatformStripEnds(run.platformStrip, run.modules, deep);
            // 站台带端点变了 ⇒ 按新带重建载体格与 BE 段索引（delta=0：位置不变，只重算）
            return migrateShift(lvl, run, 0.0F, targetVersion);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 按模块矩形 + 站台带重新算出全部载体格（与 PsdCurveLayout.build 同一套公式）。 */
    private static java.util.LinkedHashSet<Long> computeCarrierCells(List<PsdCurveRun.Module> modules,
                                                         List<PsdCurveRun.PlatformPoint> strip,
                                                         float platformWidth, int platformY,
                                                         int cornerStyle) {
        java.util.LinkedHashSet<Long> set = new java.util.LinkedHashSet<>();
        for (PsdCurveRun.Module m : modules) {
            final double radius = m.width * 0.5D + PsdCurveLayout.HALF_THICK + 0.5D;
            final int minX = (int) Math.floor(m.x - radius);
            final int maxX = (int) Math.floor(m.x + radius);
            final int minZ = (int) Math.floor(m.z - radius);
            final int maxZ = (int) Math.floor(m.z + radius);
            final int baseY = (int) Math.floor(m.y + 1.0E-6D);
            final int topY = (int) Math.ceil(m.y + m.height(cornerStyle) - 1.0E-6D);
            for (int bx = minX; bx <= maxX; bx++) {
                for (int bz = minZ; bz <= maxZ; bz++) {
                    if (!PsdCurveLayout.rasterHit(m, bx, bz)) {
                        continue;
                    }
                    for (int by = baseY; by < topY; by++) {
                        set.add(new BlockPos(bx, by, bz).asLong());
                    }
                }
            }
        }
        if (cornerStyle != PsdCurvePreset.TYPE_NONE) {
            final double wallBaseY = strip.isEmpty() ? platformY + 1.0D : strip.get(0).y;
            PsdCurveLayout.addCornerReturnCarriers(set, modules, wallBaseY, cornerStyle);
        }
        set.addAll(computePlatformCells(strip, platformWidth, platformY));
        return set;
    }

    /**
     * 【修订】站台带宽度修正为 1 格里（旧档 platformWidth=0.5 时，绘制/碰撞都只盖住中间半格，
     * 屏蔽门与老站台之间左右各漏 0.25 格）。补齐平台载体格并重新分配 BE 段索引。
     */
    private static boolean migratePlatformWidth(ServerLevel lvl, PsdCurveRun run) {
        try {
            if (run.platformStrip.size() < 2) {
                run.version = 4;
                return true;
            }
            if (Math.abs(run.platformWidth - 1.0F) < 1.0E-3F) {
                run.version = 4;
                return true;
            }
            final int platformY = (int) Math.floor(run.platformStrip.get(0).y - 1.0E-4F);
            final java.util.LinkedHashSet<Long> newCells = computePlatformCells(run.platformStrip, 1.0F, platformY);
            for (long packed : newCells) {
                if (!lvl.isLoaded(BlockPos.of(packed))) {
                    return false;
                }
            }
            run.platformWidth = 1.0F;
            if (PsdCurveCarrierBlock.CARRIER != null) {
                BlockState carrierState = PsdCurveCarrierBlock.CARRIER.defaultBlockState();
                for (long packed : newCells) {
                    if (run.carriers.contains(packed)) {
                        continue;
                    }
                    BlockPos p = BlockPos.of(packed);
                    BlockState cur = lvl.getBlockState(p);
                    if (cur.isAir() || cur.canBeReplaced()) {
                        lvl.setBlock(p, carrierState, 3);
                    }
                    if (PsdCurveCarrierBlock.isCarrier(lvl.getBlockState(p))) {
                        run.carriers.add(packed);
                    }
                }
                reassignCarriers(lvl, run, platformY);
            }
            run.version = 4;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 【修订】把 v1 门串的站台带从「轨道与屏蔽门之间」平移到「屏蔽门外侧（站台侧）」，
     * 同时迁移站台载体格（旧格清掉、新格补上、方块实体重新分配站台段下标）。
     * 区块没加载全时返回 false，下个巡检周期再试。
     */
    private static boolean migratePlatformSide(MinecraftServer server, ServerLevel lvl, PsdCurveRun run) {
        try {
            if (run.platformStrip.size() < 2) {
                run.version = 2;
                return true;
            }
            final double off = run.preset.offset;
            final double oldCenter = (Math.max(0.0D, off - 1.0D) + off) * 0.5D;
            final double newCenter = off + 0.5D;
            final float shift = (float) (newCenter - oldCenter);
            final int platformY = (int) Math.floor(run.platformStrip.get(0).y - 1.0E-4F);

            List<PsdCurveRun.PlatformPoint> moved = new ArrayList<>(run.platformStrip.size());
            for (PsdCurveRun.PlatformPoint pp : run.platformStrip) {
                moved.add(new PsdCurveRun.PlatformPoint(
                        pp.x + (-pp.tz) * shift, pp.y, pp.z + pp.tx * shift, pp.tx, pp.tz, pp.s));
            }
            final java.util.LinkedHashSet<Long> newCells = computePlatformCells(moved, 1.0F, platformY);
            List<Long> oldCells = new ArrayList<>();
            for (long packed : run.carriers) {
                if (BlockPos.of(packed).getY() == platformY) {
                    oldCells.add(packed);
                }
            }
            for (long packed : oldCells) {
                if (!lvl.isLoaded(BlockPos.of(packed))) {
                    return false;
                }
            }
            for (long packed : newCells) {
                if (!lvl.isLoaded(BlockPos.of(packed))) {
                    return false;
                }
            }

            // 应用新中心线
            for (int i = 0; i < run.platformStrip.size(); i++) {
                PsdCurveRun.PlatformPoint dst = run.platformStrip.get(i);
                PsdCurveRun.PlatformPoint src = moved.get(i);
                dst.x = src.x;
                dst.z = src.z;
            }
            run.platformWidth = 1.0F;
            run.version = 2;

            for (long packed : oldCells) {
                BlockPos p = BlockPos.of(packed);
                if (PsdCurveCarrierBlock.isCarrier(lvl.getBlockState(p))) {
                    lvl.setBlock(p, Blocks.AIR.defaultBlockState(), 2);
                }
                run.carriers.remove(packed);
            }
            if (PsdCurveCarrierBlock.CARRIER != null) {
                BlockState carrierState = PsdCurveCarrierBlock.CARRIER.defaultBlockState();
                for (long packed : newCells) {
                    if (run.carriers.contains(packed)) {
                        continue;
                    }
                    BlockPos p = BlockPos.of(packed);
                    BlockState cur = lvl.getBlockState(p);
                    if (cur.isAir() || cur.canBeReplaced()) {
                        lvl.setBlock(p, carrierState, 3);
                        run.carriers.add(packed);
                    }
                }
                java.util.LinkedHashSet<Long> placed = new java.util.LinkedHashSet<>();
                for (long packed : run.carriers) {
                    BlockPos p = BlockPos.of(packed);
                    if (lvl.isLoaded(p) && PsdCurveCarrierBlock.isCarrier(lvl.getBlockState(p))) {
                        placed.add(packed);
                    }
                }
                Map<Long, List<Integer>> modAssign = new HashMap<>();
                for (int mi = 0; mi < run.modules.size(); mi++) {
                    PsdCurveRun.Module m = run.modules.get(mi);
                    long anchor = findAnchorCell(placed, (int) Math.floor(m.x), (int) Math.floor(m.y), (int) Math.floor(m.z));
                    if (anchor != Long.MIN_VALUE) {
                        modAssign.computeIfAbsent(anchor, k -> new ArrayList<>()).add(mi);
                    }
                }
                Map<Long, List<Integer>> segAssign = new HashMap<>();
                List<PsdCurveRun.PlatformPoint> strip = run.platformStrip;
                for (int si = 0; si + 1 < strip.size(); si++) {
                    PsdCurveRun.PlatformPoint a = strip.get(si);
                    PsdCurveRun.PlatformPoint b = strip.get(si + 1);
                    int mx = (int) Math.floor((a.x + b.x) * 0.5D);
                    int mz = (int) Math.floor((a.z + b.z) * 0.5D);
                    long anchor = findAnchorCell(placed, mx, platformY, mz);
                    if (anchor != Long.MIN_VALUE) {
                        segAssign.computeIfAbsent(anchor, k -> new ArrayList<>()).add(si);
                    }
                }
                for (long packed : placed) {
                    BlockPos p = BlockPos.of(packed);
                    if (lvl.getBlockEntity(p) instanceof PsdCurveCarrierBlockEntity be) {
                        be.setPayload(run.id, toIntArray(modAssign.get(packed)), toIntArray(segAssign.get(packed)));
                        lvl.sendBlockUpdated(p, be.getBlockState(), be.getBlockState(), 3);
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static java.util.LinkedHashSet<Long> computePlatformCells(List<PsdCurveRun.PlatformPoint> strip,
                                                                     float width, int platformY) {
        final java.util.LinkedHashSet<Long> cells = new java.util.LinkedHashSet<>();
        for (int i = 0; i + 1 < strip.size(); i++) {
            PsdCurveRun.PlatformPoint a = strip.get(i);
            PsdCurveRun.PlatformPoint b = strip.get(i + 1);
            int cminX = (int) Math.floor(Math.min(a.x, b.x) - width * 0.5D - 1.0D);
            int cmaxX = (int) Math.floor(Math.max(a.x, b.x) + width * 0.5D + 1.0D);
            int cminZ = (int) Math.floor(Math.min(a.z, b.z) - width * 0.5D - 1.0D);
            int cmaxZ = (int) Math.floor(Math.max(a.z, b.z) + width * 0.5D + 1.0D);
            for (int bx = cminX; bx <= cmaxX; bx++) {
                for (int bz = cminZ; bz <= cmaxZ; bz++) {
                    long key = new BlockPos(bx, platformY, bz).asLong();
                    if (cells.contains(key)) {
                        continue;
                    }
                    if (PsdCurveLayout.platformRasterHit(strip, width, bx, bz)) {
                        cells.add(key);
                    }
                }
            }
        }
        return cells;
    }

    /**
     * v2→v3：v2 站台带用弧长裁切，弯曲段因中心线弧长与屏蔽门线不一致会被裁短；
     * 这里按尾端模块外缘横截面把站台带补到端头，并补站台载体格 + 重新分配方块实体。
     */
    private static boolean migrateStripTail(ServerLevel lvl, PsdCurveRun run) {
        try {
            if (run.modules.isEmpty() || run.platformStrip.size() < 2) {
                run.version = 3;
                return true;
            }
            final PsdCurveRun.Module end = run.modules.get(run.modules.size() - 1);
            final float btx = end.tx;
            final float btz = end.tz;
            final float bx;
            final float bz;
            if (end.kind == PsdCurveRun.KIND_END) {
                bx = end.x + btx * 0.5F;
                bz = end.z + btz * 0.5F;
            } else {
                bx = end.x + btx * (end.width * 0.5F);
                bz = end.z + btz * (end.width * 0.5F);
            }
            final PsdCurveRun.PlatformPoint last = run.platformStrip.get(run.platformStrip.size() - 1);
            final double deficit = (bx - last.x) * btx + (bz - last.z) * btz;
            if (deficit <= 0.05D || deficit > 2.0D) {
                run.version = 3;
                return true;
            }
            double dx = last.tx;
            double dz = last.tz;
            double denom = dx * btx + dz * btz;
            if (denom < 0.2D) {
                dx = btx;
                dz = btz;
                denom = 1.0D;
            }
            double len = Math.min(2.5D, deficit / denom);
            final PsdCurveRun.PlatformPoint q = new PsdCurveRun.PlatformPoint(
                    (float) (last.x + dx * len), (float) last.y, (float) (last.z + dz * len),
                    (float) dx, (float) dz, last.s + (float) len);
            List<PsdCurveRun.PlatformPoint> temp = new ArrayList<>(run.platformStrip);
            temp.add(q);
            final int platformY = (int) Math.floor(q.y - 1.0E-4F);
            final java.util.LinkedHashSet<Long> newCells =
                    computePlatformCells(temp, run.platformWidth, platformY);
            List<Long> toAdd = new ArrayList<>();
            for (long packed : newCells) {
                if (!run.carriers.contains(packed)) {
                    toAdd.add(packed);
                }
            }
            for (long packed : toAdd) {
                if (!lvl.isLoaded(BlockPos.of(packed))) {
                    return false;
                }
            }
            run.platformStrip.add(q);
            run.version = 3;
            if (PsdCurveCarrierBlock.CARRIER != null) {
                BlockState carrierState = PsdCurveCarrierBlock.CARRIER.defaultBlockState();
                for (long packed : toAdd) {
                    BlockPos p = BlockPos.of(packed);
                    BlockState cur = lvl.getBlockState(p);
                    if (cur.isAir() || cur.canBeReplaced()) {
                        lvl.setBlock(p, carrierState, 3);
                        run.carriers.add(packed);
                    }
                }
                reassignCarriers(lvl, run, platformY);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 按当前 modules / platformStrip 重新计算每个载体方块实体负责的模块与站台段。 */
    private static void reassignCarriers(ServerLevel lvl, PsdCurveRun run, int platformY) {
        java.util.LinkedHashSet<Long> placed = new java.util.LinkedHashSet<>();
        for (long packed : run.carriers) {
            BlockPos p = BlockPos.of(packed);
            if (lvl.isLoaded(p) && PsdCurveCarrierBlock.isCarrier(lvl.getBlockState(p))) {
                placed.add(packed);
            }
        }
        Map<Long, List<Integer>> modAssign = new HashMap<>();
        for (int mi = 0; mi < run.modules.size(); mi++) {
            PsdCurveRun.Module m = run.modules.get(mi);
            long anchor = findAnchorCell(placed, (int) Math.floor(m.x), (int) Math.floor(m.y), (int) Math.floor(m.z));
            if (anchor != Long.MIN_VALUE) {
                modAssign.computeIfAbsent(anchor, k -> new ArrayList<>()).add(mi);
            }
        }
        Map<Long, List<Integer>> segAssign = new HashMap<>();
        List<PsdCurveRun.PlatformPoint> strip = run.platformStrip;
        for (int si = 0; si + 1 < strip.size(); si++) {
            PsdCurveRun.PlatformPoint a = strip.get(si);
            PsdCurveRun.PlatformPoint b = strip.get(si + 1);
            int mx = (int) Math.floor((a.x + b.x) * 0.5D);
            int mz = (int) Math.floor((a.z + b.z) * 0.5D);
            long anchor = findAnchorCell(placed, mx, platformY, mz);
            if (anchor != Long.MIN_VALUE) {
                segAssign.computeIfAbsent(anchor, k -> new ArrayList<>()).add(si);
            }
        }
        for (long packed : placed) {
            BlockPos p = BlockPos.of(packed);
            if (lvl.getBlockEntity(p) instanceof PsdCurveCarrierBlockEntity be) {
                be.setPayload(run.id, toIntArray(modAssign.get(packed)), toIntArray(segAssign.get(packed)));
                lvl.sendBlockUpdated(p, be.getBlockState(), be.getBlockState(), 3);
            }
        }
    }

    public static ServerLevel levelOf(MinecraftServer server, String dimension) {
        try {
            ResourceLocation rl = ResourceLocation.tryParse(dimension);
            if (rl == null) {
                return null;
            }
            return server.getLevel(ResourceKey.create(Registries.DIMENSION, rl));
        } catch (Throwable t) {
            return null;
        }
    }

    /** 从模块/站台段中心格开始找一格已经放好的载体方块（找不到返回 Long.MIN_VALUE）。 */
    private static long findAnchorCell(java.util.Set<Long> placed, int x, int y, int z) {
        long direct = new BlockPos(x, y, z).asLong();
        if (placed.contains(direct)) {
            return direct;
        }
        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -r; dz <= r; dz++) {
                        long key = new BlockPos(x + dx, y + dy, z + dz).asLong();
                        if (placed.contains(key)) {
                            return key;
                        }
                    }
                }
            }
        }
        return Long.MIN_VALUE;
    }

    private static int[] toIntArray(List<Integer> list) {
        if (list == null || list.isEmpty()) {
            return new int[0];
        }
        int[] arr = new int[list.size()];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = list.get(i);
        }
        return arr;
    }
    private static Block resolveBlock(String id) {
        try {
            ResourceLocation rl = ResourceLocation.tryParse(id == null ? "" : id.trim());
            if (rl == null) {
                return null;
            }
            Optional<Block> block = BuiltInRegistries.BLOCK.getOptional(rl);
            return block.orElse(null);
        } catch (Throwable t) {
            return null;
        }
    }
}