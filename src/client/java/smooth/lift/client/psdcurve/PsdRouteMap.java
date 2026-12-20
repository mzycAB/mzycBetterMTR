package smooth.lift.client.psdcurve;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;
import org.mtr.mod.InitClient;
import org.mtr.mod.client.DynamicTextureCache;
import org.mtr.mod.data.IGui;
import smooth.lift.psdcurve.PsdCurveRun;

/**
 * 【1.43.1204】读取 MTR 原生线路图动态贴图：
 * - 非 APG：给弯曲屏蔽门吊板（psd_top）的连续檐口贴透明底线路图 / 方向牌；
 * - APG 半高：给玻璃正面顶部 1/4 格贴白底不透明的线路图 / 方向牌（同 MTR RenderAPGGlass）。
 * 通过 MTR 的 findClosePlatform 找附近站台，再用 DynamicTextureCache.getRouteMap / getDirectionArrow 拿动态贴图。
 */
public final class PsdRouteMap {

    private static final class Entry {
        final long platformId;
        final long expireAt;

        Entry(long platformId, long expireAt) {
            this.platformId = platformId;
            this.expireAt = expireAt;
        }
    }

    private static final Map<Long, Entry> PLATFORM_CACHE = new HashMap<>();

    private PsdRouteMap() {
    }

    public static void clear() {
        synchronized (PLATFORM_CACHE) {
            PLATFORM_CACHE.clear();
        }
    }

    /** 找这条弯曲屏蔽门附近的 MTR 站台 ID（缓存 5 秒）。 */
    public static long platformIdFor(PsdCurveRun run, float x, float y, float z) {
        final long now = System.currentTimeMillis();
        synchronized (PLATFORM_CACHE) {
            Entry e = PLATFORM_CACHE.get(run.id);
            if (e != null && now < e.expireAt) {
                return e.platformId;
            }
        }
        long found = -1L;
        try {
            final long[] holder = new long[]{-1L};
            final org.mtr.mapping.holder.BlockPos bp = new org.mtr.mapping.holder.BlockPos(
                    (int) Math.floor(x), (int) Math.floor(y - 1.0E-4F), (int) Math.floor(z));
            InitClient.findClosePlatform(bp, 5, p -> holder[0] = p.getId());
            found = holder[0];
        } catch (Throwable ignored) {
        }
        synchronized (PLATFORM_CACHE) {
            PLATFORM_CACHE.put(run.id, new Entry(found, now + 5000L));
        }
        return found;
    }

    /**
     * 取 MTR 动态线路图贴图（scale 与板面宽高比对应）。
     * transparentWhite=false → 白底不透明（APG 半高信息板同 RenderAPGGlass）；true → 透明底（PSD 吊板，叠在 psd_top 上）。
     */
    public static ResourceLocation routeMapTexture(long platformId, float scale, boolean transparentWhite) {
        return routeMapTexture(platformId, scale, transparentWhite, false);
    }

    /**
     * 【修订】同 MTR RenderRouteBase：getRouteMap(platformId, false, (arrowDir & 2) == 2, aspect, transparentWhite)。
     * flip=true 时线路图方向反转（镜像）。
     */
    public static ResourceLocation routeMapTexture(long platformId, float scale, boolean transparentWhite, boolean flip) {
        if (platformId < 0L) {
            return null;
        }
        try {
            if (DynamicTextureCache.instance == null) {
                return null;
            }
            DynamicTextureCache.DynamicResource res =
                    DynamicTextureCache.instance.getRouteMap(platformId, false, flip, scale, transparentWhite);
            if (res == null || res.identifier == null) {
                return null;
            }
            return res.identifier.data;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 取 MTR 原生屏蔽门吊板「线路色带」动态贴图（RenderPSDTop 的 getColorStrip）。 */
    public static ResourceLocation colorStripTexture(long platformId) {
        if (platformId < 0L) {
            return null;
        }
        try {
            if (DynamicTextureCache.instance == null) {
                return null;
            }
            DynamicTextureCache.DynamicResource res = DynamicTextureCache.instance.getColorStrip(platformId);
            if (res == null || res.identifier == null) {
                return null;
            }
            return res.identifier.data;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 取 MTR 原生屏蔽门吊板「方向箭头 / 往XX站」动态贴图（参数同 RenderRouteBase ARROW 分支）。
     * transparentWhite=true → 透明底（PSD 吊板）；false → 白底不透明（APG 半高信息板，最后一个颜色参数传 0）。
     */
    public static ResourceLocation directionArrowTexture(long platformId, float scale, boolean transparentWhite) {
        return directionArrowTexture(platformId, scale, transparentWhite, false, false);
    }

    /**
     * 【修订】同 MTR RenderRouteBase：getDirectionArrow(platformId, (arrowDir & 1) > 0, (arrowDir & 2) > 0, CENTER, true, 0.25F, aspect, -1, textColor, bg)。
     * left / right = 方向箭头朝左 / 朝右（两个都 true = 双向）。
     */
    public static ResourceLocation directionArrowTexture(long platformId, float scale, boolean transparentWhite,
                                                         boolean left, boolean right) {
        if (platformId < 0L) {
            return null;
        }
        try {
            if (DynamicTextureCache.instance == null) {
                return null;
            }
            DynamicTextureCache.DynamicResource res = DynamicTextureCache.instance.getDirectionArrow(
                    platformId, left, right, IGui.HorizontalAlignment.CENTER, true,
                    0.25F, scale, -1, 0xFF000000, transparentWhite ? -1 : 0);
            if (res == null || res.identifier == null) {
                return null;
            }
            return res.identifier.data;
        } catch (Throwable ignored) {
            return null;
        }
    }
}