package smooth.lift.psdcurve;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.Tag;

/**
 * 【1.43.1204】一条由创建器生成的弯曲屏蔽门门串。
 *
 * <p>绑定在一条 MTR 轨道上（两个端点节点 + 左/右侧），保存生成时算好的模块几何、
 * 碰撞载体方块坐标和铺过的站台方块，供渲染、碰撞、删除器与“轨道拆掉门也拆掉”使用。</p>
 */
public final class PsdCurveRun {

    public static final int KIND_DOOR = 0;
    public static final int KIND_GLASS = 1;
    public static final int KIND_END = 2;

    public long id;
    /** 数据版本：…13=按新端玻璃/后端余量排布自动重建；14=可用总长取整到最近整格，补回终点前一格；15=基准整体回退 1 格修正前移。 */
    public int version = 15;
    /** 维度 id，例如 minecraft:overworld */
    public String dimension = "minecraft:overworld";
    /** 轨道两端节点（规范顺序：asLong 较小的是 nodeA）。 */
    public BlockPos nodeA = BlockPos.ZERO;
    public BlockPos nodeB = BlockPos.ZERO;
    /** +1 = nodeA → nodeB 方向的右侧；-1 = 左侧。 */
    public int side = 1;
    public PsdCurvePreset preset = new PsdCurvePreset();
    public final List<Module> modules = new ArrayList<>();
    /** 碰撞载体方块坐标（BlockPos.asLong）。 */
    public final List<Long> carriers = new ArrayList<>();
    /** 旧版：生成器铺下的站台方块（1.43 起站台改成弯曲渲染，不再放真实方块；这里只保留旧档清理用）。 */
    public final List<PlacedBlock> platform = new ArrayList<>();
    /** 【1.43.1204 修订】弯曲站台带中心线（y = 站台顶面高度；s = 沿带弧长，供贴图平铺）。 */
    public final List<PlatformPoint> platformStrip = new ArrayList<>();
    /** 站台带宽度（格）。 */
    public float platformWidth = 1.0F;
    /**
     * 【修订】线路图 / 方向牌方向（同 MTR BlockPSDTop.ARROW_DIRECTION 0..3，刷子右键吊板循环、整条墙一起变）：
     * bit0 = 门上方向箭头朝左，bit1 = 朝右；bit1 同时让玻璃上方线路图镜像反转。
     */
    public int arrowDirection = 0;
    /** 【修订】剪刀切换的 MTR PERSISTENT 吊板形态：true=顶部短吊板，false=普通全高屏蔽门顶板。 */
    public boolean beamForm = false;

    public static final class Module {
        public int kind;
        /** 门/玻璃：1=PSD1，2=PSD2，3=APG；尾端：1=左，2=右。 */
        public int style;
        /** 模块底部中心的世界坐标。 */
        public float x;
        public float y;
        public float z;
        /** 沿轨道前进方向（单位向量，水平）。 */
        public float tx;
        public float tz;
        /** 模块宽度（格）。 */
        public float width;
        /** 是否属于特殊间隔的玻璃格（特殊格吊板线路图显示开关用）。 */
        public boolean special;

        public Module() {
        }

        public Module(int kind, int style, float x, float y, float z, float tx, float tz, float width) {
            this.kind = kind;
            this.style = style;
            this.x = x;
            this.y = y;
            this.z = z;
            this.tx = tx;
            this.tz = tz;
            this.width = width;
        }

        public float height() {
            return PsdCurvePreset.isHalfHeight(style) ? 1.5F : 3.0F;
        }

        /**
         * 按整条门串的转角样式取真实高度。
         * END 的 style 是 END_LEFT/END_RIGHT（1/2），不能直接交给 {@link #height()}，否则 APG 尾端会被误算成 3 格高。
         */
        public float height(int cornerStyle) {
            if (kind == KIND_END) {
                return cornerStyle == PsdCurvePreset.TYPE_APG ? 1.5F : 3.0F;
            }
            return height();
        }

        public Module copy() {
            Module c = new Module(kind, style, x, y, z, tx, tz, width);
            c.special = special;
            return c;
        }

        /** 右侧法线（相对前进方向）：(-tz, tx)。 */
        public float nx() {
            return -tz;
        }

        public float nz() {
            return tx;
        }

        public CompoundTag toTag() {
            CompoundTag tag = new CompoundTag();
            tag.putInt("K", kind);
            tag.putInt("S", style);
            tag.putFloat("X", x);
            tag.putFloat("Y", y);
            tag.putFloat("Z", z);
            tag.putFloat("TX", tx);
            tag.putFloat("TZ", tz);
            tag.putFloat("W", width);
            tag.putBoolean("Sp", special);
            return tag;
        }

        public static Module fromTag(CompoundTag tag) {
            Module m = new Module(tag.getInt("K"), tag.getInt("S"),
                    tag.getFloat("X"), tag.getFloat("Y"), tag.getFloat("Z"),
                    tag.getFloat("TX"), tag.getFloat("TZ"), tag.getFloat("W"));
            m.special = tag.getBoolean("Sp");
            return m;
        }
    }

    /** 弯曲站台带上的一个采样点。 */
    public static final class PlatformPoint {
        public float x;
        public float y;
        public float z;
        public float tx;
        public float tz;
        public float s;

        public PlatformPoint() {
        }

        public PlatformPoint(float x, float y, float z, float tx, float tz, float s) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.tx = tx;
            this.tz = tz;
            this.s = s;
        }

        public CompoundTag toTag() {
            CompoundTag tag = new CompoundTag();
            tag.putFloat("X", x);
            tag.putFloat("Y", y);
            tag.putFloat("Z", z);
            tag.putFloat("TX", tx);
            tag.putFloat("TZ", tz);
            tag.putFloat("S", s);
            return tag;
        }

        public static PlatformPoint fromTag(CompoundTag tag) {
            return new PlatformPoint(tag.getFloat("X"), tag.getFloat("Y"), tag.getFloat("Z"),
                    tag.getFloat("TX"), tag.getFloat("TZ"), tag.getFloat("S"));
        }
    }

    public static final class PlacedBlock {
        public long pos;
        public String blockId;

        public PlacedBlock() {
        }

        public PlacedBlock(long pos, String blockId) {
            this.pos = pos;
            this.blockId = blockId;
        }
    }

    public CompoundTag toTag() {
        CompoundTag tag = new CompoundTag();
        tag.putLong("Id", id);
        tag.putInt("Ver", version);
        tag.putString("Dim", dimension);
        tag.putLong("NodeA", nodeA.asLong());
        tag.putLong("NodeB", nodeB.asLong());
        tag.putInt("Side", side);
        tag.put("Preset", preset.toTag());

        ListTag mods = new ListTag();
        for (Module m : modules) {
            mods.add(m.toTag());
        }
        tag.put("Modules", mods);

        long[] carr = new long[carriers.size()];
        for (int i = 0; i < carr.length; i++) {
            carr[i] = carriers.get(i);
        }
        tag.put("Carriers", new LongArrayTag(carr));

        ListTag plat = new ListTag();
        for (PlacedBlock pb : platform) {
            CompoundTag t = new CompoundTag();
            t.putLong("P", pb.pos);
            t.putString("B", pb.blockId);
            plat.add(t);
        }
        tag.put("Platform", plat);

        ListTag strip = new ListTag();
        for (PlatformPoint pp : platformStrip) {
            strip.add(pp.toTag());
        }
        tag.put("Strip", strip);
        tag.putFloat("PlatW", platformWidth);
        tag.putInt("ArrowDir", arrowDirection & 3);
        tag.putBoolean("BeamForm", beamForm);
        return tag;
    }

    public static PsdCurveRun fromTag(CompoundTag tag) {
        PsdCurveRun run = new PsdCurveRun();
        run.id = tag.getLong("Id");
        run.version = tag.contains("Ver") ? tag.getInt("Ver") : 1;
        run.dimension = tag.getString("Dim");
        run.nodeA = BlockPos.of(tag.getLong("NodeA"));
        run.nodeB = BlockPos.of(tag.getLong("NodeB"));
        run.side = tag.getInt("Side") < 0 ? -1 : 1;
        run.preset = PsdCurvePreset.fromTag(tag.getCompound("Preset"));

        ListTag mods = tag.getList("Modules", Tag.TAG_COMPOUND);
        for (int i = 0; i < mods.size(); i++) {
            run.modules.add(Module.fromTag(mods.getCompound(i)));
        }
        long[] carr = tag.getLongArray("Carriers");
        for (long l : carr) {
            run.carriers.add(l);
        }
        ListTag plat = tag.getList("Platform", Tag.TAG_COMPOUND);
        for (int i = 0; i < plat.size(); i++) {
            CompoundTag t = plat.getCompound(i);
            run.platform.add(new PlacedBlock(t.getLong("P"), t.getString("B")));
        }
        ListTag strip = tag.getList("Strip", Tag.TAG_COMPOUND);
        for (int i = 0; i < strip.size(); i++) {
            run.platformStrip.add(PlatformPoint.fromTag(strip.getCompound(i)));
        }
        // 站台带宽度固定为 1 格（旧档里的 PlatW=0.5 读到也按 1 格算）
        run.platformWidth = 1.0F;
        run.arrowDirection = tag.contains("ArrowDir") ? (tag.getInt("ArrowDir") & 3) : 0;
        run.beamForm = tag.getBoolean("BeamForm");
        return run;
    }

    /** 门模块下标列表（用于开门状态）。 */
    public boolean isDoor(int index) {
        return index >= 0 && index < modules.size() && modules.get(index).kind == KIND_DOOR;
    }
}