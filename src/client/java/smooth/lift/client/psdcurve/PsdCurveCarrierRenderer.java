package smooth.lift.client.psdcurve;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.mtr.mapping.holder.EntityAbstractMapping;
import org.mtr.mapping.mapper.EntityModelExtension;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.mtr.mapping.mapper.ModelPartExtension;
import smooth.lift.psdcurve.PsdCurveCarrierBlockEntity;
import smooth.lift.psdcurve.PsdCurvePreset;
import smooth.lift.psdcurve.PsdCurveRun;

/**
 * 【1.43.1204 修订】弯曲屏蔽门 + 弯曲站台的方块实体渲染器。
 *
 * <p>由碰撞载体方块实体驱动（和 MTR 原版屏蔽门同一个渲染通道：方块实体的 PoseStack 已经带好
 * 相机旋转与相对平移，不会随视线乱飘）。每块载体只画登记在它身上的门/玻璃/尾端模块，
 * 以及它负责的那一小段弯曲站台带。</p>
 *
 * <p>【样式 / 里外修正】门与 APG 半高门使用与 MTR 完全相同的盒式 UV 模型
 * （{@link EntityModelExtension} + 与 MTR RenderPSDAPGDoor 相同的方块尺寸与贴图宽高），
 * 不再把整张图集拉伸到整个面片上；玻璃 / 尾端按 MTR blockstate 模型的几何与 UV 半幅映射；
 * 正背面朝向按 MTR 原版规则：站台侧（轨道外移方向，局部 +Z）看到带白色踢脚线的一面。</p>
 */
public class PsdCurveCarrierRenderer implements BlockEntityRenderer<PsdCurveCarrierBlockEntity> {

    /** 门板（2px 厚 = 1/8 格）半厚。 */
    private static final float PANEL_HALF = 0.0625F;
    /** 屏蔽玻璃（含尾端玻璃）面板中心：MTR 模型玻璃从站台边缘内缩 2/16 起、厚 2/16 → 占 z=[2/16, 4/16]、中心 3/16。 */
    private static final float PANE_Z = 3.0F / 16.0F;
    /** 门板占 z=[0, 2/16]：轨道侧表面与站台边缘齐平，门与站台齐平。 */
    private static final float DOOR_Z_SHIFT = 8.0F / 16.0F;
    /** MTR RenderPSDTop.getAdditionalOffset：PERSISTENT 吊板相对普通顶板上移 7.5/16 格。 */
    private static final float PERSISTENT_OFFSET = 7.5F / 16.0F;

    // MTR 门 / APG 门模型的原始尺寸（与 RenderPSDAPGDoor 静态初始化一致）
    // 门缝贴合（同 MTR）：PSD 门扇就是完整的 16×16×2 立方体 MODEL_DOOR（MTR MODEL_PSD 同款），
    // 左右门扇各占满 1 格宽，合拢时在门洞中线贴死；不再收窄门扇或裁掉内侧贴图，不留任何透缝。
    private static final SingleCubeModel MODEL_DOOR = new SingleCubeModel(36, 18, 0, 0, 0, 16, 16, 2);
    private static final SingleCubeModel MODEL_APG_TOP = new SingleCubeModel(34, 9, 0, 8, 1, 16, 8, 1);
    private static final ApgDoorBottomModel MODEL_APG_BOTTOM = new ApgDoorBottomModel();
    /** 【修订】APG 门灯（MTR RenderPSDAPGDoor$ModelAPGDoorLight）：门扇外侧上角的橙褐色小三角/斜楔。 */
    private static final ApgDoorLightModel MODEL_APG_LIGHT = new ApgDoorLightModel();

    private static final Map<String, TextureAtlasSprite[]> PLATFORM_SPRITES = new HashMap<>();
    /** 【性能】贴图 ResourceLocation 只构造一次，避免每帧每个面片都新建（渲染热路径）。 */
    private static final Map<String, ResourceLocation> TEXTURE_CACHE = new HashMap<>();

    public PsdCurveCarrierRenderer(BlockEntityRendererProvider.Context context) {
    }

    @Override
    public void render(PsdCurveCarrierBlockEntity be, float partialTick, PoseStack ps, MultiBufferSource buffers,
                       int packedLight, int packedOverlay) {
        if (be == null || be.runId < 0 || ClientPsdCurve.RUNS.isEmpty()) {
            return;
        }
        // 【性能】runId → run 走 ClientPsdCurve 的哈希索引，不再每个载体每帧线性扫 RUNS。
        PsdCurveRun run = ClientPsdCurve.findRun(be.runId);
        if (run == null) {
            return;
        }
        final BlockPos bp = be.getBlockPos();
        final float[] arr = ClientPsdCurve.peekOpen(run.id);

        // 【性能】整条门串每帧只查一次站台（结果本来也是按 run.id 缓存 5 秒的），
        // 不再让每个模块的吊板内容/色带/APG 板各查一遍。
        final long platformId = PsdRouteMap.platformIdFor(run,
                bp.getX() + 0.5F, bp.getY() + 0.5F, bp.getZ() + 0.5F);

        // 1) 屏蔽门模块
        if (be.modules != null) {
            final PsdCurveBend.Curve curve = PsdCurveBend.curveFor(run);
            for (int idx : be.modules) {
                if (idx < 0 || idx >= run.modules.size()) {
                    continue;
                }
                PsdCurveRun.Module m = run.modules.get(idx);
                float open = 0.0F;
                if (m.kind == PsdCurveRun.KIND_DOOR && arr != null && idx < arr.length) {
                    open = arr[idx];
                }
                float rx = m.x;
                float rz = m.z;
                // 旧存档兼容：尾端模块若因旧布局留了余量而和前一节脱开，渲染时贴回前一节外缘
                if (m.kind == PsdCurveRun.KIND_END && idx == run.modules.size() - 1) {
                    final float gap = farEndGap(run);
                    if (gap > 0.001F) {
                        rx -= m.tx * gap;
                        rz -= m.tz * gap;
                    }
                }
                ps.pushPose();
                ps.translate(rx - bp.getX(), m.y - bp.getY(), rz - bp.getZ());
                float yaw = (float) Math.toDegrees(Math.atan2(-m.tz, m.tx));
                ps.mulPose(Axis.YP.rotationDegrees(yaw));
                // 【v17】玻璃 / 吊板 / 动态内容改用沿轨道的真曲线几何；门扇仍用原 buffers 直摆。
                final MultiBufferSource curved = PsdCurveBend.wrap(buffers, run, curve, idx, m, ps);
                drawModule(ps, buffers, curved, run, idx, m, open, partialTick, packedLight, platformId);
                if (m.kind == PsdCurveRun.KIND_GLASS && m.style != PsdCurvePreset.TYPE_NCM
                        && (!run.beamForm || m.style == PsdCurvePreset.TYPE_APG)) {
                    drawGlassDoorJointPosts(ps, buffers, run, idx, m, packedLight);
                }
                ps.popPose();
            }
        }

        // 2) 弯曲站台带
        drawPlatform(be, run, ps, buffers, bp, packedLight);
    }

    @Override
    public boolean shouldRenderOffScreen(PsdCurveCarrierBlockEntity blockEntity) {
        return true;
    }

    // ------------------------------------------------------------------
    // 模块分发
    // ------------------------------------------------------------------

    private static float farEndGap(PsdCurveRun run) {
        if (run.modules.size() <= 2) {
            return 0.0F;
        }
        PsdCurveRun.Module end = run.modules.get(run.modules.size() - 1);
        if (end.kind != PsdCurveRun.KIND_END) {
            return 0.0F;
        }
        int prevIdx = run.modules.size() - 2;
        if (prevIdx >= 0 && run.modules.get(prevIdx).kind == PsdCurveRun.KIND_END) {
            prevIdx--;
        }
        if (prevIdx < 0) {
            return 0.0F;
        }
        PsdCurveRun.Module prev = run.modules.get(prevIdx);
        final float pex = prev.x + prev.tx * (prev.width * 0.5F);
        final float pez = prev.z + prev.tz * (prev.width * 0.5F);
        final float iex = end.x - end.tx * 0.5F;
        final float iez = end.z - end.tz * 0.5F;
        final float gap = (iex - pex) * end.tx + (iez - pez) * end.tz;
        return gap > 0.001F && gap < 1.5F ? gap : 0.0F;
    }

    private static void drawModule(PoseStack ps, MultiBufferSource buffers, MultiBufferSource curved,
                                   PsdCurveRun run, int idx,
                                   PsdCurveRun.Module m, float open, float partialTick, int light, long platformId) {
        // 【1.47.1204】南昌地铁高屏蔽门样式：整块模块（门/玻璃/转角 + 吊板 + 站名牌/方向牌/线路图/色带）
        // 全部交给 mzycTransit 的桥接渲染；没装 mzycTransit 时跳过（不留 MTR 风格的半截模型）。
        final int ncmStyle = m.kind == PsdCurveRun.KIND_END ? run.preset.cornerStyle : m.style;
        if (ncmStyle == PsdCurvePreset.TYPE_NCM) {
            NcmCurveCompat.renderModule(ps, buffers, run, idx, m, open, partialTick, light, platformId);
            return;
        }
        final MultiBufferSource body = curved != null ? curved : buffers;
        final boolean selfContent = idx < PsdCurveBend.contentCount(run);
        boolean apg;
        switch (m.kind) {
            case PsdCurveRun.KIND_DOOR -> {
                apg = m.style == PsdCurvePreset.TYPE_APG;
                if (!run.beamForm || apg) {
                    drawDoor(ps, buffers, m.style, open, light); // 门扇保持直线，用原相机位姿
                    if (apg) {
                        // APG 门灯：门扇外侧顶部、紧邻 APG 玻璃/尾端一侧
                        drawApgDoorLights(ps, buffers, run, idx, m, open, light);
                    }
                }
            }
            case PsdCurveRun.KIND_GLASS -> {
                apg = m.style == PsdCurvePreset.TYPE_APG;
                if (!run.beamForm || apg) {
                    drawGlass(ps, body, run, idx, m, light);
                    if (apg && run.preset.glassJoined) {
                        drawApgBoard(ps, body, run, idx, m, light, platformId);
                    }
                }
            }
            case PsdCurveRun.KIND_END -> {
                drawEnd(ps, buffers, run, idx, m.style, light);
                apg = run.preset.cornerStyle == PsdCurvePreset.TYPE_APG;
            }
            default -> {
                return;
            }
        }
        // 非 APG 的 PSD 线在门/玻璃上方有 1 格高的顶部檐口（psd_top），逐格平铺
        if (!apg) {
            final float beamW = Math.max(0.5F, m.width);
            drawTopBeam(ps, body, beamW, light, run.beamForm);
            // 【修订】按实际墙面顺序找下一节，而不是简单 idx+1：布局把内容模块放前面、起点/终点 END 追加在末尾。
            // 起点 END 的下一节是第一块内容；最后一块内容的下一节是终点 END；最后内容绝不能跨整条墙连到起点 END。
            final PsdCurveRun.Module next = visualNextModule(run, idx);
            if (next != null) {
                final boolean nextApg = (next.kind != PsdCurveRun.KIND_END)
                        ? next.style == PsdCurvePreset.TYPE_APG
                        : run.preset.cornerStyle == PsdCurvePreset.TYPE_APG;
                if (!nextApg) {
                    final boolean bothCurved = selfContent && next.kind != PsdCurveRun.KIND_END;
                    // 【v17】连续内容模块的吊板已按同一条曲线无缝弯曲，不再画直板楔形补角；
                    // 内容↔首尾转角（转角未弯曲）仍按原直板补缝。
                    if (!bothCurved) {
                        drawBeamBendFill(ps, buffers, m, next, beamW, Math.max(0.5F, next.width), light, run.beamForm);
                    }
                }
            }
            // MTR 原生吊板底部线路色带（同类型连续模块之间不断开，只有门/玻璃交界才允许断开）
            drawBeamColorStrip(ps, body, run, idx, m, beamW, light, platformId);
            // 门上方吊板底部的小门灯（随门开合切换 light_on / light_off）
            if (m.kind == PsdCurveRun.KIND_DOOR) {
                drawDoorIndicatorLight(ps, body, open, light, run.beamForm ? PERSISTENT_OFFSET : 0.0F);
            }
            // 【修订】吊板内容（门缝 / 玻璃缝分开设定）：
            // - 「不刷在一起」时门上方吊板仍显示目的地（内容为全部/目的地），只是玻璃吊板不显示；
            // - 玻璃上方吊板只在刷在一起时显示（内容为全部/线路图）；
            // - 内容选「无」/与模块类型不匹配时不显示。
            if (nonApgBeamDisplayAllowed(run, m)) {
                drawTopBeamDisplay(ps, body, run, idx, light, platformId);
            }
            // 吊板模块接缝：连续玻璃（刷在一起）内部不画，门/玻璃交界与不刷在一起处画细竖缝
            drawBeamSeams(ps, body, run, idx, m, beamW, light);
        } else if (m.kind != PsdCurveRun.KIND_DOOR) {
            // APG 半高玻璃/尾端的顶部压条也需要按真实相邻顺序补转角；门扇顶部不是这种压条，跳过。
            final PsdCurveRun.Module next = visualNextModule(run, idx);
            if (next != null && next.kind != PsdCurveRun.KIND_DOOR) {
                final boolean nextApg = next.kind == PsdCurveRun.KIND_END
                        ? run.preset.cornerStyle == PsdCurvePreset.TYPE_APG
                        : next.style == PsdCurvePreset.TYPE_APG;
                final boolean bothCurved = selfContent && next.kind != PsdCurveRun.KIND_END;
                if (nextApg && !bothCurved) {
                    drawApgCapBendFill(ps, buffers, m, next, Math.max(0.5F, m.width),
                            Math.max(0.5F, next.width), light);
                }
            }
        }
    }

    /** 非尾端内容模块总数（尾端模块追加在 modules 末尾）。 */
    private static int contentModuleCount(PsdCurveRun run) {
        int n = run.modules.size();
        while (n > 0 && run.modules.get(n - 1).kind == PsdCurveRun.KIND_END) {
            n--;
        }
        return n;
    }

    /**
     * 墙面上沿线路前进方向的下一节模块。
     * modules 存储顺序是「全部内容 → 起点 END → 终点 END」，不是墙面顺序，不能直接用 idx+1。
     */
    private static PsdCurveRun.Module visualNextModule(PsdCurveRun run, int idx) {
        final int content = contentModuleCount(run);
        if (content <= 0 || idx < 0 || idx >= run.modules.size()) {
            return null;
        }
        if (idx < content - 1) {
            return run.modules.get(idx + 1);
        }
        if (idx == content - 1) {
            for (int i = run.modules.size() - 1; i >= content; i--) {
                PsdCurveRun.Module end = run.modules.get(i);
                if (end.kind == PsdCurveRun.KIND_END && end.style == PsdCurvePreset.END_RIGHT) {
                    return end;
                }
            }
            return null;
        }
        final PsdCurveRun.Module current = run.modules.get(idx);
        if (current.kind == PsdCurveRun.KIND_END && current.style == PsdCurvePreset.END_LEFT) {
            return run.modules.get(0);
        }
        return null;
    }

    /** 墙面顺序里的上一节（与 {@link #visualNextModule} 对称，O(1)）。 */
    private static PsdCurveRun.Module visualPrevModule(PsdCurveRun run, int idx) {
        final int content = contentModuleCount(run);
        if (content <= 0 || idx < 0 || idx >= run.modules.size()) {
            return null;
        }
        if (idx > 0 && idx < content) {
            return run.modules.get(idx - 1);
        }
        if (idx == 0) {
            for (int i = run.modules.size() - 1; i >= content; i--) {
                PsdCurveRun.Module end = run.modules.get(i);
                if (end.kind == PsdCurveRun.KIND_END && end.style == PsdCurvePreset.END_LEFT) {
                    return end;
                }
            }
            return null;
        }
        final PsdCurveRun.Module current = run.modules.get(idx);
        if (current.kind == PsdCurveRun.KIND_END && current.style == PsdCurvePreset.END_RIGHT) {
            return run.modules.get(content - 1);
        }
        return null;
    }

    /** 该玻璃模块的吊板是否允许显示线路图（特殊格由预设开关控制）。 */
    private static boolean glassShowsRouteMap(PsdCurveRun run, PsdCurveRun.Module m) {
        return m.kind == PsdCurveRun.KIND_GLASS && (!m.special || run.preset.specialGlassRouteMap);
    }

    /**
     * 【修订】非 APG 全高 PSD 吊板是否显示动态内容（目的地 / 线路图），受「吊板内容」与「玻璃拼接」共同约束：
     * - 门上方吊板：内容为「全部」或「目的地」时显示目的地，不刷在一起也照样显示；
     * - 玻璃上方吊板：必须刷在一起，且内容为「全部」或「线路图」才显示线路图；不刷在一起一律不显示。
     */
    private static boolean nonApgBeamDisplayAllowed(PsdCurveRun run, PsdCurveRun.Module m) {
        final int beamContent = PsdCurvePreset.clampBeamContent(run.preset.beamContent);
        if (m.kind == PsdCurveRun.KIND_DOOR) {
            return beamContent == PsdCurvePreset.BEAM_ALL || beamContent == PsdCurvePreset.BEAM_DESTINATION;
        }
        if (m.kind == PsdCurveRun.KIND_GLASS) {
            return run.preset.glassJoined
                    && (beamContent == PsdCurvePreset.BEAM_ALL || beamContent == PsdCurvePreset.BEAM_ROUTE_MAP);
        }
        return false;
    }

    /**
     * 【修订】按 MTR 原生 RenderPSDTop 规则在吊板正面显示动态内容：
     * - 门上方（连续门模块）：方向箭头/往XX站牌（玻璃-门-玻璃的中间部分）；
     * - 玻璃上方（连续可见玻璃模块）：线路图；
     * - 特殊间隔玻璃格由「特殊格显示线路图」开关决定是否参与显示；尾端吊板不显示。
     * 贴图横向铺满整段连续同类模块，每格只画自己的切片。
     */
    private static void drawTopBeamDisplay(PoseStack ps, MultiBufferSource buffers, PsdCurveRun run, int idx,
                                           int light, long platformId) {
        drawBeamDisplay(ps, buffers, run, idx, light, platformId, 2.0F + (run.beamForm ? PERSISTENT_OFFSET : 0.0F),
                1.0F, 6.0F / 16.0F + 0.002F,
                1.95F / 16.0F, 7.5F / 16.0F, 1.5F / 16.0F);
    }

    /** 该模块是否属于 APG 半高信息板的连续玻璃段（只认 APG 玻璃；特殊间隔格由预设开关控制）。 */
    private static boolean isApgBoardGlass(PsdCurveRun run, PsdCurveRun.Module m) {
        return m.kind == PsdCurveRun.KIND_GLASS && m.style == PsdCurvePreset.TYPE_APG
                && (!m.special || run.preset.specialGlassRouteMap);
    }

    /**
     * 可显示 APG 信息板的连续玻璃段序号（0 起），从**第二次点击的节点 B / 车头端**向节点 A 数。
     * 布局模块列表沿采样方向 A→B 排列，所以必须先统计可见段总数，再把 target 的正向序号换成 total-1-index。
     * 少于 2 格、不显示信息板的短段不占序号。这样 B 端永远是 0=目的地，向 A 端依次 1=线路图、2=目的地……
     */
    private static int apgVisibleBoardSegmentOrdinal(PsdCurveRun run, int targetStart) {
        final int content = contentModuleCount(run);
        int targetForwardIndex = -1;
        int totalVisibleSegments = 0;
        int i = 0;
        while (i < content) {
            if (!isApgBoardGlass(run, run.modules.get(i))) {
                i++;
                continue;
            }
            int j = i + 1;
            while (j < content && isApgBoardGlass(run, run.modules.get(j))) {
                j++;
            }
            if (j - i >= 2) {
                if (i == targetStart) {
                    targetForwardIndex = totalVisibleSegments;
                }
                totalVisibleSegments++;
            }
            i = j;
        }
        return targetForwardIndex < 0 ? 0 : totalVisibleSegments - 1 - targetForwardIndex;
    }

    /**
     * 【修订】APG 半高信息板（对齐 MTR RenderAPGGlass，不再用 PSD 2 格吊板那套）：
     * - 只画在幕墙玻璃上，门 / 尾端没有信息板（原 y=1.5..2.0 的顶部大板整个去掉）；
     * - 板面就是玻璃正面顶部 1/4 格：y 1.25..1.5，z = 玻璃正面 + 0.002，横向跨整段连续玻璃（两端各留 0.5 格，板宽 = 段宽 - 1）；
     * - 连续玻璃段至少 2 格才显示（MTR 中 SIDE_EXTENDED == SINGLE 的单格玻璃不显示）；
     * - 显示内容按整条门串的可见连续玻璃段交替：目的地 → 线路图 → 目的地……不再各段独立按坐标判定；
     * - 贴图用白底不透明动态贴图（transparentWhite=false，同 RenderAPGGlass），板面正下方紧贴一条线路色带（y 1.21875..1.25）。
     * 缩放参数 scale = 板宽 / 板高，板高 = 1 - topPadding(0.5) - bottomPadding(0.25) = 0.25 格（同 RenderRouteBase）。
     */
    private static void drawApgBoard(PoseStack ps, MultiBufferSource buffers, PsdCurveRun run, int idx,
                                     PsdCurveRun.Module m, int light, long platformId) {
        if (!isApgBoardGlass(run, m)) {
            return;
        }
        final int beamContent = PsdCurvePreset.clampBeamContent(run.preset.beamContent);
        if (beamContent == PsdCurvePreset.BEAM_NONE) {
            return;
        }
        final int contentCount = contentModuleCount(run);
        int start = idx;
        int end = idx + 1;
        while (start > 0 && isApgBoardGlass(run, run.modules.get(start - 1))) {
            start--;
        }
        while (end < contentCount && isApgBoardGlass(run, run.modules.get(end))) {
            end++;
        }
        if (end - start < 2) {
            return;
        }
        float totalWidth = 0.0F;
        float beforeWidth = 0.0F;
        for (int i = start; i < end; i++) {
            final float w = Math.max(0.5F, run.modules.get(i).width);
            if (i < idx) {
                beforeWidth += w;
            }
            totalWidth += w;
        }
        // MTR RenderAPGGlass: sidePadding = 8/16 = 0.5 格，线路图/箭头两端各留 0.5 格
        final float span = totalWidth - 1.0F;
        if (span <= 0.05F) {
            return;
        }
        final float width = Math.max(0.5F, m.width);
        final float run0 = Math.max(beforeWidth, 0.5F);
        final float run1 = Math.min(beforeWidth + width, totalWidth - 0.5F);
        if (run1 - run0 <= 1.0E-3F) {
            return;
        }
        final float x0 = run0 - beforeWidth - width * 0.5F;
        final float x1 = run1 - beforeWidth - width * 0.5F;
        final float u0 = (run0 - 0.5F) / span;
        final float u1 = (run1 - 0.5F) / span;
        try {
            if (platformId == PsdRouteMap.NO_PLATFORM) {
                return;
            }
            // 【修订】从第二次点击的节点 B（车头端）向节点 A 给可显示玻璃段编号：
            // 「全部」时 B 端第一段固定目的地，之后线路图 → 目的地……（交替）；
            // 「吊板内容」选「线路图」/「目的地」时整条所有信息板统一显示对应内容（不再交替）。
            final boolean routeMap;
            if (beamContent == PsdCurvePreset.BEAM_ROUTE_MAP) {
                routeMap = true;
            } else if (beamContent == PsdCurvePreset.BEAM_DESTINATION) {
                routeMap = false;
            } else {
                routeMap = (apgVisibleBoardSegmentOrdinal(run, start) & 1) == 1;
            }
            // MTR RenderRouteBase: scale = (段宽 - 2*sidePadding) / (1 - topPadding - bottomPadding) = span / 0.25
            final float scale = span / 0.25F;
            // 【修订】同 MTR RenderAPGGlass / RenderRouteBase：ARROW_DIRECTION 的 bit0/bit1 决定方向牌箭头与线路图是否反向
            final int arrowDir = run.arrowDirection & 3;
            final ResourceLocation rl = routeMap
                    ? PsdRouteMap.routeMapTexture(platformId, scale, false, (arrowDir & 2) == 2)
                    : PsdRouteMap.directionArrowTexture(platformId, scale, false, (arrowDir & 1) > 0, (arrowDir & 2) > 0);
            final float z = PANE_Z + PANEL_HALF + 0.002F;
            final Matrix4f mat = ps.last().pose();
            final Matrix3f nrm = ps.last().normal();
            if (rl != null) {
                // 用带背面剔除的 entityCutout：和玻璃正面一样只从站台侧可见，轨道侧看不到镜像信息板
                final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutout(rl));
                vertex(vc, mat, nrm, x0, 1.25F, z, u0, 1.0F, 0, 0, 1, 255, 255, 255, light);
                vertex(vc, mat, nrm, x1, 1.25F, z, u1, 1.0F, 0, 0, 1, 255, 255, 255, light);
                vertex(vc, mat, nrm, x1, 1.5F, z, u1, 0.0F, 0, 0, 1, 255, 255, 255, light);
                vertex(vc, mat, nrm, x0, 1.5F, z, u0, 0.0F, 0, 0, 1, 255, 255, 255, light);
            }
            // 线路色带：贴在信息板正下方（MTR RenderAPGGlass 在 0.75..0.78125，对应世界 y 1.21875..1.25）
            final ResourceLocation strip = PsdRouteMap.colorStripTexture(platformId);
            if (strip != null) {
                final VertexConsumer sv = buffers.getBuffer(RenderType.entityCutout(strip));
                vertex(sv, mat, nrm, x0, 1.21875F, z, u0, 1.0F, 0, 0, 1, 255, 255, 255, light);
                vertex(sv, mat, nrm, x1, 1.21875F, z, u1, 1.0F, 0, 0, 1, 255, 255, 255, light);
                vertex(sv, mat, nrm, x1, 1.25F, z, u1, 0.0F, 0, 0, 1, 255, 255, 255, light);
                vertex(sv, mat, nrm, x0, 1.25F, z, u0, 0.0F, 0, 0, 1, 255, 255, 255, light);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void drawBeamDisplay(PoseStack ps, MultiBufferSource buffers, PsdCurveRun run, int idx, int light,
                                        long platformId, float beamY, float beamH, float z,
                                        float topPad, float bottomPad, float sidePad) {
        final int contentCount = contentModuleCount(run);
        if (idx < 0 || idx >= contentCount) {
            return;
        }
        final PsdCurveRun.Module m = run.modules.get(idx);
        final boolean isDoor = m.kind == PsdCurveRun.KIND_DOOR;
        final boolean isGlass = glassShowsRouteMap(run, m);
        if (!isDoor && !isGlass) {
            return;
        }
        int start = idx;
        int end = idx + 1;
        if (isDoor) {
            while (start > 0 && run.modules.get(start - 1).kind == PsdCurveRun.KIND_DOOR) {
                start--;
            }
            while (end < contentCount && run.modules.get(end).kind == PsdCurveRun.KIND_DOOR) {
                end++;
            }
        } else {
            // 连续「可见玻璃」段：隐藏的特殊格会把段切开
            while (start > 0 && glassShowsRouteMap(run, run.modules.get(start - 1))) {
                start--;
            }
            while (end < contentCount && glassShowsRouteMap(run, run.modules.get(end))) {
                end++;
            }
        }
        float totalWidth = 0.0F;
        float beforeWidth = 0.0F;
        for (int i = start; i < end; i++) {
            float w = Math.max(0.5F, run.modules.get(i).width);
            if (i < idx) {
                beforeWidth += w;
            }
            totalWidth += w;
        }
        if (totalWidth <= 0.1F) {
            return;
        }
        final float width = Math.max(0.5F, m.width);
        final float u0 = beforeWidth / totalWidth;
        final float u1 = (beforeWidth + width) / totalWidth;
        try {
            if (platformId == PsdRouteMap.NO_PLATFORM) {
                return;
            }
            final float bandH = beamH - topPad - bottomPad;
            final float scale = (totalWidth - 2.0F * sidePad) / bandH;
            // 【修订】同 MTR RenderPSDTop / RenderRouteBase：ARROW_DIRECTION(0..3) 的 bit0=左箭头、bit1=右箭头（门上），
            // 玻璃上方线路图在 bit1 置位时反向（GetRouteMap 第 3 个参数）。
            final int arrowDir = run.arrowDirection & 3;
            final ResourceLocation rl = isDoor
                    ? PsdRouteMap.directionArrowTexture(platformId, scale, true, (arrowDir & 1) > 0, (arrowDir & 2) > 0)
                    : PsdRouteMap.routeMapTexture(platformId, scale, true, (arrowDir & 2) == 2);
            if (rl == null) {
                return;
            }
            final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(rl));
            final Matrix4f mat = ps.last().pose();
            final Matrix3f nrm = ps.last().normal();
            final float x0 = -width * 0.5F;
            final float x1 = width * 0.5F;
            // 【修订】按 MTR 原生 RenderPSDTop 的竖向布局：内容在吊板「下吊板」区域（下方留 topPadding 小边距、上方留 bottomPadding 大边距），
            // 之前上下写反导致内容贴在上半部分。缩放比例参数保持与 MTR RenderRouteBase 一致。
            final float yBottom = beamY + topPad;
            final float yTop = beamY + beamH - bottomPad;
            vertex(vc, mat, nrm, x0, yBottom, z, u0, 1.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x1, yBottom, z, u1, 1.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x1, yTop, z, u1, 0.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x0, yTop, z, u0, 0.0F, 0, 0, 1, 255, 255, 255, light);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // 吊板附加细节：底部线路色带 / 门灯 / 板缝
    // ------------------------------------------------------------------

    /** 色带是否与相邻模块连在一起：相邻存在且同为门或同为玻璃时不断开（门↔玻璃交界允许断开）。 */
    private static boolean colorStripJoined(PsdCurveRun run, int idx, int dir) {
        final int contentCount = contentModuleCount(run);
        final int j = idx + dir;
        if (idx < 0 || idx >= contentCount || j < 0 || j >= contentCount) {
            return false;
        }
        final PsdCurveRun.Module a = run.modules.get(idx);
        final PsdCurveRun.Module b = run.modules.get(j);
        return a.kind == b.kind && (a.kind == PsdCurveRun.KIND_DOOR || a.kind == PsdCurveRun.KIND_GLASS);
    }

    /** MTR RenderPSDTop 的 getColorStrip(platformId) 色带：贴在吊板正面底部 y 2.0625~2.09375。 */
    private static void drawBeamColorStrip(PoseStack ps, MultiBufferSource buffers, PsdCurveRun run, int idx,
                                           PsdCurveRun.Module m, float width, int light, long platformId) {
        try {
            final ResourceLocation rl = PsdRouteMap.colorStripTexture(platformId);
            if (rl == null) {
                return;
            }
            final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(rl));
            final Matrix4f mat = ps.last().pose();
            final Matrix3f nrm = ps.last().normal();
            final float x0 = -width * 0.5F + (colorStripJoined(run, idx, -1) ? 0.0F : 0.008F);
            final float x1 = width * 0.5F - (colorStripJoined(run, idx, 1) ? 0.0F : 0.008F);
            final float z = 6.0F / 16.0F + 0.003F;
            final float y0 = 2.0F + 1.0F / 16.0F + (run.beamForm ? PERSISTENT_OFFSET : 0.0F);
            final float y1 = 2.0F + 1.5F / 16.0F + (run.beamForm ? PERSISTENT_OFFSET : 0.0F);
            vertex(vc, mat, nrm, x0, y0, z, 0.0F, 1.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x1, y0, z, 1.0F, 1.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x1, y1, z, 1.0F, 0.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x0, y1, z, 0.0F, 0.0F, 0, 0, 1, 255, 255, 255, light);
        } catch (Throwable ignored) {
        }
    }

    /** 门上方吊板底边的小门灯：嵌在吊板最底部 1/16 层的前缘（和 MTR psd_top_light 一样不悬空，旁边仍有吊板底边）。 */
    private static void drawDoorIndicatorLight(PoseStack ps, MultiBufferSource buffers, float open, int light, float offsetY) {
        final boolean on = open > 0.02F;
        final ResourceLocation rl = tex(on ? "light_on" : "light_off");
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(rl));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        final float x0 = -1.0F / 16.0F;
        final float x1 = 1.0F / 16.0F;
        // 吊板占 y 2..3；灯体占最底 1/16 层（y 2..2+1/16），微凸 0.002 防 z-fighting
        final float y0 = 2.0F - 0.002F + offsetY;
        final float y1 = 2.0F + 1.0F / 16.0F + offsetY;
        final float zf = 6.0F / 16.0F + 0.002F;
        final float zb = 5.0F / 16.0F;
        final int lampLight = on ? 0xF000F0 : light;
        // 正面 (+Z)
        vertex(vc, mat, nrm, x0, y0, zf, 0.0F, 1.0F, 0, 0, 1, 255, 255, 255, lampLight);
        vertex(vc, mat, nrm, x1, y0, zf, 1.0F, 1.0F, 0, 0, 1, 255, 255, 255, lampLight);
        vertex(vc, mat, nrm, x1, y1, zf, 1.0F, 0.0F, 0, 0, 1, 255, 255, 255, lampLight);
        vertex(vc, mat, nrm, x0, y1, zf, 0.0F, 0.0F, 0, 0, 1, 255, 255, 255, lampLight);
        // 底色面 (-Y)
        vertex(vc, mat, nrm, x0, y0, zb, 0.0F, 1.0F, 0, -1, 0, 235, 235, 235, lampLight);
        vertex(vc, mat, nrm, x1, y0, zb, 1.0F, 1.0F, 0, -1, 0, 235, 235, 235, lampLight);
        vertex(vc, mat, nrm, x1, y0, zf, 1.0F, 0.0F, 0, -1, 0, 235, 235, 235, lampLight);
        vertex(vc, mat, nrm, x0, y0, zf, 0.0F, 0.0F, 0, -1, 0, 235, 235, 235, lampLight);
        // 左/右侧面
        vertex(vc, mat, nrm, x0, y0, zf, 0.0F, 1.0F, -1, 0, 0, 235, 235, 235, lampLight);
        vertex(vc, mat, nrm, x0, y0, zb, 1.0F, 1.0F, -1, 0, 0, 235, 235, 235, lampLight);
        vertex(vc, mat, nrm, x0, y1, zb, 1.0F, 0.0F, -1, 0, 0, 235, 235, 235, lampLight);
        vertex(vc, mat, nrm, x0, y1, zf, 0.0F, 0.0F, -1, 0, 0, 235, 235, 235, lampLight);
        vertex(vc, mat, nrm, x1, y0, zb, 0.0F, 1.0F, 1, 0, 0, 235, 235, 235, lampLight);
        vertex(vc, mat, nrm, x1, y0, zf, 1.0F, 1.0F, 1, 0, 0, 235, 235, 235, lampLight);
        vertex(vc, mat, nrm, x1, y1, zf, 1.0F, 0.0F, 1, 0, 0, 235, 235, 235, lampLight);
        vertex(vc, mat, nrm, x1, y1, zb, 0.0F, 0.0F, 1, 0, 0, 235, 235, 235, lampLight);
        // 背面 (-Z，贴吊板前缘的内侧)
        vertex(vc, mat, nrm, x1, y0, zb, 0.0F, 1.0F, 0, 0, -1, 210, 210, 210, lampLight);
        vertex(vc, mat, nrm, x0, y0, zb, 1.0F, 1.0F, 0, 0, -1, 210, 210, 210, lampLight);
        vertex(vc, mat, nrm, x0, y1, zb, 1.0F, 0.0F, 0, 0, -1, 210, 210, 210, lampLight);
        vertex(vc, mat, nrm, x1, y1, zb, 0.0F, 0.0F, 0, 0, -1, 210, 210, 210, lampLight);
    }

    /** 相邻两个模块之间吊板是否要画竖缝：连续且「刷在一起」的同类型玻璃内部不画。 */
    private static boolean hasBeamSeam(PsdCurveRun run, int idx, int dir) {
        final int contentCount = contentModuleCount(run);
        if (idx < 0 || idx >= run.modules.size()) {
            return false;
        }
        final PsdCurveRun.Module m = run.modules.get(idx);
        if (idx >= contentCount) {
            return true; // 尾端模块自身的吊板边
        }
        final int j = idx + dir;
        if (j < 0 || j >= contentCount) {
            return true;
        }
        final PsdCurveRun.Module o = run.modules.get(j);
        if (m.kind == PsdCurveRun.KIND_GLASS && o.kind == PsdCurveRun.KIND_GLASS) {
            return !run.preset.glassJoined || m.style != o.style;
        }
        return true;
    }

    private static void drawBeamSeams(PoseStack ps, MultiBufferSource buffers, PsdCurveRun run, int idx,
                                      PsdCurveRun.Module m, float width, int light) {
        final boolean left = hasBeamSeam(run, idx, -1);
        final boolean right = hasBeamSeam(run, idx, 1);
        if (!left && !right) {
            return;
        }
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(tex("psd_top")));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        final float z = 6.0F / 16.0F + 0.004F;
        final float y0 = 2.0F + (run.beamForm ? PERSISTENT_OFFSET : 0.0F);
        final float y1 = 3.0F;
        final float halfSeam = 0.007F;
        if (left) {
            final float x = -width * 0.5F;
            beamSeamQuad(vc, mat, nrm, x - halfSeam, x + halfSeam, y0, y1, z, light);
        }
        if (right) {
            final float x = width * 0.5F;
            beamSeamQuad(vc, mat, nrm, x - halfSeam, x + halfSeam, y0, y1, z, light);
        }
    }

    private static void beamSeamQuad(VertexConsumer vc, Matrix4f mat, Matrix3f nrm,
                                     float x0, float x1, float y0, float y1, float z, int light) {
        vertex(vc, mat, nrm, x0, y0, z, 0.0F, 1.0F, 0, 0, 1, 155, 150, 140, light);
        vertex(vc, mat, nrm, x1, y0, z, 1.0F, 1.0F, 0, 0, 1, 155, 150, 140, light);
        vertex(vc, mat, nrm, x1, y1, z, 1.0F, 0.0F, 0, 0, 1, 155, 150, 140, light);
        vertex(vc, mat, nrm, x0, y1, z, 0.0F, 0.0F, 0, 0, 1, 155, 150, 140, light);
    }

    // ------------------------------------------------------------------
    // 门（PSD 1/2 代 + APG 半高门）：使用 MTR 原生盒式 UV 模型
    // ------------------------------------------------------------------

    private static void drawDoor(PoseStack ps, MultiBufferSource buffers, int style, float open, int light) {
        float slide = Math.max(0.0F, Math.min(1.0F, open));
        // 局部 +X = 行进切线方向，+Z = 右侧法线（站台侧）；观察者在站台侧(+Z)面向门时 +X 在右手边。
        // MTR 原版（FACING 指向轨道一侧）左扇在 -X、右扇在 +X；开门时两扇分别向 -X / +X 滑出。
        drawDoorLeaf(ps, buffers, style, true, -0.5F - slide, light);
        drawDoorLeaf(ps, buffers, style, false, 0.5F + slide, light);
    }

    private static void drawDoorLeaf(PoseStack ps, MultiBufferSource buffers, int style,
                                     boolean leftLeaf, float x, int light) {
        final String side = leftLeaf ? "left" : "right";
        final boolean apg = style == PsdCurvePreset.TYPE_APG;
        final String s = style == PsdCurvePreset.TYPE_PSD2 ? "2" : "1";

        ps.pushPose();
        ps.translate(x, 0.0F, 0.0F);
        // 与 MTR RenderPSDAPGDoor 相同的朝向：rotateY(180) + rotateX(180)（FACING 指向轨道 = 局部 -Z）
        ps.mulPose(Axis.YP.rotationDegrees(180.0F));
        ps.mulPose(Axis.XP.rotationDegrees(180.0F));
        ps.translate(0.0F, 0.0F, DOOR_Z_SHIFT);

        // 下半格（y 0..1）
        if (apg) {
            renderModel(ps, buffers, MODEL_APG_BOTTOM, tex("apg_door_bottom_" + side), light);
        } else {
            renderModel(ps, buffers, MODEL_DOOR, tex("psd_door_bottom_" + side + "_" + s), light);
        }

        // 上半格（y 1..2 或 APG 的 y 1..1.5）：此时处于旋转后的坐标系（X 翻转 180°），
        // 在旋转坐标系里 -Y 才对应世界上方；+Z 与世界上方无关、保持 +Z。
        ps.pushPose();
        ps.translate(0.0F, -1.0F, 0.0F);
        if (apg) {
            renderModel(ps, buffers, MODEL_APG_TOP, tex("apg_door_top_" + side), light);
        } else {
            renderModel(ps, buffers, MODEL_DOOR, tex("psd_door_top_" + side + "_" + s), light);
        }
        ps.popPose();

        ps.popPose();
    }

    private static void renderModel(PoseStack ps, MultiBufferSource buffers,
                                    EntityModelExtension<EntityAbstractMapping> model,
                                    ResourceLocation tex, int light) {
        // 【修订】同屏蔽玻璃（wallPanel）只画朝向观察者的一面：门/门灯模型贴图带透空（门窗玻璃区是 alpha=0），
        // 用 NoCull 会透过透明区看见背面那层框（两侧都看得到）；改为带背面剔除的 entityCutout 后只能看到一侧（同 MTR）。
        VertexConsumer vc = buffers.getBuffer(RenderType.entityCutout(tex));
        model.renderToBuffer(ps, vc, light, OverlayTexture.NO_OVERLAY, 1.0F, 1.0F, 1.0F, 1.0F);
    }

    /**
     * 幕墙玻璃交界封缝柱。刷在一起时处理玻璃↔门；不刷在一起时，还要处理独立玻璃↔玻璃及玻璃↔尾端。
     * 弯曲轨道上各模块沿各自切线摆放，交界会张开楔形缝；只检查旁边有没有门会漏掉独立玻璃之间的缝。
     */
    private static void drawGlassDoorJointPosts(PoseStack ps, MultiBufferSource buffers, PsdCurveRun run,
                                                int glassIdx, PsdCurveRun.Module glass, int light) {
        if (glass.style == PsdCurvePreset.TYPE_NONE) {
            return;
        }
        final int contentCount = PsdCurveBend.contentCount(run);
        // 【v17】连续内容玻璃已沿同一条曲线真实弯曲，相邻玻璃在共用边界上严丝合缝，
        // 不再需要「独立玻璃不刷在一起」的直板楔形补片/封缝片。
        final boolean selfCurvedGlass = glass.kind == PsdCurveRun.KIND_GLASS
                && glassIdx >= 0 && glassIdx < contentCount && contentCount >= 2;
        for (int dir = -1; dir <= 1; dir += 2) {
            final float lx = dir * Math.max(0.5F, glass.width * 0.5F);
            final float ex = glass.x + glass.tx * lx;
            final float ez = glass.z + glass.tz * lx;
            boolean nearJoint = false;
            float nearestLocalX = lx;
            float nearestWorldX = ex, nearestWorldZ = ez;
            PsdCurveRun.Module nearestModule = null;
            double bestDistSq = 0.75D * 0.75D;
            // 【性能】只检查墙面顺序上该侧的直接邻居（原来每个玻璃都线性扫全 run.modules，
            // 长门串 O(n²)，是弯曲玻璃掉帧的主要来源之一）。
            final PsdCurveRun.Module cand = dir < 0 ? visualPrevModule(run, glassIdx) : visualNextModule(run, glassIdx);
            if (cand != null) {
                final boolean doorJoint = cand.kind == PsdCurveRun.KIND_DOOR;
                final boolean independentJoint = !run.preset.glassJoined && cand != glass
                        && glass.style != PsdCurvePreset.TYPE_APG
                        && ((cand.kind == PsdCurveRun.KIND_GLASS && cand.style != PsdCurvePreset.TYPE_NONE
                                && cand.style != PsdCurvePreset.TYPE_APG && !selfCurvedGlass)
                        || cand.kind == PsdCurveRun.KIND_END);
                if (doorJoint || independentJoint) {
                    final float hw = Math.max(0.5F, cand.width * 0.5F);
                    for (int s = -1; s <= 1; s += 2) {
                        final float wx = cand.x + cand.tx * (s * hw);
                        final float wz = cand.z + cand.tz * (s * hw);
                        final float dx = wx - ex;
                        final float dz = wz - ez;
                        final double distSq = (double) dx * dx + (double) dz * dz;
                        if (distSq <= bestDistSq) {
                            bestDistSq = distSq;
                            nearestLocalX = (wx - glass.x) * glass.tx + (wz - glass.z) * glass.tz;
                            nearestWorldX = wx;
                            nearestWorldZ = wz;
                            nearestModule = cand;
                            nearJoint = true;
                        }
                    }
                }
            }
            if (nearJoint) {
                // 封在两个相邻模块边缘中间，薄片无厚度（只画一个 YZ 平面）
                // APG 半高门/玻璃总高 1.5625（玻璃 1.5 + 顶压条）；PSD 全高 2.0
                final float jointHeight = glass.style == PsdCurvePreset.TYPE_APG ? 1.5625F : 2.0F;
                drawJointSheet(ps, buffers, 0.5F * (lx + nearestLocalX), jointHeight, light);
                if (!run.preset.glassJoined && glass.style != PsdCurvePreset.TYPE_APG && nearestModule != null
                        && nearestModule.kind == PsdCurveRun.KIND_GLASS) {
                    // 独立玻璃在曲线上不共面：仅画 YZ 侧片正视仍会露黑缝，必须把两块玻璃的前/后边缘实际连接起来。
                    drawIndependentGlassJoint(ps, buffers, glass, lx, nearestModule,
                            nearestWorldX, nearestWorldZ, jointHeight, light);
                }
            }
        }
    }

    /** 连接两块独立玻璃在曲面上的前/后边缘；四边形使用当前玻璃的局部坐标，可直接随当前 PoseStack 渲染。 */
    private static void drawIndependentGlassJoint(PoseStack ps, MultiBufferSource buffers,
                                                  PsdCurveRun.Module glass, float glassEdgeX,
                                                  PsdCurveRun.Module neighbor, float neighborEdgeWorldX,
                                                  float neighborEdgeWorldZ, float height, int light) {
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(tex("psd_side_light")));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        final float glassNx = -glass.tz, glassNz = glass.tx;
        final float neighborNx = -neighbor.tz, neighborNz = neighbor.tx;
        for (int side = -1; side <= 1; side += 2) {
            final float z0 = PANE_Z + side * PANEL_HALF;
            final float wx = neighborEdgeWorldX + neighborNx * z0;
            final float wz = neighborEdgeWorldZ + neighborNz * z0;
            final float dx = wx - glass.x, dz = wz - glass.z;
            final float x1 = dx * glass.tx + dz * glass.tz;
            final float z1 = dx * glassNx + dz * glassNz;
            if (Math.abs(x1 - glassEdgeX) + Math.abs(z1 - z0) < 0.0005F) {
                continue; // 共线且边缘已重合，无需在接缝上叠一层
            }
            vertex(vc, mat, nrm, glassEdgeX, 0.0F, z0, 0.0F, 1.0F, 0, 0, side, 235, 235, 235, light);
            vertex(vc, mat, nrm, x1, 0.0F, z1, 1.0F, 1.0F, 0, 0, side, 235, 235, 235, light);
            vertex(vc, mat, nrm, x1, height, z1, 1.0F, 0.0F, 0, 0, side, 235, 235, 235, light);
            vertex(vc, mat, nrm, glassEdgeX, height, z0, 0.0F, 0.0F, 0, 0, side, 235, 235, 235, light);
        }
    }

    /**
     * 封缝薄片：零厚度单面片（YZ 平面，法线沿切向），psd_side_light 贴图。
     * 只跨墙面厚度 z∈[-0.012, 0.262]、通高 y∈[0,height]；从站台正面看是一条细线，沿走廊斜看才是一条封缝板，和 MTR 一致。
     */
    private static void drawJointSheet(PoseStack ps, MultiBufferSource buffers, float x, float height, int light) {
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(tex("psd_side_light")));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        final float y0 = 0.0F;
        final float y1 = height;
        // 只封玻璃自身的厚度区间 [2/16, 4/16]（各外扩 0.004 防缝），不再连门板 0..2/16 一起封，避免封片宽一倍、和门挤在一起
        final float z0 = PANE_Z - PANEL_HALF - 0.004F;
        final float z1 = PANE_Z + PANEL_HALF + 0.004F;
        // 单面片：正面 +X，背面由 entityCutoutNoCull 自动可见
        vertex(vc, mat, nrm, x, y0, z1, 0.0F, 1.0F, 1, 0, 0, 235, 235, 235, light);
        vertex(vc, mat, nrm, x, y0, z0, 1.0F, 1.0F, 1, 0, 0, 235, 235, 235, light);
        vertex(vc, mat, nrm, x, y1, z0, 1.0F, 0.0F, 1, 0, 0, 235, 235, 235, light);
        vertex(vc, mat, nrm, x, y1, z1, 0.0F, 0.0F, 1, 0, 0, 235, 235, 235, light);
    }

    // ------------------------------------------------------------------
    // 幕墙玻璃
    // ------------------------------------------------------------------

    private static void drawGlass(PoseStack ps, MultiBufferSource buffers, PsdCurveRun run, int idx,
                                  PsdCurveRun.Module m, int light) {
        final int style = m.style;
        if (style == PsdCurvePreset.TYPE_NONE) {
            return;
        }
        if (style == PsdCurvePreset.TYPE_APG) {
            // 【修订】APG 半高幕墙按 MTR apg_glass 模型还原：
            // 下格整格高（apg_glass_bottom）；上格半格高（1.0~1.5，贴图下半幅 8..16 行）；
            // 顶部一圈 psd_side_light 顶盖（1.5~1.5625 高）；连续幕墙的两端各加 psd_side_light 竖向角柱。
            final ResourceLocation ab = tex("apg_glass_bottom");
            final ResourceLocation at = tex("apg_glass_top");
            final ResourceLocation sb = tex("apg_glass_single_bottom");
            final ResourceLocation st = tex("apg_glass_single_top");
            final boolean prevGlass = isGlassNeighbor(run, idx - 1, style);
            final boolean nextGlass = isGlassNeighbor(run, idx + 1, style);
            final boolean joined = run.preset.glassJoined;
            final boolean connPrev = joined && prevGlass;
            final boolean connNext = joined && nextGlass;
            if (!joined) {
                // 不刷在一起：每格用整幅贴图保留独立竖框（模组原样式，每格框在左 + 中间一根中梃）
                wallPanel(ps, buffers, ab, ab, -0.5F, 0.5F, 0.0F, 1.0F,
                        0.0F, 1.0F, 1.0F, 0.0F, 0.0F, 1.0F, light);
                wallPanel(ps, buffers, at, at, -0.5F, 0.5F, 1.0F, 1.5F,
                        0.0F, 1.0F, 1.0F, 0.0F, 0.5F, 1.0F, light);
            } else if (!connPrev && !connNext) {
                // MTR apg_glass_*_single：孤立单格，两侧都有竖框、中间无中梃（apg_glass_single_top/bottom）
                wallPanel(ps, buffers, sb, sb, -0.5F, 0.5F, 0.0F, 1.0F,
                        0.0F, 1.0F, 1.0F, 0.0F, 0.0F, 1.0F, light);
                wallPanel(ps, buffers, st, st, -0.5F, 0.5F, 1.0F, 1.5F,
                        0.0F, 1.0F, 1.0F, 0.0F, 0.5F, 1.0F, light);
            } else if (connPrev && connNext) {
                // MTR apg_glass_*_middle：左右两片半格，贴图用 apg_glass_single_bottom/top 取中段 u=0.25..0.75 镜像拼接。
                // 单格贴图只有两侧边框（0..7、120..127）没有中梃，所以连续段中间格是无竖框的通透玻璃 + 下半截金属踢脚 + 1px 横档。
                wallPanel(ps, buffers, sb, sb, -0.5F, 0.0F, 0.0F, 1.0F,
                        0.25F, 0.75F, 0.75F, 0.25F, 0.0F, 1.0F, light);
                wallPanel(ps, buffers, st, st, -0.5F, 0.0F, 1.0F, 1.5F,
                        0.25F, 0.75F, 0.75F, 0.25F, 0.5F, 1.0F, light);
                wallPanel(ps, buffers, sb, sb, 0.0F, 0.5F, 0.0F, 1.0F,
                        0.75F, 0.25F, 0.25F, 0.75F, 0.0F, 1.0F, light);
                wallPanel(ps, buffers, st, st, 0.0F, 0.5F, 1.0F, 1.5F,
                        0.75F, 0.25F, 0.25F, 0.75F, 0.5F, 1.0F, light);
            } else {
                // MTR apg_glass_*_left/right（连续段端格）：整幅贴图；靠未连接端有外框（+中梃），靠邻格一端透明衔接。
                // 未连接端在局部 -X 时不镜像（框在左），在 +X 时水平镜像（框在右）。
                final boolean frameAtLeft = !connPrev;
                final float fuL = frameAtLeft ? 0.0F : 1.0F;
                final float fuR = frameAtLeft ? 1.0F : 0.0F;
                wallPanel(ps, buffers, ab, ab, -0.5F, 0.5F, 0.0F, 1.0F,
                        fuL, fuR, fuR, fuL, 0.0F, 1.0F, light);
                wallPanel(ps, buffers, at, at, -0.5F, 0.5F, 1.0F, 1.5F,
                        fuL, fuR, fuR, fuL, 0.5F, 1.0F, light);
            }
            apgTopCap(ps, buffers, light);
            // 端面灯带只在相邻格不是同款 APG 玻璃时画（真正的幕墙端头/断口）；
            // 「不刷在一起」时每格本身就是带框整幅贴图，格与格之间不再补 psd_side_light 端面，避免多出杆子。
            if (!prevGlass) {
                edgeLight(ps, buffers, -0.5F, false, 0.0F, 1.0F, light);
                edgeLight(ps, buffers, -0.5F, false, 1.0F, 1.5F, light);
            }
            if (!nextGlass) {
                edgeLight(ps, buffers, 0.5F, true, 0.0F, 1.0F, light);
                edgeLight(ps, buffers, 0.5F, true, 1.0F, 1.5F, light);
            }
            return;
        }
        final String s = style == PsdCurvePreset.TYPE_PSD2 ? "2" : "1";
        final ResourceLocation fb = tex("psd_glass_bottom_" + s);
        final ResourceLocation bb = tex("psd_glass_bottom_back_" + s);
        final ResourceLocation ft = tex("psd_glass_top_" + s);
        final ResourceLocation bt = tex("psd_glass_top_back_" + s);

        // 【修订】不刷在一起：每格都是独立整幅玻璃（保留竖框），并补齐 MTR 独立玻璃的两个侧端面。
        if (!run.preset.glassJoined) {
            wallPanel(ps, buffers, fb, bb, -0.5F, 0.5F, 0.0F, 1.0F,
                    0.0F, 1.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);
            wallPanel(ps, buffers, ft, bt, -0.5F, 0.5F, 1.0F, 2.0F,
                    0.0F, 1.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);
            // 整幅贴图的竖框只在一侧：另一侧补镜像竖框，否则两块独立玻璃之间少一边“杆子”。
            drawGlassRightFrame(ps, buffers, fb, bb, ft, bt, light);
            edgeLight(ps, buffers, -0.5F, false, 0.0F, 1.0F, light);
            edgeLight(ps, buffers, -0.5F, false, 1.0F, 2.0F, light);
            edgeLight(ps, buffers, 0.5F, true, 0.0F, 1.0F, light);
            edgeLight(ps, buffers, 0.5F, true, 1.0F, 2.0F, light);
            return;
        }

        // 【修订】刷在一起：连续幕墙。
        // 与 MTR psd_glass 的 left / middle / right 基模型一致：
        //   连续段首格/末格：整幅贴图（末格水平镜像，避免两侧竖框同向）；
        //   中间格：左右半格各取贴图中段 4/16..12/16（对称拼成无竖缝的连续玻璃）。
        final boolean leftGlass = isGlassNeighbor(run, idx - 1, style);
        final boolean rightGlass = isGlassNeighbor(run, idx + 1, style);
        if (leftGlass && rightGlass) {
            // 左半格：正面 4/16→12/16，背面（轨道侧看）12/16→4/16
            wallPanel(ps, buffers, fb, bb, -0.5F, 0.0F, 0.0F, 1.0F,
                    4.0F / 16.0F, 12.0F / 16.0F, 12.0F / 16.0F, 4.0F / 16.0F, 0.0F, 1.0F, light);
            wallPanel(ps, buffers, ft, bt, -0.5F, 0.0F, 1.0F, 2.0F,
                    4.0F / 16.0F, 12.0F / 16.0F, 12.0F / 16.0F, 4.0F / 16.0F, 0.0F, 1.0F, light);
            // 右半格：正面 12/16→4/16，背面 4/16→12/16
            wallPanel(ps, buffers, fb, bb, 0.0F, 0.5F, 0.0F, 1.0F,
                    12.0F / 16.0F, 4.0F / 16.0F, 4.0F / 16.0F, 12.0F / 16.0F, 0.0F, 1.0F, light);
            wallPanel(ps, buffers, ft, bt, 0.0F, 0.5F, 1.0F, 2.0F,
                    12.0F / 16.0F, 4.0F / 16.0F, 4.0F / 16.0F, 12.0F / 16.0F, 0.0F, 1.0F, light);
        } else if (leftGlass) {
            // 连续段最后一格（右端）：整幅贴图水平镜像
            wallPanel(ps, buffers, fb, bb, -0.5F, 0.5F, 0.0F, 1.0F,
                    1.0F, 0.0F, 1.0F, 0.0F, 0.0F, 1.0F, light);
            wallPanel(ps, buffers, ft, bt, -0.5F, 0.5F, 1.0F, 2.0F,
                    1.0F, 0.0F, 1.0F, 0.0F, 0.0F, 1.0F, light);
        } else {
            // 连续段第一格 / 单格：整幅贴图
            wallPanel(ps, buffers, fb, bb, -0.5F, 0.5F, 0.0F, 1.0F,
                    0.0F, 1.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);
            wallPanel(ps, buffers, ft, bt, -0.5F, 0.5F, 1.0F, 2.0F,
                    0.0F, 1.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);
        }
    }

    /**
     * 「不刷在一起」的每格 PSD 独立玻璃：正面贴图竖框在最左 1/16 格、背面贴图竖框在最右 1/16 格，
     * 每格另一侧没有框，两块独立玻璃之间只剩灰柱，看起来“少了一边杆子”。
     * 这里在每格右缘补一条镜像竖框（上下两格分别取 bottom / top 贴图），让每格独立玻璃左右都有框，
     * 格间呈「框—灰柱—框」。
     */
    private static void drawGlassRightFrame(PoseStack ps, MultiBufferSource buffers,
                                            ResourceLocation fb, ResourceLocation bb,
                                            ResourceLocation ft, ResourceLocation bt, int light) {
        final float fw = 1.0F / 16.0F;
        final float xa = 0.5F - fw;
        final float xb = 0.5F;
        final float zf = PANE_Z + PANEL_HALF + 0.0006F;
        final float zb = PANE_Z - PANEL_HALF - 0.0006F;
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        for (int part = 0; part < 2; part++) {
            final float y0 = part;
            final float y1 = part + 1.0F;
            // 站台侧正面：把贴图最左侧 1/16 的竖框镜像到右缘（外缘 u=0，向内 u=1/16）
            final VertexConsumer vf = buffers.getBuffer(RenderType.entityCutout(part == 0 ? fb : ft));
            vertex(vf, mat, nrm, xa, y0, zf, fw, 1.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(vf, mat, nrm, xb, y0, zf, 0.0F, 1.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(vf, mat, nrm, xb, y1, zf, 0.0F, 0.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(vf, mat, nrm, xa, y1, zf, fw, 0.0F, 0, 0, 1, 255, 255, 255, light);
            // 轨道侧背面：背面贴图竖框在最右 1/16（u 15/16..1），同样镜像到这一侧的右缘
            final VertexConsumer vb = buffers.getBuffer(RenderType.entityCutout(part == 0 ? bb : bt));
            vertex(vb, mat, nrm, xb, y0, zb, 1.0F, 1.0F, 0, 0, -1, 255, 255, 255, light);
            vertex(vb, mat, nrm, xa, y0, zb, 1.0F - fw, 1.0F, 0, 0, -1, 255, 255, 255, light);
            vertex(vb, mat, nrm, xa, y1, zb, 1.0F - fw, 0.0F, 0, 0, -1, 255, 255, 255, light);
            vertex(vb, mat, nrm, xb, y1, zb, 1.0F, 0.0F, 0, 0, -1, 255, 255, 255, light);
        }
    }

    private static boolean isGlassNeighbor(PsdCurveRun run, int idx, int style) {
        if (idx < 0 || idx >= run.modules.size()) {
            return false;
        }
        PsdCurveRun.Module n = run.modules.get(idx);
        return n.kind == PsdCurveRun.KIND_GLASS && n.style == style;
    }

    /** 门模块局部 side 端是否紧贴 APG 玻璃或 APG 尾端（MTR RenderPSDAPGDoor 门灯的显示条件：相邻方块为 BlockAPGGlass / BlockAPGGlassEnd）。 */
    private static boolean apgGlassAtSide(PsdCurveRun run, int idx, PsdCurveRun.Module door, int side) {
        final PsdCurveRun.Module n = side < 0 ? visualPrevModule(run, idx) : visualNextModule(run, idx);
        if (n == null) {
            return false;
        }
        final boolean apgEnd = run.preset.cornerStyle == PsdCurvePreset.TYPE_APG;
        final boolean ok = (n.kind == PsdCurveRun.KIND_GLASS && n.style == PsdCurvePreset.TYPE_APG)
                || (n.kind == PsdCurveRun.KIND_END && apgEnd);
        if (!ok) {
            return false;
        }
        final float hw = Math.max(0.5F, door.width * 0.5F);
        final float ex = door.x + door.tx * side * hw;
        final float ez = door.z + door.tz * side * hw;
        final float nhw = Math.max(0.5F, n.width * 0.5F);
        for (int s = -1; s <= 1; s += 2) {
            final float nx = n.x + n.tx * s * nhw;
            final float nz = n.z + n.tz * s * nhw;
            final float dx = nx - ex;
            final float dz = nz - ez;
            if ((double) dx * dx + (double) dz * dz <= 0.75D * 0.75D) {
                return true;
            }
        }
        return false;
    }

    /**
     * 【修订】APG 门灯（同 MTR RenderPSDAPGDoor 的 MODEL_APG_LIGHT）：贴在靠玻璃一侧的门扇外侧上角，
     * 关门时是暗橙褐色小斜楔（apg_door_light_off），任一门开度 &gt; 0 时换亮橙（apg_door_light_on）并全亮；
     * 位置固定在门框角上，不随门扇滑动。
     */
    private static void drawApgDoorLights(PoseStack ps, MultiBufferSource buffers, PsdCurveRun run,
                                          int idx, PsdCurveRun.Module door, float open, int light) {
        final boolean on = open > 0.001F;
        final ResourceLocation lampTex = tex(on ? "apg_door_light_on" : "apg_door_light_off");
        final int lampLight = on ? 0xF000F0 : light;
        for (int side = -1; side <= 1; side += 2) {
            if (!apgGlassAtSide(run, idx, door, side)) {
                continue;
            }
            // 左扇在 -X、贴 -X 外缘；右扇在 +X、贴 +X 外缘。
            // 门叶坐标系（rotY180 + rotX180 + DOOR_Z_SHIFT）下 MTR 的模型空间 x 与我们世界 x 反向，
            // 故 MTR 的 translate(±0.515625) 在这里符号相反：左扇 +0.515625、右扇 -0.515625；scale(0.5,1,1) 同 MTR。
            final float leafX = side < 0 ? -0.5F : 0.5F;
            final float dx = side < 0 ? 0.515625F : -0.515625F;
            ps.pushPose();
            ps.translate(leafX, 0.0F, 0.0F);
            ps.mulPose(Axis.YP.rotationDegrees(180.0F));
            ps.mulPose(Axis.XP.rotationDegrees(180.0F));
            ps.translate(0.0F, 0.0F, DOOR_Z_SHIFT);
            ps.translate(0.0F, -1.0F, 0.0F);
            ps.translate(dx, 0.0F, 0.0F);
            ps.scale(0.5F, 1.0F, 1.0F);
            renderModel(ps, buffers, MODEL_APG_LIGHT, lampTex, lampLight);
            ps.popPose();
        }
    }

    // ------------------------------------------------------------------
    // 尾端转角玻璃（MTR 原生 psd_glass_end 的左/右收口）
    // ------------------------------------------------------------------

    private static void drawEnd(PoseStack ps, MultiBufferSource buffers, PsdCurveRun run,
                                int idx, int endStyle, int light) {
        if (run.preset.cornerStyle == PsdCurvePreset.TYPE_NONE) {
            return;
        }
        final String s = run.preset.cornerStyle == PsdCurvePreset.TYPE_PSD2 ? "2" : "1";
        // 布局里最后两个模块固定是「起点端 / 终点端」尾端：
        // 起点端固定 style=END_LEFT（外侧在局部 -X），终点端固定 style=END_RIGHT（外侧在局部 +X）；
        // 兼容旧存档两端 style 相同的情况，再按所在下标判断。
        boolean isStart;
        if (endStyle == PsdCurvePreset.END_LEFT) {
            isStart = !(idx == run.modules.size() - 1 && idx >= 1
                    && run.modules.get(idx - 1).kind == PsdCurveRun.KIND_END);
        } else if (endStyle == PsdCurvePreset.END_RIGHT) {
            isStart = idx == run.modules.size() - 2 && idx >= 0
                    && idx + 1 < run.modules.size()
                    && run.modules.get(idx + 1).kind == PsdCurveRun.KIND_END;
        } else {
            isStart = idx == run.modules.size() - 2;
        }
        // 吊板形态：下方尾端玻璃和插入站台的回折玻璃全部隐藏，只保留顶部 L 形吊板。
        // 主线路方向吊板仍由 drawModule 的非 APG 分支绘制。
        if (run.beamForm && run.preset.cornerStyle != PsdCurvePreset.TYPE_APG) {
            drawReturnBeam(ps, buffers, isStart, light, true);
            return;
        }
        if (run.preset.cornerStyle == PsdCurvePreset.TYPE_APG) {
            // APG 半高尾端：沿线路方向的收口板 + 插入站台内部的半高转角玻璃
            drawApgEnd(ps, buffers, light);
            drawApgCornerReturn(ps, buffers, isStart, light);
            return;
        }
        PsdCurveRun.Module neighbor = null;
        if (run.modules.size() > 1) {
            int neighborIdx;
            if (isStart) {
                neighborIdx = 0;
            } else {
                neighborIdx = run.modules.size() - 1;
                if (neighborIdx == idx) {
                    neighborIdx--;
                }
                if (neighborIdx >= 0 && run.modules.get(neighborIdx).kind == PsdCurveRun.KIND_END) {
                    neighborIdx--;
                }
            }
            if (neighborIdx >= 0 && neighborIdx < run.modules.size() && neighborIdx != idx) {
                neighbor = run.modules.get(neighborIdx);
            }
        }
        final boolean neighborDoor = neighbor != null && neighbor.kind == PsdCurveRun.KIND_DOOR;

        final ResourceLocation fb = tex("psd_glass_bottom_" + s);
        final ResourceLocation bb = tex("psd_glass_bottom_back_" + s);
        final ResourceLocation ft = tex("psd_glass_top_" + s);
        final ResourceLocation bt = tex("psd_glass_top_back_" + s);

        // 按 MTR psd_glass_end multipart 的真实组合还原（两种尾端都自动按外侧镜像）：
        // 1) 靠空气一侧的玻璃面片：相邻门时占 8/16（0.5 格，含 2/16 灰色封边条后总共仍是 10/16），相邻玻璃时占 10/16；
        //    整幅贴图（左竖框 + 底部踢脚）；
        // 2) 玻璃在端头的截面（psd_side_light 竖向灯带面）；
        // 3) 靠相邻模块一侧（8/16）：
        //    - 相邻门：MTR _door_base = 2/16 灰色封边玻璃细条（正面 uv [0,0,2,16] 灰竖框、背面 [14,0,16,16] 黑框，
        //      灰框贴着红色段一侧）+ 6/16 红色警示段 + 底部白色踢脚片；
        //    - 相邻玻璃：MTR 的整幅半格玻璃面（镜像/正向）补齐整格。
        final float airX0 = isStart ? -0.5F : (neighborDoor ? 0.0F : -0.125F);
        final float airX1 = isStart ? (neighborDoor ? 0.0F : 0.125F) : 0.5F;
        wallPanel(ps, buffers, fb, bb, airX0, airX1, 0.0F, 1.0F,
                0.0F, 1.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);
        wallPanel(ps, buffers, ft, bt, airX0, airX1, 1.0F, 2.0F,
                0.0F, 1.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);

        // 端头玻璃截面灯带（外侧边界，朝向线外）：只有相邻是玻璃时转角才是灰白转角柱；
        // 相邻门时转角为红色警示段（在 drawCornerReturn 里画），不再叠加灯带柱。
        final float edgeX = isStart ? -0.5F : 0.5F;
        if (!neighborDoor) {
            edgeLight(ps, buffers, edgeX, !isStart, 0.0F, 1.0F, light);
            edgeLight(ps, buffers, edgeX, !isStart, 1.0F, 2.0F, light);
        }

        if (neighborDoor) {
            // 【修订】MTR psd_glass_end_*_door_base 的 "Glass section"：2/16 宽灰色封边玻璃细条，
            // 正面取 psd_glass_bottom/top 左缘 [0,0,2,16]（灰竖框），背面取 back 右缘 [14,0,16,16]（黑框），
            // 灰框始终贴在靠红色警示段一侧；之前把 10/16 整段当一块玻璃画，漏掉了这条灰色封边。
            final float gs0 = isStart ? 0.0F : -0.125F;
            final float gs1 = isStart ? 0.125F : 0.0F;
            if (isStart) {
                wallPanel(ps, buffers, fb, bb, gs0, gs1, 0.0F, 1.0F,
                        2.0F / 16.0F, 0.0F, 1.0F, 14.0F / 16.0F, 0.0F, 1.0F, light);
                wallPanel(ps, buffers, ft, bt, gs0, gs1, 1.0F, 2.0F,
                        2.0F / 16.0F, 0.0F, 1.0F, 14.0F / 16.0F, 0.0F, 1.0F, light);
            } else {
                wallPanel(ps, buffers, fb, bb, gs0, gs1, 0.0F, 1.0F,
                        0.0F, 2.0F / 16.0F, 14.0F / 16.0F, 1.0F, 0.0F, 1.0F, light);
                wallPanel(ps, buffers, ft, bt, gs0, gs1, 1.0F, 2.0F,
                        0.0F, 2.0F / 16.0F, 14.0F / 16.0F, 1.0F, 0.0F, 1.0F, light);
            }
            // 相邻门：剩余 6/16 用红色警示段补齐（站台侧红、轨道侧黑，与 MTR _door 段一致）
            final ResourceLocation redT = tex("psd_red_top");
            final ResourceLocation black = tex("black");
            final float rx0 = isStart ? 0.125F : -0.5F;
            final float rx1 = isStart ? 0.5F : -0.125F;
            // 上下两格都用整张不透明的 psd_red_top，避免 psd_red_bottom 顶部透明行漏缝
            wallPanel(ps, buffers, redT, black, rx0, rx1, 0.0F, 1.0F,
                    0.0F, 6.0F / 16.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);
            wallPanel(ps, buffers, redT, black, rx0, rx1, 1.0F, 2.0F,
                    0.0F, 6.0F / 16.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);
            // 红色段底部的白色踢脚小片（MTR small bottom section）
            if (isStart) {
                overlayStrip(ps, buffers, fb, true, rx0, rx1, 0.0F, 0.125F,
                        16.0F / 16.0F, 10.0F / 16.0F, 14.0F / 16.0F, 1.0F, light);
            } else {
                overlayStrip(ps, buffers, fb, true, rx0, rx1, 0.0F, 0.125F,
                        10.0F / 16.0F, 16.0F / 16.0F, 14.0F / 16.0F, 1.0F, light);
            }
        } else {
            // 相邻玻璃/空气：补齐端头模块靠内侧剩余的 6/16 玻璃面，必须和主幕墙同一平面（PANE_Z），
            // 不能再用旧的 -0.02 平面，否则斜看时这块面会脱离主幕墙、看起来像断开/碎裂。
            if (isStart) {
                wallPanel(ps, buffers, fb, bb, 0.125F, 0.5F, 0.0F, 1.0F,
                        0.0F, 1.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);
                wallPanel(ps, buffers, ft, bt, 0.125F, 0.5F, 1.0F, 2.0F,
                        0.0F, 1.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);
            } else {
                wallPanel(ps, buffers, fb, bb, -0.5F, -0.125F, 0.0F, 1.0F,
                        0.0F, 1.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);
                wallPanel(ps, buffers, ft, bt, -0.5F, -0.125F, 1.0F, 2.0F,
                        0.0F, 1.0F, 0.0F, 1.0F, 0.0F, 1.0F, light);
            }
        }

        // 【修订】MTR 风格转角：向站台内部延伸的玻璃转角（_air/_1/_door 拼接 + 转角柱）+ 顶部 L 形檐口
        drawCornerReturn(ps, buffers, s, isStart, neighborDoor, light);
        drawReturnBeam(ps, buffers, isStart, light, run.beamForm);
    }

    /**
     * 尾端转角插入站台内部的玻璃面（按 MTR psd_glass_end 旋转 90° 的样式）：
     * 位于端头横截面（x = ±0.5），从屏蔽门线（局部 z=0）沿站台方向（+Z）延伸到站台外缘（z=+1）。
     * - 相邻门：靠转角 6/16 红色警示段 + 2/16 灰色封边玻璃细条（MTR _door_base 的 Glass section）+ 其余 8/16 完整玻璃面；
     * - 相邻玻璃：靠转角为 psd_side_light 竖向转角柱（1/8 格），其余为完整玻璃面。
     */
    private static void drawCornerReturn(PoseStack ps, MultiBufferSource buffers, String s,
                                         boolean isStart, boolean neighborDoor, int light) {
        final ResourceLocation fb = tex("psd_glass_bottom_" + s);
        final ResourceLocation bb = tex("psd_glass_bottom_back_" + s);
        final ResourceLocation ft = tex("psd_glass_top_" + s);
        final ResourceLocation bt = tex("psd_glass_top_back_" + s);
        final float xPlane = isStart ? -0.5F : 0.5F;
        final float x0 = xPlane - PANEL_HALF;
        final float x1 = xPlane + PANEL_HALF;
        final float gStart = 0.0F; // 转角回折玻璃必须一直封到站台边缘（z=0），否则转角处会漏出缺口/碎玻璃观感；留余量只针对直段幕墙
        final float z1 = 1.0F;
        if (neighborDoor) {
            // 红色警示段（psd_red_top 整张 16x16 都是不透明红；psd_red_bottom 顶部 2px 透明会漏缝）
            final ResourceLocation redT = tex("psd_red_top");
            final float redW = 6.0F / 16.0F;
            // 靠门（z=0）到 redW 为红色段；外侧与内侧都画红，v 取 0..1 满幅不透明区
            if (isStart) {
                yFace(ps, buffers, redT, x0, false, 0.0F, 1.0F, gStart, gStart + redW, 0.0F, 6.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, redT, x0, false, 1.0F, 2.0F, gStart, gStart + redW, 0.0F, 6.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, redT, x1, true, 0.0F, 1.0F, gStart, gStart + redW, 0.0F, 6.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, redT, x1, true, 1.0F, 2.0F, gStart, gStart + redW, 0.0F, 6.0F / 16.0F, 0.0F, 1.0F, light);
            } else {
                yFace(ps, buffers, redT, x1, true, 0.0F, 1.0F, gStart, gStart + redW, 0.0F, 6.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, redT, x1, true, 1.0F, 2.0F, gStart, gStart + redW, 0.0F, 6.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, redT, x0, false, 0.0F, 1.0F, gStart, gStart + redW, 0.0F, 6.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, redT, x0, false, 1.0F, 2.0F, gStart, gStart + redW, 0.0F, 6.0F / 16.0F, 0.0F, 1.0F, light);
            }
            // 【修订】MTR _door_base 的 2/16 灰色封边玻璃细条：贴在红色段外侧（z=6/16..8/16）。
            // 正面 fb/ft 取 [0,2/16]（灰竖框靠红色段一侧），背面 bb/bt 取 [14/16,1]（黑框同样靠红色段一侧）。
            final float trimZ0 = gStart + redW;
            final float trimZ1 = trimZ0 + 2.0F / 16.0F;
            if (isStart) {
                yFace(ps, buffers, fb, x0, false, 0.0F, 1.0F, trimZ0, trimZ1, 0.0F, 2.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, ft, x0, false, 1.0F, 2.0F, trimZ0, trimZ1, 0.0F, 2.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bb, x1, true, 0.0F, 1.0F, trimZ0, trimZ1, 1.0F, 14.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bt, x1, true, 1.0F, 2.0F, trimZ0, trimZ1, 1.0F, 14.0F / 16.0F, 0.0F, 1.0F, light);
            } else {
                yFace(ps, buffers, fb, x1, true, 0.0F, 1.0F, trimZ0, trimZ1, 0.0F, 2.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, ft, x1, true, 1.0F, 2.0F, trimZ0, trimZ1, 0.0F, 2.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bb, x0, false, 0.0F, 1.0F, trimZ0, trimZ1, 1.0F, 14.0F / 16.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bt, x0, false, 1.0F, 2.0F, trimZ0, trimZ1, 1.0F, 14.0F / 16.0F, 0.0F, 1.0F, light);
            }
            // 剩余 8/16 完整玻璃面（外缘黑框在 z=1，底部踢脚随贴图）
            final float gz0 = trimZ1;
            if (isStart) {
                yFace(ps, buffers, fb, x0, false, 0.0F, 1.0F, gz0, z1, 1.0F, 0.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, ft, x0, false, 1.0F, 2.0F, gz0, z1, 1.0F, 0.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bb, x1, true, 0.0F, 1.0F, gz0, z1, 0.0F, 1.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bt, x1, true, 1.0F, 2.0F, gz0, z1, 0.0F, 1.0F, 0.0F, 1.0F, light);
            } else {
                yFace(ps, buffers, fb, x1, true, 0.0F, 1.0F, gz0, z1, 1.0F, 0.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, ft, x1, true, 1.0F, 2.0F, gz0, z1, 1.0F, 0.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bb, x0, false, 0.0F, 1.0F, gz0, z1, 0.0F, 1.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bt, x0, false, 1.0F, 2.0F, gz0, z1, 0.0F, 1.0F, 0.0F, 1.0F, light);
            }
        } else {
            // 相邻玻璃：转角柱（psd_side_light，1/8 格宽，上下两格通高）
            final ResourceLocation lightTex = tex("psd_side_light");
            final float postW = 0.125F;
            if (isStart) {
                yFace(ps, buffers, lightTex, x0, false, 0.0F, 2.0F, gStart, gStart + postW, 0.0F, 1.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, lightTex, x1, true, 0.0F, 2.0F, gStart, gStart + postW, 0.0F, 1.0F, 0.0F, 1.0F, light);
                final float gzLast = gStart + postW;
                yFace(ps, buffers, fb, x0, false, 0.0F, 1.0F, gzLast, z1, 1.0F, 0.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, ft, x0, false, 1.0F, 2.0F, gzLast, z1, 1.0F, 0.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bb, x1, true, 0.0F, 1.0F, gzLast, z1, 0.0F, 1.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bt, x1, true, 1.0F, 2.0F, gzLast, z1, 0.0F, 1.0F, 0.0F, 1.0F, light);
            } else {
                yFace(ps, buffers, lightTex, x1, true, 0.0F, 2.0F, gStart, gStart + postW, 0.0F, 1.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, lightTex, x0, false, 0.0F, 2.0F, gStart, gStart + postW, 0.0F, 1.0F, 0.0F, 1.0F, light);
                final float gzLast2 = gStart + postW;
                yFace(ps, buffers, fb, x1, true, 0.0F, 1.0F, gzLast2, z1, 1.0F, 0.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, ft, x1, true, 1.0F, 2.0F, gzLast2, z1, 1.0F, 0.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bb, x0, false, 0.0F, 1.0F, gzLast2, z1, 0.0F, 1.0F, 0.0F, 1.0F, light);
                yFace(ps, buffers, bt, x0, false, 1.0F, 2.0F, gzLast2, z1, 0.0F, 1.0F, 0.0F, 1.0F, light);
            }
        }
        // 回折玻璃插进站台那一侧（z=1）的端头封口：MTR psd_glass_end 的 south 面就是 psd_side_light 竖向柱子。
        // 之前只封了两侧玻璃面、没封这个端头，从站台侧看回折玻璃尽头缺一根“柱子”。
        final VertexConsumer cap = buffers.getBuffer(RenderType.entityCutoutNoCull(tex("psd_side_light")));
        final Matrix4f capMat = ps.last().pose();
        final Matrix3f capNrm = ps.last().normal();
        for (int part = 0; part < 2; part++) {
            final float cy0 = part;
            final float cy1 = part + 1.0F;
            vertex(cap, capMat, capNrm, x0, cy0, z1, 0.0F, 1.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(cap, capMat, capNrm, x1, cy0, z1, 1.0F, 1.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(cap, capMat, capNrm, x1, cy1, z1, 1.0F, 0.0F, 0, 0, 1, 255, 255, 255, light);
            vertex(cap, capMat, capNrm, x0, cy1, z1, 0.0F, 0.0F, 0, 0, 1, 255, 255, 255, light);
        }
    }

    /** 顶部 L 形转角檐口：沿站台深度方向铺一格 psd_top 横梁，和线路方向檐口在端头拼成直角。 */
    private static void drawReturnBeam(PoseStack ps, MultiBufferSource buffers, boolean isStart, int light, boolean beamForm) {
        final float xPlane = isStart ? -0.5F : 0.5F;
        ps.pushPose();
        ps.translate(xPlane, 0.0F, 0.0F);
        if (isStart) {
            // 起点端：梁外挑面朝 +X（向线路内侧伸展）
            ps.mulPose(Axis.YP.rotationDegrees(90.0F));   // 局部 +X -> 世界 -Z
            ps.translate(-0.5F, 0.0F, 0.0F);              // 梁沿 z 从 0 铺到 1
        } else {
            // 终点端：梁外挑面朝 -X（向线路内侧伸展）
            ps.mulPose(Axis.YP.rotationDegrees(-90.0F));  // 局部 +X -> 世界 +Z
            ps.translate(0.5F, 0.0F, 0.0F);
        }
        drawTopBeam(ps, buffers, 1.0F, light, beamForm);
        ps.popPose();
    }

    /**
     * 【修订】弯轨转角吊板补角（非 APG 的 psd_top 檐口）：相邻两节模块 A、B 朝向不同时，
     * 在两节直吊板的端面（各是 6/16 厚、y 2..3 的竖直矩形截面）之间补一块楔形棱柱，
     * 堵住弯轨拐弯处顶部缺掉的檐口块（之前转角外侧能看到下面的道砟）。
     * 全部在当前（A）模块的局部坐标里算：+X = A 前进方向，+Z = A 的站台侧（吊板厚度 0..6/16）。
     */
    private static void drawBeamBendFill(PoseStack ps, MultiBufferSource buffers,
                                         PsdCurveRun.Module m, PsdCurveRun.Module next,
                                         float wA, float wB, int light, boolean beamForm) {
        drawJointFill(ps, buffers, m, next, wA, wB, light,
                2.0F + (beamForm ? PERSISTENT_OFFSET : 0.0F), 3.0F,
                0.0F, 6.0F / 16.0F, tex("psd_top"));
    }

    /** APG 半高玻璃顶部压条的弯折补角：截面与 {@link #apgTopCap} 完全一致。 */
    private static void drawApgCapBendFill(PoseStack ps, MultiBufferSource buffers,
                                           PsdCurveRun.Module m, PsdCurveRun.Module next,
                                           float wA, float wB, int light) {
        drawJointFill(ps, buffers, m, next, wA, wB, light,
                1.5F, 1.5625F,
                PANE_Z - PANEL_HALF - 0.06F, PANE_Z + PANEL_HALF + 0.06F,
                tex("psd_side_light"));
    }

    /** 在 A 末端与 B 起端两个任意高度/深度的截面之间补一块转角棱柱。 */
    private static void drawJointFill(PoseStack ps, MultiBufferSource buffers,
                                      PsdCurveRun.Module m, PsdCurveRun.Module next,
                                      float wA, float wB, int light,
                                      float y0, float y1, float z0, float z1, ResourceLocation texture) {
        final float dot = m.tx * next.tx + m.tz * next.tz;
        if (dot > 0.999999F) { // 完全平行：直墙不补；极缓弯也按实际端面补角
            return;
        }
        final float rx = next.x - m.x;
        final float rz = next.z - m.z;
        final float bx = rx * m.tx + rz * m.tz;
        final float bz = -rx * m.tz + rz * m.tx;
        final float ntx = next.tx * m.tx + next.tz * m.tz;
        final float ntz = -next.tx * m.tz + next.tz * m.tx;
        // A 的末端截面（x=wA/2，法向范围 z0..z1）
        final float ax = wA * 0.5F;
        // B 的起端截面：先退到 B 起点，再沿 B 的站台侧法向取 z0、z1。
        final float sbx = bx - ntx * wB * 0.5F;
        final float sbz = bz - ntz * wB * 0.5F;
        final float a0x = ax, a0z = z0;
        final float a1x = ax, a1z = z1;
        final float b0x = sbx - ntz * z0, b0z = sbz + ntx * z0;
        final float b1x = sbx - ntz * z1, b1z = sbz + ntx * z1;
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(texture));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        final float uS0 = 2.0F / 16.0F, uS1 = 3.0F / 16.0F;
        // 顶面 (+Y)、底面 (-Y)：必须沿 b0—a1 对角线拆成两个三角形。
        // 直角转弯时 a0、b0、b1 可能共线，旧四边形默认拆法会把第一片退化成零面积，只剩一小三角，转角仍缺块。
        triangle(vc, mat, nrm, a0x, y1, a0z, b0x, y1, b0z, a1x, y1, a1z, uS0, uS1, 0, 1, 0, light);
        triangle(vc, mat, nrm, a1x, y1, a1z, b0x, y1, b0z, b1x, y1, b1z, uS0, uS1, 0, 1, 0, light);
        triangle(vc, mat, nrm, a0x, y0, a0z, b0x, y0, b0z, a1x, y0, a1z, uS0, uS1, 0, -1, 0, light);
        triangle(vc, mat, nrm, a1x, y0, a1z, b0x, y0, b0z, b1x, y0, b1z, uS0, uS1, 0, -1, 0, light);
        // 四个侧面：A 端面 a0→a1、外侧 a1→b1、B 端面 b1→b0、内侧 b0→a0
        sideWall(vc, mat, nrm, a0x, a0z, a1x, a1z, y0, y1, light);
        sideWall(vc, mat, nrm, a1x, a1z, b1x, b1z, y0, y1, light);
        sideWall(vc, mat, nrm, b1x, b1z, b0x, b0z, y0, y1, light);
        sideWall(vc, mat, nrm, b0x, b0z, a0x, a0z, y0, y1, light);
    }

    private static void triangle(VertexConsumer vc, Matrix4f mat, Matrix3f nrm,
                                 float x0, float y0, float z0, float x1, float y1, float z1,
                                 float x2, float y2, float z2,
                                 float u0, float u1, float nx, float ny, float nz, int light) {
        // QUADS 模式用重复第 3 点表示一个三角形，避免共线端点导致错误三角剖分。
        vertex(vc, mat, nrm, x0, y0, z0, u0, u0, nx, ny, nz, 255, 255, 255, light);
        vertex(vc, mat, nrm, x1, y1, z1, u1, u0, nx, ny, nz, 255, 255, 255, light);
        vertex(vc, mat, nrm, x2, y2, z2, u1, u1, nx, ny, nz, 255, 255, 255, light);
        vertex(vc, mat, nrm, x2, y2, z2, u1, u1, nx, ny, nz, 255, 255, 255, light);
    }

    private static void sideWall(VertexConsumer vc, Matrix4f mat, Matrix3f nrm,
                                 float xa, float za, float xb, float zb, float y0, float y1, int light) {
        final float dx = xb - xa;
        final float dz = zb - za;
        final float len = (float) Math.hypot(dx, dz);
        if (len < 1.0E-5F) {
            return;
        }
        final float nx = -dz / len;
        final float nz = dx / len;
        vertex(vc, mat, nrm, xa, y0, za, 0.0F, 15.0F / 16.0F, nx, 0, nz, 255, 255, 255, light);
        vertex(vc, mat, nrm, xb, y0, zb, 1.0F, 15.0F / 16.0F, nx, 0, nz, 255, 255, 255, light);
        vertex(vc, mat, nrm, xb, y1, zb, 1.0F, 0.0F, nx, 0, nz, 255, 255, 255, light);
        vertex(vc, mat, nrm, xa, y1, za, 0.0F, 0.0F, nx, 0, nz, 255, 255, 255, light);
    }

    /** 在固定 x 的 YZ 平面画一面朝 ±X 的玻璃面片；uZ0/uZ1 分别是 z0、z1 处的贴图 u。 */
    private static void yFace(PoseStack ps, MultiBufferSource buffers, ResourceLocation texture,
                              float x, boolean positiveX, float y0, float y1,
                              float z0, float z1, float uZ0, float uZ1,
                              float vTop, float vBot, int light) {
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutout(texture));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        if (positiveX) {
            // 观察者在 +X 面向 -X：右=-Z，左=+Z（z1）
            vertex(vc, mat, nrm, x, y0, z1, uZ1, vBot, 1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y0, z0, uZ0, vBot, 1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y1, z0, uZ0, vTop, 1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y1, z1, uZ1, vTop, 1, 0, 0, 255, 255, 255, light);
        } else {
            // 观察者在 -X 面向 +X：右=+Z，左=-Z（z0）
            vertex(vc, mat, nrm, x, y0, z0, uZ0, vBot, -1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y0, z1, uZ1, vBot, -1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y1, z1, uZ1, vTop, -1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y1, z0, uZ0, vTop, -1, 0, 0, 255, 255, 255, light);
        }
    }

    /** 玻璃端头厚度截面：psd_side_light 竖向灯带（normal 朝线外）。 */
    private static void edgeLight(PoseStack ps, MultiBufferSource buffers, float x, boolean positiveX,
                                  float y0, float y1, int light) {
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutout(tex("psd_side_light")));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        final float zf = PANE_Z + PANEL_HALF + 0.004F;
        final float zb = PANE_Z - PANEL_HALF - 0.004F;
        if (positiveX) {
            vertex(vc, mat, nrm, x, y0, zf, 0.0F, 1.0F, 1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y0, zb, 1.0F, 1.0F, 1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y1, zb, 1.0F, 0.0F, 1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y1, zf, 0.0F, 0.0F, 1, 0, 0, 255, 255, 255, light);
        } else {
            vertex(vc, mat, nrm, x, y0, zb, 0.0F, 1.0F, -1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y0, zf, 1.0F, 1.0F, -1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y1, zf, 1.0F, 0.0F, -1, 0, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, x, y1, zb, 0.0F, 0.0F, -1, 0, 0, 255, 255, 255, light);
        }
    }

    /** 叠一层单面贴片（front=true 为站台侧 +Z，否则轨道侧 -Z）。 */
    private static void overlayStrip(PoseStack ps, MultiBufferSource buffers, ResourceLocation texture,
                                     boolean front, float x0, float x1, float y0, float y1,
                                     float uL, float uR, float vTop, float vBot, int light) {
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(texture));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        if (front) {
            final float z = PANE_Z + PANEL_HALF + 0.002F;
            vertex(vc, mat, nrm, x0, y0, z, uL, vBot, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x1, y0, z, uR, vBot, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x1, y1, z, uR, vTop, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x0, y1, z, uL, vTop, 0, 0, 1, 255, 255, 255, light);
        } else {
            final float z = PANE_Z - PANEL_HALF - 0.002F;
            vertex(vc, mat, nrm, x1, y0, z, uL, vBot, 0, 0, -1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x0, y0, z, uR, vBot, 0, 0, -1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x0, y1, z, uR, vTop, 0, 0, -1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x1, y1, z, uL, vTop, 0, 0, -1, 255, 255, 255, light);
        }
    }

    // APG 半高玻璃顶部斜檐盖板（MTR apg_glass_top 顶部 x 0.835..4px、y 8..9px 的斜切压条）
    private static void apgTopCap(PoseStack ps, MultiBufferSource buffers, int light) {
        final ResourceLocation lt = tex("psd_side_light");
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(lt));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        final float x0 = -0.5F;
        final float x1 = 0.5F;
        final float y0 = 1.5F;
        final float y1 = 1.5625F;
        final float z0 = PANE_Z - PANEL_HALF - 0.06F;
        final float z1 = PANE_Z + PANEL_HALF + 0.06F;
        // 顶面
        vertex(vc, mat, nrm, x0, y1, z1, 0.0F, 1.0F, 0, 1, 0, 255, 255, 255, light);
        vertex(vc, mat, nrm, x1, y1, z1, 1.0F, 1.0F, 0, 1, 0, 255, 255, 255, light);
        vertex(vc, mat, nrm, x1, y1, z0, 1.0F, 0.0F, 0, 1, 0, 255, 255, 255, light);
        vertex(vc, mat, nrm, x0, y1, z0, 0.0F, 0.0F, 0, 1, 0, 255, 255, 255, light);
        // 站台侧 (+Z)
        vertex(vc, mat, nrm, x0, y0, z1, 0.0F, 1.0F, 0, 0, 1, 255, 255, 255, light);
        vertex(vc, mat, nrm, x1, y0, z1, 1.0F, 1.0F, 0, 0, 1, 255, 255, 255, light);
        vertex(vc, mat, nrm, x1, y1, z1, 1.0F, 0.0F, 0, 0, 1, 255, 255, 255, light);
        vertex(vc, mat, nrm, x0, y1, z1, 0.0F, 0.0F, 0, 0, 1, 255, 255, 255, light);
        // 轨道侧 (-Z)
        vertex(vc, mat, nrm, x1, y0, z0, 0.0F, 1.0F, 0, 0, -1, 255, 255, 255, light);
        vertex(vc, mat, nrm, x0, y0, z0, 1.0F, 1.0F, 0, 0, -1, 255, 255, 255, light);
        vertex(vc, mat, nrm, x0, y1, z0, 1.0F, 0.0F, 0, 0, -1, 255, 255, 255, light);
        vertex(vc, mat, nrm, x1, y1, z0, 0.0F, 0.0F, 0, 0, -1, 255, 255, 255, light);
    }

    /** APG 尾端：MTR apg_glass_end 是沿线路方向的一块 1 格宽、2px 厚收口板（底 1 格 + 顶 0.5625 格），两端为灯带端面。 */
    private static void drawApgEnd(PoseStack ps, MultiBufferSource buffers, int light) {
        final ResourceLocation sb = tex("apg_glass_single_bottom");
        final ResourceLocation st = tex("apg_glass_single_top");
        // 下格
        wallPanel(ps, buffers, sb, sb, -0.5F, 0.5F, 0.0F, 1.0F,
                0.0F, 1.0F, 1.0F, 0.0F, 0.0F, 1.0F, light);
        // 上格：MTR apg_glass_end_top 元素高 9px，UV v 取 7..16 行
        wallPanel(ps, buffers, st, st, -0.5F, 0.5F, 1.0F, 1.5625F,
                0.0F, 1.0F, 1.0F, 0.0F, 7.0F / 16.0F, 1.0F, light);
        // 两端灯带端面（east/west = psd_side_light）
        edgeLight(ps, buffers, -0.5F, false, 0.0F, 1.0F, light);
        edgeLight(ps, buffers, 0.5F, true, 0.0F, 1.0F, light);
        edgeLight(ps, buffers, -0.5F, false, 1.0F, 1.5625F, light);
        edgeLight(ps, buffers, 0.5F, true, 1.0F, 1.5625F, light);
        // 主幕墙这一格的顶部压条也要画；不能只画插入站台回折玻璃的压条，否则转角交接处缺一块顶面。
        apgTopCap(ps, buffers, light);
    }

    /** APG 半高尾端插入站台内部的转角玻璃：沿平台深度 z 0..1 的垂直半高玻璃面 + 顶部米色压条。 */
    private static void drawApgCornerReturn(PoseStack ps, MultiBufferSource buffers, boolean isStart, int light) {
        final ResourceLocation ab = tex("apg_glass_bottom");
        final ResourceLocation at = tex("apg_glass_top");
        final float xPlane = isStart ? -0.5F : 0.5F;
        final float x0 = xPlane - PANEL_HALF;
        final float x1 = xPlane + PANEL_HALF;
        final float z0 = 0.0F;
        final float z1 = 1.0F;
        // 下格：整格高通高金属/玻璃 (apg_glass_bottom)
        yFace(ps, buffers, ab, x0, false, 0.0F, 1.0F, z0, z1, 1.0F, 0.0F, 0.0F, 1.0F, light);
        yFace(ps, buffers, ab, x1, true, 0.0F, 1.0F, z0, z1, 0.0F, 1.0F, 0.0F, 1.0F, light);
        // 上格：半格高 (apg_glass_top 取贴图下半幅 8..16 行，与 drawGlass 的 APG 上格一致)
        yFace(ps, buffers, at, x0, false, 1.0F, 1.5F, z0, z1, 1.0F, 0.0F, 0.5F, 1.0F, light);
        yFace(ps, buffers, at, x1, true, 1.0F, 1.5F, z0, z1, 0.0F, 1.0F, 0.5F, 1.0F, light);
        // 顶部米色压条（与主 APG 幕墙 apgTopCap 同高度 y=1.5..1.5625，沿站台深度铺到 z=1）
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(tex("psd_side_light")));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        final float px0 = xPlane - 0.06F;
        final float px1 = xPlane + 0.06F;
        final float y0 = 1.5F;
        final float y1 = 1.5625F;
        // 顶面
        vertex(vc, mat, nrm, px0, y1, z1, 0, 1, 0, 1, 0, 250, 250, 250, light);
        vertex(vc, mat, nrm, px1, y1, z1, 1, 1, 0, 1, 0, 250, 250, 250, light);
        vertex(vc, mat, nrm, px1, y1, z0, 1, 0, 0, 1, 0, 250, 250, 250, light);
        vertex(vc, mat, nrm, px0, y1, z0, 0, 0, 0, 1, 0, 250, 250, 250, light);
        // 底面
        vertex(vc, mat, nrm, px0, y0, z0, 0, 0, 0, -1, 0, 225, 225, 225, light);
        vertex(vc, mat, nrm, px1, y0, z0, 1, 0, 0, -1, 0, 225, 225, 225, light);
        vertex(vc, mat, nrm, px1, y0, z1, 1, 1, 0, -1, 0, 225, 225, 225, light);
        vertex(vc, mat, nrm, px0, y0, z1, 0, 1, 0, -1, 0, 225, 225, 225, light);
        // 两侧面 ±X
        vertex(vc, mat, nrm, px1, y0, z1, 0, 1, 1, 0, 0, 240, 240, 240, light);
        vertex(vc, mat, nrm, px1, y0, z0, 1, 1, 1, 0, 0, 240, 240, 240, light);
        vertex(vc, mat, nrm, px1, y1, z0, 1, 0, 1, 0, 0, 240, 240, 240, light);
        vertex(vc, mat, nrm, px1, y1, z1, 0, 0, 1, 0, 0, 240, 240, 240, light);
        vertex(vc, mat, nrm, px0, y0, z0, 0, 1, -1, 0, 0, 240, 240, 240, light);
        vertex(vc, mat, nrm, px0, y0, z1, 1, 1, -1, 0, 0, 240, 240, 240, light);
        vertex(vc, mat, nrm, px0, y1, z1, 1, 0, -1, 0, 0, 240, 240, 240, light);
        vertex(vc, mat, nrm, px0, y1, z0, 0, 0, -1, 0, 0, 240, 240, 240, light);
        // 末端（z=1）封口
        vertex(vc, mat, nrm, px0, y0, z1, 0, 0, 0, 0, 1, 230, 230, 230, light);
        vertex(vc, mat, nrm, px1, y0, z1, 1, 0, 0, 0, 1, 230, 230, 230, light);
        vertex(vc, mat, nrm, px1, y1, z1, 1, 1, 0, 0, 1, 230, 230, 230, light);
        vertex(vc, mat, nrm, px0, y1, z1, 0, 1, 0, 0, 1, 230, 230, 230, light);
    }

    // ------------------------------------------------------------------
    // 顶部檐口 psd_top：按 MTR psd_top_left_base 的截面做成一条窄檐（0.375 格厚）
    // ------------------------------------------------------------------

    private static void drawTopBeam(PoseStack ps, MultiBufferSource buffers, float width, int light, boolean beamForm) {
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(tex("psd_top")));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        // MTR psd_top 模型：幕墙厚度从站台边缘（局部 z=0）向站台侧厚 6/16 格。
        // PERSISTENT（剪刀切换的吊板形态）使用 psd_top_*_persistent_base：
        // 底面从 y=7.5/16 起（普通形态 y=0），主面贴图 V 也从 7.5/16 起，而不是把整格模型等比压扁。
        final float z0 = 0.0F;
        final float z1 = 6.0F / 16.0F;
        final float y0 = 2.0F + (beamForm ? PERSISTENT_OFFSET : 0.0F);
        final float y1 = 3.0F;
        final float vTop = beamForm ? 7.5F / 16.0F : 0.0F;
        final float vBot = 15.0F / 16.0F;
        final int segments = Math.max(1, (int) Math.ceil(width - 1.0E-4F));
        final float segW = width / segments;
        final float uSmall0 = 2.0F / 16.0F;
        final float uSmall1 = 3.0F / 16.0F;
        for (int i = 0; i < segments; i++) {
            final float xa = -width * 0.5F + i * segW;
            final float xb = xa + segW;
            // 站台侧 (+Z)
            vertex(vc, mat, nrm, xa, y0, z1, 0.0F, vBot, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, xb, y0, z1, 1.0F, vBot, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, xb, y1, z1, 1.0F, vTop, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, xa, y1, z1, 0.0F, vTop, 0, 0, 1, 255, 255, 255, light);
            // 轨道侧 (-Z)：MTR 的 west 面 UV 水平镜像 [16,0,0,15]，轨道侧观察者左手边是 +X(xb)
            vertex(vc, mat, nrm, xb, y0, z0, 1.0F, vBot, 0, 0, -1, 235, 235, 235, light);
            vertex(vc, mat, nrm, xa, y0, z0, 0.0F, vBot, 0, 0, -1, 235, 235, 235, light);
            vertex(vc, mat, nrm, xa, y1, z0, 0.0F, vTop, 0, 0, -1, 235, 235, 235, light);
            vertex(vc, mat, nrm, xb, y1, z0, 1.0F, vTop, 0, 0, -1, 235, 235, 235, light);
            // 顶面 (+Y)、底面 (-Y)：采样图集里均匀的金属小块 [2,2,3,3]
            vertex(vc, mat, nrm, xa, y1, z1, uSmall0, uSmall1, 0, 1, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, xb, y1, z1, uSmall1, uSmall1, 0, 1, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, xb, y1, z0, uSmall1, uSmall0, 0, 1, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, xa, y1, z0, uSmall0, uSmall0, 0, 1, 0, 255, 255, 255, light);

            // 底面 (-Y)：与正面同一 psd_top 主色，不再额外压暗成灰色（仰视吊板下方时应该和吊板同色）
            vertex(vc, mat, nrm, xa, y0, z0, uSmall0, uSmall0, 0, -1, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, xb, y0, z0, uSmall1, uSmall0, 0, -1, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, xb, y0, z1, uSmall1, uSmall1, 0, -1, 0, 255, 255, 255, light);
            vertex(vc, mat, nrm, xa, y0, z1, uSmall0, uSmall1, 0, -1, 0, 255, 255, 255, light);
            // 两端封口：整幅贴图
            vertex(vc, mat, nrm, xb, y0, z1, 0.0F, 1.0F, 1, 0, 0, 245, 245, 245, light);
            vertex(vc, mat, nrm, xb, y0, z0, 0.0F, 0.0F, 1, 0, 0, 245, 245, 245, light);
            vertex(vc, mat, nrm, xb, y1, z0, 1.0F, 0.0F, 1, 0, 0, 245, 245, 245, light);
            vertex(vc, mat, nrm, xb, y1, z1, 1.0F, 1.0F, 1, 0, 0, 245, 245, 245, light);

            vertex(vc, mat, nrm, xa, y0, z0, 0.0F, 1.0F, -1, 0, 0, 245, 245, 245, light);
            vertex(vc, mat, nrm, xa, y0, z1, 0.0F, 0.0F, -1, 0, 0, 245, 245, 245, light);
            vertex(vc, mat, nrm, xa, y1, z1, 1.0F, 0.0F, -1, 0, 0, 245, 245, 245, light);
            vertex(vc, mat, nrm, xa, y1, z0, 1.0F, 1.0F, -1, 0, 0, 245, 245, 245, light);
        }
    }

    // ------------------------------------------------------------------
    // 平面墙片工具（玻璃 / 尾端）
    // ------------------------------------------------------------------

    private static ResourceLocation tex(String name) {
        ResourceLocation cached = TEXTURE_CACHE.get(name);
        if (cached != null) {
            return cached;
        }
        ResourceLocation rl = new ResourceLocation("mtr", "textures/block/" + name + ".png");
        TEXTURE_CACHE.put(name, rl);
        return rl;
    }

    /**
     * 一块厚度 1/8 格的面板：+Z 面（站台侧）用 frontTex，-Z 面（轨道侧）用 backTex。
     * 正面 UV 按“站台侧观察者左→右”为 uFrontL→uFrontR；背面按“轨道侧观察者左→右”为 uBackL→uBackR。
     */
    private static void wallPanel(PoseStack ps, MultiBufferSource buffers,
                                  ResourceLocation frontTex, ResourceLocation backTex,
                                  float x0, float x1, float y0, float y1,
                                  float uFrontL, float uFrontR,
                                  float uBackL, float uBackR,
                                  float vTop, float vBot, int light) {
        wallPanelZ(ps, buffers, frontTex, backTex, x0, x1, y0, y1,
                uFrontL, uFrontR, uBackL, uBackR, vTop, vBot, light, PANE_Z);
    }

    private static void wallPanelZ(PoseStack ps, MultiBufferSource buffers,
                                   ResourceLocation frontTex, ResourceLocation backTex,
                                   float x0, float x1, float y0, float y1,
                                   float uFrontL, float uFrontR,
                                   float uBackL, float uBackR,
                                   float vTop, float vBot, int light, float zCenter) {
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        final float zf = zCenter + PANEL_HALF;
        final float zb = zCenter - PANEL_HALF;
        if (frontTex != null) {
            // 用带背面剔除的 entityCutout：站台侧只看正面、轨道侧只看背面，透过玻璃只看到一边的边框（同 MTR）
            final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutout(frontTex));
            vertex(vc, mat, nrm, x0, y0, zf, uFrontL, vBot, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x1, y0, zf, uFrontR, vBot, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x1, y1, zf, uFrontR, vTop, 0, 0, 1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x0, y1, zf, uFrontL, vTop, 0, 0, 1, 255, 255, 255, light);
        }
        if (backTex != null) {
            final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutout(backTex));
            // 轨道侧观察者：左手边是局部 +X，所以先写 x1 再写 x0
            vertex(vc, mat, nrm, x1, y0, zb, uBackL, vBot, 0, 0, -1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x0, y0, zb, uBackR, vBot, 0, 0, -1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x0, y1, zb, uBackR, vTop, 0, 0, -1, 255, 255, 255, light);
            vertex(vc, mat, nrm, x1, y1, zb, uBackL, vTop, 0, 0, -1, 255, 255, 255, light);
        }
    }

    // ------------------------------------------------------------------
    // 弯曲站台带（用预设里选的站台方块贴图平铺）
    // ------------------------------------------------------------------

    private static void drawPlatform(PsdCurveCarrierBlockEntity be, PsdCurveRun run, PoseStack ps,
                                     MultiBufferSource buffers, BlockPos bp, int packedLight) {
        if (be.platformSegs == null || be.platformSegs.length == 0 || run.platformStrip.size() < 2) {
            return;
        }
        TextureAtlasSprite[] sprites = platformSprites(run.preset.platformBlock);
        if (sprites == null || sprites[0] == null || sprites[1] == null) {
            return;
        }
        final TextureAtlasSprite topSprite = sprites[0];
        final TextureAtlasSprite sideSprite = sprites[1];
        final TextureAtlasSprite innerSprite = sprites.length > 2 && sprites[2] != null ? sprites[2] : sideSprite;
        final boolean indented = isIndentedPlatform(run.preset.platformBlock);
        final VertexConsumer vc = buffers.getBuffer(RenderType.entityCutoutNoCull(TextureAtlas.LOCATION_BLOCKS));
        final Matrix4f mat = ps.last().pose();
        final Matrix3f nrm = ps.last().normal();
        final float half = 0.5F; // 弯曲站台恒定 1 格宽
        final float su0 = topSprite.getU0();
        final float su1 = topSprite.getU1();
        final float sv0 = topSprite.getV0();
        final float sv1 = topSprite.getV1();
        final float du = su1 - su0;
        final float sideSu0 = sideSprite.getU0();
        final float sideSu1 = sideSprite.getU1();
        final float sideSv0 = sideSprite.getV0();
        final float sideSv1 = sideSprite.getV1();
        final float sideDu = sideSu1 - sideSu0;
        final float sideDv = sideSv1 - sideSv0;
        final float innerSu0 = innerSprite.getU0();
        final float innerDu = innerSprite.getU1() - innerSu0;
        final float innerSv0 = innerSprite.getV0();
        final float innerDv = innerSprite.getV1() - innerSv0;
        final float ox = bp.getX();
        final float oy = bp.getY();
        final float oz = bp.getZ();
        final float height = (float) run.preset.platformTopHeight(); // *_slab=下半砖 0.5；其余整格=1
        // 旧存档尾端模块被渲染贴回去后，站台带尾部多出来的那一小截不再画
        // 【1.45.1204】深出站台在尾部追加了 deepPlatform 格（s 同步 +deepPlatform），裁剪参考线要扣掉这段
        final float endGap = farEndGap(run);
        final float deepTail = Math.max(0, PsdCurvePreset.clampDeepPlatform(run.preset.deepPlatform));
        final float clipS = (endGap > 0.05F && !run.platformStrip.isEmpty())
                ? run.platformStrip.get(run.platformStrip.size() - 1).s - deepTail - endGap + 0.02F : -1.0F;

        for (int si : be.platformSegs) {
            if (si < 0 || si + 1 >= run.platformStrip.size()) {
                continue;
            }
            PsdCurveRun.PlatformPoint a = run.platformStrip.get(si);
            PsdCurveRun.PlatformPoint b = run.platformStrip.get(si + 1);
            if (clipS > 0.0F && a.s >= clipS) {
                continue;
            }
            float ax = a.x - ox, ay = a.y - oy, az = a.z - oz;
            float bx = b.x - ox, by = b.y - oy, bz = b.z - oz;
            float naX = -a.tz * half, naZ = a.tx * half;
            float nbX = -b.tz * half, nbZ = b.tx * half;
            float aLx = ax - naX, aLz = az - naZ, aRx = ax + naX, aRz = az + naZ;
            float bLx = bx - nbX, bLz = bz - nbZ, bRx = bx + nbX, bRz = bz + nbZ;
            // 顶面：贴图沿弧长 s 平铺、横向一格一张
            float ua = frac(a.s), ub = frac(b.s);
            float topU0 = su0 + du * ua;
            float topU1 = su0 + du * ub;
            // 同一段跨过整数时避免纹理反向拉伸：直接按段长推进
            if (b.s - a.s > 1.0E-4F && Math.abs((b.s - a.s) - 0.5F) < 0.31F) {
                if (ua > ub) {
                    topU1 = su0 + du * 1.0F;
                } else {
                    topU1 = su0 + du * ub;
                }
            }
            // 顶层基面：MTR platform_base 是「主材质整块 + 顶面 16.05px 处叠顶面贴图」两层。
            // 这里先铺一层侧面主材质（stone 等）在 y=ay，再在其上 0.004 处叠 platform_* 顶面装饰贴图
            // （顶面贴图大部分是透明像素，只负责白色安全线/黄色盲道线等，透明处会露出下面的主材质）。
            final float vFrac1 = du > 1.0E-6F ? (topU1 - su0) / du : ub;
            final float baseU0 = sideSu0 + sideDu * ua;
            final float baseU1 = sideSu0 + sideDu * vFrac1;
            vertex(vc, mat, nrm, aLx, ay, aLz, baseU0, sideSv0, 0, 1, 0, 255, 255, 255, packedLight);
            vertex(vc, mat, nrm, aRx, ay, aRz, baseU0, sideSv1, 0, 1, 0, 255, 255, 255, packedLight);
            vertex(vc, mat, nrm, bRx, by, bRz, baseU1, sideSv1, 0, 1, 0, 255, 255, 255, packedLight);
            vertex(vc, mat, nrm, bLx, by, bLz, baseU1, sideSv0, 0, 1, 0, 255, 255, 255, packedLight);
            // 顶面装饰层（+Y，抬高一点避免与基面 z-fighting）
            final float oy2 = 0.004F;
            vertex(vc, mat, nrm, aLx, ay + oy2, aLz, topU0, sv0, 0, 1, 0, 255, 255, 255, packedLight);
            vertex(vc, mat, nrm, aRx, ay + oy2, aRz, topU0, sv1, 0, 1, 0, 255, 255, 255, packedLight);
            vertex(vc, mat, nrm, bRx, by + oy2, bRz, topU1, sv1, 0, 1, 0, 255, 255, 255, packedLight);
            vertex(vc, mat, nrm, bLx, by + oy2, bLz, topU1, sv0, 0, 1, 0, 255, 255, 255, packedLight);
            if (indented) {
                // MTR platform_base_indented：顶部 3/16 格厚、整宽；轨道侧下部向内缩 6/16 格，形成倒楼梯/L 形截面。
                final float lip = 3.0F / 16.0F;
                final float inset = 6.0F / 16.0F; // 站台宽固定 1，因此也等于插值比例
                final float aIx = aLx + (aRx - aLx) * inset, aIz = aLz + (aRz - aLz) * inset;
                final float bIx = bLx + (bRx - bLx) * inset, bIz = bLz + (bRz - bLz) * inset;
                // 轨道侧顶部挑檐竖面（y-3/16..y）
                sideFace(vc, mat, nrm, aLx, ay - lip, aLz, bLx, by - lip, bLz, ay, by,
                        a.tz, 0.0F, -a.tx, ua, ub, sideSu0, sideDu, sideSv0, sideDv, 205, packedLight);
                // 挑檐下方的水平内缩面（朝下）
                vertex(vc, mat, nrm, aLx, ay - lip, aLz, baseU0, sideSv0, 0, -1, 0, 190, 190, 190, packedLight);
                vertex(vc, mat, nrm, aIx, ay - lip, aIz, baseU0, sideSv1, 0, -1, 0, 190, 190, 190, packedLight);
                vertex(vc, mat, nrm, bIx, by - lip, bIz, baseU1, sideSv1, 0, -1, 0, 190, 190, 190, packedLight);
                vertex(vc, mat, nrm, bLx, by - lip, bLz, baseU1, sideSv0, 0, -1, 0, 190, 190, 190, packedLight);
                // 内缩处的竖直 inner 面（MTR 默认石砖；UK 为磨制黑石砖）
                sideFace(vc, mat, nrm, aIx, ay - height, aIz, bIx, by - height, bIz, ay - lip, by - lip,
                        a.tz, 0.0F, -a.tx, ua, ub, innerSu0, innerDu, innerSv0, innerDv, 185, packedLight);
                // 站台外侧仍是整高侧面
                sideFace(vc, mat, nrm, bRx, by - height, bRz, aRx, ay - height, aRz, by, ay,
                        -b.tz, 0.0F, b.tx, ub, ua, sideSu0, sideDu, sideSv0, sideDv, 170, packedLight);
                // 下部主体的底面，只覆盖内缩点→站台外缘，不把轨道侧缺口封回完整方块
                vertex(vc, mat, nrm, aIx, ay - height, aIz, baseU0, sideSv0, 0, -1, 0, 175, 175, 175, packedLight);
                vertex(vc, mat, nrm, aRx, ay - height, aRz, baseU0, sideSv1, 0, -1, 0, 175, 175, 175, packedLight);
                vertex(vc, mat, nrm, bRx, by - height, bRz, baseU1, sideSv1, 0, -1, 0, 175, 175, 175, packedLight);
                vertex(vc, mat, nrm, bIx, by - height, bIz, baseU1, sideSv0, 0, -1, 0, 175, 175, 175, packedLight);
            } else {
                // 普通站台：轨道侧与外侧都是整高矩形侧面
                sideFace(vc, mat, nrm, aLx, ay - height, aLz, bLx, by - height, bLz, ay, by, a.tz, 0.0F, -a.tx, ua, ub, sideSu0, sideDu, sideSv0, sideDv, 205, packedLight);
                sideFace(vc, mat, nrm, bRx, by - height, bRz, aRx, ay - height, aRz, by, ay, -b.tz, 0.0F, b.tx, ub, ua, sideSu0, sideDu, sideSv0, sideDv, 170, packedLight);
            }
        }
        // 【修订】站台两端横截面封口（用侧面主材质，直角矩形封边）
        for (int si : be.platformSegs) {
            if (si == 0) {
                platformEndCap(vc, mat, nrm, run.platformStrip.get(0), half, height,
                        run.platformStrip.get(0).tx, run.platformStrip.get(0).tz,
                        ox, oy, oz, sideSprite, packedLight, indented);
            }
            if (si == run.platformStrip.size() - 2) {
                PsdCurveRun.PlatformPoint p = run.platformStrip.get(run.platformStrip.size() - 1);
                platformEndCap(vc, mat, nrm, p, half, height, -p.tx, -p.tz,
                        ox, oy, oz, sideSprite, packedLight, indented);
            }
        }
    }

    /** 站台端头横截面封口：法向 (nx,nz)，从 y-height 到 y 一整面矩形。 */
    private static void platformEndCap(VertexConsumer vc, Matrix4f mat, Matrix3f nrm,
                                       PsdCurveRun.PlatformPoint p, float half, float height,
                                       float nx, float nz, float ox, float oy, float oz,
                                       TextureAtlasSprite sideSprite, int light, boolean indented) {
        // 面向观察者时右手方向 = (nz, -nx)
        float rx = nz * half;
        float rz = -nx * half;
        float cx = p.x - ox;
        float cy = p.y - oy;
        float cz = p.z - oz;
        // 左手点 = center - right，右手点 = center + right
        float lx = cx - rx, lz = cz - rz;
        float qx = cx + rx, qz = cz + rz;
        float u0 = sideSprite.getU0();
        float u1 = sideSprite.getU1();
        float vTop = sideSprite.getV0();
        float vBot = sideSprite.getV1();
        if (indented) {
            // 端头也必须沿用同一个 L 形截面；若仍封矩形，会把轨道侧下部内缩区重新填成完整方块。
            final float platformNx = -p.tz, platformNz = p.tx;
            final float trackX = cx - platformNx * half, trackZ = cz - platformNz * half;
            final float outerX = cx + platformNx * half, outerZ = cz + platformNz * half;
            final float inset = 6.0F / 16.0F;
            final float innerX = trackX + (outerX - trackX) * inset;
            final float innerZ = trackZ + (outerZ - trackZ) * inset;
            final float lip = 3.0F / 16.0F;
            platformCapPart(vc, mat, nrm, trackX, trackZ, outerX, outerZ, cy - lip, cy,
                    nx, nz, u0, u1, vTop, vBot, light);
            platformCapPart(vc, mat, nrm, innerX, innerZ, outerX, outerZ, cy - height, cy - lip,
                    nx, nz, u0, u1, vTop, vBot, light);
            return;
        }
        vertex(vc, mat, nrm, lx, cy - height, lz, u0, vBot, nx, 0, nz, 235, 235, 235, light);
        vertex(vc, mat, nrm, qx, cy - height, qz, u1, vBot, nx, 0, nz, 235, 235, 235, light);
        vertex(vc, mat, nrm, qx, cy, qz, u1, vTop, nx, 0, nz, 235, 235, 235, light);
        vertex(vc, mat, nrm, lx, cy, lz, u0, vTop, nx, 0, nz, 235, 235, 235, light);
    }

    private static void platformCapPart(VertexConsumer vc, Matrix4f mat, Matrix3f nrm,
                                        float x0, float z0, float x1, float z1, float y0, float y1,
                                        float nx, float nz, float u0, float u1, float vTop, float vBot, int light) {
        vertex(vc, mat, nrm, x0, y0, z0, u0, vBot, nx, 0, nz, 235, 235, 235, light);
        vertex(vc, mat, nrm, x1, y0, z1, u1, vBot, nx, 0, nz, 235, 235, 235, light);
        vertex(vc, mat, nrm, x1, y1, z1, u1, vTop, nx, 0, nz, 235, 235, 235, light);
        vertex(vc, mat, nrm, x0, y1, z0, u0, vTop, nx, 0, nz, 235, 235, 235, light);
    }

    private static void sideFace(VertexConsumer vc, Matrix4f mat, Matrix3f nrm,
                                 float x0, float y0, float z0, float x1, float y1, float z1,
                                 float topY0, float topY1,
                                 float nx, float ny, float nz,
                                 float s0, float s1, float su0, float du, float sv0, float dv,
                                 int shade, int light) {
        float uA = su0 + du * frac(s0);
        float uB = su0 + du * frac(s1);
        float vBottom = sv0 + dv;
        float vTop = sv0;
        vertex(vc, mat, nrm, x0, y0, z0, uA, vBottom, nx, ny, nz, shade, shade, shade, light);
        vertex(vc, mat, nrm, x1, y1, z1, uB, vBottom, nx, ny, nz, shade, shade, shade, light);
        vertex(vc, mat, nrm, x1, topY1, z1, uB, vTop, nx, ny, nz, shade, shade, shade, light);
        vertex(vc, mat, nrm, x0, topY0, z0, uA, vTop, nx, ny, nz, shade, shade, shade, light);
    }

    private static void vertex(VertexConsumer vc, Matrix4f mat, Matrix3f nrm,
                               float x, float y, float z, float u, float v,
                               float nx, float ny, float nz, int r, int g, int b, int light) {
        vc.vertex(mat, x, y, z).color(r, g, b, 255).uv(u, v)
                .overlayCoords(OverlayTexture.NO_OVERLAY).uv2(light).normal(nrm, nx, ny, nz).endVertex();
    }

    private static float frac(float v) {
        float f = v - (float) Math.floor(v);
        return f < 0.0F ? f + 1.0F : f;
    }

    /** 站点方块 → {顶面贴图, 侧面主材质贴图}，按 MTR 原生 platform_* 模型配置。 */
    private static String[] platformTextureIds(String blockId) {
        ResourceLocation rl = ResourceLocation.tryParse(blockId == null ? "" : blockId);
        String path = rl == null ? "" : rl.getPath();
        // 【1.47.1204】mzycTransit 的南昌地铁站台方块（nanchangmetro:platform / platform_indented）：
        // 与 platform_ncm_door*.json 模型同一套贴图（顶面 platform_na_2 + 石头侧面 / 石砖内缩面）。
        if (rl != null && "nanchangmetro".equals(rl.getNamespace())) {
            if ("platform".equals(path) || "platform_indented".equals(path)) {
                return new String[]{"nanchangmetro:block/platform_na_2", "minecraft:block/stone", "minecraft:block/stone_bricks"};
            }
        }
        if (path.startsWith("platform_na_1")) {
            return new String[]{"mtr:block/platform_na_1", "minecraft:block/stone", "minecraft:block/stone_bricks"};
        }
        if (path.startsWith("platform_na_2")) {
            return new String[]{"mtr:block/platform_na_2", "minecraft:block/stone", "minecraft:block/stone_bricks"};
        }
        if (path.startsWith("platform_uk_1")) {
            return new String[]{"mtr:block/platform_uk_1", "minecraft:block/coal_block", "minecraft:block/polished_blackstone_bricks"};
        }
        if (path.startsWith("platform_apg")) {
            return new String[]{"mtr:block/platform_hk_2", "mtr:block/rock_2"};
        }
        if (path.startsWith("platform_psd")) {
            return new String[]{"mtr:block/rock_1", "mtr:block/rock_1"};
        }
        if (path.startsWith("platform")) {
            return new String[]{"mtr:block/platform_hk_1", "minecraft:block/stone", "minecraft:block/stone_bricks"};
        }
        return null;
    }

    private static boolean isIndentedPlatform(String blockId) {
        ResourceLocation rl = ResourceLocation.tryParse(blockId == null ? "" : blockId);
        return rl != null && rl.getPath().endsWith("_indented");
    }

    private static TextureAtlasSprite atlasSprite(ResourceLocation rl) {
        if (rl == null) {
            return null;
        }
        try {
            return Minecraft.getInstance().getTextureAtlas(TextureAtlas.LOCATION_BLOCKS).apply(rl);
        } catch (Throwable t) {
            return null;
        }
    }

    private static TextureAtlasSprite[] platformSprites(String blockId) {
        if (blockId == null || blockId.isEmpty()) {
            return null;
        }
        TextureAtlasSprite[] cached = PLATFORM_SPRITES.get(blockId);
        if (cached != null) {
            return cached;
        }
        try {
            String[] ids = platformTextureIds(blockId);
            TextureAtlasSprite top = null;
            TextureAtlasSprite side = null;
            TextureAtlasSprite inner = null;
            if (ids != null) {
                top = atlasSprite(ResourceLocation.tryParse(ids[0]));
                side = atlasSprite(ResourceLocation.tryParse(ids[1]));
                inner = ids.length > 2 ? atlasSprite(ResourceLocation.tryParse(ids[2])) : side;
            }
            if (top == null || side == null) {
                ResourceLocation rl = ResourceLocation.tryParse(blockId);
                Block block = rl == null ? null : BuiltInRegistries.BLOCK.get(rl);
                if (block == null) {
                    return null;
                }
                TextureAtlasSprite fallback = Minecraft.getInstance().getBlockRenderer().getBlockModelShaper()
                        .getParticleIcon(block.defaultBlockState());
                if (fallback == null) {
                    return null;
                }
                if (top == null) {
                    top = fallback;
                }
                if (side == null) {
                    side = fallback;
                }
            }
            if (inner == null) {
                inner = side;
            }
            TextureAtlasSprite[] pair = new TextureAtlasSprite[]{top, side, inner};
            PLATFORM_SPRITES.put(blockId, pair);
            return pair;
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 与 MTR RenderPSDAPGDoor 同构的盒式 UV 模型
    // ------------------------------------------------------------------

    private static final class SingleCubeModel extends EntityModelExtension<EntityAbstractMapping> {
        private final ModelPartExtension cube;

        private SingleCubeModel(int tw, int th, int x, int y, int z, int w, int h, int d) {
            super(tw, th);
            cube = createModelPart();
            cube.setTextureUVOffset(0, 0);
            cube.addCuboid(x - 8.0F, y - 16.0F, z - 8.0F, w, h, d, 0.0F, false);
            buildModel();
        }

        @Override
        public void render(GraphicsHolder gh, int light, int overlay, float r, float g, float b, float a) {
            cube.render(gh, 0.0F, 0.0F, 0.0F, light, overlay);
        }

        @Override
        public void setAngles2(EntityAbstractMapping entity, float limbAngle, float limbDistance,
                               float age, float headYaw, float headPitch) {
        }

        @Override
        public void setupAnim(EntityAbstractMapping entity, float limbAngle, float limbDistance,
                              float age, float headYaw, float headPitch) {
        }
    }

    /** 与 MTR RenderPSDAPGDoor$ModelAPGDoorBottom 完全相同的三块体 + 底部斜面。 */
    private static final class ApgDoorBottomModel extends EntityModelExtension<EntityAbstractMapping> {
        private final ModelPartExtension bone;

        private ApgDoorBottomModel() {
            super(34, 27);
            bone = createModelPart();
            bone.setTextureUVOffset(0, 0);
            bone.addCuboid(-8.0F, -16.0F, -7.0F, 16, 16, 1, 0.0F, false);
            bone.setTextureUVOffset(0, 17);
            bone.addCuboid(-8.0F, -6.0F, -8.0F, 16, 6, 1, 0.0F, false);
            ModelPartExtension child = bone.addChild();
            child.setPivot(0.0F, -6.0F, -8.0F);
            child.setRotation(-0.7854F, 0.0F, 0.0F);
            child.setTextureUVOffset(0, 24);
            child.addCuboid(-8.0F, -2.0F, 0.0F, 16, 2, 1, 0.0F, false);
            buildModel();
        }

        @Override
        public void render(GraphicsHolder gh, int light, int overlay, float r, float g, float b, float a) {
            bone.render(gh, 0.0F, 0.0F, 0.0F, light, overlay);
        }

        @Override
        public void setAngles2(EntityAbstractMapping entity, float limbAngle, float limbDistance,
                               float age, float headYaw, float headPitch) {
        }

        @Override
        public void setupAnim(EntityAbstractMapping entity, float limbAngle, float limbDistance,
                              float age, float headYaw, float headPitch) {
        }
    }

    /** 与 MTR RenderPSDAPGDoor$ModelAPGDoorLight 完全相同的门灯（两块体：一块小横楔 + 45°/22.5° 斜楔，贴图 apg_door_light_on/off 64×64）。 */
    private static final class ApgDoorLightModel extends EntityModelExtension<EntityAbstractMapping> {
        private final ModelPartExtension bone;

        private ApgDoorLightModel() {
            super(8, 8);
            bone = createModelPart();
            bone.setTextureUVOffset(0, 4);
            bone.addCuboid(-0.5F, -9.0F, -7.0F, 1, 1, 3, 0.05F, false);
            ModelPartExtension child = bone.addChild();
            child.setPivot(0.0F, -9.05F, -4.95F);
            child.setRotation(0.3927F, 0.0F, 0.0F);
            child.setTextureUVOffset(0, 0);
            child.addCuboid(-0.5F, 0.05F, -3.05F, 1, 1, 3, 0.05F, false);
            buildModel();
        }

        @Override
        public void render(GraphicsHolder gh, int light, int overlay, float r, float g, float b, float a) {
            bone.render(gh, 0.0F, 0.0F, 0.0F, light, overlay);
        }

        @Override
        public void setAngles2(EntityAbstractMapping entity, float limbAngle, float limbDistance,
                               float age, float headYaw, float headPitch) {
        }

        @Override
        public void setupAnim(EntityAbstractMapping entity, float limbAngle, float limbDistance,
                              float age, float headYaw, float headPitch) {
        }
    }
}
