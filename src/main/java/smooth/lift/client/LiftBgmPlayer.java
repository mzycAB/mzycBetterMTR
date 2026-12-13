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
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.openal.AL10;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import smooth.lift.EscalatorSpeedData;
import smooth.lift.EscalatorSpeedManager;

import java.util.List;

/**
 * 【1.39.11182】电梯 BGM：直梯（MTR Lift）**移动时循环播放**玩家自己导入的 ogg。
 *
 * <h2>与开关门提示音的区别（用户点名：样式一样，只差这一条）</h2>
 * <ul>
 *   <li>{@link LiftChimePlayer} 是**事件性**的：门值一跳变，按排期播几下就完；</li>
 *   <li>本播放器是**持续性**的：只要附近有一条直梯在动（有目标楼层 / 位置在变），
 *       就把选中的 ogg 以 {@code looping = true} 挂在它身上；
 *       真正停稳（方向 NONE 且位置连续若干 tick 不变）或玩家走远/换世界，才把实例判停。</li>
 * </ul>
 *
 * <p>★ <b>没有默认音频</b>：{@code /liftbgm} 的取值只有「不播」与
 * {@code MBM_Audio/lift/liftbgm} 里导入过的文件名两种。没有内置 ogg、也不回落 liftmusic，
 * 所以不设就是彻底静音（用户点名「要用户自己导入」）。
 *
 * <h2>★★【1.40】BGM 取哪一条：按「这条直梯的竖井列」查</h2>
 * 与 {@link LiftChimePlayer} 同一套身份：{@code liftToneKeyNear(lift.x(), lift.z())}。
 * 石斧右键楼层轨道打开的界面改的就是这一条 ⇒ 播放端必须按**这条直梯**取素材，
 * 否则「界面里只改这一条、结果别的电梯也变了」或者反过来（界面改了却听不到）。
 *
 * <h2>★★【1.40】跟随玩家 / 行进途中不许中断（用户点名）</h2>
 * 症状：「电梯 BGM 移动一会就停止播放」。两个根因都堵掉：
 * <ol>
 *   <li><b>声源不跟着轿厢</b>：旧实现把声源钉在 {@link MtrLiftAccess.LiftView#y()} 上，
 *       而那个 y 是「车门那一端」（MTR4 是最近楼层），轿厢一走远，音量按
 *       {@code /lifthelpround} 的垂直范围线性淡到 0 ⇒ 听起来就是「响一下没了」。</li>
 *   <li><b>「在动」判得太死</b>：{@code move() != NONE} 只要有一 tick 抖成 NONE，旧实现立刻判停、
 *       下一 tick 再重新起播（循环从头开始，听感同样是「断了」）。</li>
 * </ol>
 * 现在的做法：
 * <ul>
 *   <li>玩家**在轿厢里 / 贴着竖井列**（见 {@link #riding}）⇒ 声源直接摆在**玩家自己身上**、
 *       音量 100% ⇒ 乘梯全程跟着玩家走，绝不会因为轿厢远离「端点」而淡出；</li>
 *   <li>在动 = {@code move() != NONE} <b>或</b> y 相对上一 tick 有位移 ⇒ MTR 偶发的一 tick NONE
 *       不会把循环判停；真停稳要连续 {@link #IDLE_GRACE_TICKS} tick 不动才收；</li>
 *   <li>锁定同一条直梯（{@link #activeLiftId}）：不因为「最近的那条换人了」而中途换源重开。</li>
 * </ul>
 *
 * <h2>音量</h2>
 * 有**自己**的旋钮（UI 里「电梯BGM设置…」右边的输入框；-1 = 跟随共用默认
 * {@code /lifthelploud}）。音量 &gt; 100 仍然要成对放开（{@link GainManagedSound} +
 * 抬 {@code AL_MAX_GAIN}），与 {@link LiftChimePlayer} 同一套做法。
 *
 * <p>★ 1.18.2 平台差异：{@code new ResourceLocation}（无 fromNamespaceAndPath）、
 * {@code AbstractSoundInstance} 两参构造（无 RandomSource）、{@code Sound} 用
 * {@code (String, float, float, …)}（无 ConstantFloat）。
 */
public final class LiftBgmPlayer {

    private static final Logger LOGGER = LoggerFactory.getLogger("smoothlift");

    /** 占位事件：自定义素材走注入，{@code resolve()} 会把事件换成注入进去的那一段。 */
    private static final ResourceLocation PLACEHOLDER_EVENT =
            new ResourceLocation("smoothlift", "audio/liftmusic");

    /** 【1.40】判「真停稳」的宽限：连续这么多 tick 既没方向也没位移才收掉 BGM（约 0.5 秒）。 */
    private static final int IDLE_GRACE_TICKS = 10;

    /** 【1.40】玩家离这条直梯多远就不该再听了（水平 / 垂直，格）。 */
    private static final double MAX_HORIZONTAL_DISTANCE = 32.0;
    private static final double MAX_VERTICAL_DISTANCE = 48.0;

    /** 【1.40】「贴着竖井列」的水平容差（格）：在此范围内算「人就在这条直梯上」。 */
    private static final double SHAFT_HORIZONTAL_EPS = 2.0;

    /** 当前正在循环的那一条实例；{@code null} = 没在播。 */
    private static LiftBgmInstance current;
    /** 当前实例用的素材名（改了就要重开一条）。 */
    private static String currentAudioId;

    /** 【1.40】锁定的那条直梯 ID（快照里找不到才重新挑）。 */
    private static long activeLiftId = Long.MIN_VALUE;
    /** 【1.40】上一 tick 锁定的那条直梯的 y（判「位置在变」用）。 */
    private static double lastLiftY = Double.NaN;
    /** 【1.40】连续「没方向也没位移」的 tick 数。 */
    private static int idleTicks;

    private LiftBgmPlayer() {
    }

    /** 每客户端刻：找「玩家所在 / 最近的、正在动」的直梯，维持/切换/停掉循环实例。 */
    public static void onClientTick(Minecraft mc) {
        if (mc.level == null || mc.player == null) {
            stop();
            return;
        }
        Vec3 playerPos = mc.player.position();
        MtrLiftAccess.LiftView lift = selectLift(mc, playerPos);
        if (lift == null) {
            stop();
            return;
        }

        // 「还在动」：有方向 或 位置相对上一 tick 变了。
        //   ★ 位置也要看：MTR 的方向是每 tick 从待办指令重算的，偶发一 tick NONE
        //     不能让循环中途判停（旧实现就是在这里断的）。
        double dy = Double.isNaN(lastLiftY) ? 0.0 : Math.abs(lift.y() - lastLiftY);
        lastLiftY = lift.y();
        boolean moving = lift.move() != MtrLiftAccess.Move.NONE || dy > 0.02;
        idleTicks = moving ? 0 : idleTicks + 1;
        if (idleTicks > IDLE_GRACE_TICKS) {
            stop();
            return;
        }

        // 【1.40】素材按「这条直梯的竖井列」取（单独设置优先，否则维度默认）。
        long shaftKey = EscalatorSpeedManager.liftToneKeyNear(lift.x(), lift.z());
        String audioId = EscalatorSpeedManager.getLiftBgmAudio(mc.level, shaftKey);
        if (EscalatorSpeedData.LIFT_BGM_OFF.equals(audioId)) {
            stop();
            return;
        }

        // 【1.40】在轿厢里 ⇒ 声源跟着玩家本人走、满音量；否则挂在轿厢中心（会按距离淡出）。
        boolean riding = riding(playerPos, lift);
        Vec3 source = riding ? playerPos : carPos(lift);
        float base = EscalatorSpeedData.clampLiftHelpVolume(
                EscalatorSpeedManager.getLiftBgmVolume(mc.level)) / 100.0f;

        // 素材换了 / 实例已被引擎回收 ⇒ 重新注入并起播；否则只更新位置与音量，绝不打断循环。
        if (current == null || current.isStopped() || !audioId.equals(currentAudioId)) {
            stop();
            if (!EscalatorAudioPlayer.injectAudio(mc, audioId)) {
                return; // 字节还没同步到 / 解码失败：下一 tick 再试，不刷屏
            }
            LiftBgmInstance inst = new LiftBgmInstance(audioId);
            inst.place(source, base, riding, mc);
            mc.getSoundManager().play(inst);
            raiseMaxGain(mc, inst);
            current = inst;
            currentAudioId = audioId;
            LOGGER.info("[SmoothLift/LiftBgm] 电梯 #{} 开始移动 → 循环播放 BGM「{}」（竖井 {}）",
                    lift.id(), audioId, shaftKey);
            return;
        }
        current.place(source, base, riding, mc);
    }

    /**
     * 【1.40】挑这一 tick 该盯着哪条直梯：
     * <ol>
     *   <li>先看 {@link #activeLiftId} 还在不在快照里、玩家有没有走太远 —— 在就继续用它
     *       （不因为「旁边另一条更近」而中途换源，换源等于循环从头开始）；</li>
     *   <li>否则挑「离玩家最近、且正在动（有方向）」的那条；</li>
     *   <li>都没有 ⇒ {@code null}（收掉 BGM）。</li>
     * </ol>
     */
    private static MtrLiftAccess.LiftView selectLift(Minecraft mc, Vec3 playerPos) {
        List<MtrLiftAccess.LiftView> lifts = MtrLiftAccess.snapshot(mc.level);
        if (lifts.isEmpty()) {
            activeLiftId = Long.MIN_VALUE;
            lastLiftY = Double.NaN;
            return null;
        }
        MtrLiftAccess.LiftView locked = null;
        for (MtrLiftAccess.LiftView lift : lifts) {
            if (lift.id() == activeLiftId) {
                locked = lift;
                break;
            }
        }
        if (locked != null && !tooFar(playerPos, locked)) {
            return locked;
        }
        MtrLiftAccess.LiftView best = null;
        // ★【1.40 性能】只比**平方距离**（与真实距离同序）：不再给每条直梯 new 一个 Vec3、
        //   也不再开方 —— 这里要的只是「谁最近」，用不到那个绝对值。
        double bestSqr = Double.MAX_VALUE;
        for (MtrLiftAccess.LiftView lift : lifts) {
            if (lift.move() == MtrLiftAccess.Move.NONE || tooFar(playerPos, lift)) {
                continue;
            }
            double dx = lift.x() - playerPos.x;
            double dy = lift.y() - playerPos.y;
            double dz = lift.z() - playerPos.z;
            double distSqr = dx * dx + dy * dy + dz * dz;
            if (distSqr < bestSqr) {
                bestSqr = distSqr;
                best = lift;
            }
        }
        if (best == null) {
            // 没有可盯的直梯：锁定与位移基准一起作废（下次重新挑一条）
            activeLiftId = Long.MIN_VALUE;
            lastLiftY = Double.NaN;
            idleTicks = 0;
            return null;
        }
        if (best.id() != activeLiftId) {
            // 换了一条直梯：位移基准重置，否则第一 tick 会把「两条直梯的 y 差」当成在移动
            activeLiftId = best.id();
            lastLiftY = Double.NaN;
            idleTicks = 0;
        }
        return best;
    }

    /** 玩家离这条直梯太远（水平或垂直超出上限）⇒ 不该再占着播放实例。 */
    private static boolean tooFar(Vec3 playerPos, MtrLiftAccess.LiftView lift) {
        double dxz = Math.hypot(playerPos.x - lift.x(), playerPos.z - lift.z());
        double dy = Math.abs(playerPos.y - lift.y());
        return dxz > MAX_HORIZONTAL_DISTANCE || dy > MAX_VERTICAL_DISTANCE;
    }

    /**
     * 【1.40】这条直梯**轿厢中心**的世界坐标（声源摆这里，不摆「车门端点」）。
     *
     * <p>读得到真实几何（MTR「直梯自定义」里的宽度/深度/高度 + 偏移）就用它：
     * {@code centerX/centerZ} 已经加过偏移、{@code baseY} 是轿厢底面 ⇒ 取「底面 + 半个高度」。
     * 读不到就回落 MTR 给的端点坐标（与 {@link LiftChimePlayer} 的兜底同一口径）。
     */
    private static Vec3 carPos(MtrLiftAccess.LiftView lift) {
        MtrLiftAccess.Cabin cabin = lift.cabin();
        if (cabin != null && cabin.height() > 0.0) {
            return new Vec3(cabin.centerX(), cabin.baseY() + cabin.height() / 2.0, cabin.centerZ());
        }
        return new Vec3(lift.x(), lift.y(), lift.z());
    }

    /**
     * 【1.40】玩家是不是「在这条直梯的轿厢里 / 贴着竖井列」。
     *
     * <p>判据刻意宽松一点（BGM 是背景音乐，判严了就会「乘梯中途突然没声」）：
     * <ul>
     *   <li>水平：读得到真实轿厢盒时按「半宽 / 半深 + 余量」（**带偏移**，宽轿厢不会被切在厢内），
     *       读不到就回落「到车门端点 {@link #SHAFT_HORIZONTAL_EPS} 格」；</li>
     *   <li>垂直：按 {@code 高度 + 相邻楼层间距} 放容差
     *       （{@code getCurrentFloor()} 取的是所在那段的**较近一端**，行进中最多偏一整段，
     *       与 {@link LiftChimePlayer} 的同名容差同理）；读不到就退化成 3 格。</li>
     * </ul>
     */
    private static boolean riding(Vec3 playerPos, MtrLiftAccess.LiftView lift) {
        MtrLiftAccess.Cabin cabin = lift.cabin();
        double cx;
        double cz;
        double allowX;
        double allowZ;
        double yMin;
        double yMax;
        if (cabin != null && cabin.halfWidth() > 0.0 && cabin.halfDepth() > 0.0) {
            cx = cabin.centerX();
            cz = cabin.centerZ();
            allowX = cabin.halfWidth() + 1.5;
            allowZ = cabin.halfDepth() + 1.5;
            double slack = cabin.spacing() > 0.0 ? cabin.spacing() + 1.0 : 3.0;
            yMin = cabin.baseY() - slack;
            yMax = cabin.baseY() + Math.max(cabin.height(), 2.0) + slack;
        } else {
            cx = lift.x();
            cz = lift.z();
            allowX = SHAFT_HORIZONTAL_EPS;
            allowZ = SHAFT_HORIZONTAL_EPS;
            yMin = lift.y() - 3.0;
            yMax = lift.y() + 3.0;
        }
        if (Math.abs(playerPos.x - cx) > allowX || Math.abs(playerPos.z - cz) > allowZ) {
            return false;
        }
        return playerPos.y >= yMin && playerPos.y <= yMax;
    }

    /** 停掉当前循环（把实例判停，交给原版 SoundEngine 回收通道）。 */
    private static void stop() {
        LiftBgmInstance inst = current;
        current = null;
        currentAudioId = null;
        if (inst != null) {
            inst.markStopped();
        }
    }

    /** 断线 / 换世界：实例与素材缓存一起作废。 */
    public static void onDisconnect() {
        stop();
        activeLiftId = Long.MIN_VALUE;
        lastLiftY = Double.NaN;
        idleTicks = 0;
    }

    /** 见 {@link LiftChimePlayer} 里同名方法：音量上限要「实例 + OpenAL 源」成对放开。 */
    private static void raiseMaxGain(Minecraft mc, LiftBgmInstance inst) {
        SoundEngine engine = mc.getSoundManager().soundEngine;
        ChannelAccess.ChannelHandle handle = engine.instanceToChannel.get(inst);
        if (handle != null) {
            handle.execute(ch -> AL10.alSourcef(ch.source, AL10.AL_MAX_GAIN, EscalatorAudioPlayer.MAX_GAIN));
        }
    }

    /**
     * 距离增益：水平 / 垂直两维各按 {@code /lifthelpround} 线性淡出、取较小值。
     * 玩家不在世界里时按「贴脸」处理（与项目里其它播放器同一口径）。
     *
     * <p>★【1.40】只有「玩家不在轿厢里」时才用这条曲线 —— 在轿厢里直接 100%（见 {@link #riding}）。
     */
    private static float spatialGain(Minecraft mc, Vec3 pos) {
        if (mc.player == null || mc.level == null) {
            return 1.0f;
        }
        Vec3 player = mc.player.position();
        double roundXz = Math.max(1, EscalatorSpeedManager.getLiftHelpRound(mc.level));
        double roundY = Math.max(1, EscalatorSpeedManager.getLiftHelpRoundY(mc.level));
        double dxz = Math.hypot(player.x - pos.x, player.z - pos.z);
        double dy = Math.abs(player.y - pos.y);
        double f = Math.min(1.0 - dxz / roundXz, 1.0 - dy / roundY);
        return (float) Math.max(0.0f, f);
    }

    /**
     * 循环播放实例：{@code looping = true}，{@code isStopped()} 由本模组自己控制
     * （一次性实例能靠引擎「播完自动回收」，循环实例不会自己结束，必须我们判停）。
     */
    private static final class LiftBgmInstance extends AbstractSoundInstance
            implements TickableSoundInstance, GainManagedSound {

        private final String customId;
        private float baseVolume;
        /** 【1.40】声源是不是「贴在玩家身上」（是就不做距离衰减）。 */
        private boolean followsPlayer;
        private boolean stopped;

        LiftBgmInstance(String customId) {
            // 1.18.2 的 AbstractSoundInstance 构造是两参 (ResourceLocation, SoundSource)
            super(PLACEHOLDER_EVENT, SoundSource.BLOCKS);
            this.customId = customId;
            this.looping = true;
            this.attenuation = SoundInstance.Attenuation.NONE;
            this.relative = false;
            this.volume = 0.0f;
            this.pitch = 1.0f;
        }

        /** 每 tick 更新声源位置（跟着轿厢 / 玩家走）+ 设置音量；音量按玩家当前位置现算。 */
        void place(Vec3 pos, float baseVolume, boolean riding, Minecraft mc) {
            this.x = pos.x;
            this.y = pos.y;
            this.z = pos.z;
            this.baseVolume = baseVolume;
            this.followsPlayer = riding;
            this.volume = riding ? baseVolume : baseVolume * spatialGain(mc, pos);
        }

        @Override
        public void tick() {
            if (stopped) {
                this.volume = 0.0f;
                return;
            }
            Minecraft mc = Minecraft.getInstance();
            // 贴玩家时（乘梯途中）没有再算距离的意义，直接满音量 —— 也避免玩家自己走动时被距离算成 0。
            this.volume = followsPlayer ? baseVolume
                    : baseVolume * spatialGain(mc, new Vec3(this.x, this.y, this.z));
        }

        @Override
        public boolean isStopped() {
            return stopped;
        }

        void markStopped() {
            this.stopped = true;
            this.volume = 0.0f;
        }

        /** 自定义素材：把事件解析成「引擎缓存里那段注入的音频」。 */
        @Override
        public WeighedSoundEvents resolve(SoundManager soundManager) {
            ResourceLocation name = EscalatorAudioPlayer.soundLocation(customId);
            // 1.18.2 的 Sound 构造是 (String 路径, float 音量, float 音调, …)
            Sound s = new Sound(name.toString(), 1.0F, 1.0F,
                    1, Sound.Type.FILE, false, false, 0);
            this.sound = s;
            WeighedSoundEvents events = new WeighedSoundEvents(name, null);
            events.addSound(s);
            return events;
        }
    }
}
