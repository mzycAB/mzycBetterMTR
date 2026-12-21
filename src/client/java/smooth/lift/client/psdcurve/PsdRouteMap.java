package smooth.lift.client.psdcurve;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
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

    /**
     * 【1.46.1204】找不到站台时的哨兵。
     * MTR 的站台 id 是 {@code Random().nextLong()}，**可以是负数**（本存档「东延路东」两个站台就是负数），
     * 所以不能用 {@code id < 0} 判断无效，只有这个哨兵才代表「没找到」。
     */
    public static final long NO_PLATFORM = -1L;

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

    /** 查询单个位置附近（radius 格内）最近的 MTR 站台；找不到返回 {@link #NO_PLATFORM}。 */
    private static long findPlatformAt(float x, float y, float z, int radius) {
        long found = NO_PLATFORM;
        try {
            final long[] holder = new long[]{NO_PLATFORM};
            final org.mtr.mapping.holder.BlockPos bp = new org.mtr.mapping.holder.BlockPos(
                    (int) Math.floor(x), (int) Math.floor(y - 1.0E-4F), (int) Math.floor(z));
            InitClient.findClosePlatform(bp, radius, p -> holder[0] = p.getId());
            found = holder[0];
        } catch (Throwable ignored) {
        }
        return found;
    }

    /**
     * 【1.46.1204】该站台是否挂在某条「有名字的线路」上。
     *
     * <p>MTR 的线路图 / 方向牌动态贴图由 {@code RouteMapGenerator.generateRouteMap} 按线路生成：
     * 一份站台如果不在任何线路里（或者线路名为空），生成的图是 {@code null}，吊板整块空白。
     * 所以找站台时优先选「挂在线路上」的那一个 —— 岛屿站台 / 相邻股道往往有多个站台都落在同一个
     * 5 格判定范围内，先撞见哪个取决于渲染顺序，选到没挂线路的那个就表现为「有的弯曲屏蔽门吊板不显示内容」。</p>
     */
    private static boolean platformHasRoute(long platformId) {
        if (platformId == NO_PLATFORM) {
            return false;
        }
        try {
            final org.mtr.mod.client.MinecraftClientData data =
                    org.mtr.mod.client.MinecraftClientData.getInstance();
            if (data == null) {
                return false;
            }
            for (org.mtr.core.data.SimplifiedRoute route : data.simplifiedRoutes) {
                if (route != null && route.getPlatformIndex(platformId) >= 0 && !route.getName().isEmpty()) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 【修订】整条弯曲屏蔽门只认一个站台 ID（吊板内容全串同一身份），但不能拿「最先渲染的那一格」的查询结果缓存整串：
     * 原先 {@code platformIdFor(run,x,y,z)} 只按 run.id 缓存 5 秒，哪个方块实体先渲染（随玩家站位/相机距离变化）
     * 就用它那一点的坐标查站台；而一条弯曲屏蔽门/弯曲站台沿曲线延伸，直线站台数据（MTR 站台是两点直线）在弯道中段
     * 或伸出站台的部分可能超出 5 格，或者恰好先查到相邻站台。结果同一条门串有时整条吊板内容空白、站在另一端又正常。
     *
     * <p>现在解析时沿整串模块从中间向两端取样：都在 5 格内找最近站台并投票，取票数最多的站台
     * （同票保留更靠中段的候选）；若曲线整段都离直线站台超过 5 格，再用中段大半径兜底取最近站台。
     * 解析结果仍按 run.id 缓存 5 秒，但所有模块共用这一份投票结果，不再受渲染顺序/玩家站位影响。</p>
     */
    public static long platformIdFor(PsdCurveRun run, float x, float y, float z) {
        final long now = System.currentTimeMillis();
        synchronized (PLATFORM_CACHE) {
            Entry e = PLATFORM_CACHE.get(run.id);
            if (e != null && now < e.expireAt) {
                return e.platformId;
            }
        }
        final long found = resolvePlatformId(run, x, y, z);
        synchronized (PLATFORM_CACHE) {
            PLATFORM_CACHE.put(run.id, new Entry(found, now + 5000L));
        }
        return found;
    }

    private static long resolvePlatformId(PsdCurveRun run, float fallbackX, float fallbackY, float fallbackZ) {
        final List<PsdCurveRun.Module> modules = run == null ? null : run.modules;
        if (modules == null || modules.isEmpty()) {
            return findPlatformAt(fallbackX, fallbackY, fallbackZ, 5);
        }
        final int n = modules.size();
        // 取样最多 25 个模块（等距），按离中段距离从近到远排序，保证同票优先中段
        final List<Integer> indices = new ArrayList<>();
        final int samples = Math.min(25, n);
        if (samples == n) {
            for (int i = 0; i < n; i++) {
                indices.add(i);
            }
        } else {
            for (int i = 0; i < samples; i++) {
                indices.add((int) Math.round(i * (n - 1) / (double) (samples - 1)));
            }
        }
        final double center = (n - 1) * 0.5D;
        indices.sort(Comparator.comparingDouble(i -> Math.abs(i - center)));
        final Map<Long, Integer> votes = new LinkedHashMap<>();
        for (int idx : indices) {
            final PsdCurveRun.Module m = modules.get(idx);
            final long id = findPlatformAt(m.x, m.y, m.z, 5);
            if (id != NO_PLATFORM) {
                votes.merge(id, 1, Integer::sum);
            }
        }
        long best = NO_PLATFORM;
        int bestVotes = 0;
        long bestRouted = NO_PLATFORM;
        int bestRoutedVotes = 0;
        for (Map.Entry<Long, Integer> e : votes.entrySet()) {
            if (e.getValue() > bestVotes) {
                bestVotes = e.getValue();
                best = e.getKey();
            }
            // 【1.46.1204】优先选挂在线路上的站台：没挂线路的站台生成不出线路图/方向牌，吊板会一片空白
            if (e.getValue() > bestRoutedVotes && platformHasRoute(e.getKey())) {
                bestRoutedVotes = e.getValue();
                bestRouted = e.getKey();
            }
        }
        if (bestRouted != NO_PLATFORM) {
            return bestRouted;
        }
        if (best != NO_PLATFORM) {
            return best;
        }
        // 曲线偏离直线站台数据 >5 格（整串都在 5 格判定外）：中段 / 两端逐级放大半径找最近的站台
        return searchWider(modules);
    }

    /**
     * 【1.46.1204】5 格投票全军覆没时的兜底：中段与两端先按 16 格、再按 64 格找，
     * 过程中只要有「挂在线路上」的站台就直接采用（曲率大的弯曲站台中段离 MTR 直线站台数据
     * 可能远大于 5 格，直径越大越容易先撞到没挂线路的相邻站台）。
     */
    private static long searchWider(List<PsdCurveRun.Module> modules) {
        final int n = modules.size();
        final int[] anchors = {0, (n - 1) / 2, n - 1};
        long first = NO_PLATFORM;
        for (int radius : new int[]{16, 64}) {
            for (int idx : anchors) {
                final PsdCurveRun.Module m = modules.get(idx);
                final long id = findPlatformAt(m.x, m.y, m.z, radius);
                if (id == NO_PLATFORM) {
                    continue;
                }
                if (platformHasRoute(id)) {
                    return id;
                }
                if (first == NO_PLATFORM) {
                    first = id;
                }
            }
        }
        if (first != NO_PLATFORM) {
            return first;
        }
        final PsdCurveRun.Module mid = modules.get((n - 1) / 2);
        return findPlatformAt(mid.x, mid.y, mid.z, 64);
    }

    /**
     * 【修订】同 MTR RenderRouteBase：getRouteMap(platformId, false, (arrowDir & 2) == 2, aspect, transparentWhite)。
     * flip=true 时线路图方向反转（镜像）。
     */
    public static ResourceLocation routeMapTexture(long platformId, float scale, boolean transparentWhite, boolean flip) {
        if (platformId == NO_PLATFORM) {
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
        if (platformId == NO_PLATFORM) {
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
     * 【修订】同 MTR RenderRouteBase：getDirectionArrow(platformId, (arrowDir & 1) > 0, (arrowDir & 2) > 0, CENTER, true, 0.25F, aspect, -1, textColor, bg)。
     * left / right = 方向箭头朝左 / 朝右（两个都 true = 双向）。
     */
    public static ResourceLocation directionArrowTexture(long platformId, float scale, boolean transparentWhite,
                                                         boolean left, boolean right) {
        if (platformId == NO_PLATFORM) {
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
