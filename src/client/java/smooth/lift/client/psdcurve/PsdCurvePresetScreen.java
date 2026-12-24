package smooth.lift.client.psdcurve;

import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import smooth.lift.psdcurve.PsdCurveNet;
import smooth.lift.psdcurve.PsdCurvePreset;

/**
 * 【1.43.1204】弯曲屏蔽门预设编辑界面。
 * 可编辑：站台方块下拉 / 屏蔽门·玻璃·转角类型（同一行三个下拉） / 玻璃拼接、吊板内容与插入端玻璃 / 特殊格线路图开关 / 玻璃排布（正常格/次数/特殊格） / 前后偏移 / 轨道中心外移。
 */
public class PsdCurvePresetScreen extends Screen {

    private static final String[] MTR_PLATFORM_BLOCKS = {
            "mtr:platform",
            "mtr:platform_indented",
            "mtr:platform_slab",
            "mtr:platform_na_1",
            "mtr:platform_na_1_indented",
            "mtr:platform_na_1_slab",
            "mtr:platform_na_2",
            "mtr:platform_na_2_indented",
            "mtr:platform_na_2_slab",
            "mtr:platform_uk_1",
            "mtr:platform_uk_1_indented",
            "mtr:platform_uk_1_slab",
            // 【1.47.1204】mzycTransit 内嵌的南昌地铁站台（没装 mzycTransit 时被 blockExists 过滤掉）
            "nanchangmetro:platform",
            "nanchangmetro:platform_indented"
    };
    private static final int ROW = 20;
    /** 行距（标题固定 y=10、内容从 y=34 起下移；底部按钮与 PsdToneSetupScreen 的返回/刷新同一相对位置）。 */
    private static final int ROW_STEP = 22;
    private static final int CONTENT_TOP = 34;
    private static final int MAX_VISIBLE = 8;

    /** 三个类型下拉框左侧的物品缩略图（下标 = TYPE_NONE/PSD1/PSD2/APG；NCM 走真实物品图标，见 drawStyleIcon）。 */
    private static final ResourceLocation[] DOOR_ICONS = {
            null,
            new ResourceLocation("mtr", "textures/item/psd_door_1.png"),
            new ResourceLocation("mtr", "textures/item/psd_door_2.png"),
            new ResourceLocation("mtr", "textures/item/apg_door.png")
    };
    private static final ResourceLocation[] GLASS_ICONS = {
            null,
            new ResourceLocation("mtr", "textures/item/psd_glass_1.png"),
            new ResourceLocation("mtr", "textures/item/psd_glass_2.png"),
            new ResourceLocation("mtr", "textures/item/apg_glass.png")
    };
    private static final ResourceLocation[] CORNER_ICONS = {
            null,
            new ResourceLocation("mtr", "textures/item/psd_glass_end_1.png"),
            new ResourceLocation("mtr", "textures/item/psd_glass_end_2.png"),
            new ResourceLocation("mtr", "textures/item/apg_glass_end.png")
    };
    /** 南昌地铁样式的缩略图 = mzycTransit 里对应物品的真实图标（3D 物品模型，不是贴图集）。 */
    private static final String[] NCM_DOOR_ITEM = {"nanchangmetro:ncm_psd_door"};
    private static final String[] NCM_GLASS_ITEM = {"nanchangmetro:ncm_psd_glass"};
    private static final String[] NCM_CORNER_ITEM = {"nanchangmetro:ncm_psd_glass_end"};

    /** mzycTransit 是否已安装（以南昌地铁屏蔽门方块是否注册为准）。 */
    private static boolean ncmStyleAvailable() {
        return blockExists("nanchangmetro:psd_door_ncm");
    }

    private static final int DD_NONE = -1;
    private static final int DD_PLATFORM = 0;
    private static final int DD_DOOR = 1;
    private static final int DD_GLASS = 2;
    private static final int DD_END = 3;

    private final PsdCurvePreset preset;
    /** 【修订】>=0：编辑的是这一条弯曲屏蔽门（run）自己的预设（石斧右键玻璃打开），右下角按钮为「修改」；<0：全局预设（长按 Shift 打开），按钮为「保存」。 */
    private final long editRunId;
    private final List<String> platformOptions = new ArrayList<>();
    private EditBox gapBox;
    private EditBox specialEveryBox;
    private EditBox specialGapBox;
    private EditBox frontOffsetBox;
    private EditBox backOffsetBox;
    private EditBox verticalOffsetBox;
    private EditBox longitudinalOffsetBox;
    private EditBox offsetBox;
    private EditBox deepPlatformBox;
    private Button platformBtn;
    private Button doorBtn;
    private Button glassBtn;
    private Button endBtn;
    private Button glassJoinBtn;
    private Button beamContentBtn;
    private Button glassPlacementBtn;
    private Button specialMapBtn;
    private int openDropdown = DD_NONE;
    private int dropdownScroll;
    /** 展开下拉框前的选择快照：未选中任何项就关闭时恢复，保持原来的选择而不是落回「无」。 */
    private String snapPlatformBlock;
    private int snapDoorType, snapGlassType, snapCornerStyle, snapEndType;
    private String error = "";
    /** 下拉框打开时临时清空被遮住控件的文字（渲染结束还原），防止底层按钮/输入框文字穿透到列表上方。 */
    private final java.util.Map<Button, Component> hiddenMessages = new java.util.IdentityHashMap<>();
    private final java.util.Map<EditBox, String> hiddenValues = new java.util.IdentityHashMap<>();

    public PsdCurvePresetScreen(PsdCurvePreset preset) {
        this(preset, -1L);
    }

    /** 【修订】editRunId >= 0：编辑这条弯曲屏蔽门（run）自己的预设，点「修改」立刻改这条。 */
    public PsdCurvePresetScreen(PsdCurvePreset preset, long editRunId) {
        super(Component.literal("弯曲屏蔽门预设编辑"));
        this.preset = preset == null ? new PsdCurvePreset() : preset.copy();
        this.editRunId = editRunId;
    }

    private static boolean blockExists(String id) {
        ResourceLocation rl = ResourceLocation.tryParse(id);
        return rl != null && BuiltInRegistries.BLOCK.containsKey(rl);
    }

    private static String blockName(String id) {
        ResourceLocation rl = ResourceLocation.tryParse(id);
        if (rl == null) {
            return id == null ? "?" : id;
        }
        Block block = BuiltInRegistries.BLOCK.get(rl);
        try {
            return block.getName().getString();
        } catch (Throwable t) {
            return rl.toString();
        }
    }

    private static String platformName(String id) {
        return id == null || id.isEmpty() ? "无" : blockName(id);
    }

    private static ItemStack blockIcon(String id) {
        ResourceLocation rl = ResourceLocation.tryParse(id);
        if (rl == null) {
            return ItemStack.EMPTY;
        }
        Block block = BuiltInRegistries.BLOCK.get(rl);
        if (block == null) {
            return ItemStack.EMPTY;
        }
        try {
            return new ItemStack(block.asItem());
        } catch (Throwable t) {
            return ItemStack.EMPTY;
        }
    }

    private Button buttonFor(int which) {
        return switch (which) {
            case DD_PLATFORM -> platformBtn;
            case DD_DOOR -> doorBtn;
            case DD_GLASS -> glassBtn;
            case DD_END -> endBtn;
            default -> null;
        };
    }

    private void snapshotSelection() {
        snapPlatformBlock = preset.platformBlock;
        snapDoorType = preset.doorType;
        snapGlassType = preset.glassType;
        snapCornerStyle = preset.cornerStyle;
        snapEndType = preset.endType;
    }

    private void restoreSelection() {
        if (snapPlatformBlock != null || openDropdown != DD_NONE) {
            preset.platformBlock = snapPlatformBlock == null ? "" : snapPlatformBlock;
            preset.doorType = snapDoorType;
            preset.glassType = snapGlassType;
            preset.cornerStyle = snapCornerStyle;
            preset.endType = snapEndType;
        }
    }

    private void openDropdown(int which) {
        if (openDropdown != DD_NONE) {
            restoreSelection();
        }
        openDropdown = which;
        dropdownScroll = 0;
        snapshotSelection();
    }

    /** 关闭下拉框但不改变当前选择。 */
    private void closeDropdown() {
        restoreSelection();
        openDropdown = DD_NONE;
        dropdownScroll = 0;
    }

    private void toggleDropdown(int which) {
        if (openDropdown == which) {
            closeDropdown();
        } else {
            openDropdown(which);
        }
    }

    private List<String> optionsFor(int which) {
        List<String> list = new ArrayList<>();
        if (which == DD_PLATFORM) {
            list.addAll(platformOptions);
        } else if (which == DD_DOOR || which == DD_GLASS || which == DD_END) {
            // 转角下拉框与门/玻璃一样：无 / PSD 1代 / PSD 2代 / APG 半高 /（装了 mzycTransit 时）南昌地铁
            final int count = ncmStyleAvailable() ? 5 : 4;
            for (int v = 0; v < count; v++) {
                list.add(PsdCurvePreset.typeName(v));
            }
        }
        return list;
    }

    @Override
    protected void init() {
        platformOptions.clear();
        // 第一项「无」= 只铺门/玻璃/转角，不铺弯曲站台
        platformOptions.add("");
        for (String id : MTR_PLATFORM_BLOCKS) {
            if (blockExists(id)) {
                platformOptions.add(id);
            }
        }
        if (preset.platformBlock != null && !preset.platformBlock.isEmpty()
                && !platformOptions.contains(preset.platformBlock) && blockExists(preset.platformBlock)) {
            platformOptions.add(1, preset.platformBlock);
        }
        if (platformOptions.size() <= 1) {
            platformOptions.add("mtr:platform");
        }

        final int cx = this.width / 2;
        int y = CONTENT_TOP;
        final int fieldX = cx - 70;
        final int fieldW = 236;

        // 站台方块下拉
        platformBtn = Button.builder(Component.literal(""), b -> toggleDropdown(DD_PLATFORM))
                .bounds(fieldX, y, fieldW, 20).build();
        addRenderableWidget(platformBtn);
        y += ROW_STEP;

        // 屏蔽门 / 玻璃 / 转角玻璃样式：同一行三个下拉框（各自带缩略图）
        doorBtn = Button.builder(Component.literal(""), b -> toggleDropdown(DD_DOOR))
                .bounds(fieldX, y, 76, 20).build();
        addRenderableWidget(doorBtn);
        glassBtn = Button.builder(Component.literal(""), b -> toggleDropdown(DD_GLASS))
                .bounds(fieldX + 80, y, 76, 20).build();
        addRenderableWidget(glassBtn);
        endBtn = Button.builder(Component.literal(""), b -> toggleDropdown(DD_END))
                .bounds(fieldX + 160, y, 76, 20).build();
        addRenderableWidget(endBtn);
        y += ROW_STEP;

        // 【1.45.1204】玻璃拼接 / 插入端玻璃：各占一半；吊板内容移到下一行「特殊格吊板」旁边
        final int halfBtnW = (fieldW - 4) / 2; // 116
        glassJoinBtn = Button.builder(Component.literal(PsdCurvePreset.glassJoinedName(preset.glassJoined)), b -> {
            preset.glassJoined = !preset.glassJoined;
            b.setMessage(Component.literal(PsdCurvePreset.glassJoinedName(preset.glassJoined)));
        }).bounds(fieldX, y, halfBtnW, 20).build();
        addRenderableWidget(glassJoinBtn);
        glassPlacementBtn = Button.builder(Component.literal(PsdCurvePreset.glassPlacementName(preset.glassPlacement)), b -> {
            preset.glassPlacement = PsdCurvePreset.nextGlassPlacement(preset.glassPlacement);
            b.setMessage(Component.literal(PsdCurvePreset.glassPlacementName(preset.glassPlacement)));
        }).bounds(fieldX + halfBtnW + 4, y, halfBtnW, 20).build();
        addRenderableWidget(glassPlacementBtn);
        y += ROW_STEP;

        // 特殊格吊板 / 吊板内容：同一行各占一半
        specialMapBtn = Button.builder(Component.literal(specialMapName(preset.specialGlassRouteMap)), b -> {
            preset.specialGlassRouteMap = !preset.specialGlassRouteMap;
            b.setMessage(Component.literal(specialMapName(preset.specialGlassRouteMap)));
        }).bounds(fieldX, y, halfBtnW, 20).build();
        addRenderableWidget(specialMapBtn);
        beamContentBtn = Button.builder(Component.literal(PsdCurvePreset.beamContentName(preset.beamContent)), b -> {
            preset.beamContent = PsdCurvePreset.nextBeamContent(preset.beamContent);
            b.setMessage(Component.literal(PsdCurvePreset.beamContentName(preset.beamContent)));
        }).bounds(fieldX + halfBtnW + 4, y, halfBtnW, 20).build();
        addRenderableWidget(beamContentBtn);
        y += ROW_STEP;

        // 幕墙玻璃排布：正常格 / 每几次后特殊 / 特殊格（3 个输入框等宽各占 1/3）
        final int thirdBoxW = (fieldW - 8) / 3; // 76
        gapBox = new EditBox(this.font, fieldX, y, thirdBoxW, 18, Component.literal("正常格"));
        gapBox.setMaxLength(3);
        gapBox.setValue(String.valueOf(preset.glassGap));
        addRenderableWidget(gapBox);
        specialEveryBox = new EditBox(this.font, fieldX + thirdBoxW + 4, y, thirdBoxW, 18, Component.literal("次数"));
        specialEveryBox.setMaxLength(3);
        specialEveryBox.setValue(String.valueOf(preset.glassSpecialEvery));
        addRenderableWidget(specialEveryBox);
        specialGapBox = new EditBox(this.font, fieldX + (thirdBoxW + 4) * 2, y, thirdBoxW, 18, Component.literal("特殊格"));
        specialGapBox.setMaxLength(3);
        specialGapBox.setValue(String.valueOf(preset.glassSpecialGap));
        addRenderableWidget(specialGapBox);
        y += ROW_STEP;

        // 前偏移 / 后偏移（可负：负=向内，正=向外）；宽度与上方 1/2 按钮一致（116，间距 4）
        final int halfFieldX2 = fieldX + halfBtnW + 4; // 120
        frontOffsetBox = new EditBox(this.font, fieldX, y, halfBtnW, 18, Component.literal("前偏移"));
        frontOffsetBox.setMaxLength(8);
        frontOffsetBox.setValue(trimNumber(preset.frontOffset));
        addRenderableWidget(frontOffsetBox);
        backOffsetBox = new EditBox(this.font, halfFieldX2, y, halfBtnW, 18, Component.literal("后偏移"));
        backOffsetBox.setMaxLength(8);
        backOffsetBox.setValue(trimNumber(preset.backOffset));
        addRenderableWidget(backOffsetBox);
        y += ROW_STEP;

        offsetBox = new EditBox(this.font, fieldX, y, halfBtnW, 18, Component.literal("轨道中心外移"));
        offsetBox.setMaxLength(6);
        offsetBox.setValue(trimNumber(preset.offset));
        addRenderableWidget(offsetBox);
        // 【1.45.1204】深出站台：轨道中心外移右侧；首次加模组默认 0
        deepPlatformBox = new EditBox(this.font, halfFieldX2, y, halfBtnW, 18, Component.literal("深出站台"));
        deepPlatformBox.setMaxLength(3);
        deepPlatformBox.setValue(String.valueOf(PsdCurvePreset.clampDeepPlatform(preset.deepPlatform)));
        addRenderableWidget(deepPlatformBox);
        y += ROW_STEP;

        // 上下偏移（正=上，负=下）/ 左右偏移（正=前端(B)，负=后端(A)）
        verticalOffsetBox = new EditBox(this.font, fieldX, y, halfBtnW, 18, Component.literal("上下偏移"));
        verticalOffsetBox.setMaxLength(8);
        verticalOffsetBox.setValue(trimNumber(preset.verticalOffset));
        addRenderableWidget(verticalOffsetBox);
        longitudinalOffsetBox = new EditBox(this.font, halfFieldX2, y, halfBtnW, 18, Component.literal("左右偏移"));
        longitudinalOffsetBox.setMaxLength(8);
        longitudinalOffsetBox.setValue(trimNumber(preset.longitudinalOffset));
        addRenderableWidget(longitudinalOffsetBox);

        // 底部按钮：与 PsdToneSetupScreen 的「返回/刷新」相同的屏幕相对位置（cx-100 / cx+4, height-30, 96x20）
        final int btnY = this.height - 30;
        addRenderableWidget(Button.builder(Component.literal("取消"), b -> onClose())
                .bounds(cx - 100, btnY, 96, 20).build());
        addRenderableWidget(Button.builder(Component.literal(editRunId >= 0L ? "修改" : "保存"), b -> save())
                .bounds(cx + 4, btnY, 96, 20).build());
    }

    private static String specialMapName(boolean show) {
        return show ? "特殊格显示线路图" : "特殊格不显示线路图";
    }

    private static boolean rectsOverlap(int ax, int ay, int aw, int ah, int bx, int by, int bw, int bh) {
        return ax < bx + bw && ax + aw > bx && ay < by + bh && ay + ah > by;
    }

    private void restoreHiddenTexts() {
        for (java.util.Map.Entry<Button, Component> e : hiddenMessages.entrySet()) {
            e.getKey().setMessage(e.getValue());
        }
        hiddenMessages.clear();
        for (java.util.Map.Entry<EditBox, String> e : hiddenValues.entrySet()) {
            e.getKey().setValue(e.getValue());
        }
        hiddenValues.clear();
    }

    private void suppressHiddenTexts() {
        restoreHiddenTexts();
        if (openDropdown == DD_NONE || platformBtn == null) {
            return;
        }
        Button open = buttonFor(openDropdown);
        if (open == null) {
            return;
        }
        final int px = platformBtn.getX();
        final int pw = platformBtn.getWidth();
        final int py = open.getY() + 20;
        final int rows = Math.min(MAX_VISIBLE, optionsFor(openDropdown).size());
        final int ph = rows * ROW;
        for (var r : this.children()) {
            if (r instanceof Button b) {
                if (b == open || b == platformBtn && openDropdown == DD_PLATFORM) {
                    continue;
                }
                if (rectsOverlap(b.getX(), b.getY(), b.getWidth(), b.getHeight(), px, py, pw, ph)) {
                    hiddenMessages.put(b, b.getMessage());
                    b.setMessage(Component.empty());
                }
            } else if (r instanceof EditBox e) {
                if (rectsOverlap(e.getX(), e.getY(), e.getWidth(), e.getHeight(), px, py, pw, ph)) {
                    hiddenValues.put(e, e.getValue());
                    e.setValue("");
                }
            }
        }
    }

    private int dropdownRowAt(double mouseX, double mouseY) {
        if (openDropdown == DD_NONE) {
            return -1;
        }
        Button btn = buttonFor(openDropdown);
        if (btn == null || platformBtn == null) {
            return -1;
        }
        final int x = platformBtn.getX();
        final int y0 = btn.getY() + 20;
        final int w = platformBtn.getWidth();
        if (mouseX < x || mouseX >= x + w) {
            return -1;
        }
        int rel = (int) ((mouseY - y0) / ROW);
        if (rel < 0 || rel >= MAX_VISIBLE) {
            return -1;
        }
        List<String> opts = optionsFor(openDropdown);
        int row = dropdownScroll + rel;
        if (row < 0 || row >= opts.size()) {
            return -1;
        }
        return row;
    }

    private void selectOption(int which, int row) {
        if (which == DD_PLATFORM) {
            if (row >= 0 && row < platformOptions.size()) {
                preset.platformBlock = platformOptions.get(row);
            }
        } else if (which == DD_DOOR) {
            preset.doorType = row;
        } else if (which == DD_GLASS) {
            preset.glassType = row;
        } else if (which == DD_END) {
            preset.cornerStyle = row;
            // 选「无」不铺转角；选任一样式则两端都铺
            preset.endType = row == PsdCurvePreset.TYPE_NONE ? PsdCurvePreset.END_NONE : PsdCurvePreset.END_BOTH;
        }
    }

    /** 下拉行号 → 实际样式值（四类样式下拉行号均与 TYPE_* 一致）。 */
    private static int styleValueForRow(int which, int row) {
        return row;
    }

    private static ResourceLocation typeIcon(int which, int value) {
        ResourceLocation[] arr = which == DD_DOOR ? DOOR_ICONS : which == DD_GLASS ? GLASS_ICONS : CORNER_ICONS;
        return value >= 0 && value < arr.length ? arr[value] : null;
    }

    private static void drawFlatIcon(GuiGraphics g, ResourceLocation rl, int x, int y) {
        if (rl != null) {
            g.blit(rl, x, y, 0.0F, 0.0F, 16, 16, 16, 16);
        }
    }

    private static ItemStack itemIcon(String id) {
        ResourceLocation rl = ResourceLocation.tryParse(id);
        if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) {
            return ItemStack.EMPTY;
        }
        try {
            return new ItemStack(BuiltInRegistries.ITEM.get(rl));
        } catch (Throwable t) {
            return ItemStack.EMPTY;
        }
    }

    /**
     * 样式下拉框左侧缩略图：南昌地铁（TYPE_NCM）用 mzycTransit 对应物品的真实物品图标
     * （gpbmtt.png 是 3D 模型的 UV 贴图集，直接当平面图标画出来是错的）；其余沿用 MTR 平面图标。
     */
    private static void drawStyleIcon(GuiGraphics g, int which, int value, int x, int y) {
        if (value == PsdCurvePreset.TYPE_NCM) {
            final String id = which == DD_DOOR ? NCM_DOOR_ITEM[0]
                    : which == DD_GLASS ? NCM_GLASS_ITEM[0] : NCM_CORNER_ITEM[0];
            ItemStack icon = itemIcon(id);
            if (!icon.isEmpty()) {
                g.renderItem(icon, x, y);
            }
            return;
        }
        drawFlatIcon(g, typeIcon(which, value), x, y);
    }

    private void drawTypeButton(GuiGraphics g, int which, int value, Button btn) {
        if (btn == null) {
            return;
        }
        drawStyleIcon(g, which, value, btn.getX() + 2, btn.getY() + 2);
        g.drawString(this.font, PsdCurvePreset.typeName(value), btn.getX() + 20, btn.getY() + 6, 0xFFFFFF, false);
        g.drawString(this.font, openDropdown == which ? "▲" : "▼",
                btn.getX() + btn.getWidth() - 9, btn.getY() + 6, 0xE0E0E0, false);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double deltaX, double deltaY) {
        if (openDropdown != DD_NONE) {
            int size = optionsFor(openDropdown).size();
            final int max = Math.max(0, size - MAX_VISIBLE);
            if (max > 0) {
                double d = Math.abs(deltaY) > 1.0E-6D ? deltaY : deltaX;
                int step = d > 0 ? -1 : 1;
                dropdownScroll = Math.max(0, Math.min(max, dropdownScroll + step));
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, deltaX, deltaY);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (openDropdown != DD_NONE) {
            final int row = dropdownRowAt(mouseX, mouseY);
            if (row >= 0) {
                selectOption(openDropdown, row);
                openDropdown = DD_NONE;
                dropdownScroll = 0;
                snapshotSelection();
                return true;
            }
            // 点其他下拉按钮：直接切换到那个下拉框；点同一个或空白处：收起且保持原选择
            for (int which = DD_PLATFORM; which <= DD_END; which++) {
                Button b = buttonFor(which);
                if (b != null && b.isMouseOver(mouseX, mouseY)) {
                    if (openDropdown == which) {
                        closeDropdown();
                    } else {
                        openDropdown(which);
                    }
                    return true;
                }
            }
            closeDropdown();
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (openDropdown != DD_NONE && keyCode == org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE) {
            closeDropdown();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    private static String trimNumber(double v) {
        if (Math.abs(v - Math.rint(v)) < 1.0E-6D) {
            return String.valueOf((long) Math.rint(v));
        }
        String s = String.valueOf(v);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    private static int parseIntBox(EditBox box, int def) throws NumberFormatException {
        String s = box.getValue() == null ? "" : box.getValue().trim();
        if (s.isEmpty()) {
            return def;
        }
        return Integer.parseInt(s);
    }

    private static double parseDoubleBox(EditBox box, double def) throws NumberFormatException {
        String s = box.getValue() == null ? "" : box.getValue().trim();
        if (s.isEmpty()) {
            return def;
        }
        return Double.parseDouble(s);
    }

    private void save() {
        String blockId = preset.platformBlock == null ? "" : preset.platformBlock.trim();
        // 空串 = 站台「无」：只铺门/玻璃/转角
        if (!blockId.isEmpty()) {
            ResourceLocation rl = ResourceLocation.tryParse(blockId);
            if (rl == null || !BuiltInRegistries.BLOCK.containsKey(rl)) {
                error = "站台方块类型无效";
                return;
            }
        }
        int gap;
        int specialEvery;
        int specialGap;
        try {
            gap = parseIntBox(gapBox, 2);
            specialEvery = parseIntBox(specialEveryBox, 0);
            // 【1.45.1204】玻璃排布第三个框（特殊格）不填写时默认 0（不再是 2）
            specialGap = parseIntBox(specialGapBox, 0);
        } catch (Throwable t) {
            error = "玻璃排布必须是整数（正常格/次数/特殊格）";
            return;
        }
        if (gap < 0 || gap > 32 || specialEvery < 0 || specialEvery > 32 || specialGap < 0 || specialGap > 32) {
            error = "玻璃排布每项范围 0~32";
            return;
        }
        double front;
        double back;
        try {
            front = parseDoubleBox(frontOffsetBox, 0.0D);
            back = parseDoubleBox(backOffsetBox, 0.0D);
        } catch (Throwable t) {
            error = "前/后偏移必须是数字（可为负数）";
            return;
        }
        if (front < -64.0D || front > 64.0D || back < -64.0D || back > 64.0D) {
            error = "前/后偏移范围 -64 ~ 64 格";
            return;
        }
        double off;
        try {
            off = parseDoubleBox(offsetBox, 2.0D);
        } catch (Throwable t) {
            error = "偏移必须是数字";
            return;
        }
        if (!(off > 0.5D && off < 16.0D)) {
            error = "轨道中心外移范围 0.5 ~ 16 格";
            return;
        }
        int deep;
        try {
            deep = parseIntBox(deepPlatformBox, 0);
        } catch (Throwable t) {
            error = "深出站台必须是整数";
            return;
        }
        if (deep < 0 || deep > PsdCurvePreset.MAX_DEEP_PLATFORM) {
            error = "深出站台范围 0~" + PsdCurvePreset.MAX_DEEP_PLATFORM + " 格";
            return;
        }
        double vertical;
        double longitudinal;
        try {
            vertical = parseDoubleBox(verticalOffsetBox, 0.0D);
            longitudinal = parseDoubleBox(longitudinalOffsetBox, 0.0D);
        } catch (Throwable t) {
            error = "上/下偏移与左/右偏移必须是数字（可为负数）";
            return;
        }
        if (vertical < -64.0D || vertical > 64.0D || longitudinal < -64.0D || longitudinal > 64.0D) {
            error = "上/下偏移与左/右偏移范围 -64 ~ 64 格";
            return;
        }
        preset.platformBlock = blockId;
        preset.glassGap = gap;
        preset.glassSpecialEvery = specialEvery;
        preset.glassSpecialGap = specialGap;
        preset.frontOffset = front;
        preset.backOffset = back;
        preset.offset = off;
        preset.deepPlatform = deep;
        preset.verticalOffset = vertical;
        preset.longitudinalOffset = longitudinal;
        preset.endType = preset.cornerStyle == PsdCurvePreset.TYPE_NONE
                ? PsdCurvePreset.END_NONE : PsdCurvePreset.END_BOTH;
        FriendlyByteBuf buf = PacketByteBufs.create();
        if (editRunId >= 0L) {
            // 【修订】石斧右键玻璃打开的界面：点「修改」立刻改这一条弯曲屏蔽门的预设
            buf.writeLong(editRunId);
            buf.writeNbt(preset.toTag());
            ClientPlayNetworking.send(PsdCurveNet.MODIFY_RUN_PRESET_CHANNEL, buf);
        } else {
            buf.writeNbt(preset.toTag());
            ClientPlayNetworking.send(PsdCurveNet.SAVE_PRESET_CHANNEL, buf);
        }
        onClose();
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        suppressHiddenTexts();
        try {
            renderInternal(g, mouseX, mouseY, partialTick);
        } finally {
            restoreHiddenTexts();
        }
    }

    private void renderInternal(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(g, mouseX, mouseY, partialTick);
        super.render(g, mouseX, mouseY, partialTick);
        final int cx = this.width / 2;
        int y = CONTENT_TOP;
        final int labelX = Math.max(2, cx - 228);
        g.drawCenteredString(this.font, this.title, cx, 10, 0xFFFFFF);

        // 当前站台方块按钮：左侧缩略图 + 名称 + 下拉箭头
        if (platformBtn != null) {
            final int bx = platformBtn.getX();
            final int by = platformBtn.getY();
            ItemStack icon = blockIcon(preset.platformBlock);
            if (!icon.isEmpty()) {
                g.renderItem(icon, bx + 3, by + 2);
            }
            String name = platformName(preset.platformBlock);
            g.drawString(this.font, name, bx + 23, by + 6, 0xFFFFFF, false);
            g.drawString(this.font, openDropdown == DD_PLATFORM ? "▲" : "▼", bx + platformBtn.getWidth() - 12, by + 6, 0xE0E0E0, false);
        }
        g.drawString(this.font, "站台方块类型", labelX, y + 6, 0xE0E0E0, false);
        y += ROW_STEP;

        // 屏蔽门 / 玻璃 / 转角玻璃样式三个下拉框（左侧带 MTR 缩略图）
        drawTypeButton(g, DD_DOOR, preset.doorType, doorBtn);
        drawTypeButton(g, DD_GLASS, preset.glassType, glassBtn);
        drawTypeButton(g, DD_END, preset.cornerStyle, endBtn);
        g.drawString(this.font, "屏蔽门 / 玻璃 / 转角玻璃样式", labelX, y + 6, 0xE0E0E0, false);
        y += ROW_STEP;
        g.drawString(this.font, "玻璃拼接/插入端玻璃", labelX, y + 6, 0xE0E0E0, false);
        y += ROW_STEP;
        g.drawString(this.font, "特殊格吊板/吊板内容", labelX, y + 6, 0xE0E0E0, false);
        y += ROW_STEP;
        g.drawString(this.font, "玻璃排布", labelX, y + 5, 0xE0E0E0, false);
        y += ROW_STEP;
        g.drawString(this.font, "前/后偏移", labelX, y + 5, 0xE0E0E0, false);
        y += ROW_STEP;
        g.drawString(this.font, "轨道中心外移/深出站台", labelX, y + 5, 0xE0E0E0, false);
        y += ROW_STEP;
        g.drawString(this.font, "上/下偏移 / 左/右偏移", labelX, y + 5, 0xE0E0E0, false);

        // 下拉列表（不透明、可滚动）。先 flush 把底层所有控件/文字提交，再画下拉底色与列表文字，
// 保证下拉框绝对盖在按钮文字和输入框数字上方（GuiGraphics 会按渲染层批处理，不 flush 会被后面补画的文字穿透）。
        if (openDropdown != DD_NONE) {
            Button btn = buttonFor(openDropdown);
            if (btn != null) {
                final List<String> opts = optionsFor(openDropdown);
                final int dx = platformBtn != null ? platformBtn.getX() : btn.getX();
                final int dy = btn.getY() + 20;
                final int dw = platformBtn != null ? platformBtn.getWidth() : btn.getWidth();
                final int shown = Math.min(MAX_VISIBLE, opts.size() - dropdownScroll);
                g.flush();
                // 物品图标走 ItemRenderer，会按 z=150 立即提交并写入深度；普通 gui fill 在 z=0 会被深度测试挡掉，
                // 导致下层南昌物品图标穿透下拉框。把整个下拉层抬到物品图标之上再绘制。
                g.pose().pushPose();
                g.pose().translate(0.0F, 0.0F, 300.0F);
                try {
                    for (int r = 0; r < shown; r++) {
                        final int ry = dy + r * ROW;
                        final boolean hover = mouseX >= dx && mouseX < dx + dw && mouseY >= ry && mouseY < ry + ROW;
                        g.fill(dx, ry, dx + dw, ry + ROW - 1, hover ? 0xFF2A5A80 : 0xFF14141E);
                        g.fill(dx, ry + ROW - 1, dx + dw, ry + ROW, 0xFF505050);
                    }
                    final int maxScroll = Math.max(0, opts.size() - MAX_VISIBLE);
                    if (maxScroll > 0) {
                        final int trackX = dx + dw - 5;
                        final int trackY = dy;
                        final int trackH = MAX_VISIBLE * ROW;
                        g.fill(trackX, trackY, trackX + 3, trackY + trackH, 0xFF303038);
                        final int thumbH = Math.max(16, trackH * MAX_VISIBLE / opts.size());
                        final int thumbY = trackY + (trackH - thumbH) * dropdownScroll / maxScroll;
                        g.fill(trackX, thumbY, trackX + 3, thumbY + thumbH, 0xFFB0B0C0);
                    }
                    g.flush();
                    for (int r = 0; r < shown; r++) {
                        final int i = dropdownScroll + r;
                        final int ry = dy + r * ROW;
                        if (openDropdown == DD_PLATFORM) {
                            String id = opts.get(i);
                            ItemStack icon = blockIcon(id);
                            if (!icon.isEmpty()) {
                                g.renderItem(icon, dx + 3, ry + 2);
                            }
                            g.drawString(this.font, platformName(id), dx + 23, ry + 6, 0xFFFFFF, false);
                        } else {
                            drawStyleIcon(g, openDropdown, styleValueForRow(openDropdown, i), dx + 3, ry + 2);
                            g.drawString(this.font, opts.get(i), dx + 22, ry + 6, 0xFFFFFF, false);
                        }
                    }
                    g.flush();
                } finally {
                    g.pose().popPose();
                }
            }
        }
        if (error != null && !error.isEmpty()) {
            g.drawCenteredString(this.font, error, cx, this.height - 42, 0xFF5555);
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}