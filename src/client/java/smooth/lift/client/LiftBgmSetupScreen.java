package smooth.lift.client;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import smooth.lift.EscalatorSpeedData;
import smooth.lift.EscalatorSpeedManager;
import smooth.lift.SmoothLift;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 【1.39.1204】「电梯 BGM」选择界面 —— 版式**照抄**直梯开关门提示音那几页
 * （{@link LiftToneSetupScreen} 的二级页 / {@link SoundListLayout}）：左右两列列表、
 * 未导入存档 / 已导入存档、中间竖线、滚动条、返回 / 刷新。
 *
 * <h2>与开关门提示音那页**唯一**的差别</h2>
 * <ul>
 *   <li>这里是「电梯**移动时循环播放**」的 BGM（播放端 {@link LiftBgmPlayer}），
 *       不是门一跳变就播一下的事件音；</li>
 *   <li>★ **没有默认音频**：右列**只有「不播」+ 已导入的 ogg**，没有「默认」那一行
 *       （用户点名「这个没有默认音频，要用户自己导入」）。导入目录固定
 *       {@code <存档>/MBM_Audio/lift/liftbgm}。</li>
 * </ul>
 *
 * <h2>★★【1.40】作用范围：只作用于**这一条直梯**</h2>
 * 用户原话：「石斧右键楼层轨道打开 ui 之后操作电梯 bgm，应该是只应用于这个轨道上的电梯的，
 * 而不是所有电梯的。但是 ui 点击右上角同步按钮 或者 liftbgm 指令才是应用所有电梯。」
 * <ul>
 *   <li>页面构造时拿到右键那一格楼层轨道的坐标 ⇒ 算出**竖井列 key**（{@code liftToneKey(x, z)}，
 *       同一条直梯的所有楼层轨道共享它）；</li>
 *   <li>「选用 / 不播 / 导入并存为 BGM」都只写这一条竖井列（{@link SmoothLift#SET_LIFT_BGM_CHANNEL}
 *       带上 key）；</li>
 *   <li>右上角「同步所有」= 把这一条直梯此刻的值推给**本维度全部电梯**
 *       （{@link SmoothLift#SYNC_SETTINGS_CHANNEL} 的 {@code liftbgm} 域）。</li>
 * </ul>
 *
 * <h2>反馈 / 小字</h2>
 * 界面里**一个字的状态/提示都不画**（用户点名「不要加一堆没用的小字」）：
 * 每次操作只把成败记进服务端的「本次界面会话」，退出直梯界面时统一回一条
 * 「UI执行成功 / UI执行失败」；指令侧同理只回「指令执行成功 / 指令执行失败」。
 *
 * <p>本页从直梯一级菜单点「电梯BGM设置…」进入，关闭时回到那一页（由它发 UI_CLOSE）。
 * 万一被单独打开（parent == null），就自己发一条 UI_CLOSE，不会丢反馈。
 */
public class LiftBgmSetupScreen extends Screen {

    /** 本次界面会话里是否出现过失败。 */
    private boolean uiFailed;

    // 两列版式：**全部**取自 SoundListLayout（唯一来源）
    private static final int ROW_H = SoundListLayout.ROW_H;
    private static final int LIST_TOP = SoundListLayout.LIST_TOP;
    private static final int COL_W = SoundListLayout.COL_W;
    private static final int ROW_BTN_W = SoundListLayout.ROW_BTN_W;
    private static final int ROW_NAME_W = SoundListLayout.ROW_NAME_W;
    private static final int ROW_NAME_CHARS = SoundListLayout.ROW_NAME_CHARS;
    private static final int BTN_Y = SoundListLayout.BTN_Y;
    private static final int BOTTOM_RESERVE_LIST = SoundListLayout.BOTTOM_RESERVE_LIST;

    /** 右列特殊行数：只有第 0 行「不播」⇒ 已导入第 i 条落在第 i + 1 行。 */
    private static final int RIGHT_SPECIAL_ROWS = 1;

    private final Screen parent;
    /** 【1.40】右键那一格楼层轨道的竖井列 key（= 这一条直梯的身份）。 */
    private final long shaftKey;

    private final List<String> stored = new ArrayList<>();
    private final List<String> pending = new ArrayList<>();

    private int scroll;
    private int maxScroll;
    private int listBottom;
    private int listTop = LIST_TOP + ROW_H;

    private static volatile LiftBgmSetupScreen OPEN;

    /**
     * @param parent 从哪一页进来的（关闭时回到它）
     * @param pos    石斧右键到的那一格楼层轨道（只用来算竖井列 key）
     */
    public LiftBgmSetupScreen(Screen parent, BlockPos pos) {
        super(Component.literal("选择电梯BGM"));
        this.parent = parent;
        this.shaftKey = EscalatorSpeedManager.liftToneKey(pos.getX(), pos.getZ());
    }

    /** 服务端同步回来时刷新列表（界面还开着的情况下）。 */
    public static void notifyBgmDataChanged() {
        LiftBgmSetupScreen s = OPEN;
        if (s == null) {
            return;
        }
        Minecraft.getInstance().execute(() -> {
            if (OPEN == s) {
                s.init();
            }
        });
    }

    @Override
    protected void init() {
        OPEN = this;
        Minecraft mc = Minecraft.getInstance();
        stored.clear();
        pending.clear();
        if (mc.level != null) {
            stored.addAll(EscalatorSpeedManager.getClientAudioLibraryKeys(mc.level, EscalatorSpeedManager.CAT_LIFT_BGM));
            pending.addAll(EscalatorSpeedManager.getClientFolderAudioKeys(mc.level, EscalatorSpeedManager.CAT_LIFT_BGM));
        }
        Collections.sort(stored);
        Collections.sort(pending);
        buildUi();
    }

    private void buildUi() {
        clearWidgets();
        listBottom = Math.max(LIST_TOP + ROW_H, this.height - BOTTOM_RESERVE_LIST);
        listTop = LIST_TOP + ROW_H;
        maxScroll = SoundListLayout.maxScroll(listTop, listBottom,
                pending.size(), RIGHT_SPECIAL_ROWS + stored.size());
        scroll = Math.max(0, Math.min(scroll, maxScroll));

        int cx = this.width / 2;
        addRenderableWidget(Button.builder(Component.literal("返回"), button -> onClose())
                .bounds(cx - 100, this.height + BTN_Y, 96, 20).build());
        addRenderableWidget(Button.builder(Component.literal("刷新"), button ->
                        ClientPlayNetworking.send(SmoothLift.REQUEST_SYNC_CHANNEL, PacketByteBufs.empty()))
                .bounds(cx + 4, this.height + BTN_Y, 96, 20).build());
        // 右上角「打开文件夹」：本页读的就是 MBM_Audio/lift/liftbgm，按钮开同一个目录。
        addRenderableWidget(FolderOpenButton.of(this,
                FolderOpenButton.audioPath(EscalatorSpeedManager.CAT_LIFT_BGM)));
        // 【1.40】右上角「同步所有」：**这才是应用所有电梯**（用户点名）。
        //   界面里逐条点的「选用」只作用于右键这一条直梯 ⇒ 这个按钮是把这条直梯的值推给全部。
        addRenderableWidget(SyncPopupScreen.entryButton(this, "同步所有", "同步",
                List.of(new SyncPopupScreen.Option("同步所有", this::syncAllShafts)), null));

        // 左列：本分类文件夹里还没入库的 OGG —— 点一下 = 导入存档并设为 BGM。
        for (int i = 0; i < pending.size(); i++) {
            int y = rowY(i);
            if (!fullyVisible(y)) {
                continue;
            }
            String id = pending.get(i);
            addRenderableWidget(Button.builder(Component.literal(truncate(id, 22)),
                            button -> importPending(id))
                    .bounds(SoundListLayout.leftColX(this.width), y, COL_W, 20).build());
        }

        String cur = currentValue();
        // 右列第 0 行：「不播」。它不是一个文件 ⇒ 只有「选用」、没有「删除」。
        //   ★ 本功能没有默认音频，所以**没有「默认」行**（用户点名）。
        int yOff = rowY(0);
        if (fullyVisible(yOff)) {
            boolean offNow = EscalatorSpeedData.LIFT_BGM_OFF.equals(cur);
            addRenderableWidget(Button.builder(
                            Component.literal((offNow ? "✓" : "") + "不播"),
                            button -> pick(EscalatorSpeedData.LIFT_BGM_OFF))
                    .bounds(SoundListLayout.rightColX(this.width), yOff, ROW_NAME_W, 20).build());
            addRenderableWidget(Button.builder(Component.literal("选用"),
                            button -> pick(EscalatorSpeedData.LIFT_BGM_OFF))
                    .bounds(SoundListLayout.rowPickX(this.width), yOff, ROW_BTN_W, 20).build());
        }

        // 右列：已存入存档的音频 —— 名字 / 选用 / 删除。
        for (int i = 0; i < stored.size(); i++) {
            int y = rowY(i + RIGHT_SPECIAL_ROWS);
            if (!fullyVisible(y)) {
                continue;
            }
            String id = stored.get(i);
            boolean isCurrent = id.equals(cur);
            addRenderableWidget(Button.builder(
                            Component.literal((isCurrent ? "✓" : "") + truncate(id, ROW_NAME_CHARS)),
                            button -> pick(id))
                    .bounds(SoundListLayout.rightColX(this.width), y, ROW_NAME_W, 20).build());
            addRenderableWidget(Button.builder(Component.literal("选用"), button -> pick(id))
                    .bounds(SoundListLayout.rowPickX(this.width), y, ROW_BTN_W, 20).build());
            addRenderableWidget(Button.builder(Component.literal("删除"), button -> deleteStored(id))
                    .bounds(SoundListLayout.rowDeleteX(this.width), y, ROW_BTN_W, 20).build());
        }
    }

    /**
     * 【1.40】这一条直梯**生效**的 BGM（界面拿它打 ✓）。
     * 读的是「单独设置优先、否则维度默认」，与播放端 {@link LiftBgmPlayer} 同一个口径。
     */
    private String currentValue() {
        Minecraft mc = Minecraft.getInstance();
        return mc.level == null
                ? EscalatorSpeedData.LIFT_BGM_OFF
                : EscalatorSpeedManager.getLiftBgmAudio(mc.level, shaftKey);
    }

    /** 点右列：把**这一条直梯**的 BGM 设为 {「不播」/ 某段已导入的 ogg}。 */
    private void pick(String audioId) {
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeLong(shaftKey);
        buf.writeUtf(audioId, 128);
        ClientPlayNetworking.send(SmoothLift.SET_LIFT_BGM_CHANNEL, buf);
        // 本地镜像立即跟上（服务端同步回来会再用权威值校准）。
        if (mcLevel() != null) {
            EscalatorSpeedManager.applyClientLiftBgmLocal(mcLevel().dimension(), shaftKey, audioId);
        }
        init();
    }

    /** 右上角「同步所有」：把**这一条直梯**此刻的 BGM 推给本维度全部电梯。 */
    private void syncAllShafts() {
        String cur = currentValue();
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeUtf("liftbgm", 16);
        buf.writeVarInt(0);
        buf.writeBoolean(false);       // 只本维度（force = 所有维度是 -f 的口子）
        buf.writeLong(shaftKey);
        ClientPlayNetworking.send(SmoothLift.SYNC_SETTINGS_CHANNEL, buf);
        if (mcLevel() != null) {
            EscalatorSpeedManager.applyClientLiftBgmAllLocal(mcLevel().dimension(), cur);
        }
        init();
    }

    /** 点左列：把文件夹里的 ogg 导入存档并直接设为**这一条直梯**的 BGM（复用直梯那套导入通道）。 */
    private void importPending(String audioId) {
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeLong(shaftKey);           // 【1.40】BGM 只作用于这一条竖井列
        buf.writeUtf("bgm", 32);
        buf.writeUtf(audioId, 128);
        ClientPlayNetworking.send(SmoothLift.IMPORT_FOLDER_LIFT_TONE_CHANNEL, buf);
        pending.remove(audioId);
        if (mcLevel() != null) {
            EscalatorSpeedManager.applyClientLiftBgmLocal(mcLevel().dimension(), shaftKey, audioId);
        }
        init();
    }

    /** 从存档删掉一段本分类的音频（服务端会同时把引用它的 BGM 回落成「不播」）。 */
    private void deleteStored(String id) {
        FriendlyByteBuf buf = PacketByteBufs.create();
        buf.writeUtf(EscalatorSpeedManager.CAT_LIFT_BGM, 64);
        buf.writeUtf(id, 128);
        ClientPlayNetworking.send(SmoothLift.DELETE_AUDIO_CHANNEL, buf);
        stored.remove(id);
        init();
    }

    @Override
    public void onClose() {
        if (OPEN == this) {
            OPEN = null;
        }
        if (parent != null) {
            // 回到直梯一级菜单：由它在最终退出时统一回一条「UI执行成功 / UI执行失败」。
            Minecraft.getInstance().setScreen(parent);
        } else {
            SmoothLiftClient.sendUiClose(!uiFailed);
            super.onClose();
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (maxScroll > 0 && scrollY != 0.0) {
            scroll -= (int) Math.round(scrollY * ROW_H);
            scroll = Math.max(0, Math.min(scroll, maxScroll));
            buildUi();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(guiGraphics, mouseX, mouseY, partialTick);
        super.render(guiGraphics, mouseX, mouseY, partialTick);

        guiGraphics.drawCenteredString(this.font, this.title, this.width / 2, 10, 0xFFFFFF);
        // 两列表头（与直梯 / 屏蔽门那几页逐字相同）
        guiGraphics.drawCenteredString(this.font, Component.literal("未导入存档"),
                SoundListLayout.leftColX(this.width) + COL_W / 2, LIST_TOP + 2, 0xFFFFFF);
        guiGraphics.drawCenteredString(this.font, Component.literal("已导入存档"),
                SoundListLayout.rightColX(this.width) + COL_W / 2, LIST_TOP + 2, 0xFFFFFF);

        // 中间竖线 + 滚动条；★ 不画任何状态 / 反馈小字（用户点名）
        int cx = this.width / 2;
        guiGraphics.fill(cx, listTop, cx + 1, listBottom, 0x80FFFFFF);
        int rowCount = Math.max(pending.size(), RIGHT_SPECIAL_ROWS + stored.size());
        if (maxScroll > 0 && rowCount > 0) {
            int barX = SoundListLayout.scrollBarX(this.width);
            int trackH = Math.max(ROW_H, listBottom - listTop);
            guiGraphics.fill(barX, listTop, barX + 4, listTop + trackH, 0x40000000);
            int thumbH = Math.max(14, trackH * trackH / (rowCount * ROW_H));
            int thumbY = listTop + (trackH - thumbH) * scroll / maxScroll;
            guiGraphics.fill(barX, thumbY, barX + 4, thumbY + thumbH, 0xFFAAAAAA);
        }
    }

    private net.minecraft.world.level.Level mcLevel() {
        return Minecraft.getInstance().level;
    }

    private int rowY(int index) {
        return SoundListLayout.rowY(listTop, index, scroll);
    }

    private boolean fullyVisible(int y) {
        return y >= listTop && y + 20 <= listBottom;
    }

    private static String truncate(String s, int limit) {
        if (s == null) {
            return "";
        }
        return s.length() <= limit ? s : s.substring(0, limit) + "…";
    }
}
