package smooth.lift.client.slab;

/**
 * 【1.41.11182】由 {@link smooth.lift.client.mixin.slab.SlabRailMathMixin} 实现在 MTR 的
 * {@code RailMath} 上，用于给某一段轨道整体叠加一个竖向偏移（半砖节点用 -0.5）。
 *
 * <p>移植自 {@code mtrSlabNode} 的同名接口，方法前缀从 {@code mtrslab$} 改成 {@code mbm$}，
 * 避免和其他模组（尤其是旧模组同时安装时）在同一个类上撞成员名。</p>
 */
public interface SlabRailMath {

    /**
     * 设置这一段轨道两端的竖向偏移。偏移量沿轨道线性插值，所以半砖节点和普通节点相连时
     * 会得到一段 0.5 格的缓坡，而不是突然错开。
     *
     * @param startOffset 靠 {@code RailMath} 起点（坐标较小的节点）一侧的偏移
     * @param endOffset   靠另一侧的偏移
     * @param epoch       解析时的编号，用于避免每帧重复解析
     */
    void mbm$setOffsets(double startOffset, double endOffset, long epoch);

    /** 上次解析时的编号；与当前编号相同说明这一段已经处理过了。 */
    long mbm$epoch();
}
