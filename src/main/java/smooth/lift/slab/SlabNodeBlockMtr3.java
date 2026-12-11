package smooth.lift.slab;

import mtr.block.BlockNode;
import mtr.data.TransportMode;

/**
 * 【1.41.11182】半砖轨道节点 —— **MTR 3 版**（MTR 3 的节点类是 {@code mtr.block.BlockNode}，
 * 与 MTR 4 的 {@code org.mtr.mod.block.BlockNode} 毫无关系，所以必须是独立的类）。
 *
 * <p>外形、行为与 MTR 3 原生节点一致（同样的朝向 / 22.5° / 45° / 连通状态，同样的用水桶右键），
 * 只是方块模型整体下移 8 像素：放在半砖<b>上方那一格</b>时底座落在半砖顶面。</p>
 *
 * <p>钢轨高度由客户端 {@code Mtr3SlabRailMathMixin} 注入 MTR 3 的 {@code Rail#getPositionY}
 * 叠加 -0.5 得到（渲染与列车取位共用这一个出口，所以轨道、列车、人始终同高）。</p>
 */
public class SlabNodeBlockMtr3 extends BlockNode {

    public SlabNodeBlockMtr3() {
        super(TransportMode.TRAIN);
    }
}
