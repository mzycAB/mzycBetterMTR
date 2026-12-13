package smooth.lift.client.slab;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.mtr.client.MinecraftClientData;

/**
 * 【1.41.1211a】MTR 客户端「轨道集合」的容错访问层 —— 修掉 1.21.1 铁轨闪烁。
 *
 * <h2>★ 事故：铁轨每秒闪 20 次（2026-12-12 日志实证）</h2>
 * <pre>
 * [rails] Scheduled draw failed; further failures of this draw are silenced
 * java.lang.NoSuchFieldError: Class org.mtr.client.MinecraftClientData does not have
 *   member field 'org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectArrayMap railWrapperList'
 *   at smooth.lift.client.slab.SlabRailOffsets.resolveAll(SlabRailOffsets.java:112)
 *   at org.mtr.render.RenderRails.handler$dek000$smooth_lift$mbm$resolveSlabRailOffsets
 *   at org.mtr.render.RenderRails.render(RenderRails.java)
 * </pre>
 * <p>模组是按官方 {@code mtr-4.1.0-mojmap.jar} 编译的，那个 jar 里 {@code MinecraftClientData}
 * 确实有 {@code Object2ObjectArrayMap&lt;String, RailWrapper&gt; railWrapperList}。但实际装的是
 * 第三方分支 {@code 4.1.0-beta-2.yanyang.23}，JVM 解析字段时<b>名字和类型一起匹配</b>，
 * 类型一变（哪怕名字还在）就抛 {@code NoSuchFieldError}，名字被改掉更不用说。</p>
 *
 * <p>所以这里彻底不写死字段类型：先按若干候选名找字段，再把值当 {@code java.util.Map} /
 * {@code Iterable} 用；候选名都不中，就<b>按形状探测</b>——扫一遍
 * {@code MinecraftClientData} 的字段，谁的值里装的是 {@code Rail} / {@code RailWrapper} 就用谁。</p>
 *
 * <p>整条链路上任何一次反射失败都只是「拿不到」：调用方会把偏移当 0 处理，也就是回到
 * MTR 原生轨道高度，<b>绝不再让异常冒进 {@code RenderRails.render}</b>。</p>
 */
public final class SlabRailAccess {

    /** 候选字段名：官方 4.1 的叫第一个，后面是各分支可能改成的名字。 */
    private static final String[] COLLECTION_FIELDS = {
            "railWrapperList",
            "railWrapperMap",
            "railWrappers",
            "railMap",
            "rails",
            "positionsToRail"
    };

    /** {@code org.mtr.core.data.Rail} 上指向 {@code RailMath} 的成员（字段优先，其次 getter）。 */
    private static final String RAIL_MATH_FIELD = "railMath";
    private static final String RAIL_MATH_GETTER = "getRailMath";

    /** {@code MinecraftClientData.RailWrapper} 上取 {@code Rail} 的方法。 */
    private static final String GET_RAIL = "getRail";

    private static final String RAIL_CLASS = "org.mtr.core.data.Rail";

    private static final Map<Class<?>, Field> RAIL_MATH_FIELD_CACHE = new ConcurrentHashMap<>();
    private static final Map<Class<?>, Method> RAIL_MATH_GETTER_CACHE = new ConcurrentHashMap<>();
    private static final Map<Class<?>, Method> GET_RAIL_CACHE = new ConcurrentHashMap<>();

    private static Field collectionField;
    private static String collectionFieldName;

    private SlabRailAccess() {
    }

    /** 实际接上的字段名（诊断用）。 */
    public static String collectionFieldName() {
        return collectionFieldName == null ? "（未接入）" : collectionFieldName;
    }

    /**
     * 取当前客户端已知的全部轨道条目（可能是 {@code Rail}，也可能是 {@code RailWrapper}）。
     *
     * @return 条目快照；<b>null 表示「拿不到集合」</b>（与「集合是空的」区分开，调用方要分别处理）
     */
    public static List<Object> snapshot(MinecraftClientData data) {
        if (data == null) {
            return null;
        }
        final Field field = collectionField(data);
        if (field == null) {
            return null;
        }
        try {
            final Object value = field.get(data);
            if (value instanceof Map<?, ?> map) {
                // ★ 复制一份再遍历：MTR 的客户端数据可能在别的线程增删，直接 forEach 会
                //   ConcurrentModificationException —— 那也是会冒进渲染线程的。
                return new ArrayList<>(map.values());
            }
            if (value instanceof Iterable<?> iterable) {
                final List<Object> list = new ArrayList<>();
                for (Object element : iterable) {
                    list.add(element);
                }
                return list;
            }
        } catch (Throwable ignored) {
        }
        // 字段在、但这会儿还没填内容（刚进世界 / 数据还没同步）：当成空集合，下一 tick 再试。
        return Collections.emptyList();
    }

    /** 条目 → {@code Rail}：本身就是 Rail 就直接用，是包装类就调 {@code getRail()}。 */
    public static Object railOf(Object entry) {
        if (entry == null) {
            return null;
        }
        final Class<?> type = entry.getClass();
        if (RAIL_CLASS.equals(type.getName())) {
            return entry;
        }
        Method getter = GET_RAIL_CACHE.get(type);
        if (getter == null) {
            getter = findMethod(type, GET_RAIL);
            if (getter == null) {
                return null;
            }
            GET_RAIL_CACHE.put(type, getter);
        }
        try {
            return getter.invoke(entry);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** {@code Rail} → {@code RailMath}：字段优先，其次 {@code getRailMath()}。 */
    public static Object railMathOf(Object rail) {
        if (rail == null) {
            return null;
        }
        final Class<?> type = rail.getClass();
        Field field = RAIL_MATH_FIELD_CACHE.get(type);
        if (field == null) {
            field = findField(type, RAIL_MATH_FIELD);
            if (field != null) {
                RAIL_MATH_FIELD_CACHE.put(type, field);
            }
        }
        if (field != null) {
            try {
                return field.get(rail);
            } catch (Throwable ignored) {
            }
        }
        Method getter = RAIL_MATH_GETTER_CACHE.get(type);
        if (getter == null) {
            getter = findMethod(type, RAIL_MATH_GETTER);
            if (getter != null) {
                RAIL_MATH_GETTER_CACHE.put(type, getter);
            }
        }
        if (getter != null) {
            try {
                return getter.invoke(rail);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Field collectionField(MinecraftClientData data) {
        if (collectionField != null) {
            return collectionField;
        }
        final Class<?> type = data.getClass();
        for (String name : COLLECTION_FIELDS) {
            final Field field = findField(type, name);
            if (field != null && isCollectionType(field.getType())) {
                collectionField = field;
                collectionFieldName = name;
                return field;
            }
        }
        // 名字全不中 ⇒ 按形状探测。这里不缓存「找不到」，因为探测需要集合里已有元素：
        // 世界刚进、轨道还没同步过来时扫不到，之后再进来一条就能认出字段了。
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (!isCollectionType(field.getType())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    final Object first = firstElement(field.get(data));
                    if (isRailLike(first)) {
                        collectionField = field;
                        collectionFieldName = current.getSimpleName() + "#" + field.getName() + "（按形状探测）";
                        return field;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static boolean isCollectionType(Class<?> type) {
        return Map.class.isAssignableFrom(type) || Iterable.class.isAssignableFrom(type);
    }

    private static Object firstElement(Object value) {
        try {
            if (value instanceof Map<?, ?> map) {
                final Iterator<?> iterator = map.values().iterator();
                return iterator.hasNext() ? iterator.next() : null;
            }
            if (value instanceof Iterable<?> iterable) {
                final Iterator<?> iterator = iterable.iterator();
                return iterator.hasNext() ? iterator.next() : null;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isRailLike(Object value) {
        if (value == null) {
            return false;
        }
        final String name = value.getClass().getName();
        return RAIL_CLASS.equals(name) || name.endsWith("$RailWrapper");
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                final Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (Throwable ignored) {
                // 继续往上找父类
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> type, String name) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                final Method method = current.getDeclaredMethod(name);
                method.setAccessible(true);
                return method;
            } catch (Throwable ignored) {
                // 继续往上找父类
            }
        }
        return null;
    }

    /** 诊断用：没有接上任何集合时给出候选名，方便下次日志直接看出是哪一个。 */
    public static List<String> candidates() {
        return Collections.unmodifiableList(java.util.Arrays.asList(COLLECTION_FIELDS));
    }
}
