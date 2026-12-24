package smooth.lift.client.psdcurve;

import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.renderer.MultiBufferSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;

/**
 * 【1.47.1204】弯曲屏蔽门「南昌地铁」样式（{@code PsdCurvePreset.TYPE_NCM}）的外部渲染桥。
 *
 * <p>南昌地铁高屏蔽门 / 屏蔽玻璃 / 吊板 / 站名牌 / 方向牌 / 线路图 / 线路色带全部属于
 * mzycTransit（内嵌的 nanchangmetro 内容）。本模组不编译期依赖它：运行时若检测到
 * {@code mzyctransit} 已加载，就反射调用它的
 * {@code com.nanchangmetro.client.curve.NcmCurvePsdBridge.renderModule(PoseStack, MultiBufferSource,
 * Object run, int idx, Object module, float open, float partialTick, int light, long platformId)}。</p>
 *
 * <p>桥接类自己通过反射读取 run / module 的公开字段，因此本模组不需要暴露任何额外类型。
 * 没装 mzycTransit、或桥接版本不匹配时静默跳过（该样式模块不渲染），绝不让渲染线程抛异常。</p>
 */
public final class NcmCurveCompat {

    private static final Logger LOGGER = LoggerFactory.getLogger("smoothlift-psdcurve");
    private static final String BRIDGE_CLASS = "com.nanchangmetro.client.curve.NcmCurvePsdBridge";

    private static boolean resolved;
    /** 新签名：带 partialTick（门扇按帧插值，开合才和普通屏蔽门一样顺滑）。 */
    private static Method renderMethod;
    /** 旧签名（8 参数）兜底：兼容未更新的 mzycTransit。 */
    private static Method legacyMethod;

    private NcmCurveCompat() {
    }

    private static void resolve() {
        if (resolved) {
            return;
        }
        resolved = true;
        try {
            if (!FabricLoader.getInstance().isModLoaded("mzyctransit")) {
                return;
            }
            Class<?> bridge = Class.forName(BRIDGE_CLASS);
            try {
                Method m = bridge.getMethod("renderModule",
                        PoseStack.class, MultiBufferSource.class, Object.class, int.class, Object.class,
                        float.class, float.class, int.class, long.class);
                m.setAccessible(true);
                renderMethod = m;
            } catch (NoSuchMethodException e) {
                Method m = bridge.getMethod("renderModule",
                        PoseStack.class, MultiBufferSource.class, Object.class, int.class, Object.class,
                        float.class, int.class, long.class);
                m.setAccessible(true);
                legacyMethod = m;
            }
        } catch (Throwable t) {
            renderMethod = null;
            legacyMethod = null;
            LOGGER.warn("[mzycBetterMTR] 未找到 mzycTransit 弯曲屏蔽门样式桥（{}），TYPE_NCM 模块将不渲染：{}",
                    BRIDGE_CLASS, t.toString());
        }
    }

    public static boolean available() {
        resolve();
        return renderMethod != null || legacyMethod != null;
    }

    /**
     * 画一个南昌地铁样式的模块。调用时 PoseStack 已位于模块局部坐标系：
     * 原点 = 模块底部中心，+X = 轨道切线方向，+Z = 站台侧。
     *
     * @param open       该门模块本 tick 的开度（0~1）
     * @param partialTick 当前渲染帧的 tick 插值系数（0~1），交给桥接做门扇按帧插值
     */
    public static void renderModule(PoseStack ps, MultiBufferSource buffers, Object run, int idx, Object module,
                                    float open, float partialTick, int light, long platformId) {
        resolve();
        try {
            if (renderMethod != null) {
                renderMethod.invoke(null, ps, buffers, run, idx, module, open, partialTick, light, platformId);
            } else if (legacyMethod != null) {
                legacyMethod.invoke(null, ps, buffers, run, idx, module, open, light, platformId);
            }
        } catch (Throwable t) {
            // 出错就停用桥接，避免每帧刷异常
            renderMethod = null;
            legacyMethod = null;
            LOGGER.warn("[mzycBetterMTR] 南昌地铁弯曲屏蔽门渲染失败，已停用桥接：{}", t.toString());
        }
    }
}