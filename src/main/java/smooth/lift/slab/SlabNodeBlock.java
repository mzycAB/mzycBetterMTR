package smooth.lift.slab;

import org.mtr.core.data.TransportMode;
import org.mtr.mod.block.BlockNode;

/**
 * 【1.41.11182】半砖轨道节点（从 {@code mtrSlabNode} 模组移植）。
 *
 * <p>外形和 MTR 原生轨道节点一致（同一套几何：底座板 + 两根立柱 + 顶横梁），只是整体下移 8 像素，
 * 因此放在半砖<b>上方那一格</b>时，底座正好落在半砖顶面上，看起来就是一个站在半砖上的节点。</p>
 *
 * <p>钢轨随之一起压在砖面：客户端 mixin 注入 MTR {@code RailMath#getPositionY}，
 * 给「下面是半格高的面（半砖等）」的节点叠加 -0.5，钢轨就画在 {@code 半砖顶面 + 0.0656}，
 * 等于半砖自己的轨道面。若节点下面是整块方块或空气，偏移自动归零，保持 MTR 原生高度，
 * 不会出现钢轨被埋进方块里的情况。</p>
 *
 * <p>朝向、22.5°/45° 角度、连接状态、用水桶右键，以及与轨道修改器 / 线路刷 / 信号工具的交互都不变
 * —— 因为方块本体就是 MTR 的 {@link BlockNode} 子类，MTR 内部一律用 {@code instanceof BlockNode} 判定。</p>
 */
public class SlabNodeBlock extends BlockNode {

    public SlabNodeBlock() {
        super(TransportMode.TRAIN);
    }
}
