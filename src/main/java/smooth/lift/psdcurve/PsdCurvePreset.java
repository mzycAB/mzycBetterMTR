package smooth.lift.psdcurve;

import net.minecraft.nbt.CompoundTag;

/**
 * 【1.43.1204】弯曲屏蔽门预设：生成器沿轨道铺屏蔽门时使用的全部参数。
 *
 * <p>门 / 玻璃 / 尾端三项各自独立可选（{@link #TYPE_NONE} / {@link #END_NONE} = 不铺设）。</p>
 *
 * <p><b>统一方向约定：</b>创建时第一次点击 A、第二次点击 B；B=前端/车头/第 1 段，A=后端/车尾。
 * 内部采样与模块列表可继续沿 A→B 保存，但特殊间隔、玻璃位置、前后偏移、信息板顺序等玩家语义一律从 B 端解释。</p>
 */
public final class PsdCurvePreset {

    /** 门 / 玻璃类型。 */
    public static final int TYPE_NONE = 0;
    public static final int TYPE_PSD1 = 1;
    public static final int TYPE_PSD2 = 2;
    public static final int TYPE_APG = 3;
    /**
     * 【1.47.1204】南昌地铁高屏蔽门样式（来自 mzycTransit 内嵌的 nanchangmetro 内容）。
     * 该样式的模型 / 贴图 / 动态内容（站名牌、方向牌、线路图、线路色带）由 mzycTransit 的
     * {@code NcmCurvePsdBridge} 绘制，本模组只负责排布、碰撞、开合与调用桥接。
     */
    public static final int TYPE_NCM = 4;

    /** 端点选择：END_LEFT=A/后端，END_RIGHT=B/前端，双端或无；常量名保留给 MTR 左/右收口模型使用。 */
    public static final int END_NONE = 0;
    public static final int END_LEFT = 1;
    public static final int END_RIGHT = 2;
    public static final int END_BOTH = 3;

    /** 转角玻璃样式（与门/玻璃类型同一套 TYPE_* 编码：无/PSD1/PSD2/APG）。 */
    public int cornerStyle = TYPE_PSD1;

    /** 站台方块注册名（默认 MTR 站台）。 */
    public String platformBlock = "mtr:platform";
    /** 屏蔽门（门）类型。 */
    public int doorType = TYPE_PSD1;
    /** 幕墙（玻璃）类型。 */
    public int glassType = TYPE_PSD1;
    /** 端点选择（由转角玻璃样式自动决定：有样式=双端点，无=不铺）。 */
    public int endType = END_BOTH;
    /** 相邻两扇屏蔽门之间隔多少节幕墙玻璃（正常间隔）。 */
    public int glassGap = 2;
    /** 每经过多少次正常间隔后出现一次特殊间隔；0 = 不启用特殊间隔。 */
    public int glassSpecialEvery = 0;
    /** 特殊间隔的幕墙玻璃格数。 */
    public int glassSpecialGap = 2;
    /** 前偏移（第二次点击的节点 B / 车头端）：负=向内收，正=向外伸（超出 B 节点）。 */
    public double frontOffset = 0.0D;
    /** 后偏移（第一次点击的节点 A / 车尾端）：负=向内收，正=向外伸（超出 A 节点）。 */
    public double backOffset = 0.0D;
    /** 上下偏移（格）：正=向上，负=向下；整串弯曲屏蔽门与站台一起移动。 */
    public double verticalOffset = 0.0D;
    /** 左右偏移（格）：正=向前端(B)偏移，负=向后端(A)偏移；整串弯曲屏蔽门与站台一起沿线路移动。 */
    public double longitudinalOffset = 0.0D;
    /** 【修订】相邻幕墙玻璃是否「刷在一起」：true=连续幕墙（中间片只取中段贴图，无缝）；false=每格独立玻璃。 */
    public boolean glassJoined = true;
    /** 【修订】特殊间隔格的吊板是否显示线路图。 */
    public boolean specialGlassRouteMap = true;
    /** 玻璃位置：前端=B/车头、后端=A/车尾；在对应转角与第一/最后门之间插入正常格玻璃。 */
    public static final int PLACE_NONE = 0;
    public static final int PLACE_FRONT = 1;
    public static final int PLACE_BACK = 2;
    public static final int PLACE_BOTH = 3;
    public int glassPlacement = PLACE_NONE;
    /**
     * 【修订】吊板内容：选择吊板上显示什么。
     * 全部=默认（全高门上方显示目的地、玻璃上方显示线路图；APG 半高信息板沿用目的地/线路图交替）；
     * 目的地=只显示目的地（APG 所有信息板都显示目的地）；线路图=只显示线路图（APG 所有信息板都显示线路图）；
     * 无=吊板不显示任何内容。
     */
    public static final int BEAM_ALL = 0;
    public static final int BEAM_DESTINATION = 1;
    public static final int BEAM_ROUTE_MAP = 2;
    public static final int BEAM_NONE = 3;
    public int beamContent = BEAM_ALL;
    /** 轨道中心外移格数（固定 2，可调）。 */
    public double offset = 2.0D;
    /**
     * 【1.45.1204】深出站台：转角屏蔽玻璃向外再伸出的单独站台方块格数（只铺站台、不带屏蔽门）。
     * 首次加模组默认 0；填 2 即两端转角玻璃外侧各多出 2 格单独站台。
     */
    public int deepPlatform = 0;

    public static final int MAX_DEEP_PLATFORM = 32;

    public static int clampDeepPlatform(int v) {
        return Math.max(0, Math.min(MAX_DEEP_PLATFORM, v));
    }

    /** 上下 / 左右偏移的合法范围（格）。 */
    public static double clampOffset(double v) {
        return Math.max(-64.0D, Math.min(64.0D, v));
    }

    /** 是否要铺弯曲站台带；站台方块选「无」时为空串。 */
    public boolean hasPlatform() {
        return platformBlock != null && !platformBlock.isBlank();
    }

    /** 站台台阶（*_slab）是下半砖：顶面比整格站台低 0.5 格，门串整体随之下移。 */
    public boolean isSlabPlatform() {
        return platformBlock != null && platformBlock.endsWith("_slab");
    }

    /** 站台方块从 platformY 到底部门/站台带顶面的高度。 */
    public double platformTopHeight() {
        return isSlabPlatform() ? 0.5D : 1.0D;
    }

    public PsdCurvePreset copy() {
        PsdCurvePreset p = new PsdCurvePreset();
        p.platformBlock = platformBlock;
        p.doorType = doorType;
        p.glassType = glassType;
        p.endType = endType;
        p.cornerStyle = cornerStyle;
        p.glassGap = glassGap;
        p.glassSpecialEvery = glassSpecialEvery;
        p.glassSpecialGap = glassSpecialGap;
        p.frontOffset = frontOffset;
        p.backOffset = backOffset;
        p.verticalOffset = verticalOffset;
        p.longitudinalOffset = longitudinalOffset;
        p.glassJoined = glassJoined;
        p.specialGlassRouteMap = specialGlassRouteMap;
        p.glassPlacement = glassPlacement;
        p.beamContent = beamContent;
        p.offset = offset;
        p.deepPlatform = deepPlatform;
        return p;
    }

    public CompoundTag toTag() {
        CompoundTag tag = new CompoundTag();
        tag.putString("PlatformBlock", platformBlock == null ? "mtr:platform" : platformBlock);
        tag.putInt("DoorType", doorType);
        tag.putInt("GlassType", glassType);
        tag.putInt("EndType", endType);
        tag.putInt("CornerStyle", cornerStyle);
        tag.putInt("GlassGap", glassGap);
        tag.putInt("GlassSpecialEvery", glassSpecialEvery);
        tag.putInt("GlassSpecialGap", glassSpecialGap);
        tag.putDouble("FrontOffset", frontOffset);
        tag.putDouble("BackOffset", backOffset);
        tag.putDouble("VerticalOffset", verticalOffset);
        tag.putDouble("LongitudinalOffset", longitudinalOffset);
        tag.putBoolean("GlassJoined", glassJoined);
        tag.putBoolean("SpecialGlassRouteMap", specialGlassRouteMap);
        tag.putInt("GlassPlacement", clampPlacement(glassPlacement));
        tag.putInt("BeamContent", clampBeamContent(beamContent));
        tag.putDouble("Offset", offset);
        tag.putInt("DeepPlatform", clampDeepPlatform(deepPlatform));
        return tag;
    }

    public static PsdCurvePreset fromTag(CompoundTag tag) {
        PsdCurvePreset p = new PsdCurvePreset();
        if (tag == null) {
            return p;
        }
        if (tag.contains("PlatformBlock")) {
            p.platformBlock = tag.getString("PlatformBlock");
        }
        p.doorType = clampType(tag.getInt("DoorType"));
        p.glassType = clampType(tag.getInt("GlassType"));
        p.endType = clampEnd(tag.getInt("EndType"));
        if (tag.contains("CornerStyle")) {
            p.cornerStyle = clampType(tag.getInt("CornerStyle"));
        } else {
            // 旧存档没有转角样式：原来有尾端的按玻璃类型（没有玻璃则 PSD1）补
            p.cornerStyle = p.endType == END_NONE ? TYPE_NONE
                    : (p.glassType != TYPE_NONE ? p.glassType : TYPE_PSD1);
        }
        p.glassGap = Math.max(0, Math.min(32, tag.getInt("GlassGap")));
        p.glassSpecialEvery = Math.max(0, Math.min(32, tag.getInt("GlassSpecialEvery")));
        p.glassSpecialGap = Math.max(0, Math.min(32, tag.contains("GlassSpecialGap")
                ? tag.getInt("GlassSpecialGap") : p.glassGap));
        double fo = tag.getDouble("FrontOffset");
        double bo = tag.getDouble("BackOffset");
        p.frontOffset = fo >= -64.0D && fo <= 64.0D ? fo : 0.0D;
        p.backOffset = bo >= -64.0D && bo <= 64.0D ? bo : 0.0D;
        p.verticalOffset = clampOffset(tag.getDouble("VerticalOffset"));
        p.longitudinalOffset = clampOffset(tag.getDouble("LongitudinalOffset"));
        p.glassJoined = !tag.contains("GlassJoined") || tag.getBoolean("GlassJoined");
        p.specialGlassRouteMap = !tag.contains("SpecialGlassRouteMap") || tag.getBoolean("SpecialGlassRouteMap");
        p.glassPlacement = clampPlacement(tag.getInt("GlassPlacement"));
        p.beamContent = clampBeamContent(tag.getInt("BeamContent"));
        double off = tag.getDouble("Offset");
        p.offset = off > 0.5D && off < 16.0D ? off : 2.0D;
        p.deepPlatform = tag.contains("DeepPlatform") ? clampDeepPlatform(tag.getInt("DeepPlatform")) : 0;
        return p;
    }

    public static String glassJoinedName(boolean joined) {
        return joined ? "刷在一起" : "不刷在一起";
    }

    public static int clampPlacement(int v) {
        return v < PLACE_NONE || v > PLACE_BOTH ? PLACE_NONE : v;
    }

    public static String glassPlacementName(int placement) {
        return switch (placement) {
            case PLACE_FRONT -> "前端";
            case PLACE_BACK -> "后端";
            case PLACE_BOTH -> "双端";
            default -> "无";
        };
    }

    public static int nextGlassPlacement(int placement) {
        return switch (clampPlacement(placement)) {
            case PLACE_NONE -> PLACE_FRONT;
            case PLACE_FRONT -> PLACE_BACK;
            case PLACE_BACK -> PLACE_BOTH;
            default -> PLACE_NONE;
        };
    }

    public static int clampBeamContent(int v) {
        return v < BEAM_ALL || v > BEAM_NONE ? BEAM_ALL : v;
    }

    public static String beamContentName(int beamContent) {
        return switch (clampBeamContent(beamContent)) {
            case BEAM_DESTINATION -> "目的地";
            case BEAM_ROUTE_MAP -> "线路图";
            case BEAM_NONE -> "无";
            default -> "全部";
        };
    }

    public static int nextBeamContent(int beamContent) {
        return switch (clampBeamContent(beamContent)) {
            case BEAM_ALL -> BEAM_DESTINATION;
            case BEAM_DESTINATION -> BEAM_ROUTE_MAP;
            case BEAM_ROUTE_MAP -> BEAM_NONE;
            default -> BEAM_ALL;
        };
    }

    public static int clampType(int v) {
        return v < TYPE_NONE || v > TYPE_NCM ? TYPE_PSD1 : v;
    }

    public static int clampEnd(int v) {
        return v < END_NONE || v > END_BOTH ? END_NONE : v;
    }

    public static String typeName(int type) {
        return switch (type) {
            case TYPE_NONE -> "无";
            case TYPE_PSD2 -> "PSD 2代";
            case TYPE_APG -> "APG 半高";
            case TYPE_NCM -> "南昌风格";
            case TYPE_PSD1 -> "PSD 1代";
            default -> "无";
        };
    }

    /** 是否为南昌地铁高屏蔽门样式（外部样式）。 */
    public static boolean isNcm(int type) {
        return type == TYPE_NCM;
    }

    /** 该类型是否是半高（APG）。 */
    public static boolean isHalfHeight(int type) {
        return type == TYPE_APG;
    }
}