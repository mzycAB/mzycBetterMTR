package smooth.lift.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractSoundInstance;
import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.resources.sounds.TickableSoundInstance;
import net.minecraft.client.sounds.ChannelAccess;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.sounds.WeighedSoundEvents;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.openal.AL10;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import smooth.lift.EscalatorSpeedData;
import smooth.lift.EscalatorSpeedManager;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 【1.42】MTR 直梯（Lift）开关门提示音：关门连播 {@value EscalatorSpeedData#LIFT_HELP_CLOSE_REPEATS} 次
 * liftmusic.ogg、开门连播 {@value EscalatorSpeedData#LIFT_HELP_OPEN_REPEATS} 次。
 *
 * <p><b>【1.52】「2 次 / 4 次」只对**内置素材**成立</b>：竖井列上（或维度默认）换成玩家自己导入的
 * ogg 之后**只播一次**（用户点名）。理由与既有的「自定义素材按原速播」同源 —— 2 次 / 4 次那套节奏
 * 是照着 0.86 秒的内置 liftmusic 定的，玩家素材多长不可知，连播只会串成一团。
 *
 * <p><b>怎么知道「门在关」还是「门在开」</b>：不看 MTR 自己的任何布尔量（两个版本的名字不一样），
 * 只看**门开合程度的变化方向** —— {@link MtrLiftAccess.LiftView#doorFraction()} 从「全开」（1.0）
 * 掉下来 = 开始关门；从「全关」（0.0）涨上去 = 开始开门。
 * 两个跳变点都是**单 tick 内可观测**的（服务端把 doorValue / stoppingCoolDown 都同步给了客户端，
 * MTR4 的 {@code RenderLifts} 自己就是靠 {@code getDoorValue()} 画门的），所以不会漏。
 *
 * <p><b>只对「离玩家最近的那条直梯」发声</b>：与 {@link EscalatorChimePlayer} 沿用同一个约定 ——
 * 玩家周围同时有好几条直梯时，只让最近那条的开关门声发声，否则几路门声叠在一起就分不出方向了。
 * 但我们**仍然记录所有直梯**的门值（{@link #lastDoor}），这样「最近的那条」换成另一条时
 * 不会因为「第一次看到它」而误触发一次 —— 只有真正发生跳变才响。
 *
 * <p><b>连播节奏是固定的</b>（用户选定）：不管门运动用多久，按
 * {@link EscalatorSpeedData#LIFT_HELP_INTERVAL_SECONDS} / 倍速 的间隔连播完就停，
 * 不跟着门运动时长伸缩。所以「关门 4 下」永远是 4 下，只是快慢不同。
 *
 * <p><b>倍速</b>直接写进 {@code SoundInstance.pitch}，而原版
 * {@code SoundEngine.calculatePitch} 把 pitch **硬夹在 [0.5, 2.0]**，所以
 * {@link EscalatorSpeedData#LIFT_HELP_SPEED_MIN}~{@link EscalatorSpeedData#LIFT_HELP_SPEED_MAX}
 * 就是能真正生效的全部区间 —— 指令参数类型已经夹住了，这里不再夹第二次。
 *
 * <p><b>【1.43】音量</b>由 {@code /lifthelploud}（1~1000）设置，在距离增益之上再乘一个
 * 「音量百分比 / 100」（100 → 1.0 = 原始音量、1000 → 10×、1 → 0.01）。
 * {@link #volumeFactor} 与倍速一样**逐 tick 现算**（带同一份代次缓存），所以指令改完下一个 tick 就生效。
 *
 * <p><b>音量 &gt; 100 需要成对做两件事</b>（只做一件仍然最多 1.0×，1.20 在扶梯那边真踩过）：
 * <ol>
 *   <li>{@link LiftMusicInstance} 实现 {@link GainManagedSound} —— 让
 *       {@code SoundEngineVolumeMixin} 把该实例的 {@code calculateVolume} 上限从原版的 1.0
 *       抬到 {@link EscalatorAudioPlayer#MAX_GAIN}（= 10×）；</li>
 *   <li>开播时把该 OpenAL 源的 {@code AL_MAX_GAIN} 也抬到同一个值 —— 否则 OpenAL 自己
 *       还会把有效增益压回 1.0×（见 {@link #play}）。</li>
 * </ol>
 * 音量在 {@code play()} **之前**就摆进实例，所以开播当刻就是正确音量（既不炸一下，也没有开头空白）。
 *
 * <p>入口由 {@code SmoothLiftClient} 注册：{@link #onClientTick(Minecraft)}、{@link #onDisconnect()}。
 * 诊断日志前缀 {@code [SmoothLift/LiftChime]}：只在「真的响了一下」和「开关被关掉」时各打一条。
 *
 * <h2>【1.44】准备移动提示音：{@code up.ogg} / {@code down.ogg}（各一次）</h2>
 *
 * 需求原话：「扶梯准备向上移动时播放一次 up.ogg / 扶梯准备向下移动时播放一次 down.ogg；
 * 准备移动是指类似于玩家在 2 楼，按下 z 选择 3 楼时就是准备向上了」。
 *
 * <p><b>触发判据</b>：{@link MtrLiftAccess.LiftView#move()} 发生
 * <b>{@code NONE → UP/DOWN}</b>（或反向）的跳变。两版 MTR 的方向都是**每 tick 从待办指令重算**
 * 出来的（MTR3 在 {@code tick} 的 lambda 里、MTR4 在 {@code getDirection()} 里，
 * 都对着字节码核过）：只要还有目标楼层就一直是 UP/DOWN，空闲才是 NONE。
 * 所以「按下目标楼层 → 下一 tick 方向变成 UP」正好就是用户说的「准备向上」，
 * 而且**移动全程方向不变**，途中经过楼层不会重复触发（一个方向只响一次）。
 *
 * <p><b>与开关门提示音互不干扰</b>：这个是一次性音效，检测到就**立刻放**，
 * 不占用 {@link #playsLeft} 那条连播排期 —— 否则「关门连播 4 下」会被紧接着的
 * 「准备上行」打断（两者在时间上本来就是挨着的：关门 → 起步）。
 *
 * <p><b>受同一套开关管</b>：开关沿用 {@code /lifthelp}、音量沿用 {@code /lifthelploud}、
 * 音高沿用倍速（{@code /lifthelpspeed}，【1.15】已删除该指令 ⇒ 新档恒为 1.0 = 原样）。
 * 这样不必为它再加一条指令，
 * 而用户仍然能一键静音。可闻距离与开关门提示音同为 {@link #RANGE_DEFAULT}。
 *
 * <h2>【1.51】轿厢内外：进轿厢 100%、出轿厢立刻 20%，再按距离淡出</h2>
 *
 * <p>用户原话：「玩家进入直梯之后按下任何按钮立马出来的话，不管玩家离直梯轿厢多远都会清晰地
 * 听到直梯的提示音……改为玩家离开电梯轿厢之后音量立即缩小至原先的 20%，一旦进入轿厢就立刻
 * 恢复 100%，而且离轿厢越远声音越小，{@code /lifthelpround} 设定的淡入淡出范围」。
 *
 * <p><b>根因</b>：本实例 {@code attenuation = NONE}（关掉 OpenAL 自己的距离增益），音量**只**由
 * 实例的 {@code volume} 字段决定，而原版 {@code SoundEngine} 每 tick 都会拿这个字段重算一次
 * （字节码依据见 {@link LiftMusicInstance#tick()}）—— 旧代码却只在**起播那一刻**摆一次
 * ⇒ 一直按「在轿厢里按下按钮」时的满音量播完，走多远都不变。
 * 现在实例逐 tick 按玩家当前位置重算，公式见 {@link #spatialFactor}。
 */
public final class LiftChimePlayer {

    private static final Logger LOGGER = LoggerFactory.getLogger("smoothlift");

    /**
     * 内置素材事件：{@code smoothlift:audio/liftmusic}
     * （由 {@code assets/smoothlift/sounds.json} 注册，文件在
     * {@code assets/smoothlift/sounds/audio/liftmusic.ogg}）。
     */
    private static final ResourceLocation LIFT_MUSIC =
            new ResourceLocation("smoothlift", "audio/liftmusic");

    /**
     * 【1.44】准备向上移动时放一次的素材：{@code smoothlift:audio/up}
     * （文件 {@code assets/smoothlift/sounds/audio/up.ogg}，由 {@code sounds.json} 注册）。
     */
    private static final ResourceLocation LIFT_UP =
            new ResourceLocation("smoothlift", "audio/up");

    /**
     * 【1.44】准备向下移动时放一次的素材：{@code smoothlift:audio/down}
     * （文件 {@code assets/smoothlift/sounds/audio/down.ogg}）。
     */
    private static final ResourceLocation LIFT_DOWN =
            new ResourceLocation("smoothlift", "audio/down");

    /**
     * 【1.47】可闻范围（格）的**默认值**。1.47 起由 {@code /lifthelpround} 控制（★【10-05】默认
     * **5** 格 —— 用户点名「直梯 / 扶梯无障碍提示音默认 5 5」，原为 4；三项提示音共用一份），
     * 播放时用 {@link #cachedRound}（随同步包更新）。旧版（1.46 及以前）是写死的 16.0。
     */
    private static final double RANGE_DEFAULT = EscalatorSpeedData.DEFAULT_LIFT_HELP_ROUND;

    /**
     * ★【10-03】**垂直（y 轴）**默认射程（格）= {@link EscalatorSpeedData#DEFAULT_LIFT_HELP_ROUND_Y} = 5。
     * 与 {@link #RANGE_DEFAULT}（水平，★【10-05】默认 10）成对：双维各算线性、取较小（见 {@link #spatialFactor}）。
     */
    private static final double RANGE_DEFAULT_Y = EscalatorSpeedData.DEFAULT_LIFT_HELP_ROUND_Y;

    /**
     * 【1.51】「玩家在轿厢里」的**回落**判定半径（格）—— 只在【1.52】**读不到 MTR 的真实轿厢尺寸**
     * 时才用它。
     *
     * <p>MTR 直梯轿厢默认 1×1：玩家在厢内的水平偏移约 0.7 格（站在格子中心）到 1.0 格（贴边）；
     * MTR4 支持更宽的轿厢（2×2 时厢内中心 ≈ 1.41 格）⇒ 取 1.5 把这两种都盖住。
     *
     * <p>★ 为什么【1.52】要把它降级成回落：这是个**以楼层方块为心**的圆，而楼层方块只是轿厢的
     * 一个**角**（不是中心）⇒ 轿厢只要比 3×3 大，这个圆就切在**轿厢里面**，玩家在厢内走动时
     * 反复穿过它，音量在 100% 与 ~15% 之间硬跳 —— 正是用户报的「一会大一会小」。
     * 读得到真实尺寸时一律走 {@link MtrLiftAccess.Cabin} 那个盒（见 {@link #spatialFactor}）。
     */
    private static final double CABIN_RADIUS_H = 1.5;

    /**
     * 【1.52】真实轿厢盒外再放宽的余量（格）。
     *
     * <p>玩家是个**有宽度**的点（{@code player.position()} 在脚下中心，身宽 ≈ 0.6）：贴着厢壁站
     * 时那个点可以正好压在盒边、甚至略微出界。不留余量就会「贴墙站 = 掉到 20%」。
     * 取 0.5 够盖住贴墙站位，又远小于任何真实轿厢尺寸，不会把「厢内」扩到厢外去。
     */
    private static final double CABIN_MARGIN = 0.5;

    /**
     * 【1.51】玩家**离开轿厢**后音量立刻降到的比例：原先的 20%
     * （再按**比例线性**衰减到 {@code /lifthelpround} 处的 0；★【10-03】原为平方，已按用户点名拉直）。
     */
    private static final float OUTSIDE_CABIN_FACTOR = 0.2f;

    /** 判定「全开 / 全关」的容差（门值已归一化到 [0,1]）。 */
    private static final float EPS = 1.0e-3f;

    private static final int TICKS_PER_SECOND = 20;

    /** 每条直梯上一次看到的门开合程度：直梯ID → [0,1]。用来发现「跳变」。 */
    private static final Map<Long, Float> lastDoor = new HashMap<>();

    /**
     * 【1.44】每条直梯上一次看到的「打算往哪走」：直梯ID → {@link MtrLiftAccess.Move}。
     *
     * <p>与 {@link #lastDoor} 同样的道理：要有上一次的值才认得出跳变，
     * 且**每条直梯都记**（不只是最近那条），这样「最近的一条」换成另一条时
     * 不会因为「第一次看到它」而误响一声。
     */
    private static final Map<Long, MtrLiftAccess.Move> lastMove = new HashMap<>();

    /**
     * 【1.40 性能】每 tick 用来「记住这一 tick 还活着的直梯 id」的临时集合 —— 跨 tick 复用，
     * 免得每秒新建 20 个 {@link HashSet}（之前在 {@code onClientTick} 里每次 {@code new}）。
     * 只在本类主线程里用，用完下一 tick 先 {@code clear()}。
     */
    private static final Set<Long> seenScratch = new HashSet<>();

    // ------------------------------------------------------------------
    // 连播排期（同一时刻只有一条排期：新的跳变会顶掉旧的）
    // ------------------------------------------------------------------

    /** 这一轮还要放几下。 */
    private static int playsLeft;
    /** 下一该放的时刻（{@code level.getGameTime()}）。 */
    private static long nextPlayTick;
    /** 这一轮发声的位置。 */
    private static Vec3 seqPos;
    /** 【1.52】这一轮发声那条直梯的轿厢盒（null = 读不到尺寸 ⇒ 回落 1.5 格圆）。 */
    private static MtrLiftAccess.Cabin seqCabin;
    /** 这一轮的倍速（pitch）。 */
    private static float seqPitch = 1.0f;
    /** 【1.45】这一轮连播用的素材：null = 内置 {@link #LIFT_MUSIC}；否则音频库文件名。 */
    private static String seqCustomId;
    /** 【1.60】这一轮连播是哪一项（"open" 开门 / "close" 关门）—— 音量按它取单项。 */
    private static String seqWhich = "close";

    /** 【1.45】直梯提示音素材设置的镜像代数（服务端同步回来时刷新本地缓存用）。 */
    private static long cachedToneGeneration = -1L;

    // ------------------------------------------------------------------
    // 「开关 / 倍速」的查询缓存（策略同 EscalatorChimePlayer：只在代次变了时才真查）
    // ------------------------------------------------------------------

    private static long cachedGeneration = -1L;
    private static boolean cachedEnabled = true;
    private static float cachedSpeed = EscalatorSpeedData.DEFAULT_LIFT_HELP_SPEED;
    /** 【1.43】音量（1~1000，100 = 原始音量），与上面两个共用同一份代次缓存。 */
    private static int cachedVolume = EscalatorSpeedData.DEFAULT_LIFT_HELP_VOLUME;
    /** 【1.47】淡入淡出范围（格）——**水平（xz）**维，与上面共用同一份代次缓存。 */
    private static double cachedRound = RANGE_DEFAULT;

    /** ★【10-03】淡入淡出范围——**垂直（y）**维，与上面共用同一份代次缓存（默认 5）。 */
    private static double cachedRoundY = RANGE_DEFAULT_Y;

    /** 上一次「因为开关关掉而静音」时打的日志只打一次。 */
    private static boolean lastEnabled = true;

    /** {@code sounds.json} 里没注册某个事件时只提示一次（资源包缺条目 / 装错 jar）。 */
    private static final Set<ResourceLocation> warnedMissingEvents = new HashSet<>();

    /**
     * 【补丁】这版**故意移除**了两个内置事件（{@link #LIFT_UP} / {@link #LIFT_DOWN}）。
     *
     * <p>用户点名：「直梯上下楼语音提示音的自带音频删掉」—— 实测那两段是人声播报，
     * 属于外部来源素材。所以 `up.ogg` / `down.ogg` 与它们在 {@code sounds.json} 里的条目
     * 都已删除，**默认不出声**；`Repair.zip` 导入后由补丁字节经注入路径发声。
     * 这两个事件「查不到」是**预期状态**，用 info 而不是 warn（见 {@link #play}）。
     */
    private static final Set<ResourceLocation> WITHDRAWN_EVENTS = Set.of(LIFT_UP, LIFT_DOWN);

    /** 「已移除」那条 info 只打一次（每次门跳变都打会把日志刷爆）。 */
    private static final Set<ResourceLocation> withdrawnLogged = new HashSet<>();

    private LiftChimePlayer() {
    }

    /**
     * 每客户端刻调用。整体流程：读设置 → 取最近直梯 → 比较门值发现跳变 → 推进连播排期。
     */
    public static void onClientTick(Minecraft mc) {
        if (mc.level == null || mc.player == null) {
            reset();
            return;
        }
        // 1) 设置（开关 + 倍速 + 音量）逐 tick 现算（带代次缓存）：指令改完下一个 tick 就生效，不用重进世界。
        boolean enabled = liftHelpEnabled(mc);
        float speed = liftHelpSpeed(mc);
        // 【1.48】共用默认音量（单项没调过时用它）；各项实际音量在 detect/detectMove/advance 里
        //   按 which 查（单项 -1 → 回落到它）。
        int helpVolume = liftHelpVolume(mc);
        if (!enabled) {
            if (lastEnabled) {
                LOGGER.info("[SmoothLift/LiftChime] 直梯开关门提示音已关闭（/lifthelp on 可打开）");
                lastEnabled = false;
            }
            reset();
            return;
        }
        if (!lastEnabled) {
            LOGGER.info("[SmoothLift/LiftChime] 直梯开关门提示音已恢复播放");
            lastEnabled = true;
        }

        // 2) 取全部直梯快照，找离玩家最近的那条。
        List<MtrLiftAccess.LiftView> lifts = MtrLiftAccess.snapshot(mc.level);
        if (lifts.isEmpty()) {
            reset();
            return;
        }
        Vec3 player = mc.player.position();
        MtrLiftAccess.LiftView nearest = null;
        // ★【1.40 性能】选最近那条用**平方距离**：省掉每条直梯一次 {@code new Vec3} 分配与一次 sqrt
        //   （外层每 tick 跑两遍这个循环 —— 提示音一遍、BGM 一遍）。平方距离与真实距离同序，
        //   只对最终选中的那条开一次方（它只用于日志里的距离）。
        double nearestSqr = Double.MAX_VALUE;
        Set<Long> seen = seenScratch;
        seen.clear();
        for (MtrLiftAccess.LiftView lift : lifts) {
            seen.add(lift.id());
            double dx = lift.x() - player.x;
            double dy = lift.y() - player.y;
            double dz = lift.z() - player.z;
            double distSqr = dx * dx + dy * dy + dz * dz;
            if (distSqr < nearestSqr) {
                nearestSqr = distSqr;
                nearest = lift;
            }
        }
        if (nearest == null) {
            reset();
            return;
        }
        double nearestDist = Math.sqrt(nearestSqr);

        // 3) 记录/更新每条直梯的状态（先全部更新，再单独看最近那条的跳变）。
        for (MtrLiftAccess.LiftView lift : lifts) {
            float prevDoor = lastDoor.containsKey(lift.id()) ? lastDoor.get(lift.id()) : lift.doorFraction();
            MtrLiftAccess.Move prevMove = lastMove.containsKey(lift.id())
                    ? lastMove.get(lift.id()) : lift.move();
            if (lift == nearest) {
                detect(mc, lift, prevDoor, nearestDist);
                detectMove(mc, lift, prevMove, nearestDist, helpVolume);
            }
            lastDoor.put(lift.id(), lift.doorFraction());
            lastMove.put(lift.id(), lift.move());
        }
        // 清掉这一帧已经不在客户端集合里的直梯（走远了 / 被删了），避免 Map 无限长大。
        lastDoor.keySet().retainAll(seen);
        lastMove.keySet().retainAll(seen);

        // 4) 推进连播排期。音量逐 tick 现算（不是起播时定死），所以 /lifthelploud 改完
        //    连播途中也会立刻跟着变 —— 与倍速（起播定死、只影响连播间隔）刻意不同。
        advance(mc, helpVolume);
    }

    /**
     * 看这一条直梯的门值有没有发生「开始关 / 开始开」的跳变，有就起一轮连播。
     *
     * @param prev 上一次看到的门值（首次看到时 == 当前值，因此不会误触发）
     */
    private static void detect(Minecraft mc, MtrLiftAccess.LiftView lift, float prev, double distance) {
        float now = lift.doorFraction();
        boolean closing = prev >= 1.0f - EPS && now < 1.0f - EPS;
        boolean opening = prev <= EPS && now > EPS;
        if (!closing && !opening) {
            return;
        }
        seqPos = new Vec3(lift.x(), lift.y(), lift.z());
        // 【1.52】这一轮的轿厢盒 —— 音量判定用它（读到 null 就回落 1.5 格圆）。
        seqCabin = lift.cabin();
        seqPitch = cachedSpeed;
        // 【1.60】开关门连播素材：竖井列上设了自定义 open/close 就用自定义；「不播」→ 静默跳过；
        // 默认素材 = 内置 liftmusic。which 按本次跳变方向取（开门 → open、关门 → close）。
        String which = closing ? "close" : "open";
        seqWhich = which;
        String customId = liftToneCustomId(mc, lift, which);
        // 【09-29】★★ 两个「不播」的原因必须**分开报**：以前一律说「设为『不播』」，
        //   于是「子开关被预设关死了」看起来像「素材选了不播」—— 用户据此在 UI 里
        //   反复换素材、越换越没声音（LOG5 那次就是这么被误导的）。
        if (SWITCH_OFF_SENTINEL.equals(customId)) {
            LOGGER.info("[SmoothLift/LiftChime] 直梯 #{} 开始{}，但本维度「{}提示音」的**子开关是关的**"
                            + "（不是素材问题：素材 = {}）—— 子开关关着时播放端直接跳过。"
                            + "要出声：/lifthelp {} on，或石斧 UI 那一页右列第 0 行的「切换」",
                    lift.id(), closing ? "关门" : "开门", closing ? "关门" : "开门",
                    EscalatorSpeedManager.getLiftToneAudio(mc.level, which), which);
            playsLeft = 0;
            nextPlayTick = 0L;
            seqPos = null;
            seqCabin = null;
            seqCustomId = null;
            return;
        }
        if (STOP_SENTINEL.equals(customId)) {
            LOGGER.info("[SmoothLift/LiftChime] 直梯 #{} 开始{}，但{}提示音这一项的素材就是「不播」，跳过"
                            + "（子开关是开的；想听：/lifthelp {} default 换成内置素材）",
                    lift.id(), closing ? "关门" : "开门", closing ? "关门" : "开门", which);
            // 清掉可能残留的上一轮排期（避免旧 playsLeft 干等）
            playsLeft = 0;
            nextPlayTick = 0L;
            seqPos = null;
            seqCabin = null;
            seqCustomId = null;
            return;
        }
        seqCustomId = customId;
        // 【1.52】连播次数：**只有内置素材**才走「关门 4 次 / 开门 2 次」那套节奏；
        //   玩家自己导入的 ogg **只播一次**（用户点名）。
        //   与下面那条「自定义素材按原速播」同一个道理：2/4 次是照着 0.86 秒的内置 liftmusic
        //   定的节奏，导入素材多长不可知，连播只会串成一团。
        int repeats;
        if (customId != null) {
            // 自定义素材按原速播（不能按倍速变速 —— 那是给内置素材连播用的）
            seqPitch = 1.0f;
            repeats = 1;
        } else {
            repeats = closing ? EscalatorSpeedData.LIFT_HELP_CLOSE_REPEATS
                    : EscalatorSpeedData.LIFT_HELP_OPEN_REPEATS;
        }
        playsLeft = repeats;
        // 立刻放第一下（不等一个间隔）：门开始动的那一瞬就该听见，这与扶梯提示音「一触发就听得见」一致。
        nextPlayTick = mc.level.getGameTime();
        LOGGER.info("[SmoothLift/LiftChime] 直梯 #{} 开始{}，连播 {} 次（距玩家 {} 格，倍速 {}，素材 {}）",
                lift.id(), closing ? "关门" : "开门", repeats,
                String.format("%.1f", distance), String.format("%.2f", cachedSpeed),
                seqCustomId == null ? "内置" : seqCustomId);
    }

    /**
     * 【1.44】看这一条直梯的「打算往哪走」有没有变化；变成 UP / DOWN 就**立刻放一次**对应素材。
     *
     * <p><b>判据 {@code now != NONE && now != prev}</b> 覆盖三种真实情况：
     * 待命→上行（{@code NONE→UP}）、待命→下行（{@code NONE→DOWN}）、
     * 以及**中途反悔**（{@code UP→DOWN}，比如玩家又按了更低那层）。
     * 「方向没变」不响（那是移动全程的常态）、「变成 NONE」也不响（那是到站停下）。
     *
     * <p><b>刻意不走连播排期</b>（直接 {@link #play}）：这样它不会顶掉正在进行的
     * 「关门连播 4 下」—— 而那两句在时间上本来就挨着（关门 → 起步）。
     *
     * @param prev 上一次看到的方向（首次看到时 == 当前值，因此不会误触发）
     */
    private static void detectMove(Minecraft mc, MtrLiftAccess.LiftView lift,
                                   MtrLiftAccess.Move prev, double distance, int helpVolume) {
        MtrLiftAccess.Move now = lift.move();
        if (now == MtrLiftAccess.Move.NONE || now == prev) {
            return;
        }
        boolean up = now == MtrLiftAccess.Move.UP;
        // 【1.48】这项（up/down）自己的音量：单项调过用它，没调过回落共用默认。
        int toneVolume = liftToneVolume(mc, up ? "up" : "down");
        // 【1.51 / 1.52】音量 = 设置音量 × 空间系数（轿厢内 1.0；出厢 0.2 起、按 /lifthelpround 淡出）。
        //   这里只判「当前位置还听得见吗」；系数本身由实例逐 tick 重算。
        Vec3 tonePos = new Vec3(lift.x(), lift.y(), lift.z());
        MtrLiftAccess.Cabin cabin = lift.cabin();
        if (volumeFactor(toneVolume) * spatialFactor(playerPos(mc), tonePos, cabin) <= 0.0f) {
            return;
        }
        // 【1.45】准备移动提示音素材：竖井列上设了自定义 up/down 就用自定义；
        // 「不播」→ STOP_SENTINEL → 直接静默跳过；默认素材 → null → 内置 up.ogg/down.ogg。
        // 【09-29】本维度该项的**子开关**关着 → SWITCH_OFF_SENTINEL（另一个哨兵，日志要说实话）。
        String customId = liftToneCustomId(mc, lift, up ? "up" : "down");
        // 【09-29】两个原因分开报（见 detect 里那段说明）。
        if (SWITCH_OFF_SENTINEL.equals(customId)) {
            LOGGER.info("[SmoothLift/LiftChime] 直梯 #{} 准备{}移动，但本维度「{}提示音」的**子开关是关的**"
                            + "（素材 = {}）—— 要出声：/lifthelp {} on",
                    lift.id(), up ? "向上" : "向下", up ? "上楼" : "下楼",
                    EscalatorSpeedManager.getLiftToneAudio(mc.level, up ? "up" : "down"), up ? "up" : "down");
            return;
        }
        if (STOP_SENTINEL.equals(customId)) {
            LOGGER.info("[SmoothLift/LiftChime] 直梯 #{} 准备{}移动，但该项提示音的素材就是「不播」，跳过"
                            + "（子开关是开的；想听：/lifthelp {} default）",
                    lift.id(), up ? "向上" : "向下", up ? "up" : "down");
            return;
        }
        play(mc, up ? LIFT_UP : LIFT_DOWN, customId, tonePos,
                volumeFactor(toneVolume), customId == null ? cachedSpeed : 1.0f, cabin);
        LOGGER.info("[SmoothLift/LiftChime] 直梯 #{} 准备{}移动 → 播放 {}（距玩家 {} 格、倍速 {}）",
                lift.id(), up ? "向上" : "向下", customId == null ? (up ? "up.ogg" : "down.ogg") : customId,
                String.format("%.1f", distance), String.format("%.2f", cachedSpeed));
    }

    /**
     * 【1.45】这条直梯（竖井列）某一项提示音**实际要播的素材**：
     * <ul>
     *   <li>{@link EscalatorSpeedData#LIFT_TONE_OFF} → 不播：返回 {@code STOP}（调用方静默跳过）；</li>
     *   <li>{@link EscalatorSpeedData#LIFT_TONE_DEFAULT} → 内置素材：返回 {@code null}；</li>
     *   <li>其它 → 音频库文件名（返回它，调用方用 {@code injectAudio} 分支播）。</li>
     * </ul>
     *
     * <p>【1.46】在这之前先看**维度默认子开关**（{@code /lifthelp up|down|door on|off} 或石斧 UI 开关）：
     * 该维度这项整体关了 → 直接返回 {@link #SWITCH_OFF_SENTINEL}（连单条素材都不用查）。
     *
     * <p>★★【09-29】这个「子开关」是**闸门**：它关着时，无论素材设成什么都不会出声。
     * 所以两个「不播」必须用**不同的哨兵**返回 —— {@link #SWITCH_OFF_SENTINEL}（闸门关）与
     * {@link #STOP_SENTINEL}（素材本身选了「不播」），调用方才能把原因如实写进日志。
     * ★ 旧版两个原因都返回同一个哨兵、日志一律写「设为『不播』」，于是「子开关被预设关死」
     * 看起来像「素材选错了」—— 用户会一直在 UI 里换素材（LOG5 就是这么被误导的）。
     *
     * <p><b>【1.15】两层查找</b>：先看这条直梯（竖井列）的单独设置；没有这一条、或者那一项正好是
     * {@code default}（「跟上一层」），就回落到**维度默认素材**（{@code /lifthelp up|down|door <名字>}）；
     * 维度默认再是 {@code default} 才是模组内置素材。
     * 两层的 {@code default} 因此都是同一个意思（跟上一层），
     * 不设任何东西时行为与 1.14 完全一致。
     */
    private static String liftToneCustomId(Minecraft mc, MtrLiftAccess.LiftView lift, String which) {
        // 【1.45】素材镜像的代数缓存：只在有同步变化时才真查。
        long generation = EscalatorSpeedManager.clientLiftToneGeneration();
        if (generation != cachedToneGeneration) {
            cachedToneGeneration = generation;
        }
        if (mc.level == null) {
            return null;
        }
        // ① 这条直梯（竖井列）的身份：先算出来，「闸门」也要按它判（见下一条）
        long key = EscalatorSpeedManager.liftToneKeyNear(lift.x(), lift.z());
        // 【1.46 / 1.40 修复】闸门 = **逐列位** 或 **维度子开关**（两层，与素材表对称）。
        //   · 界面里给这条梯选过真实素材 ⇒ 这一位置 1 ⇒ 放行（**不影响**别的直梯）；
        //   · 没位 ⇒ 回落维度子开关（`/lifthelp <项> on|off` 与预设走的那一层）。
        //   旧实现只看维度子开关，于是界面为了让它出声只能去改**整个维度**的开关
        //   （用户点名「选素材时被顺带改掉」，这次修复就是把那条全局写入删掉、换成这一位）。
        if (!EscalatorSpeedManager.isLiftToneEnabled(mc.level, key, which)) {
            return SWITCH_OFF_SENTINEL;
        }
        // ③ 这条直梯的单独设置
        EscalatorSpeedData.LiftToneAudio tone = EscalatorSpeedManager.getClientLiftTone(mc.level, key);
        String value = EscalatorSpeedManager.toneField(tone, which);
        // ④ default（含「没这一项」）= 跟维度默认
        if (value == null || value.isEmpty() || EscalatorSpeedData.LIFT_TONE_DEFAULT.equals(value)) {
            value = EscalatorSpeedManager.getLiftToneAudio(mc.level, which);
        }
        if (EscalatorSpeedData.LIFT_TONE_OFF.equals(value)) {
            return STOP_SENTINEL;
        }
        if (value == null || value.isEmpty() || EscalatorSpeedData.LIFT_TONE_DEFAULT.equals(value)) {
            return null;
        }
        return value;
    }

    /** 【1.45】「这条直梯不播该项」的哨兵（与「没设置」区分开：没设置 = 内置素材）。 */
    private static final String STOP_SENTINEL = "\u0000STOP";

    /**
     * 【09-29】「本维度这一项的**子开关**关着」的哨兵 —— 与 {@link #STOP_SENTINEL}（素材=不播）
     * 分开，好让日志说实话。
     *
     * <p>它描述的是**闸门**，不是素材：闸门关着时，素材设成什么都不会出声。
     * 「预设写 `-f off` 把闸门焊死」正是靠这一层生效的（见 {@code PRESET_*} 那段说明）。
     */
    private static final String SWITCH_OFF_SENTINEL = "\u0000SWITCHOFF";

    /**
     * 到点就放一下，放完这一轮就停。
     *
     * @param helpVolume 【1.43】共用默认音量（1~1000）；【1.60】实际用 open/close 单项（没调过回落它）
     */
    private static void advance(Minecraft mc, int helpVolume) {
        if (playsLeft <= 0 || seqPos == null) {
            return;
        }
        long now = mc.level.getGameTime();
        if (now < nextPlayTick) {
            return;
        }
        // 【1.60】开关门连播用 open/close 单项音量（-1 → 回落共用默认）
        int toneVolume = liftToneVolume(mc, seqWhich);
        // 【1.51】先判当前位置还听得见吗；听不见也照样往下推进排期，别把连播卡死。
        float base = volumeFactor(toneVolume);
        if (base * spatialFactor(playerPos(mc), seqPos, seqCabin) > 0.0f) {
            play(mc, LIFT_MUSIC, seqCustomId, seqPos, base, seqPitch, seqCabin);
        }
        playsLeft--;
        nextPlayTick = now + intervalTicks(seqPitch);
        if (playsLeft <= 0) {
            seqPos = null;
            seqCabin = null;
            seqCustomId = null;
        }
    }

    /**
     * 【1.43】提示音音量百分比 → 增益系数：{@code 音量 / 100}
     * （100 → 1.0 = 原始音量，1000 → 10.0 = 10×，1 → 0.01）。
     *
     * <p>这里再夹一次（而不是只靠指令参数类型）是为了挡住**存档里被外部改坏的值**：
     * 一个越界的音量乘进增益后会被原版那两道夹取压回去，表现是「填了没用」而不是报错，
     * 不如在算增益的源头就夹住。
     *
     * <p>上限 10.0 正好等于 {@link EscalatorAudioPlayer#MAX_GAIN}，与
     * {@link GainManagedSound} + {@code SoundEngineVolumeMixin} 放开的那个上限一致 ——
     * 三处必须同步（{@link EscalatorSpeedData#HELP_VOLUME_MAX} / {@code MAX_GAIN} / 本函数）。
     */
    private static float volumeFactor(int helpVolume) {
        return EscalatorSpeedData.clampLiftHelpVolume(helpVolume) / 100.0f;
    }

    /**
     * 连播的间隔（tick）= {@link EscalatorSpeedData#LIFT_HELP_INTERVAL_SECONDS} × 20 / 倍速。
     *
     * <p>倍速同时作用于**音高**和**间隔**是有意的：只改音高的话，放慢到 0.5 倍时
     * 每一下会拖到 1.7 秒长、却仍然每 0.8 秒叠进来一次，听起来是一团糊；
     * 一起缩放才保持「一下一下分得清」的节奏。下限 1 tick，避免极小倍速把间隔算成 0。
     */
    private static long intervalTicks(float speed) {
        double seconds = EscalatorSpeedData.LIFT_HELP_INTERVAL_SECONDS / speed;
        return Math.max(1L, Math.round(seconds * TICKS_PER_SECOND));
    }

    /** 【1.51】玩家当前位置；没有玩家时返回 {@code null}（{@link #spatialFactor} 按「不衰减」处理）。 */
    private static Vec3 playerPos(Minecraft mc) {
        return mc.player == null ? null : mc.player.position();
    }

    /**
     * 【1.51 / 1.52】空间音量系数（乘在 {@link #volumeFactor} 的设置音量上）：
     *
     * <pre>
     *   在轿厢里                                   → 1.0   （用户点名：进轿厢立刻 100%）
     *   之外，记 x = 到**轿厢表面**的距离
     *     x ≥ 淡出跨度（= /lifthelpround − 1.5）    → 0.0   （超出范围：静音）
     *     否则                                     → 0.2 · (1 − x/跨度)
     * </pre>
     *
     * <p>所以「刚迈出轿厢」那一刻正好是 **20%**（用户点名要的那个数），再往远走**按比例线性**衰减，
     * 到 {@code /lifthelpround} 格归零 —— 淡出跨度从**轿厢表面**起算，这样 20% 才落在
     * 「出轿厢」这一瞬，而不是被距离再打一次折。
     *
     * <p>★★【10-03 用户点名，两点】：
     * <ol>
     *   <li><b>进出轿厢那一下不淡入淡出</b> —— 轿厢内 100%、出厢**一步直接**掉到 20%
     *       （就是上面 {@code beyond <= 0 ? 1.0 : …} 那个硬跳，别给它加过渡）。</li>
     *   <li><b>轿厢外那段改成按比例</b> —— 原来是 {@code 0.2 · (1 − x/跨度)²}，现在去掉平方。
     *       于是「距离 0 格」= 20%（不是 100%，因为出厢那一步已经把 100 打到 20 了），
     *       之后每远 1 格减 {@code 20/跨度}%，线性归零。</li>
     * </ol>
     * 与扶梯提示音（{@link EscalatorChimePlayer}）同一条「按比例」曲线，只差这个 20% 的起点系数。
     *
     * <p>★【1.52】「轿厢」从**以楼层方块为心、半径 1.5 格的圆**换成了
     * {@link MtrLiftAccess.Cabin 真实轿厢盒}（= MTR「直梯自定义」里那组宽度/深度/高度 + 偏移）。
     * 旧那个圆的圆心是轿厢的**一个角**、半径又是写死的 1.5 ⇒ 轿厢一宽，圆就切在厢内，
     * 玩家走动时音量在 100% 与 ~15% 之间硬跳 —— 正是用户报的「一会大一会小」。
     * 读不到真实尺寸时 {@code cabin == null} ⇒ 回落旧圆（保留 1.5 这条线，行为与 1.51 一致）。
     *
     * <p>★ 竖直方向**必须留容差**：{@code getCurrentFloor()} 取的是 railProgress 所在那一段的
     * **较近一端**（javap 实测 {@code lambda$getCurrentFloor$3}），行进中基准最多偏一整段 ⇒
     * 容差取 {@link MtrLiftAccess.Cabin#spacing()}（相邻楼层最小间距）。留小了会把**正在乘坐的
     * 乘客**判成轿厢外、让那声提示音在行进途中一路淡下去 —— 那比原来的病更难听。
     * 拿不到楼层表（{@code spacing == 0}）时**不做**竖直判定，只按水平盒判。
     *
     * <p>★ {@code /lifthelpround ≤ 1.5}（指令下限 1 格）时淡出跨度 ≤ 0 ⇒ 轿厢外一律静音
     * （可见范围已经全被轿厢占满），这是可预期的降级，不特判。
     *
     * @param sound 声源（楼层方块位置）；只有回落分支还用它 —— 真实盒走的是 {@code cabin} 自己的中心
     */
    private static float spatialFactor(Vec3 player, Vec3 sound, MtrLiftAccess.Cabin cabin) {
        if (player == null) {
            return 1.0f;
        }
        if (cabin == null) {
            // 【1.51】回落圆（读不到真实轿厢尺寸时）：**旧口径逐字保住** —— 水平 1.5 格内算在厢里，
            // 之外 = (3D 距离 − 1.5)；曲线【10-03】已从平方拉直成线性。这一支**不做双维拆分**。
            double dx = player.x - sound.x;
            double dz = player.z - sound.z;
            if (Math.sqrt(dx * dx + dz * dz) <= CABIN_RADIUS_H) {
                return 1.0f;
            }
            double beyond = player.distanceTo(sound) - CABIN_RADIUS_H;
            double span = cachedRound - CABIN_RADIUS_H;
            if (!(span > 0.0) || beyond >= span) {
                return 0.0f;
            }
            return (float) (OUTSIDE_CABIN_FACTOR * (1.0 - beyond / span));
        }
        // ★【10-03】真实轿厢盒：**双维**（水平 xz 默认 5 —— ★【10-05】用户点名 5 5 / 垂直 y 默认 5），任一维越界即静音；
        //   范围内两维各算**按比例线性**、取**较小**。出厢那一步 100%→20% 的硬跳保持不变。
        double hxz = cabinExcessHorizontal(player, cabin);
        double py = cabinExcessVertical(player, cabin);
        if (hxz <= 0.0 && py <= 0.0) {
            return 1.0f;
        }
        double spanXz = cachedRound - CABIN_RADIUS_H;
        double spanY = cachedRoundY - CABIN_RADIUS_H;
        if (!(spanXz > 0.0) || !(spanY > 0.0) || !(hxz < spanXz) || !(py < spanY)) {
            return 0.0f;
        }
        double f = Math.min(1.0 - hxz / spanXz, 1.0 - py / spanY);
        return (float) (OUTSIDE_CABIN_FACTOR * f);
    }

    /**
     * 【1.52】玩家到**轿厢表面**的距离：{@code <= 0} = 在轿厢里；{@code > 0} = 已出厢多少格。
     *
     * <p>真实盒：把玩家坐标与盒面逐轴相减、负的夹到 0，再取欧氏长度（= 点到轴对齐盒的距离，
     * 标准做法）。三轴**同时** ≤ 0 就是「在盒里」，直接返 0 让调用方给 100%。
     *
     * <p>{@code cabin == null} 时回落【1.51】的圆：水平 ≤ {@link #CABIN_RADIUS_H} 算在厢里，
     * 否则 {@code 3D 距离 − 半径}。**这一支必须逐字保住**，它就是「宽轿厢读不到尺寸」时的兜底。
     */
    /**
     * ★【10-03】真实轿厢盒：玩家在**水平（xz）**方向超出盒面多少格（在盒内 ≤ 0）。
     *
     * <p>把玩家坐标与盒的 x / z 两面各相减、负的夹到 0，再取水平欧氏长度（点到轴对齐盒的
     * **水平**距离，就是旧 {@code beyondCabin} 里 px / pz 那两轴）。
     */
    private static double cabinExcessHorizontal(Vec3 player, MtrLiftAccess.Cabin cabin) {
        double ex = Math.abs(player.x - cabin.centerX()) - (cabin.halfWidth() + CABIN_MARGIN);
        double ez = Math.abs(player.z - cabin.centerZ()) - (cabin.halfDepth() + CABIN_MARGIN);
        double px = Math.max(ex, 0.0);
        double pz = Math.max(ez, 0.0);
        return Math.sqrt(px * px + pz * pz);
    }

    /**
     * ★【10-03】真实轿厢盒：玩家在**垂直（y）**方向超出盒面多少格（在盒内 ≤ 0；含
     * {@code spacing} 容差，理由见 {@link #spatialFactor}）。
     *
     * <p>拿不到楼层表（{@code spacing == 0}）时**不做**竖直判定、恒返 0 —— 与旧口径一致。
     */
    private static double cabinExcessVertical(Vec3 player, MtrLiftAccess.Cabin cabin) {
        if (!(cabin.spacing() > 0.0)) {
            return 0.0;
        }
        double slack = cabin.spacing();
        double below = cabin.baseY() - slack;
        double above = cabin.baseY() + cabin.height() + slack;
        return Math.max(0.0, Math.max(below - player.y, player.y - above));
    }

    /**
     * 放一下指定的提示音（**一次性**，不循环）。
     *
     * <p>{@code play()} 之前先把位置和音量摆好：{@code SoundEngine.play} 会立刻用实例当时的
     * volume 建源开播，摆好它开播当刻就是正确音量（既不会先满音量炸一下，也没有开头空白）。
     * 这里刻意**不做淡入** —— 提示音是脉冲式的，见 {@link EscalatorChimePlayer} 里那条教训。
     *
     * @param event    内置声音事件：{@link #LIFT_MUSIC}（开关门）/ {@link #LIFT_UP} / {@link #LIFT_DOWN}。
     *                 {@code customId != null} 时它只是占位（不会被用到）。
     * @param customId 【1.45】音频库文件名（null = 用内置 event）。
     * @param baseVolume 【1.51】**不含**空间系数的设置音量（= {@code volumeFactor(该提示音音量)}）；
     *                   真实音量由 {@link LiftMusicInstance} 按「轿厢内外 + 距离」逐 tick 现算。
     * @param cabin      【1.52】这条直梯的真实轿厢盒（{@code null} = 读不到 ⇒ 实例回落 1.5 格圆）。
     */
    private static void play(Minecraft mc, ResourceLocation event, String customId, Vec3 pos,
                            float baseVolume, float pitch, MtrLiftAccess.Cabin cabin) {
        if (customId == null) {
            // 【补丁】这段内置素材被补丁覆盖过（Repair.zip：up / down / liftmusic 三段的原始音频）：
            //   补丁字节既不在 jar 里、也不在资源包里，而是**存档的 repairAssets** 同步过来的镜像
            //   ⇒ 原版资源包那条路读不到，只能走注入 —— 注入 ID 就用内置 key
            //   （与 EscalatorAudioPlayer.bundledBytes 的键一致）。
            String builtinKey = builtinKeyOf(event);
            if (builtinKey != null && EscalatorAudioPlayer.patched(builtinKey)) {
                byte[] patch = EscalatorAudioPlayer.bundledBytes(builtinKey);
                if (patch != null && EscalatorAudioPlayer.injectPlayback(mc, builtinKey, patch)) {
                    playInstance(mc, event, builtinKey, pos, baseVolume, pitch, cabin);
                    return;
                }
                // 注入失败（解不出来 / 缓存拿不到）→ 掉到下面原版事件那条路，宁可出原音也不要静音
            }
            if (mc.getSoundManager().getSoundEvent(event) == null) {
                if (WITHDRAWN_EVENTS.contains(event)) {
                    // 【补丁】up / down 的自带音频已按用户要求**移除**（直梯上下楼提示音默认静音）
                    //   ⇒ 这里不是故障，用 info 说明「怎么恢复」，免得玩家以为模组坏了。
                    if (withdrawnLogged.add(event)) {
                        LOGGER.info("[SmoothLift/LiftChime] 直梯上下楼提示音已移除（默认静音）：{} 未注册。"
                                + "想恢复原始语音：把 Repair.zip 放进 存档/MBM_Repair/ 后，在 /MBM help 里点「导入补丁」",
                                event);
                    }
                } else if (warnedMissingEvents.add(event)) {
                    LOGGER.warn("[SmoothLift/LiftChime] 声音事件 {} 没注册（模组的 sounds.json 没被加载？），"
                            + "这个直梯提示音不会出声", event);
                }
                return;
            }
            LiftMusicInstance inst = new LiftMusicInstance(event);
            inst.setPosition(pos, baseVolume, cabin);
            inst.setPitch(pitch);
            mc.getSoundManager().play(inst);
            raiseMaxGain(mc, inst);
            return;
        }
        // 【1.45】自定义（玩家导入的）素材：注入→播，逻辑复用扶梯那套（injectAudio + 自定义实例）。
        if (!EscalatorAudioPlayer.injectAudio(mc, customId)) {
            return; // 没同步到 / 解码失败 / 已被删除 → 静默跳过（日志已在 injectAudio 内部处理过）
        }
        playInstance(mc, event, customId, pos, baseVolume, pitch, cabin);
    }

    /**
     * 【1.43】注入路径的实例播放（自定义素材 / 补丁素材共用这一份）。
     *
     * <p>音量上限要**成对**放开，只做一半就还是「调到 100 以上完全没变化」：
     * ① {@code LiftMusicInstance} 实现 {@code GainManagedSound} → {@code SoundEngineVolumeMixin}
     * 不再把 {@code calculateVolume} 夹到原版的 1.0（这一步在 {@code play()} 之前就已经靠接口成立）；
     * ② 这里再把该 OpenAL 源的 {@code AL_MAX_GAIN} 抬到 {@code MAX_GAIN} —— 否则 OpenAL 自己会把
     * **有效增益**压回 1.0×（它默认就是 1.0）。
     * 该属性是按源保留的（引擎每 tick 只改 AL_GAIN / pitch / position，不碰它），
     * 所以开播时设一次即可；和 EscalatorChimePlayer 那边是同一套做法。
     */
    private static void playInstance(Minecraft mc, ResourceLocation event, String playbackId, Vec3 pos,
                                     float baseVolume, float pitch, MtrLiftAccess.Cabin cabin) {
        LiftMusicInstance inst = new LiftMusicInstance(event, playbackId);
        inst.setPosition(pos, baseVolume, cabin);
        inst.setPitch(pitch);
        mc.getSoundManager().play(inst);
        raiseMaxGain(mc, inst);
    }

    /** 见 {@link #playInstance} 的说明。 */
    private static void raiseMaxGain(Minecraft mc, LiftMusicInstance inst) {
        SoundEngine engine = mc.getSoundManager().soundEngine;
        ChannelAccess.ChannelHandle handle = engine.instanceToChannel.get(inst);
        if (handle != null) {
            handle.execute(ch -> AL10.alSourcef(ch.source, AL10.AL_MAX_GAIN, EscalatorAudioPlayer.MAX_GAIN));
        }
    }

    /**
     * 【补丁】内置事件 → 补丁/素材键（{@code liftmusic} / {@code up} / {@code down}）。
     * 认不出来返回 {@code null}（调用方按「没有补丁」处理）。
     */
    private static String builtinKeyOf(ResourceLocation event) {
        if (LIFT_MUSIC.equals(event)) {
            return "liftmusic";
        }
        if (LIFT_UP.equals(event)) {
            return "up";
        }
        if (LIFT_DOWN.equals(event)) {
            return "down";
        }
        return null;
    }

    /**
     * 清空「连播排期」和「门值记录」。
     *
     * <p>注意**不清** {@link #lastEnabled}：那一位是「日志只打一次」的状态，与播放无关。
     */
    private static void reset() {
        playsLeft = 0;
        nextPlayTick = 0L;
        seqPos = null;
        seqCabin = null;
        seqCustomId = null;
        lastDoor.clear();
        lastMove.clear();
    }

    /** 断开连接：停掉一切并清掉缓存（连设置缓存一起清，避免下一个世界沿用旧倍速）。 */
    public static void onDisconnect() {
        reset();
        cachedGeneration = -1L;
        cachedEnabled = true;
        cachedSpeed = EscalatorSpeedData.DEFAULT_LIFT_HELP_SPEED;
        cachedVolume = EscalatorSpeedData.DEFAULT_LIFT_HELP_VOLUME;
        cachedRound = RANGE_DEFAULT;
        cachedRoundY = RANGE_DEFAULT_Y;
        lastEnabled = true;
    }

    /** 直梯提示音开关（带代次缓存：只在同步包到达 / 断线时才真的查一次）。 */
    private static boolean liftHelpEnabled(Minecraft mc) {
        refreshSettings(mc);
        return cachedEnabled;
    }

    /** 直梯提示音倍速（同一份缓存）。 */
    private static float liftHelpSpeed(Minecraft mc) {
        refreshSettings(mc);
        return cachedSpeed;
    }

    /** 【1.43】直梯提示音音量 1~1000（同一份缓存）。 */
    private static int liftHelpVolume(Minecraft mc) {
        refreshSettings(mc);
        return cachedVolume;
    }

    /**
     * 【1.60】某项（up / down / open / close）**生效**的音量：该项单独调过用它，没调过（-1）回落共用默认。
     * 用同一个 {@link #cachedGeneration} 缓存（Manager 的镜像整体同步，一次刷新三项都新鲜）。
     */
    private static int liftToneVolume(Minecraft mc, String which) {
        refreshSettings(mc);
        return EscalatorSpeedManager.getLiftToneVolume(mc.level, which);
    }

    private static void refreshSettings(Minecraft mc) {
        long generation = EscalatorSpeedManager.clientLiftChimeGeneration();
        if (generation == cachedGeneration) {
            return;
        }
        cachedGeneration = generation;
        cachedEnabled = EscalatorSpeedManager.isLiftHelpEnabled(mc.level);
        cachedSpeed = EscalatorSpeedManager.getLiftHelpSpeed(mc.level);
        cachedVolume = EscalatorSpeedManager.getLiftHelpVolume(mc.level);
        cachedRound = EscalatorSpeedManager.getLiftHelpRound(mc.level);
        cachedRoundY = EscalatorSpeedManager.getLiftHelpRoundY(mc.level);
    }

    /**
     * 提示音（liftmusic.ogg / up.ogg / down.ogg，由 {@code event} 决定）的播放实例：
     * **一次性**（{@code looping = false}），播完由原版 {@code SoundEngine} 自己回收通道
     * —— 但**必须**实现 {@link TickableSoundInstance}：{@code AbstractSoundInstance} 本身
     * 并不实现它（javap 实测），只实现 {@code SoundInstance}；不实现就进不了
     * {@code SoundEngine.tickingSounds}，引擎压根不会每 tick 回来读音量，
     * 【1.51】的「出轿厢立刻降档」也就无从生效。
     *
     * <p>{@code attenuation = NONE} 表示「关掉 OpenAL 的距离增益，只保留声像」——
     * 音量由 {@link #spatialFactor}（轿厢内外 + 到直梯的距离，再乘 {@link #volumeFactor}）算，
     * 和扶梯那两个播放器同一套做法，这样「多远开始听不见」完全由我们的 {@link #RANGE_DEFAULT} 说了算，
     * 不受原版 16 格与声音来源滑块的组合影响。
     *
     * <p><b>【1.43】实现 {@link GainManagedSound}</b>：{@code /lifthelploud} 的音量上限是 1000
     * （= 10×），而原版 {@code SoundEngine.calculateVolume} 会把增益夹到 [0,1]，
     * 所以必须让 {@code SoundEngineVolumeMixin} 认得出本实例、放行到
     * {@link EscalatorAudioPlayer#MAX_GAIN}；配套的 {@code AL_MAX_GAIN} 在 {@link #play} 里抬。
     * 1.42 时这里刻意**没有**实现它（当时音量恒为 1.0，用不上），1.43 加音量后必须补上 ——
     * 只有接口没有 {@code AL_MAX_GAIN}（或反过来）都还是最多 1.0×。
     *
     * <p><b>【1.44】事件变成构造参数</b>（原先写死 liftmusic）：up/down 与开关门三者共用这一个
     * 实例类，音量/音高/距离的行为完全一致，不重复三份。
     */
    private static final class LiftMusicInstance extends AbstractSoundInstance implements TickableSoundInstance,
            GainManagedSound {

        private final String customId;

        /**
         * 【1.51】**不含**空间系数的设置音量（{@code /lifthelploud} / 该项音量 / 100）。
         * 真实音量 = 它 × {@link LiftChimePlayer#spatialFactor}，每 tick 重算。
         */
        private float baseVolume = 1.0f;

        /**
         * 【1.52】起播那一刻这条直梯的轿厢盒（{@code null} = 读不到尺寸 ⇒ 回落 1.5 格圆）。
         * 位置本身就取起播时的，轿厢盒同理**不再刷新**：一次提示音只响几秒，中途轿厢不会变形。
         */
        private MtrLiftAccess.Cabin cabin;

        LiftMusicInstance(ResourceLocation event) {
            this(event, null);
        }

        /** 【1.45】{@code customId != null} = 玩家导入的音频（走 injectAudio 分支，不读资源包）。 */
        LiftMusicInstance(ResourceLocation event, String customId) {
            super(event, SoundSource.BLOCKS, RandomSource.create());
            this.customId = customId;
            this.looping = false;
            this.attenuation = SoundInstance.Attenuation.NONE;
            this.relative = false;
            this.volume = 1.0f;
            this.pitch = 1.0f;
        }

        /** 【1.45】自定义素材时把事件解析成「引擎缓存里那段注入的音频」（仿扶梯 ChimeInstance）。 */
        @Override
        public WeighedSoundEvents resolve(SoundManager soundManager) {
            if (customId == null) {
                return super.resolve(soundManager);
            }
            ResourceLocation name = EscalatorAudioPlayer.soundLocation(customId);
            Sound s = new Sound(name.toString(), ConstantFloat.of(1.0F), ConstantFloat.of(1.0F),
                    1, Sound.Type.FILE, false, false, 0);
            this.sound = s;
            WeighedSoundEvents events = new WeighedSoundEvents(name, null);
            events.addSound(s);
            return events;
        }

        /**
         * 【1.51】摆好声源位置 + 记下**设置音量**（不含空间系数），并立刻按玩家当前位置算一次
         * 初始音量 —— 这样开播当刻就是正确音量（既不炸一下、也没有开头空白）。
         */
        void setPosition(Vec3 pos, float baseVolume, MtrLiftAccess.Cabin cabin) {
            this.x = pos.x;
            this.y = pos.y;
            this.z = pos.z;
            this.baseVolume = baseVolume;
            this.cabin = cabin;
            this.volume = baseVolume * spatialFactor(playerPos(Minecraft.getInstance()), pos, cabin);
        }

        /**
         * 【1.51】★ 每 tick 按玩家**当前位置**重算音量。
         *
         * <p><b>为什么必须在这里算</b>：{@code SoundEngine} 的 {@code tickNonPaused()} 每 tick
         * 对 {@code tickingSounds} 里的每个实例依次调 {@code canPlaySound()} → {@link #tick()} →
         * {@code isStopped()} → {@code calculateVolume(this)} → {@code calculatePitch(this)}，
         * 再把这些值 {@code ChannelHandle.execute(...)} 写进 OpenAL 源
         * （javap 实测：offset 79/93/99/117/123/177 那一串）。
         * 也就是说**引擎每 tick 都重读本实例的字段**，而本实例 {@code attenuation = NONE}
         * 关掉了 OpenAL 自己的距离增益 ⇒ 音量完全由 {@code this.volume} 说了算。
         * 旧代码只在起播时摆一次这个字段 ⇒ 「在轿厢里按下按钮、马上走出来」会一直按那一刻的
         * 满音量播完（用户报的正是这个病）。
         *
         * <p>位置保持起播时那次（{@code relative=false}，引擎每 tick 把它写进声源）：
         * 轿厢竖直移动不影响「在不在轿厢里」的**水平**判定，所以不必跟着 MTR 的楼层方块跳。
         */
        @Override
        public void tick() {
            Minecraft mc = Minecraft.getInstance();
            this.volume = baseVolume
                    * spatialFactor(playerPos(mc), new Vec3(this.x, this.y, this.z), this.cabin);
        }

        /**
         * 【1.51】★ 恒为 {@code false}：一次性音效由**引擎自己**在通道播完时回收
         * （{@code SoundEngine.tickNonPaused} 扫 {@code instanceToChannel}，通道结束就把它从
         * {@code instanceToChannel} 和 {@code tickingSounds} 一并摘掉 —— javap 实测 offset 416~435）。
         * 这里返回 true 会提前把它判死，返回 false 才是「交给引擎」。
         *
         * <p>（{@code TickableSoundInstance} 把 {@code isStopped()} 声明成抽象方法，
         * {@code AbstractSoundInstance} 没实现它，所以必须自己写一个 —— 扶梯的
         * {@code ChimeInstance} 同理。）
         */
        @Override
        public boolean isStopped() {
            return false;
        }

        void setPitch(float pitch) {
            this.pitch = pitch;
        }
    }
}
