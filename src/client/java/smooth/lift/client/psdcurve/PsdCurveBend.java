package smooth.lift.client.psdcurve;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import smooth.lift.psdcurve.PsdCurveRun;

/**
 * 【v17】弯曲屏蔽门的「真曲线」几何弯曲器（本体 3 种样式 + 南昌样式共用同一套曲线与算法）。
 *
 * <p>模块数据里的玻璃/门中心点与切线本来就是沿轨道的采样：把这些内容模块按墙面顺序连成一条
 * C1 连续的 Hermite 曲线（节点 = 模块底部中心，切线 = 模块切线；模块宽度就是弧长参数区间，
 * 首尾模块外侧用切线线性延长，保证和首尾转角/旧补缝端点对齐）。</p>
 *
 * <p>门扇（以及门洞下方的玻璃/门框）仍然按模块弦线直摆；玻璃幕墙、吊板檐口、吊板上的动态内容、
 * 色带等则把每个顶点 (x,y,z) 映射到曲线上的真实位置：x 变为沿曲线弧长位置，z 沿该处法线偏移。
 * 四边形在模块局部 x 方向按曲率自适应细分成 1~4 段再映射，所以面片本身是光滑曲线，而不是只移动四个角。</p>
 *
 * <p>【性能】不逐顶点/逐模块分配矩阵或 JOML Vector：用 ThreadLocal 复用的缓冲源与顶点包装器，
 * 模块位姿直接拆成 3 个基向量 + 原点做手算；直线段模块按切线线性映射，弯段才 Hermite 求值（二分查找）；
 * 只有真正有曲率的模块才细分。</p>
 */
final class PsdCurveBend {

    private PsdCurveBend() {
    }

    static final class Frame {
        float x, z, tx, tz;
    }

    /** 墙面内容模块中心线（只含内容模块，不含首尾转角 END；它们外侧自动切线延长）。 */
    static final class Curve {
        final float[] s;
        final float[] x;
        final float[] z;
        final float[] tx;
        final float[] tz;
        /** 每个内容模块中心对应的全局弧长（按墙面顺序累计宽度），下标 = 模块下标。 */
        final float[] moduleS;
        int count;

        Curve(int cap) {
            s = new float[cap];
            x = new float[cap];
            z = new float[cap];
            tx = new float[cap];
            tz = new float[cap];
            moduleS = new float[cap];
        }

        int size() {
            return count;
        }

        /** 在弧长参数 q 处求曲线位置与单位切线（结果写入 out，避免每个顶点分配对象）。 */
        void eval(float q, Frame out) {
            final int n = count;
            if (n <= 0) {
                out.x = 0.0F;
                out.z = 0.0F;
                out.tx = 1.0F;
                out.tz = 0.0F;
                return;
            }
            if (n == 1 || q <= s[0]) {
                final float d = q - s[0];
                out.x = x[0] + tx[0] * d;
                out.z = z[0] + tz[0] * d;
                out.tx = tx[0];
                out.tz = tz[0];
                return;
            }
            if (q >= s[n - 1]) {
                final float d = q - s[n - 1];
                out.x = x[n - 1] + tx[n - 1] * d;
                out.z = z[n - 1] + tz[n - 1] * d;
                out.tx = tx[n - 1];
                out.tz = tz[n - 1];
                return;
            }
            // 二分找所在段（长墙上每顶点线性扫节点太贵）
            int lo = 0;
            int hi = n - 1;
            while (lo + 1 < hi) {
                final int mid = (lo + hi) >>> 1;
                if (q > s[mid]) {
                    lo = mid;
                } else {
                    hi = mid;
                }
            }
            final int i = lo;
            final float d = s[i + 1] - s[i];
            if (d < 1.0E-5F) {
                out.x = x[i];
                out.z = z[i];
                out.tx = tx[i];
                out.tz = tz[i];
                return;
            }
            final float t = (q - s[i]) / d;
            final float t2 = t * t;
            final float t3 = t2 * t;
            final float h00 = 2.0F * t3 - 3.0F * t2 + 1.0F;
            final float h10 = t3 - 2.0F * t2 + t;
            final float h01 = -2.0F * t3 + 3.0F * t2;
            final float h11 = t3 - t2;
            out.x = h00 * x[i] + h10 * d * tx[i] + h01 * x[i + 1] + h11 * d * tx[i + 1];
            out.z = h00 * z[i] + h10 * d * tz[i] + h01 * z[i + 1] + h11 * d * tz[i + 1];
            final float dh00 = 6.0F * t2 - 6.0F * t;
            final float dh10 = 3.0F * t2 - 4.0F * t + 1.0F;
            final float dh01 = -6.0F * t2 + 6.0F * t;
            final float dh11 = 3.0F * t2 - 2.0F * t;
            float vx = (dh00 * x[i] + dh10 * d * tx[i] + dh01 * x[i + 1] + dh11 * d * tx[i + 1]) / d;
            float vz = (dh00 * z[i] + dh10 * d * tz[i] + dh01 * z[i + 1] + dh11 * d * tz[i + 1]) / d;
            final float len = (float) Math.sqrt(vx * vx + vz * vz);
            if (len < 1.0E-5F) {
                vx = tx[i];
                vz = tz[i];
            } else {
                vx /= len;
                vz /= len;
            }
            out.tx = vx;
            out.tz = vz;
        }
    }

    private static final Map<PsdCurveRun, Curve> CACHE = new WeakHashMap<>();

    /** 内容模块数量（末尾追加的 END 不算）。 */
    static int contentCount(PsdCurveRun run) {
        int n = run.modules.size();
        while (n > 0 && run.modules.get(n - 1).kind == PsdCurveRun.KIND_END) {
            n--;
        }
        return n;
    }

    static synchronized Curve curveFor(PsdCurveRun run) {
        Curve cached = CACHE.get(run);
        if (cached != null) {
            return cached;
        }
        final int c = contentCount(run);
        Curve curve = new Curve(c);
        float cum = 0.0F;
        for (int i = 0; i < c && i < run.modules.size(); i++) {
            PsdCurveRun.Module m = run.modules.get(i);
            final float w = Math.max(0.5F, m.width);
            curve.moduleS[i] = cum + w * 0.5F;
            cum += w;
            // 门模块已被按「左右相邻玻璃中心连线」摆成直板，不再作为曲线控制点，
            // 避免把弦线方向当成轨道切线导致吊板在门上方轻微起拱；玻璃模块才是曲线节点。
            if (m.kind == PsdCurveRun.KIND_DOOR) {
                continue;
            }
            final int k = curve.count++;
            curve.s[k] = curve.moduleS[i];
            curve.x[k] = m.x;
            curve.z[k] = m.z;
            final float tlen = (float) Math.sqrt(m.tx * m.tx + m.tz * m.tz);
            if (tlen > 1.0E-5F) {
                curve.tx[k] = m.tx / tlen;
                curve.tz[k] = m.tz / tlen;
            } else {
                curve.tx[k] = 1.0F;
                curve.tz[k] = 0.0F;
            }
        }
        CACHE.put(run, curve);
        return curve;
    }

    /**
     * 为某个内容模块包一层弯曲 VertexConsumer；非内容模块或玻璃节点不足 2 个时返回原 buffers。
     * 必须在 renderer 已经把 PoseStack 摆到模块位姿（原点=模块底部中心，+X=切线，+Z=站台侧）之后调用。
     * 返回的缓冲源是 ThreadLocal 复用的，只能在当前 drawModule 调用期间使用。
     */
    static MultiBufferSource wrap(MultiBufferSource delegate, PsdCurveRun run, Curve curve, int idx,
                                  PsdCurveRun.Module m, PoseStack ps) {
        final int c = contentCount(run);
        if (delegate == null || curve == null || idx < 0 || idx >= c
                || idx >= curve.moduleS.length || curve.size() < 2) {
            return delegate;
        }
        final Scratch scratch = SCRATCH.get();
        scratch.prepare(delegate, curve, curve.moduleS[idx], m.x, m.z, m.tx, m.tz,
                Math.max(0.5F, m.width), ps);
        return scratch;
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** 复用的模块位姿 + 曲线参数上下文（无每帧分配）。 */
    private static final class Context {
        Curve curve;
        float centerS, modX, modZ, mtx, mtz;
        // 模块位姿：相机空间原点 + 3 个正交基向量（列向量，列主序矩阵手算）
        float ox, oy, oz;
        float ux, uy, uz; // local +X
        float vx, vy, vz; // local +Y
        float wx, wy, wz; // local +Z
        // 曲率：segPerUnit 控制细分；straight 时直接用模块中心帧线性映射
        float segPerUnit = 1.0F;
        boolean straight = true;
        float midX, midZ, midTx, midTz;
        final Frame f0 = new Frame();
        final Frame fm = new Frame();
        final Frame f1 = new Frame();
    }

    private static final class Scratch implements MultiBufferSource {
        final Context ctx = new Context();
        final CurvedConsumer consumer = new CurvedConsumer();
        MultiBufferSource delegate;

        void prepare(MultiBufferSource delegate, Curve curve, float centerS, float modX, float modZ,
                     float rawTx, float rawTz, float width, PoseStack ps) {
            this.delegate = delegate;
            final Context c = ctx;
            c.curve = curve;
            c.centerS = centerS;
            c.modX = modX;
            c.modZ = modZ;
            final float tl = (float) Math.sqrt(rawTx * rawTx + rawTz * rawTz);
            if (tl > 1.0E-5F) {
                c.mtx = rawTx / tl;
                c.mtz = rawTz / tl;
            } else {
                c.mtx = 1.0F;
                c.mtz = 0.0F;
            }
            final Matrix4f mat = ps.last().pose();
            c.ox = mat.m30();
            c.oy = mat.m31();
            c.oz = mat.m32();
            c.ux = mat.m00();
            c.uy = mat.m01();
            c.uz = mat.m02();
            c.vx = mat.m10();
            c.vy = mat.m11();
            c.vz = mat.m12();
            c.wx = mat.m20();
            c.wy = mat.m21();
            c.wz = mat.m22();

            final float half = width * 0.5F;
            curve.eval(centerS - half, c.f0);
            curve.eval(centerS, c.fm);
            curve.eval(centerS + half, c.f1);
            c.midX = c.fm.x;
            c.midZ = c.fm.z;
            c.midTx = c.fm.tx;
            c.midTz = c.fm.tz;
            final float dev = (float) Math.hypot(c.fm.x - (c.f0.x + c.f1.x) * 0.5F,
                    c.fm.z - (c.f0.z + c.f1.z) * 0.5F);
            final float turn = 1.0F - (c.f0.tx * c.f1.tx + c.f0.tz * c.f1.tz);
            if (turn < 1.0E-5F && dev < 0.002F) {
                c.straight = true;
                c.segPerUnit = 1.0F;
            } else {
                c.straight = false;
                final int seg;
                if (dev < 0.004F && turn < 0.01F) {
                    seg = 2;
                } else if (dev < 0.012F && turn < 0.04F) {
                    seg = 3;
                } else {
                    seg = 4;
                }
                c.segPerUnit = seg / width;
            }
            consumer.ctx = c;
        }

        @Override
        public VertexConsumer getBuffer(RenderType type) {
            final CurvedConsumer cc = consumer;
            final VertexConsumer buf = delegate.getBuffer(type);
            if (cc.out != buf) {
                cc.out = buf;
            }
            cc.qn = 0;
            return cc;
        }
    }

    private static final class CurvedConsumer implements VertexConsumer {
        VertexConsumer out;
        Context ctx;
        final Frame frame = new Frame();

        // 当前正在收集的顶点（已经逆变换为模块局部坐标、局部朝向）
        private double px, py, pz;
        private float pnx, pny, pnz;
        private float pu, pv;
        private int pr = 255, pg = 255, pb = 255, pa = 255;
        private int poU, poV;
        private int plU = 0xF000F0, plV = 0xF000F0;

        // 四边形 4 个顶点（复用）
        private final double[] qx = new double[4];
        private final double[] qy = new double[4];
        private final double[] qz = new double[4];
        private final float[] qnx = new float[4];
        private final float[] qny = new float[4];
        private final float[] qnz = new float[4];
        private final float[] qu = new float[4];
        private final float[] qv = new float[4];
        private final int[] qr = new int[4], qg = new int[4], qb = new int[4], qa = new int[4];
        private final int[] qoU = new int[4], qoV = new int[4], qlU = new int[4], qlV = new int[4];
        int qn;

        @Override
        public VertexConsumer vertex(Matrix4f mat, float x, float y, float z) {
            // 直接手算矩阵变换（避免 VertexConsumer 默认实现每个顶点 new Vector4f）
            final float cx = mat.m00() * x + mat.m10() * y + mat.m20() * z + mat.m30();
            final float cy = mat.m01() * x + mat.m11() * y + mat.m21() * z + mat.m31();
            final float cz = mat.m02() * x + mat.m12() * y + mat.m22() * z + mat.m32();
            final Context c = ctx;
            final float dx = cx - c.ox, dy = cy - c.oy, dz = cz - c.oz;
            px = c.ux * dx + c.uy * dy + c.uz * dz;
            py = c.vx * dx + c.vy * dy + c.vz * dz;
            pz = c.wx * dx + c.wy * dy + c.wz * dz;
            return this;
        }

        @Override
        public VertexConsumer vertex(double x, double y, double z) {
            final Context c = ctx;
            final double dx = x - c.ox, dy = y - c.oy, dz = z - c.oz;
            px = c.ux * dx + c.uy * dy + c.uz * dz;
            py = c.vx * dx + c.vy * dy + c.vz * dz;
            pz = c.wx * dx + c.wy * dy + c.wz * dz;
            return this;
        }

        @Override
        public VertexConsumer color(int r, int g, int b, int a) {
            pr = r;
            pg = g;
            pb = b;
            pa = a;
            return this;
        }

        @Override
        public VertexConsumer uv(float u, float v) {
            pu = u;
            pv = v;
            return this;
        }

        @Override
        public VertexConsumer overlayCoords(int u, int v) {
            poU = u;
            poV = v;
            return this;
        }

        @Override
        public VertexConsumer uv2(int u, int v) {
            plU = u;
            plV = v;
            return this;
        }

        @Override
        public VertexConsumer normal(Matrix3f mat, float x, float y, float z) {
            final float nx = mat.m00() * x + mat.m10() * y + mat.m20() * z;
            final float ny = mat.m01() * x + mat.m11() * y + mat.m21() * z;
            final float nz = mat.m02() * x + mat.m12() * y + mat.m22() * z;
            final Context c = ctx;
            pnx = c.ux * nx + c.uy * ny + c.uz * nz;
            pny = c.vx * nx + c.vy * ny + c.vz * nz;
            pnz = c.wx * nx + c.wy * ny + c.wz * nz;
            return this;
        }

        @Override
        public VertexConsumer normal(float x, float y, float z) {
            final Context c = ctx;
            pnx = c.ux * x + c.uy * y + c.uz * z;
            pny = c.vx * x + c.vy * y + c.vz * z;
            pnz = c.wx * x + c.wy * y + c.wz * z;
            return this;
        }

        @Override
        public void defaultColor(int r, int g, int b, int a) {
        }

        @Override
        public void unsetDefaultColor() {
        }

        @Override
        public void endVertex() {
            if (qn < 4) {
                qx[qn] = px;
                qy[qn] = py;
                qz[qn] = pz;
                qnx[qn] = pnx;
                qny[qn] = pny;
                qnz[qn] = pnz;
                qu[qn] = pu;
                qv[qn] = pv;
                qr[qn] = pr;
                qg[qn] = pg;
                qb[qn] = pb;
                qa[qn] = pa;
                qoU[qn] = poU;
                qoV[qn] = poV;
                qlU[qn] = plU;
                qlV[qn] = plV;
                qn++;
            }
            if (qn >= 4) {
                emitQuad();
                qn = 0;
            }
        }

        private void emitQuad() {
            double minX = qx[0], maxX = qx[0];
            for (int i = 1; i < 4; i++) {
                if (qx[i] < minX) minX = qx[i];
                if (qx[i] > maxX) maxX = qx[i];
            }
            final double spanX = maxX - minX;
            final Context c = ctx;
            final int segs;
            if (spanX < 0.02D || c.straight) {
                segs = 1;
            } else {
                segs = Math.max(1, Math.min(4, (int) Math.ceil(spanX * c.segPerUnit - 1.0E-4D)));
            }
            if (segs <= 1) {
                for (int i = 0; i < 4; i++) {
                    emitVertex(qx[i], qy[i], qz[i], qnx[i], qny[i], qnz[i],
                            qu[i], qv[i], qr[i], qg[i], qb[i], qa[i], qoU[i], qoV[i], qlU[i], qlV[i]);
                }
                return;
            }
            final double dux = Math.abs(qx[1] - qx[0]) + Math.abs(qx[2] - qx[3]);
            final double dtv = Math.abs(qx[3] - qx[0]) + Math.abs(qx[2] - qx[1]);
            if (dux >= dtv) {
                for (int s = 0; s < segs; s++) {
                    final double a = s / (double) segs;
                    final double b = (s + 1) / (double) segs;
                    emitLerped(0, 1, a);
                    emitLerped(0, 1, b);
                    emitLerped(3, 2, b);
                    emitLerped(3, 2, a);
                }
            } else {
                for (int s = 0; s < segs; s++) {
                    final double a = s / (double) segs;
                    final double b = (s + 1) / (double) segs;
                    emitLerped(0, 3, a);
                    emitLerped(1, 2, a);
                    emitLerped(1, 2, b);
                    emitLerped(0, 3, b);
                }
            }
        }

        /** 在四边形两顶点 i0→i1 之间按 f 线性插值全部属性并立即弯曲输出。 */
        private void emitLerped(int i0, int i1, double f) {
            final double g = 1.0D - f;
            final double lx = qx[i0] * g + qx[i1] * f;
            final double ly = qy[i0] * g + qy[i1] * f;
            final double lz = qz[i0] * g + qz[i1] * f;
            float nx = (float) (qnx[i0] * g + qnx[i1] * f);
            float ny = (float) (qny[i0] * g + qny[i1] * f);
            float nz = (float) (qnz[i0] * g + qnz[i1] * f);
            final float nlen = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (nlen > 1.0E-5F) {
                nx /= nlen;
                ny /= nlen;
                nz /= nlen;
            }
            final float u = (float) (qu[i0] * g + qu[i1] * f);
            final float v = (float) (qv[i0] * g + qv[i1] * f);
            final int r = (int) Math.round(qr[i0] * g + qr[i1] * f);
            final int gg = (int) Math.round(qg[i0] * g + qg[i1] * f);
            final int b = (int) Math.round(qb[i0] * g + qb[i1] * f);
            final int a = (int) Math.round(qa[i0] * g + qa[i1] * f);
            final int lU = (int) Math.round(qlU[i0] * g + qlU[i1] * f);
            final int lV = (int) Math.round(qlV[i0] * g + qlV[i1] * f);
            emitVertex(lx, ly, lz, nx, ny, nz, u, v, r, gg, b, a,
                    qoU[i0], qoV[i0], lU, lV);
        }

        private void emitVertex(double lx, double ly, double lz,
                                float nx, float ny, float nz, float u, float v,
                                int r, int g, int b, int a, int oU, int oV, int lU, int lV) {
            final Context c = ctx;
            final float fx, fz, ftx, ftz;
            if (c.straight) {
                // 直线段：模块中心帧沿切线线性延伸，不必每顶点求 Hermite
                fx = c.midX + c.midTx * (float) lx;
                fz = c.midZ + c.midTz * (float) lx;
                ftx = c.midTx;
                ftz = c.midTz;
            } else {
                final float s = c.centerS + (float) lx;
                c.curve.eval(s, frame);
                fx = frame.x;
                fz = frame.z;
                ftx = frame.tx;
                ftz = frame.tz;
            }
            final float fnx = -ftz, fnz = ftx;
            final float dx = (fx - c.modX) + fnx * (float) lz;
            final float dz = (fz - c.modZ) + fnz * (float) lz;
            final double bx = dx * c.mtx + dz * c.mtz;
            final double bz = dx * (-c.mtz) + dz * c.mtx;
            // 世界法线按曲线该处的切线/法线旋转，再换回模块局部轴
            final double wnx = nx * ftx + nz * fnx;
            final double wnz = nx * ftz + nz * fnz;
            final double bnx = wnx * c.mtx + wnz * c.mtz;
            final double bnz = wnx * (-c.mtz) + wnz * c.mtx;
            final float lyf = (float) ly;
            final float bxF = (float) bx, bzF = (float) bz;
            final float cx = c.ox + bxF * c.ux + lyf * c.vx + bzF * c.wx;
            final float cy = c.oy + bxF * c.uy + lyf * c.vy + bzF * c.wy;
            final float cz = c.oz + bxF * c.uz + lyf * c.vz + bzF * c.wz;
            final float bnxF = (float) bnx, bnzF = (float) bnz;
            float cnx = bnxF * c.ux + ny * c.vx + bnzF * c.wx;
            float cny = bnxF * c.uy + ny * c.vy + bnzF * c.wy;
            float cnz = bnxF * c.uz + ny * c.vz + bnzF * c.wz;
            final float nlen = (float) Math.sqrt(cnx * cnx + cny * cny + cnz * cnz);
            if (nlen > 1.0E-5F) {
                cnx /= nlen;
                cny /= nlen;
                cnz /= nlen;
            }
            out.vertex(cx, cy, cz).color(r, g, b, a).uv(u, v)
                    .overlayCoords(oU, oV).uv2(lU, lV).normal(cnx, cny, cnz).endVertex();
        }
    }
}