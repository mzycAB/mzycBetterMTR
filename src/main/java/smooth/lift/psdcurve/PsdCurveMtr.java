package smooth.lift.psdcurve;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import org.mtr.core.data.Rail;
import org.mtr.core.data.RailMath;
import org.mtr.core.tool.Vector;

/**
 * 【1.43.1204】唯一直接引用 MTR 类的桥：按两个节点查轨道（与隧道生成器同一套 {@code getRail}），
 * 并把轨道 {@code RailMath} 采样成普通坐标点。只在 MTR 存在时才会被调用。
 */
public final class PsdCurveMtr {

    private PsdCurveMtr() {
    }

    /** 点击的方块是不是 MTR 的轨道节点（含本模组的半砖节点子类）。 */
    public static boolean isRailNode(BlockState state) {
        return state != null && state.getBlock() instanceof org.mtr.mod.block.BlockNode;
    }

    /**
     * 与 MTR 隧道生成器一样，按两个节点位置查它们之间连接好的轨道。
     * 回调在 MTR 的响应线程里被调，调用方自己切回服务端主线程。
     */
    public static void lookupRail(ServerLevel level, BlockPos a, BlockPos b, ServerPlayer player,
                                  Consumer<RailHandle> callback) {
        try {
            org.mtr.mod.item.ItemNodeModifierBase.getRail(
                    new org.mtr.mapping.holder.World(level),
                    new org.mtr.mapping.holder.BlockPos(a),
                    new org.mtr.mapping.holder.BlockPos(b),
                    new org.mtr.mapping.holder.ServerPlayerEntity(player),
                    rail -> callback.accept(rail == null ? null : new RailHandle(rail)));
        } catch (Throwable t) {
            callback.accept(null);
        }
    }

    /** 一条查到的轨道：负责从点击起点那一端开始采样。 */
    public static final class RailHandle {
        private final Rail rail;

        RailHandle(Rail rail) {
            this.rail = rail;
        }

        public double length() {
            return rail.railMath.getLength();
        }

        /**
         * 沿轨道从靠近 {@code first} 节点的那一端开始，按 0.25 格间隔采出中心线点
         * （坐标已经是世界坐标，已含 +0.5 方块中心偏移），切线沿采样前进方向。
         */
        public List<PsdCurveLayout.Sample> sampleFrom(BlockPos first) {
            List<PsdCurveLayout.Sample> out = new ArrayList<>();
            final RailMath math = rail.railMath;
            final double len = math.getLength();
            if (!(len > 0.1D) || len > 20000.0D) {
                return out;
            }
            final double sx = first.getX() + 0.5D;
            final double sz = first.getZ() + 0.5D;
            Vector p0 = math.getPosition(0.0D, false);
            double d0 = Math.hypot(p0.x() - sx, p0.z() - sz);
            boolean reversed = false;
            if (d0 > 1.0D) {
                Vector p1 = math.getPosition(0.0D, true);
                double d1 = Math.hypot(p1.x() - sx, p1.z() - sz);
                if (d1 < d0) {
                    reversed = true;
                }
            }
            final int count = (int) Math.max(2L, Math.min(4000L, (long) Math.ceil(len / 0.25D) + 1L));
            for (int i = 0; i < count; i++) {
                double s = len * i / (count - 1);
                Vector v = math.getPosition(s, reversed);
                double ds = 0.2D;
                Vector va = math.getPosition(Math.max(0.0D, s - ds), reversed);
                Vector vb = math.getPosition(Math.min(len, s + ds), reversed);
                double tx = vb.x() - va.x();
                double tz = vb.z() - va.z();
                double l = Math.hypot(tx, tz);
                if (l < 1.0E-6D) {
                    tx = 0.0D;
                    tz = -1.0D;
                    l = 1.0D;
                }
                out.add(new PsdCurveLayout.Sample(v.x(), v.y(), v.z(), tx / l, tz / l));
            }
            return out;
        }
    }
}