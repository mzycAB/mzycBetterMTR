package smooth.lift.psdcurve;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;

/**
 * 【1.43.1204】弯曲屏蔽门的存档数据（存在主世界的 SavedData 里，全局一份）：
 * 预设 + 所有门串。每条门串自己记着维度。
 */
public final class PsdCurveData extends SavedData {

    private static final String DATA_NAME = "smoothlift_psd_curve";
    /** 复用同一个 Factory，避免每次碰撞形状查询都新建 Factory 对象。 */
    private static final SavedData.Factory<PsdCurveData> FACTORY =
            new SavedData.Factory<>(PsdCurveData::new, PsdCurveData::load,
                    net.minecraft.util.datafix.DataFixTypes.LEVEL);

    public PsdCurvePreset preset = new PsdCurvePreset();
    public final List<PsdCurveRun> runs = new ArrayList<>();
    public long nextId = 1L;

    public static PsdCurveData get(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(FACTORY, DATA_NAME);
    }

    public static PsdCurveData load(CompoundTag tag) {
        PsdCurveData data = new PsdCurveData();
        data.preset = PsdCurvePreset.fromTag(tag.getCompound("Preset"));
        data.nextId = Math.max(1L, tag.getLong("NextId"));
        ListTag list = tag.getList("Runs", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            try {
                data.runs.add(PsdCurveRun.fromTag(list.getCompound(i)));
            } catch (Throwable ignored) {
            }
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag) {
        tag.put("Preset", preset.toTag());
        tag.putLong("NextId", nextId);
        ListTag list = new ListTag();
        for (PsdCurveRun run : runs) {
            list.add(run.toTag());
        }
        tag.put("Runs", list);
        return tag;
    }

    public PsdCurveRun findByRail(String dimension, BlockPos nodeA, BlockPos nodeB, int side) {
        for (PsdCurveRun run : runs) {
            if (run.dimension.equals(dimension)
                    && run.nodeA.equals(nodeA) && run.nodeB.equals(nodeB)
                    && (run.side < 0 ? -1 : 1) == side) {
                return run;
            }
        }
        return null;
    }

    public PsdCurveRun findById(long id) {
        for (PsdCurveRun run : runs) {
            if (run.id == id) {
                return run;
            }
        }
        return null;
    }
}