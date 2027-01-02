package com.filmcam.app.camera

/**
 * 方案③：app 层等效 TTL —— **预闪差分**反解直闪曝光（11-14 23:3x）。
 *
 * 背景：公开 Camera2 三条联动入口全部证伪（precapture 不收敛 / 解除钳制带爆
 * 主体 / 场景模式无实效），方案A 反馈闭环 +0.6EV 封顶。剩下的差距 = 闪光
 * 功率随距离联动——拿不到，但**预闪本身就是测光脉冲**：
 *
 *  - 环境测光：预览 AE 收敛值 `ambientIso × ambientSec`（相机对「只有环境光」
 *    的场景想要的曝光量 P_a）；
 *  - 闪光测光：precapture 窗口内**最小** ISO×快门乘积 `flashIso × flashSec`
 *    （ALWAYS_FLASH 武装下 HAL 对「环境光 + 预闪」场景想要的曝光量 P_f）。
 *    场景被预闪照亮得越多，P_f 越小。第一轮实测：近距手掌 2733~3984、
 *    远距 18700~50270——跨 7 倍正好是距离衰减。
 *
 * 两帧差分给出 ratio = P_a / P_f = (La + Lf) / La，ratio 大 = 主体近 = 该少给
 * 曝光。P = k × P_f 中的 k 即预闪→正式帧的功率换算系数：预闪与正式帧用同一
 * 颗 LED、同一距离衰减、同一场景反射，AE 已经把正确量级算出来了，所以
 * **k≈1 而不是与距离无关的大常数**（第一轮 k=9.4 系单点拟合，已判死）。
 *
 * 锚定（第二轮校准，11-14 真机判死第一轮后落值）：k=9.4 是单点拟合
 * （3600≈9.4×384），实测预闪 AE 在近距手掌给出 P_f=2733~3984——同一颗灯、
 * 同一距离衰减、同一反射，**P_f 本身就是该灯该距离的正确曝光量级**，
 * 乘 9.4 = 凭空过曝 3.2EV，且 9.4×2733=25690 ≫ 帽，导致所有命中帧全部
 * 撞 5609、近距手掌零纹理白板（取证 tmp/ttl_1114/verdict.html）。故
 * **k=1.0：近距钉回 2733~3984（历史可接受 3600 附近）**；ratio 方向本来
 * 就对（ratio 大=近=该少给），错的是放大方向。
 *
 * 帽（第三轮，11-15 方案B）：k=1 验证成立后，近距过曝改由 P_f 逐帧接管，
 * 全局帽 5609 对远距只剩副作用（远距 P_f=29334~48411 被抽到 5609 =
 * 欠曝 2.4~3.1EV）。帽改 20810 = ISO250×83.24ms 快门包线：vc87 慢同步
 * 实验已实测该档暗场景 mean 100.3 / p50 102 追平 FIMO（113.2/105），当时
 * 判死唯一原因是近距手掌死白——那正是 TTL 接管的部分。半身人像 P_f
 * 11998~13557 也随之解禁（+1.0~1.1EV，主体受光随快门增长的风险由真机验）。
 *
 * 近距距离帽（第四轮，11-15 B2 真机后落值）：上一轮 `ratio ≥ 20 → P ≤ 4200`
 * 判据是错的——ratio 量的是「环境多亮」而非「主体多近」，关灯就掉 4~5 倍，
 * 20cm 手掌只有 12.5、2m 房间反而更高，真机 5 张一次没触发，而 20cm 手掌
 * （P_f=4116）依旧零纹理白板（取证 tmp/ttl_1114/b2_verdict.html）。
 *
 * 真实规律是**主体归一化曝光 P/d²**（ISO·ms·m²）：30cm/3107=34.5k、
 * 30cm/3767=41.9k、50cm/9568=38.3k 都落在 34.5k~41.9k 这条正确线上，唯独
 * 20cm/4116=102.9k 偏 2.4×——即 **P_f 在 30~50cm 是准的，极近距(<25cm) HAL
 * 的闪光测光开始失灵**（预闪帧被手掌占满、边缘溢出，AE 给的量反而偏大）。
 *
 * ⚠️ 范围限定（第四轮 D1 真机）：常数 40,000 是拿**手掌**（浅色高反射）标定的，
 * 一开始按 d<0.8m 全域介入，结果 37cm 自拍被砍到 5388 → 脸发黑（mean 25.7，
 * 同场景 B2 轮 14397 时是 61）。而 30cm 手掌在 k=1 直采 3107~3984 本来就正常
 * ⇒ 真正需要距离帽的只有 <25cm 这一档，故介入范围收为 d < 0.25m
 * （0.25m 处上限 2500、0.20m 处 1600，实测 22cm/2007 成像纹理完整）。
 *
 * 安全链：
 *  1. ratio < 2（预闪没明显照亮场景 / 采样失败）→ 回退既有 vc83+反馈行为；
 *  2. P ≤ ambientProduct × 1.2（亮场景不许比环境测光超 0.26EV，防补光过爆）；
 *  3. P ≤ 20810（ISO250×快门包线，远距用满；近距靠 P_f 直采自保护）；
 *  3b. d < 0.25m 时 P ≤ PRODUCT_PER_M2 × d²（极近距帽，d 无效则不介入）；
 *  4. ISO≤250 与 -0.7EV 锚不动，快门 ≤ 83.24ms、夹设备真实范围。
 *
 * 本对象刻意零 Android import，规则纯 Kotlin 可单测。
 */
object FlashTtl {

    /**
     * 主体曝光增益 k。第二轮校准（11-15）：预闪 AE 已算出正确量级，直接采用
     * （k=1.0，近距 2733~3984 落在 vc83 可用 3600 附近）；k=9.4 已真机判死。
     * 若近距仍偏白再落 0.8~0.9。
     */
    const val TTL_GAIN = 1.0f

    /**
     * 第三轮帽（11-15 方案B）：ISO250 × 83.24ms 快门包线 = 20810。近距过曝
     * 已由 P_f 直采逐帧接管，帽只管上限；vc87 实测该档远距 mean 100.3 追平
     * FIMO。与 Camera2Controller.FLASH_UNCLAMP_MAX_PRODUCT 同值。
     */
    const val MAX_PRODUCT = 20810f

    /**
     * 主体亮度常数（ISO·ms·m²）：正确成像实测带 34,500~41,900，取上沿 40,000
     * 作上限——即 `P ≤ 40000 × d²`。
     */
    const val PRODUCT_PER_M2 = 40000f

    /**
     * 距离帽介入范围：**只有 d < 0.25m 才夹**（极近距 HAL 闪光测光失灵的那一档）。
     * D1 真机教训：常数按手掌标定，如果扩到 0.8m 会把 37cm 自拍的人脸砍黑；
     * 而 30~59cm 的主体用 P_f 直采本来就是准的，不需要任何距离干预。
     */
    const val NEAR_RANGE_M = 0.25f

    /** 对焦距离可信下限（m）：更小视为超近/无效读数，不介入。 */
    const val MIN_VALID_DISTANCE_M = 0.05f

    /** 下限：极近距 P_f 很小时也别把快门压到闪不匀的程度。 */
    const val MIN_PRODUCT = 900f

    /** 亮场景护栏：P 最多比环境测光想要的量多 20%（+0.26EV）。 */
    const val AMBIENT_HEADROOM = 1.2f

    /**
     * 回退路径的**直闪锚定曝光量**（ISO·ms）—— 2027-01-01 19:40~19:43 真机 10 张标定。
     *
     * 背景：同一间暗房里 10 张直闪，TTL 差分 9 张失败（pair 两帧的 ISO×快门几乎
     * 相同，ratio≈1.0），实际全靠回退。旧回退把目标挂在 ALWAYS_FLASH 预览 AE 的
     * 环境曝光量 P_a 上（再按 1.4e-5·P_a/d² 折减），但该读数被 HAL「闪光会补光」
     * 的预判压低、并随取景内容在 520~5046 之间抖 3EV，与画面亮度无关：
     *   - 01 号 d=0.403m P_a=2568 → 回退 2102 → ISO253×8.4ms → 观感最好（人脸 p50 112）
     *   - 02 号 d=0.380m P_a=889  → 回退  819 → ISO90×9.2ms  → 偏暗（p50 95，眼周发沉）
     *   - 05/06 号 d=0.54m P_a≈1650 → 回退 1500~1600 → ISO164×9.3ms → 主体欠曝
     *   - 07/08 号 P_a=520 → 回退 510 → ISO53×9.8ms → 近黑
     *   - 09/10 号 P_a=1179~1369 → 回退 1131~1299 → 主体暗（p90 142~163）
     *   - 04 号是唯一 TTL 命中的：targetP=2338 → ISO250×9.35ms → 观感同样最好（p50 106）
     *
     * 物理口径：AE_OFF + FLASH_MODE_SINGLE 下 LED 随曝光窗口持续点亮，主体受光只由
     * ISO×快门 决定；环境读数与「该给多少」无关。
     *
     * 第二轮真机校正（19:49~19:50 同一算法 8 张，全部 targetP=2250/ISO250/9.0ms）：
     *  - 暗房/白墙自拍 01~03（人脸 p50 138~150，02 额头鼻梁洗白）：偏亮约 +0.4EV
     *  - 暖光客厅 05~07（背景黄墙已亮，人脸 p50 183~188/红通道饱和）：同样偏亮
     *  - 04（台灯）与 08（黑毛衣半身）正常
     * 对照 19:40 轮“好片”人脸 p50=106~112，2250 需要回收约 0.35EV。
     * 锚点最终取 **1800**（1800/2250 = -0.32EV）：暗房落在 100 左右仍属好片带，
     * 亮一点的房间不再洗白；仍距过曝下界 5609 有 1.6EV 余量。
     */
    const val FALLBACK_ANCHOR_PRODUCT = 1800f

    /**
     * 环境读数可信上限（ISO·ms）：P_a 低于此值才可能是真白天/强光，允许用
     * P_a×1.2 把锚点收回去防过曝；室内/暗场（本机实测 520~13497）一律用锚点。
     *
     * ⚠️ 单靠 P_a 会误判（01-01 20:11 真机 492515/03）：HAL 在 ALWAYS_FLASH 预览
     * 下预判「闪光会补光」而把 ISO 压到 34、快门仍给 8.33ms → P_a=283 < 400，
     * 旧护栏把目标收到 340（1.36ms），成片全黑（mean 10.9）。真强光 AE 一定给
     * 极短快门（≤3ms），而闪光预判压 ISO 时快门照常 8~30ms，故加双条件。
     */
    const val FALLBACK_AMBIENT_TRUST_BELOW = 400f
    const val FALLBACK_AMBIENT_TRUST_MAX_SEC = 0.003f

    /**
     * 回退路径目标曝光量（ISO·ms）：暗场锚定 [FALLBACK_ANCHOR_PRODUCT]，真强光
     * （低 P_a 且短快门）按环境量收回，极近距（<0.25m）沿用距离帽。输入非法返回 0。
     */
    fun fallbackTargetProduct(ambientIso: Int, ambientSec: Float, distanceM: Float?): Float {
        if (ambientIso <= 0 || ambientSec <= 0f) return 0f
        val amb = ambientIso * ambientSec * 1000f
        var p = FALLBACK_ANCHOR_PRODUCT
        if (amb < FALLBACK_AMBIENT_TRUST_BELOW && ambientSec <= FALLBACK_AMBIENT_TRUST_MAX_SEC) {
            p = minOf(p, amb * AMBIENT_HEADROOM)
        }
        if (distanceM != null &&
            distanceM >= MIN_VALID_DISTANCE_M &&
            distanceM < NEAR_RANGE_M
        ) {
            p = minOf(p, PRODUCT_PER_M2 * distanceM * distanceM)
        }
        return p
    }

    /** 成片反馈闭环可作用到直闪目标的乘子窗（与 FlashFeedbackLoop 的 ±EV 同量级）。 */
    const val FEEDBACK_MIN_SCALE = 0.5f
    const val FEEDBACK_MAX_SCALE = 1.52f

    /**
     * 反馈调整后目标的硬顶（ISO·ms）：只作极端保险，正常闭环达不到。
     * 01-01 20:10~20:19 真机 13 张：硬顶 2100 把闭环顶格（scale 1.516）的
     * 2729 硬砍回 2100，暗场黑衣帧（mean 22~57）连续 10 次判 dark 却再也
     * 上探不动 → 顶格等于失效。放宽到 3200：实际最大 1800×1.516=2729
     * （距过曝下界 5609 尚有 1.04EV），闭环 over 判定会自动回落。
     */
    const val FEEDBACK_MAX_TARGET = 3200f

    /**
     * 直闪曝光目标的统一收口（2027-01-01 19:55~19:57 真机 6 张）。
     *
     * 1. **目标不得低于同场景回退目标**：19:55 轮 03/06 差分命中给出
     *    900/989，比回退锚点 1800 暗近 1EV，成片中心 mean 40/21、DNG p90
     *    196/197（回退帧 336~342）；20:24 轮命中又给出 4346/7553 撞硬顶 3200，
     *    比同批回退亮 0.8EV。差分只量到「预闪把环境测光推亮多少」，与主体
     *    需要的光没有稳定关系，故 20:31 起调用侧命中/回退统一传 floorP，
     *    solve 仅留作日志诊断；本函数保留托底能力防御未来再接回。
     * 2. **接上成片反馈闭环**：旧闭环只乘 3600 的安全帽，而实际目标 900~1800
     *    永远碰不到帽 → 本轮 6 张判定 over/dark×5、scale 推到 1.516 却空转，
     *    暗场一张都没被提亮。这里让 dark 上探 / over 回收真正改变下一张。
     * 3. 两端由 [MIN_PRODUCT] 与 [FEEDBACK_MAX_TARGET] 兜住，不近黑也不过曝。
     *
     * @param product 求解/回退算出的目标（ISO·ms）
     * @param floorProduct 同场景的回退目标（白天收回时同步降低，避免白天过曝）
     * @param feedbackScale [FlashFeedbackLoop.productScale]
     */
    fun finalizeTargetProduct(product: Float, floorProduct: Float, feedbackScale: Float): Float {
        if (product <= 0f) return 0f
        val base = maxOf(product, floorProduct)
        // 白天强光收回 / 极近距距离帽：既有安全链优先，闭环一律不介入
        // （否则 scale 顶格会把 amb×1.2 或 40000×d² 的护栏抬穿）。
        if (floorProduct < FALLBACK_ANCHOR_PRODUCT) return base
        val s = feedbackScale.coerceIn(FEEDBACK_MIN_SCALE, FEEDBACK_MAX_SCALE)
        return (base * s).coerceIn(MIN_PRODUCT, FEEDBACK_MAX_TARGET)
    }

    /** 有效性门限：预闪至少把场景测光推亮 2× 才算拿到了有效差分。 */
    const val MIN_RATIO = 2f

    /** TTL 生效时的快门上限（原厂实测最长常用档，机型无关写法见接线处）。 */
    const val MAX_SHUTTER_SEC = 0.08324f

    /** 一次求解的完整画像（供日志与单测断言）。 */
    data class Solution(
        val ambientProduct: Float,
        val flashProduct: Float,
        val ratio: Float,
        val targetProduct: Float
    )

    /**
     * 由两帧测光反解最终帧总曝光量（ISO·ms）。
     * @param subjectDistanceM 预闪帧 AF 读回的主体距离（m），null/无效则不介入
     * @return null = 差分无效（采样缺失或 ratio 不足），调用侧回退既有链路
     */
    fun solve(
        ambientIso: Int,
        ambientSec: Float,
        flashIso: Int,
        flashSec: Float,
        subjectDistanceM: Float? = null
    ): Solution? {
        if (ambientIso <= 0 || ambientSec <= 0f) return null
        if (flashIso <= 0 || flashSec <= 0f) return null
        val ambientProduct = ambientIso * ambientSec * 1000f
        val flashProduct = flashIso * flashSec * 1000f
        if (flashProduct <= 0f) return null
        val ratio = ambientProduct / flashProduct
        if (ratio < MIN_RATIO) return null
        var p = TTL_GAIN * flashProduct
        p = minOf(p, MAX_PRODUCT, ambientProduct * AMBIENT_HEADROOM)
        if (subjectDistanceM != null &&
            subjectDistanceM >= MIN_VALID_DISTANCE_M &&
            subjectDistanceM < NEAR_RANGE_M
        ) {
            p = minOf(p, PRODUCT_PER_M2 * subjectDistanceM * subjectDistanceM)
        }
        p = p.coerceAtLeast(MIN_PRODUCT)
        return Solution(ambientProduct, flashProduct, ratio, p)
    }
}
