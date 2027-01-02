package com.filmcam.app.develop

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import app.spektralab.engine.EngineResources
import app.spektralab.engine.FilmStockMapper
import app.spektralab.engine.FrameBorderLock
import app.spektralab.engine.SilverGrainInjector
import app.spektralab.engine.ToneCurve
import app.spektralab.engine.SpektraProcessor
import com.filmcam.app.DefaultSettings
import com.filmcam.app.GalleryActivity
import com.filmcam.app.R
import com.filmcam.app.film.RollInfo
import com.filmcam.app.film.UndevelopedFilmStore
import java.io.File

/**
 * 暗房冲洗前台服务（规格 §6.3）。
 *
 *  - 通道 "development"，常驻进度通知（"显影中 n/36" + 进度条）
 *  - 处理线程：逐帧 decode → processFrame → DateStamp → EXIF → writeDevelopedFrame
 *  - 单帧失败不中断整卷（errorCount++，跳过）
 *  - 卷已是 developing（上次中断残留）：从 index 1 重跑全部帧（writeDevelopedFrame 覆盖写，幂等）
 *  - 完成 → finishRoll → releaseEngine → 通知"冲洗完成，可查看" → stopSelf
 *    （DevelopmentState 保留完成态给活动读）
 *  - 引擎在工作线程创建（ensureEngine 较慢，不放主线程）
 */
class DevelopmentService : Service() {

    companion object {
        private const val TAG = "DevelopmentService"
        private const val CHANNEL_ID = "development"
        private const val NOTIF_ID = 1
        private const val ACTION_START = "com.filmcam.development.START"
        private const val ACTION_STOP = "com.filmcam.development.STOP"

        /** 由 DevelopController 调用：兼容 API 26+ startForegroundService。 */
        fun start(ctx: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var worker: Thread? = null

    /** onStartCommand 传入的真实 startId，用于 stopSelf(currentStartId)。 */
    @Volatile
    private var currentStartId: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val rollId = intent?.getStringExtra(DevelopController.EXTRA_ROLL_ID)
            ?: return START_NOT_STICKY
        currentStartId = startId

        // 立即挂前台通知（API 34 必须带 type）
        startForegroundWithType(
            buildProgressNotification(0, 0, getString(R.string.dev_notif_preparing))
        )

        // 防重入：
        //  - 同一卷重复请求 → 直接忽略（正在跑的 worker 会持续刷新进度通知）
        //  - 另一卷正在冲洗 → 拒绝并发。单帧峰值内存上百 MB，两卷并发必 OOM，
        //    且两者会争用同一个引擎实例与同一块临时文件。
        val running = worker
        if (running?.isAlive == true) {
            if (DevelopmentState.rollId == rollId) {
                return START_NOT_STICKY
            }
            Log.w(TAG, "已有卷在冲洗（${DevelopmentState.rollId}），拒绝并发请求: $rollId")
            updateProgressNotification(
                DevelopmentState.done,
                DevelopmentState.total,
                getString(R.string.dev_notif_busy)
            )
            return START_NOT_STICKY
        }

        worker = Thread({ runDevelopment(rollId) }, "DevWorker-$rollId").also { it.start() }
        return START_NOT_STICKY
    }

    private fun startForegroundWithType(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.dev_darkroom),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.dev_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    // ---------- 主冲洗循环 ----------

    /**
     * 🔴母片纯净契约（vc114）：所有**喂给母片**的参数，`extraEntries` 一律传这个空表——
     * 盖掉 [FilmStockMapper.buildParamsJson] 「extraEntries=null 时按全局相框档
     * 自动补 overscan 片框」的默认分支。否则用户历史 prefs 里相框=全画幅（旧版
     * `filmcam_frame_border` 开关迁移）时，齿孔/片基会在冲洗时直接烤进母片，
     * 之后编辑页选「无/白边」都去不掉（一加 13 用户反馈的根因）。
     *
     * 带框变体（frameParamsJson / flashFrameParamsJson / mf66 带框两份）显式传
     * frameBorderEntries，不受本常量影响。契约由 MotherPurityContractTest 锁定。
     */
    private val MOTHER_EXTRA: List<Pair<String, String>> = emptyList()

    private fun runDevelopment(rollId: String) {
        // v2 暗房改造：母片模式（11-18 起全量默认开）。冲洗只出母片+预览，不直接入相册，
        // 效果（片框/日期/白边）推迟到编辑页保存时再施加。老链路仅作兜底保留。
        val motherMode = DarkroomV2.isEnabled(applicationContext)
        try {
            // 1) 定位卷（status 会自动变 developing）
            val roll: RollInfo = UndevelopedFilmStore.undevelopedRolls()
                .firstOrNull { it.rollId == rollId }
                ?: run {
                    Log.w(TAG, "未找到卷 $rollId（可能已冲洗），退出")
                    finishWithError(getString(R.string.dev_error_roll_missing))
                    return
                }

            // 幂等：卷已是 developing 也从 index 1 重跑（writeDevelopedFrame 覆盖写）
            UndevelopedFilmStore.markDeveloping(rollId)

            // 2) 初始化共享状态
            DevelopmentState.reset()
            DevelopmentState.rollId = roll.rollId
            DevelopmentState.total = roll.shotCount
            DevelopmentState.done = 0
            DevelopmentState.currentIndex = 0
            DevelopmentState.errorCount = 0
            // 第一帧出图前 EMA 还没有样本，先用上一次冲洗的实测速度当种子，
            // 「约剩多少」从第 0 秒就有；第一帧一完成，EMA 直接用实测值把它顶掉。
            DevelopmentState.frameMsSeed = lastRunFrameMs()
            // 先进入「准备」阶段：首次冲洗要把 30MB 引擎资源从 assets 拷到 filesDir
            // 并创建引擎（约 10s），此前这段静默进行，UI 停在「显影中 0/36」，
            // 用户会以为 App 卡死。
            DevelopmentState.preparingFirstTime = !EngineResources.isPrepared(this)
            DevelopmentState.phase = DevelopmentState.PHASE_PREPARING
            notifyStateToMain()

            // 3) 在工作线程创建引擎（ensureEngine 较慢）
            try {
                SpektraProcessor.ensureEngine(applicationContext)
            } catch (e: Throwable) {
                Log.e(TAG, "引擎初始化失败", e)
                finishWithError(getString(R.string.dev_error_engine_init, e.message))
                return
            }

            DevelopmentState.phase = DevelopmentState.PHASE_DEVELOPING
            notifyStateToMain()

            // 引擎能力 only once：顺便开一份诊断记录（版本、Vulkan/OpenMP 能力、机型）
            val enginePixelLimit = SpektraProcessor.framePixelLimit(applicationContext)
            // 用户在设置里选的「冲洗画质」：标准档把进引擎的像素压到约 1200 万，
            // 慢机（如麒麟 + 3540 万像素主摄）上单帧从 ~88s 降到 ~30s。
            val framePixelLimit = DevQuality.framePixelCap(this, enginePixelLimit)
            DevDiagnostics.begin(
                runCatching { app.spektralab.engine.SpektraLabEngine.buildInfo() }.getOrDefault("?"),
                runCatching {
                    SpektraProcessor.capabilities(applicationContext).replace('\n', ' ') +
                        " · maxFramePixels=$framePixelLimit" +
                        " · quality=${if (DevQuality.load(this@DevelopmentService) == DevQuality.STANDARD) "standard" else "full"}"
                }.getOrDefault("?")
            )

            // 冲洗开始时读一次设置；帧循环内不做动态重发（grain/halation/glare 是普通参数字段）
            val devSettings = FilmStockMapper.readDevSettings(this, roll.filmStockId)
            // 旧记录可能存了空相纸 id：冲洗时兜底到合法占位（反转片 scan_film 模式下不参与成像）
            val mappedPrint = roll.printStockId.ifBlank { FilmStockMapper.DEFAULT_PRINT_FALLBACK }
            val resolved = FilmStockMapper.resolvePrintStock(
                roll.filmStockId, mappedPrint, devSettings.paperOverride
            )
            if (resolved.fellBack) {
                android.widget.Toast.makeText(
                    this,
                    getString(R.string.dev_toast_slide_no_paper),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            var effective = devSettings.copy(paperOverride = resolved.paperId)
            // 滤色强度增益（色彩微调的 filter_shift_scale）：**值域未标定**，不能直接下发。
            // 只在印相档下发（店扫档不叠色彩微调，见 buildParamsJson），先拿「不带它」的
            // 保守档当基线单独问过引擎——被拒就从本场所有参数里撤掉；
            // 它要是混进参数里，连兜底链的每一级都会带着它一起失败。
            if (effective.ccScale != null && !effective.outputStyle.isScan) {
                val cleanSafe = FilmStockMapper.buildParamsJson(
                    roll.filmStockId, mappedPrint, effective.copy(ccScale = null),
                    includeStyleMark = false,
                    scanFinishLevel = FilmStockMapper.SCAN_LEVEL_SAFE,
                    extraEntries = MOTHER_EXTRA,
                )
                val scaleEntry = "filter_shift_scale" to
                    FilmStockMapper.ccScaleJsonLiteral(effective.ccScale!!)
                val rejectedScale = runCatching {
                    SpektraProcessor.probeRejectedKeys(this, cleanSafe, listOf(scaleEntry))
                }.getOrDefault(setOf(scaleEntry.first))
                if (scaleEntry.first in rejectedScale) {
                    Log.w(TAG, "filter_shift_scale=${effective.ccScale} 被引擎拒，本场不带")
                    effective = effective.copy(ccScale = null)
                }
            }
            // 交给引擎的参数：只包含引擎认识的键。
            // （曾把 output_style 这个自定义标记塞进去，引擎报 unknown parameter，整卷 0 帧出图。）
            val paramsJson = FilmStockMapper.buildParamsJson(
                roll.filmStockId, mappedPrint, effective,
                includeStyleMark = false,
                extraEntries = MOTHER_EXTRA,
            )
            // v2 母片配方：纯色彩参数（activeParamsJson 在下方兜底链确定后才赋值，
            // 这里先记 base paramsJson，landAsMother 用它作为重渲基线）。
            val motherRecipeJson = paramsJson
            // 写进 EXIF 的快照：引擎参数 + 风格标记，「拍摄同款」靠它还原档位
            val exifParamsJson = FilmStockMapper.buildExifParamsJson(roll.filmStockId, mappedPrint, effective)
            // 兜底链：扫描档下发了一批引擎新参数，机型/引擎版本认不全就整卷冲不出来。
            // 逐级退到更保守的印相档（即上一版已验证能出图的参数集），至少保证出图。
            // 一旦确认某档不被接受，后续帧直接从兜底档起跑，不再每帧白试一次。
            // 兜底链：店扫档的完整味道里有一批引擎还没验过的键（滤色片/gamma/层间效应），
            // 机型或引擎版本不认就整卷冲不出来。逐级退：
            //   完整店扫 → 保守店扫（真机已验证的那几个键，仍保留店扫的基本差别）→ 印相档
            val safeJson =
                FilmStockMapper.buildParamsJson(
                    roll.filmStockId, mappedPrint, effective,
                    includeStyleMark = false,
                    scanFinishLevel = FilmStockMapper.SCAN_LEVEL_SAFE,
                    extraEntries = MOTHER_EXTRA,
                )
            // 未经验证的键（店扫新味 + 片框）先问过引擎再下发：
            // 真机上 y_filter_shift 越界曾让两档整档降级，引擎还可能收下键却不认值。
            // 被拒的剔掉，丢一味好过整档掉回印相。
            val scanExtras = if (effective.outputStyle.isScan) {
                FilmStockMapper.fullExtraEntries(effective.outputStyle)
            } else emptyList()
            // 片框：版式匹配是**渲染期**才校验的（参数会被收下、冲到 solve 才炸，
            // 引擎原文 `overscan: a 1440 x 1080 frame is not the 135 gate's shape (36 x 24)`），
            // 只做 setParams 预检抓不到。所以先拿该版式片门比例的小图真跑一遍挑出能出图的版式，
            // 一个都不行就本次不带片框 —— 总好过整档掉回兜底白冲一张。
            val frameCheck = if (effective.frameFormat.isOn) {
                pickFrameFormat(roll.filmStockId, mappedPrint, effective)
            } else FrameCheck(null, false, false)
            val frameFormat = frameCheck.format
            // 腰平方窗拍的是 120 6×6：只有卷里真有这种帧才多跑一次片框自检、多配
            // 一套 120 参数。纯 135 卷连一个额外引擎 session 都不会开（老路径零改动）。
            val rollMf66 = rollHasMediumFormat(roll)
            val mf66 = if (rollMf66) {
                pickMediumFrame(
                    roll.filmStockId, mappedPrint, effective,
                    framed = effective.frameFormat.isOn,
                )
            } else MediumFrameCheck(null, 36f)
            Log.i(TAG, "画幅统计: 6×6 帧=${if (rollMf66) "有" else "无"} · 120 片框=${if (mf66.entries != null) "可用(${mf66.entries?.size} 键)" else "不可用"} · 幅宽=${mf66.filmFormatMm}mm")
            if (effective.frameFormat.isOn && frameFormat == null) {
                // 这一格引擎不认：关掉片框照常出图，别让用户等半天得到一个降级档
                Log.w(TAG, "片框不可用，本次冲洗不带片框")
                effective = effective.copy(frameFormat = FilmStockMapper.FrameFormat.OFF)
                // 只剩一格可试，没有"退回另一格"这回事了，得说一声，否则用户只看到片框莫名消失
                mainHandler.post {
                    android.widget.Toast.makeText(
                        this@DevelopmentService,
                        getString(R.string.dev_toast_frame_dropped),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
            // 成片片门：取景 4:3，真正落到"底片"上的只有中间那块 36×24（3:2）。
            // 片框关着也一样按这一格出片 —— 这才是"拍出来是 3:2"那件事本身。
            val gate = effective.outputGate
            // v46 输入层曝光：曝光旋钮不再动引擎的 print_exposure（那会连片框一起冲浓），
            // 改成进引擎之前对像素加线性增益。两条通路的绝对曝光来源不同：
            //   RAW → 同帧 ISP JPEG 引导（逐帧自适应）；JPEG/导入 → 没有参考，用固定基准。
            // 所以 RAW 只叠用户补偿，JPEG 还要多一个基础提亮。
            val userInputEv = FilmStockMapper.inputEvFor(effective)
            // 上限收到 +2EV：8bit JPEG 再往上拉只会把高光整片削平（RAW 通路的 DNG 增益同理）
            val jpegInputEv = (userInputEv + FilmStockMapper.JPEG_INPUT_BASE_EV).coerceIn(-1.8f, 2.0f)
            val frameExtras = frameFormat?.let {
                FilmStockMapper.frameBorderEntries(roll.filmStockId, 1, it)
            } ?: emptyList()
            // 直闪味（预检混在同一个批次里跑，省一次引擎起session）
            val flashExtras = FilmStockMapper.flashFinishEntries()
            val extras = scanExtras + frameExtras + flashExtras
            val rejected: Set<String> =
                if (extras.isEmpty()) emptySet()
                else runCatching { SpektraProcessor.probeRejectedKeys(this, safeJson, extras) }
                    .onFailure { Log.w(TAG, "参数预检失败，按保守档出图", it) }
                    .getOrDefault(extras.map { it.first }.toSet())
            val scanKeys = scanExtras.map { it.first }.toSet()
            val frameKeys = frameExtras.map { it.first }.toSet()
            val acceptedScan = scanExtras.filter { it.first !in rejected }
            val acceptedFrame = frameExtras.filter { it.first !in rejected }
            val acceptedFlash = flashExtras.filter { it.first !in rejected }
            // 片框开着但帧号没被接受时，逐帧覆盖会把被拒的键塞回去 → 整卷失败，故记录
            val perFrameNumber =
                if (effective.frameFormat.isOn && "overscan_frame_number" !in rejected) 1 else 0
            var activeParamsJson = FilmStockMapper.buildParamsJson(
                roll.filmStockId, mappedPrint, effective,
                includeStyleMark = false,
                scanFinishLevel = FilmStockMapper.SCAN_LEVEL_FULL,
                scanExtraOverride = FilmStockMapper.activeScanExtraEntries(
                    effective.outputStyle, acceptedScan
                ),
                extraEntries = MOTHER_EXTRA,
            )
            // 带片框的那一份（逐帧按朝向决定用哪份：引擎可能只认横置片门）
            val frameParamsJson = if (frameFormat != null && acceptedFrame.isNotEmpty()) {
                FilmStockMapper.buildParamsJson(
                    roll.filmStockId, mappedPrint, effective,
                    includeStyleMark = false,
                    scanFinishLevel = FilmStockMapper.SCAN_LEVEL_FULL,
                    scanExtraOverride = FilmStockMapper.activeScanExtraEntries(
                        effective.outputStyle, acceptedScan
                    ),
                    extraEntries = acceptedFrame,
                )
            } else null
            // 直闪帧的两份变体（无片框 / 带片框）：辉光增强 + 预检过的直闪键。
            // 真机上直闪底片在暗房就是另一套印法，这里把闪光帧和自然光帧真正分开。
            val flashParamsJson = FilmStockMapper.buildParamsJson(
                roll.filmStockId, mappedPrint, effective,
                includeStyleMark = false,
                scanFinishLevel = FilmStockMapper.SCAN_LEVEL_FULL,
                scanExtraOverride = FilmStockMapper.activeScanExtraEntries(
                    effective.outputStyle, acceptedScan
                ),
                extraEntries = MOTHER_EXTRA,
                flashShot = true,
                flashEntries = acceptedFlash,
            )
            val flashFrameParamsJson = if (frameParamsJson != null) {
                FilmStockMapper.buildParamsJson(
                    roll.filmStockId, mappedPrint, effective,
                    includeStyleMark = false,
                    scanFinishLevel = FilmStockMapper.SCAN_LEVEL_FULL,
                    scanExtraOverride = FilmStockMapper.activeScanExtraEntries(
                        effective.outputStyle, acceptedScan
                    ),
                    extraEntries = acceptedFrame,
                    flashShot = true,
                    flashEntries = acceptedFlash,
                )
            } else null

            // ---- 6×6 帧专属参数（120_6x6 片框 / 纯画面 / 两种直闪变体）----
            // 135 那份参数带着 135 片门形状与 36mm 幅宽，方画幅用它会被引擎拒；
            // 6×6 帧全部改走这四份：片框版式 120_6x6、底片幅宽由真机自检挑定。
            // extraEntries=emptyList() 是刻意的：显式空表会盖掉 buildParamsJson 里
            // 「按 settings.frameFormat 自动补一份 135 片框」的默认分支。
            // 用真机自检挑出来的那组版式（可能已去掉齿孔键），不是重新拼一份 135 默认版式
            val mf66FrameEntries = mf66.entries?.filter { it.first !in rejected } ?: emptyList()
            fun mf66Json(flash: Boolean, framed: Boolean): String =
                FilmStockMapper.buildParamsJson(
                    roll.filmStockId, mappedPrint, effective,
                    includeStyleMark = false,
                    scanFinishLevel = FilmStockMapper.SCAN_LEVEL_FULL,
                    scanExtraOverride = FilmStockMapper.activeScanExtraEntries(
                        effective.outputStyle, acceptedScan
                    ),
                    extraEntries = if (framed) mf66FrameEntries else emptyList(),
                    flashShot = flash,
                    flashEntries = if (flash) acceptedFlash else null,
                    filmFormatMm = mf66.filmFormatMm,
                )
            val mf66ParamsJson = if (rollMf66) mf66Json(false, false) else null
            val mf66FlashParamsJson = if (rollMf66) mf66Json(true, false) else null
            val mf66FrameParamsJson =
                if (rollMf66 && mf66FrameEntries.isNotEmpty()) mf66Json(false, true) else null
            val mf66FlashFrameParamsJson =
                if (mf66FrameParamsJson != null) mf66Json(true, true) else null

            var activeFallbackChain: List<String> = buildList {
                if (effective.outputStyle.isScan) {
                    add(safeJson)
                    add(
                        FilmStockMapper.buildParamsJson(
                            roll.filmStockId, mappedPrint,
                            effective.copy(outputStyle = FilmStockMapper.OutputStyle.PRINT),
                            includeStyleMark = false,
                            extraEntries = MOTHER_EXTRA,
                        )
                    )
                }
            }
            val filmDisplayName = FilmStockMapper.stockDisplayName(roll.filmStockId)
            // 临时文件名带 rollId：即使并发（例如被系统重新拉起）也不会互相覆写同一个文件
            val tmpJpeg = File(cacheDir, "develop_${roll.rollId}.jpg")

            // 4) 逐帧
            var firstError: String? = null
            var fallbackFrames = 0
            // v53：输入校正的「整卷基准」。一卷底片是整卷一起冲的，工艺参数全卷一致；
            // 逐帧各算各的会让同卷浓淡跳变（实测同场景三帧 hi 0.055~0.072 →
            // 自适应 0.632~1.0）。首帧统计定基准，后续帧沿用，且不再重复采样。
            // -1 = 尚未定基准（RAW 通路不经过这段，始终不写）。
            val rollNormBaseline = FloatArray(1) { -1f }
            for (index in 1..roll.shotCount) {
                if (Thread.currentThread().isInterrupted) {
                    Log.w(TAG, "冲洗被中断: $rollId")
                    return
                }

                DevelopmentState.currentIndex = index
                updateProgressNotification(
                    index - 1, roll.shotCount, progressText(index - 1, roll.shotCount)
                )
                notifyStateToMain()

                val frameStart = android.os.SystemClock.elapsedRealtime()
                // v2 片边重渲一致性：回传本帧反 ISP 归一化 k（JPEG 帧写入，RAW 帧保持 0）
                val frameNormK = FloatArray(1) { 0f }
                // v2 RAW 片边复刻：回传本帧实际输入增益/最终参数（JPEG 帧保持 0/空）
                val frameRawGain = FloatArray(1) { 0f }
                val frameRawParams = arrayOfNulls<String>(1)
                try {
                    // 日期印字由**引擎**在成像链路里当「额外曝光」印上去（`date_imprint_*`），
                    // 不再用 Canvas 在成片上补画 —— 手绘融不进镜头柔度/颗粒/印相曲线，
                    // 怎么调都像贴纸。暗房母片不印（日期推迟到编辑导出），且日期逐帧不同，
                    // 所以每次调用时现合成一份参数（不能烘进整卷共用的 activeParamsJson）。
                    val frameDate = if (!motherMode && isDateStampEnabled()) {
                        val at = runCatching { UndevelopedFilmStore.frameTakenAt(roll.rollId, index) }
                            .getOrDefault(System.currentTimeMillis())
                        app.spektralab.engine.DateImprint.t3Style(
                            app.spektralab.engine.DateImprint.textForMillis(at),
                            portrait = UndevelopedFilmStore.frameOrientation(roll.rollId, index)
                                .let { it == 90 || it == 270 },
                        )
                    } else null
                    val chainJson = if (frameDate == null) activeFallbackChain
                    else buildList {
                        // 先试「带日期」的各档；最后退回「不带日期」的同一批 ——
                        // 引擎万一不认 date_imprint_*，也要能出图，绝不因为日期丢帧。
                        addAll(activeFallbackChain.mapNotNull {
                            app.spektralab.engine.DateImprint.inject(it, frameDate)
                        })
                        addAll(activeFallbackChain)
                    }
                    val usedFallback = processOneFrame(
                        roll, index,
                        app.spektralab.engine.DateImprint.inject(activeParamsJson, frameDate)!!,
                        exifParamsJson, filmDisplayName,
                        tmpJpeg, framePixelLimit, chainJson,
                        outNormK = frameNormK,
                        outRawGainEv = frameRawGain,
                        outRawParamsJson = frameRawParams,
                        // 对照实验只在第一帧跑一次（基线用保守档，实验结果才好对比）
                        matrixBaseJson = if (index == 1) safeJson else null,
                        // 片框的帧号逐帧递增（底片暗边本来就印着"1""2"…"36"）
                        // 🔴motherMode 冲洗只出纯色彩母片：片框推迟到编辑导出时加。
                        // 这里若还传 frameParamsJson，JPG 4:3 画面喂给要求 3:2 gate 的
                        // overscan 片框 → 引擎报 "not the 135 gate's shape"（RAW 因
                        // prepareGateDng 预裁了 gate 才没中招，所以表现为「RAW 正常 JPG 报错」）。
                        frameNumber = if (motherMode) 0 else if (perFrameNumber != 0) index else 0,
                        // 成片片门（横 36×24 / 竖 24×36）：画面按这一格裁
                        gate = gate,
                        frameParamsJson = if (motherMode) null
                            else app.spektralab.engine.DateImprint.inject(frameParamsJson, frameDate),
                        frameOkPortrait = frameCheck.okPortrait,
                        // 直闪帧变体（闪光的帧用它，非闪光帧不受影响）
                        flashParamsJson = app.spektralab.engine.DateImprint.inject(flashParamsJson, frameDate),
                        flashFrameParamsJson = app.spektralab.engine.DateImprint.inject(flashFrameParamsJson, frameDate),
                        inputEv = jpegInputEv,
                        rawInputEv = userInputEv,
                        jpegNormStrength = effective.jpegNormalizeStrength,
                        rollNormBaseline = rollNormBaseline,
                        // v66：白边档在两条通路的落盘前各自外扩（整卷统一，开卷读一次）
                        whiteBorder = effective.frameFormat.isWhiteBorder,
                        // 6×6 帧专用参数：纯色彩的 mf66ParamsJson 保留（母片要正确的 6×6 片门），
                        // 只把「带片框」的两份置空，片框推迟到编辑导出
                        mf66ParamsJson = app.spektralab.engine.DateImprint.inject(mf66ParamsJson, frameDate),
                        mf66FlashParamsJson = app.spektralab.engine.DateImprint.inject(mf66FlashParamsJson, frameDate),
                        mf66FrameParamsJson = null,
                        mf66FlashFrameParamsJson = null,
                        motherMode = motherMode,
                        motherRecipeJson = if (motherMode) motherRecipeJson else "",
                    )
                    if (usedFallback) {
                        fallbackFrames++
                        // 这一档引擎不认，后面 30 几帧就别再陪它失败一遍了
                        activeFallbackChain.firstOrNull()?.let { accepted ->
                            activeParamsJson = accepted
                            activeFallbackChain = emptyList()
                        }
                    }
                    // v2 预渲染：片边档带框成片趁热渲好存私有目录，导出时直接取图秒出。
                    // 只在开关开 + 母片模式 + 这卷确实用片框档时做；失败静默忽略
                    // （导出侧会回落即时重渲），绝不影响冲洗主链路。同步跑在这帧之后，
                    // 复用刚热好的引擎会话；每帧多 ~5s，用户已确认用「冲洗变慢换导出秒出」。
                    if (motherMode && com.filmcam.app.develop.DarkroomV2.isEnabled(this)) {
                        runCatching {
                            com.filmcam.app.develop.FramedPreRenderer.preRender(this, rollId, index)
                        }.onFailure {
                            Log.w(TAG, "帧 $index 带框预渲染失败（不影响冲洗）: ${it.message}")
                        }
                    }
                    DevelopmentState.done = index
                    // 单帧耗时走 EMA（0.7/0.3）：首帧含引擎预热偏慢，直接整体平均会把
                    // 预估拉得很长，EMA 让它几帧之内收敛到稳态速度。
                    val cost = (android.os.SystemClock.elapsedRealtime() - frameStart).toFloat()
                    DevelopmentState.frameMsEma =
                        if (DevelopmentState.frameMsEma <= 0f) cost
                        else DevelopmentState.frameMsEma * 0.7f + cost * 0.3f
                } catch (e: Throwable) {
                    Log.e(TAG, "帧 $index 失败，跳过", e)
                    DevelopmentState.errorCount++
                    if (firstError == null) {
                        firstError = e.message ?: e.javaClass.simpleName
                        // 11-21：冲洗失败上下文进设备诊断报告——线上用户走
                        // 「关于 → 发邮件反馈」自动带走全文，否则 spk_open 这类
                        // 报错只有二手转述（机型/胶卷/通路全不可知），没法定位。
                        runCatching {
                            com.filmcam.app.develop.DeviceGeometryReport.putAll(
                                "dev.lastError" to (e.message ?: e.javaClass.simpleName),
                                "dev.errorFrame" to index.toString(),
                                "dev.film" to filmDisplayName,
                                "dev.errorCount" to DevelopmentState.errorCount.toString(),
                            )
                            com.filmcam.app.develop.DeviceGeometryReportIo.flush(applicationContext)
                        }
                    }
                }
                notifyStateToMain()
            }

            // 5) 收尾：有任何帧失败就走错误分支，绝不静默报"完成"
            // 延迟释放引擎：用户可能马上又冲洗下一卷，30 秒内复用避免重新初始化
            SpektraProcessor.scheduleReleaseEngine()
            val nm = getSystemService(NotificationManager::class.java)
            if (DevelopmentState.errorCount > 0) {
                DevelopmentState.phase = DevelopmentState.PHASE_ERROR
                DevelopmentState.lastError = firstError
                // 不调 finishRoll：卷保持 undeveloped/developing，用户可再次冲洗重试
                nm.notify(
                    NOTIF_ID,
                    buildErrorNotification(
                        getString(
                            R.string.dev_error_frames_detail,
                            DevelopmentState.errorCount, roll.shotCount,
                            firstError?.take(120) ?: getString(R.string.dev_error_unknown)
                        )
                    )
                )
            } else {
                if (motherMode) {
                    UndevelopedFilmStore.markEditable(rollId)
                } else {
                    UndevelopedFilmStore.finishRoll(rollId)
                }
                DevelopmentState.phase = DevelopmentState.PHASE_DONE
                // 走了兜底必须让用户知道：成片是按印相档出的，不是他选的那档口味
                if (fallbackFrames > 0) {
                    Log.w(TAG, "$fallbackFrames 帧未用所选风格出图（引擎不接受该档参数）")
                    mainHandler.post {
                        android.widget.Toast.makeText(
                            this@DevelopmentService,
                            getString(R.string.dev_toast_style_fallback, fallbackFrames),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
                nm.notify(NOTIF_ID, buildDoneNotification(roll))
            }
            // 整卷跑完：把这一次的分段耗时归档，供「关于 → 工程师模式」查看/复制
            DevDiagnostics.save(applicationContext)
            Log.i(TAG, "冲洗诊断（本次）: frames=${DevDiagnostics.frames} " +
                "avg=${DevDiagnostics.avgMs}ms max=${DevDiagnostics.maxMs}ms " +
                "decode=${DevDiagnostics.decodeMs / DevDiagnostics.frames.coerceAtLeast(1)}ms " +
                "engine=${DevDiagnostics.engineMs / DevDiagnostics.frames.coerceAtLeast(1)}ms " +
                "write=${DevDiagnostics.ioMs / DevDiagnostics.frames.coerceAtLeast(1)}ms " +
                "in=${DevDiagnostics.inW}x${DevDiagnostics.inH} " +
                "out=${DevDiagnostics.outW}x${DevDiagnostics.outH} " +
                "caps=${DevDiagnostics.caps}")
            notifyStateToMain()
            stopSelf(currentStartId)
        } catch (e: Throwable) {
            Log.e(TAG, "冲洗整体异常", e)
            finishWithError(e.message ?: getString(R.string.dev_error_unknown))
        }
    }

    /**
     * 进度文案：有样本之后就带上预估剩余时间。
     * 通知栏和暗房进度条共用同一套措辞（UI 那边算 ETA 的方式也一致）。
     */
    private fun progressText(done: Int, total: Int): String {
        val eta = DevelopmentState.etaSeconds()
        return if (eta > 0) getString(R.string.dev_progress_eta, done, total, formatEta(eta))
        else getString(R.string.dev_progress, done, total)
    }

    /** 秒 → "40 秒"（英文 "40s"）；超过一分钟拆成分 + 秒。 */
    private fun formatEta(seconds: Int): String =
        if (seconds < 60) getString(R.string.dev_eta_sec, seconds)
        else getString(R.string.dev_eta_min, seconds / 60, seconds % 60)

    /**
     * 上一次冲洗的单帧平均耗时（[DevDiagnostics] 归档进 prefs 的 diag_avg_ms）。
     *
     * 只当"种子"用：第一帧（含引擎预热）通常比稳态慢，所以这里**不参与 EMA**，
     * 第一帧一完成就被实测值替换。离谱的旧记录（0 或者几十分钟）一律当没有。
     */
    private fun lastRunFrameMs(): Float {
        val ms = getSharedPreferences("filmcam", MODE_PRIVATE).getLong("diag_avg_ms", 0L)
        return if (ms in 200..600_000) ms.toFloat() else 0f
    }

    /**
     * 解码前算一下 inSampleSize。
     *
     * 摄像头给的最大 JPEG 可能远大于引擎能吃的上限（50MP 输入 vs 12MP 上限）：
     * 先全尺寸解码、再交给 processFrame 内部缩放，等于把解码、像素转换、旋转
     * 三段的时间都按 4 倍白白烧掉一遍 —— 慢机上这一趟就是几十秒。
     * 这里只在 bounds 阶段看一眼尺寸，按 2 的幂降采样到「略高于上限」，
     * 后面 processFrame 里的精确缩放照旧，最终输出分辨率完全一样。
     */
    private fun computeSampleSize(w: Int, h: Int, maxPx: Int): Int {
        if (maxPx <= 0 || w <= 0 || h <= 0) return 1
        var s = 1
        val target = (maxPx * 1.08).toLong()
        while (s < 16 && ((w / s).toLong() * (h / s)) > target) s *= 2
        return s
    }

    /**
     * 内置直闪 RAW 底片这一帧是否「不吃光」（黑底片）。
     *
     * 机型无关、逐帧判定（不能按 BUILT_IN 写死全跳，别的机型 RAW 多半正常吃光）：
     * 读当前 DNG 全幅分块净信号的 p90（[TiffRawFlashStat]，~10ms），低于白电平 5%
     * 判黑，否则照走 RAW。解析失败不跳——误判方向永远朝「多走一次 RAW」，绝不误降级。
     * ⚠️ 21:33 复盘：旧口径读「中心 128² 均值」，人像偏心时中心恰是暗背景，
     * 正常吃光的帧被误判回落 JPEG，同批照片一半 RAW 一半 JPEG、观感分裂。
     *
     * 🔴 11-24 二次修复：去掉设备级 sticky 缓存（`flash_raw_blind` / `_v2` 全部废弃）。
     * 两处致命错误：
     * 1. **口径错**：历史「黑底片 3%」用全帧均值算的（dng_stat.py），但闪光照片背景
     *    本就贴黑（T3 平方反比签名，p50=1、87~97% 像素在地板），全帧均值被背景拉低；
     *    判定器量的是中心 128²——真机复算 7/8 帧达 0.05~0.38 正常吃光，主体信息完好。
     * 2. **缓存错**：一度改 v2 键后，一张欠曝帧（净信号 0.048 卡门限下）写死缓存，
     *    之后所有帧（含净信号 0.237/0.380 的正常帧）被连坐跳过——净信号是帧间波动量
     *    （距离/角度/场景），不是设备级常量，sticky 缓存从根上不成立。
     * 现在每帧真实判定：~10ms 相对冲洗一帧 5s 可忽略；旧键顺手清掉避免混淆。
     */
    private fun isBuiltInFlashRawBlind(dng: File, index: Int): Boolean {
        val prefs = getSharedPreferences("filmcam", MODE_PRIVATE)
        // 一次性清理历史误判缓存（旧键 + v2 键），避免残留键今后被误读。
        if (prefs.contains("flash_raw_blind") || prefs.contains("flash_raw_blind_v2")) {
            prefs.edit().remove("flash_raw_blind").remove("flash_raw_blind_v2").apply()
            Log.i(TAG, "[RAW] 清除历史误判缓存（全帧3%口径/sticky），改为逐帧真实判定")
        }
        val net = TiffRawFlashStat.netSignalRatio(dng)
        if (net == null) {
            Log.i(TAG, "帧 $index [RAW] 直闪底片结构未识别（不跳 RAW，保持原通路）")
            return false
        }
        return if (net < TiffRawFlashStat.BLIND_NET_RATIO) {
            Log.i(TAG, "帧 $index [RAW] 直闪底片净信号 ${"%.3f".format(net)} 低于门限" +
                "${TiffRawFlashStat.BLIND_NET_RATIO}，本帧回落 JPEG（逐帧判定，不影响后续帧）")
            true
        } else {
            Log.i(TAG, "帧 $index [RAW] 直闪底片净信号 ${"%.3f".format(net)}，RAW 正常吃光，照走 RAW 会话")
            false
        }
    }

    /**
     * v2 母片模式落盘：把引擎输出的纯色彩 tmpJpeg 缩成预览存私有目录，
     * 并登记母片（原始输入引用 + 色彩配方 + 指纹）。**不写 MediaStore，相册不可见**。
     * 原始 JPEG 帧 handle 与 RAW DNG 都不动，供编辑保存时重渲。
     */
    private fun landAsMother(
        roll: RollInfo,
        index: Int,
        tmpJpeg: File,
        recipeJson: String,
        shotJson: String,
        inputEv: Float = 0f,
        normK: Float = 0f,
        rawGainEv: Float = 0f,
        rawParamsJson: String = "",
    ) {
        val sourceHandle = UndevelopedFilmStore.frameHandle(roll.rollId, index)
        val rawPath = UndevelopedFilmStore.frameRawPath(roll.rollId, index).orEmpty()
        com.filmcam.app.film.MotherNegativeStore.savePreview(roll.rollId, index, tmpJpeg)
        // 全分辨率纯色彩母片：供编辑页白边/无框档 fast-path 出片（不重渲引擎）
        runCatching { com.filmcam.app.film.MotherNegativeStore.saveFull(roll.rollId, index, tmpJpeg) }
            .onFailure { Log.w(TAG, "帧 $index 全分辨率母片保存失败（片边档仍可重渲）", it) }
        com.filmcam.app.film.MotherNegativeStore.addMother(
            rollId = roll.rollId, index = index,
            sourceHandle = sourceHandle, rawPath = rawPath,
            recipeJson = recipeJson, shotJson = shotJson,
            inputEv = inputEv, normK = normK,
            rawGainEv = rawGainEv, rawParamsJson = rawParamsJson,
        )
        Log.i(TAG, "帧 $index [母片] 已登记（预览+配方），未入相册")
    }

    private fun processOneFrame(
        roll: RollInfo,
        index: Int,
        paramsJson: String,
        exifParamsJson: String,
        filmDisplayName: String,
        tmpJpeg: File,
        framePixelLimit: Int = 0,
        fallbackParamsJsons: List<String> = emptyList(),
        matrixBaseJson: String? = null,
        /** >0：片框帧号，逐帧覆盖进参数；0 = 不带帧号（片框关闭或引擎不认这个键）。 */
        frameNumber: Int = 0,
        /**
         * 成片片门：横帧走 36×24（3:2），竖帧走 24×36（2:3）。取景是 4:3，落到底片上的
         * 只有中间那一格 —— 竖拍绝不能套横置片门，那等于把竖照片压成横的、裁掉一半高度。
         */
        gate: FilmStockMapper.FrameFormat = FilmStockMapper.FrameFormat.FULL,
        /** 非 null = 带片框的那份参数；逐帧按朝向决定用不用它。 */
        frameParamsJson: String? = null,
        /** 引擎是否认这一格的**竖置**片门（冲洗前的自检问过；不认的竖帧就不带片框）。 */
        frameOkPortrait: Boolean = true,
        /** 直闪帧参数（无片框版）；闪光帧优先用它，渲染失败兜底回普通参数。 */
        flashParamsJson: String? = null,
        /** 直闪帧参数（带片框版）；null = 这卷没有可用的片框版式。 */
        flashFrameParamsJson: String? = null,
        /**
         * JPEG 通路要施加的**输入层**曝光（EV）：用户补偿 + [FilmStockMapper.JPEG_INPUT_BASE_EV]。
         * 曝光旋钮已经不在印相层（那里会连片框一起冲浓），见 [FilmStockMapper.PRINT_EXPOSURE_LOCKED]。
         */
        inputEv: Float = 0f,
        /**
         * RAW 通路的用户曝光补偿（EV，**不含** JPEG 基础提亮）。
         * RAW 的绝对曝光由同帧 ISP JPEG 引导决定，这里只叠用户口味偏移。
         */
        rawInputEv: Float = 0f,
        /** v50：JPEG 通路输入侧反 ISP 归一化倍率 [0,1]；0 = 关（旧行为）。 */
        jpegNormStrength: Float = 0f,
        /**
         * v53：长度 1 的整卷基准槽。[0] < 0 表示尚未定基准，由本帧（首帧）统计写入；
         * >= 0 时全卷沿用，不再重复采样。保证一卷里 36 张浓淡一致。
         */
        rollNormBaseline: FloatArray = FloatArray(1) { -1f },
        /**
         * v2 片边重渲用：回传本帧实际施加的反 ISP 归一化有效 k（JPEG 帧）。
         * 长度 1 输出槽，导出时用它复刻同一归一化，保证片边成片与母片同色。
         */
        outNormK: FloatArray? = null,
        /** v2 RAW 片边重渲复刻槽：回传本帧 RAW 实际增益 EV / 最终参数串。 */
        outRawGainEv: FloatArray? = null,
        outRawParamsJson: Array<String?>? = null,
        /** v66：白边相框档（App 侧外扩；本档不带任何 `overscan_*`）。 */
        whiteBorder: Boolean = false,
        /** 6×6 帧的 120 参数四变体；null = 这卷没有中画幅帧。 */
        mf66ParamsJson: String? = null,
        mf66FlashParamsJson: String? = null,
        mf66FrameParamsJson: String? = null,
        mf66FlashFrameParamsJson: String? = null,
        /** v2 母片模式：true=跳过片框/日期/白边，只出纯色彩母片+预览，不入相册 */
        motherMode: Boolean = false,
        /** 母片重渲配方（纯色彩参数 JSON）；motherMode 时随母片登记保存 */
        motherRecipeJson: String = "",
    ): Boolean {
        val tTotal0 = android.os.SystemClock.elapsedRealtime()

        // ---- P3 RAW 通路：有 DNG 底片的帧走引擎 RAW 会话（绕过 ISP 的 JPEG 加工）----
        // 任何失败（引擎不认 / 渲染炸 / 后处理异常）→ 落回下方 JPEG 通路，帧不丢
        val rawDngPath = runCatching {
            UndevelopedFilmStore.frameRawPath(roll.rollId, index)
        }.getOrNull()
        // v81：内置直闪帧的 DNG 可能是「黑底片」——S25U 的 HAL 在闪光拍照中
        // RAW_SENSOR 流不吃光（11-14 真机定量：两轮 8 张底片净信号均 ≈30/1023，
        // 连闪光主体的区域也贴黑；同快门 HAL JPEG 却正常吃光、曝光正确）。
        // 在黑底片上叠任何增益都救不回闪光信息：+1EV 实测背景仍在地板、
        // 主体先爆（用户反馈「直接过曝」）。所以**黑底片**不进 RAW 会话，
        // 落回 JPEG 通路（同快门 HAL JPEG 才是正确曝光的参考）。
        // ⚠️ 机型兼容（11-14 复盘用户点名）：别的机型 RAW 流多半正常吃光，
        // 无条件按 BUILT_IN 全跳会把那些机器的直闪画质降级 —— 判定必须看
        // DNG 原始像素（TiffRawFlashStat 中心区净信号），不能写死档位。
        // 判定结果只缓存「盲」：HAL 行为是设备级属性，一旦实锤后续直接跳；
        // 正常机型每帧轻量复检（~10ms），解析失败不跳（宁可不修不误降级）。
        // EXTERNAL 不在此列：外闪帧曝光由 app 锁死（AE_OFF+固定 ISO/快门），
        // DNG 与 JPEG 同源同亮，RAW 通路照走。
        val rawSkipForBuiltInFlash = rawDngPath != null && runCatching {
            val shot = UndevelopedFilmStore.frameShot(roll.rollId, index)
            val isBuiltIn =
                com.filmcam.app.film.ShotMeta.fromJson(shot)?.flash == "BUILT_IN"
            isBuiltIn && isBuiltInFlashRawBlind(java.io.File(rawDngPath), index)
        }.getOrDefault(false)
        if (rawSkipForBuiltInFlash) {
            Log.i(TAG, "帧 $index [RAW] 内置直闪帧跳过 RAW 会话（黑底片，回落 JPEG 通路）")
        }
        if (rawDngPath != null && !rawSkipForBuiltInFlash) {
            val tRaw0 = android.os.SystemClock.elapsedRealtime()
            val rawFellBack = runCatching {
                developFrameFromRaw(
                    roll, index, rawDngPath, paramsJson, exifParamsJson, filmDisplayName,
                    tmpJpeg, fallbackParamsJsons, frameNumber, gate,
                    frameParamsJson, frameOkPortrait, flashParamsJson, flashFrameParamsJson,
                    userInputEv = rawInputEv,
                    whiteBorder = if (motherMode) false else whiteBorder,
                    motherMode = motherMode,
                    motherRecipeJson = motherRecipeJson,
                    mf66ParamsJson = mf66ParamsJson,
                    mf66FlashParamsJson = mf66FlashParamsJson,
                    mf66FrameParamsJson = mf66FrameParamsJson,
                    mf66FlashFrameParamsJson = mf66FlashFrameParamsJson,
                    outRawGainEv = outRawGainEv,
                    outRawParamsJson = outRawParamsJson,
                )
            }.onFailure {
                Log.w(TAG, "帧 $index RAW 通路失败，落回 JPEG 通路: ${it.message}", it)
            }.getOrNull()
            if (rawFellBack != null) {
                val tRaw = android.os.SystemClock.elapsedRealtime() - tRaw0
                Log.i(TAG, "帧 $index [RAW] 用时 ${tRaw}ms · ${tmpJpeg.length() / 1024}KB")
                DevDiagnostics.frame(tRaw, 0, tRaw, 0, 0, 0, 0, 0, false)
                return rawFellBack
            }
        }

        // 只看 bounds，算出解码缩放倍数（maxPx<=0 表示引擎不限，sample 保持 1）
        var sample = 1
        if (framePixelLimit > 0) {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching {
                UndevelopedFilmStore.openFrameStream(roll.rollId, index)?.use { s ->
                    BitmapFactory.decodeStream(s, null, boundsOpts)
                }
            }
            sample = computeSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, framePixelLimit)
        }

        // openFrameStream → decode
        val stream = UndevelopedFilmStore.openFrameStream(roll.rollId, index)
            ?: throw IllegalStateException("openFrameStream 返回 null: $roll/$index")
        // ARGB_8888：8bit/通道。早前用 RGB_565「省内存」其实更费：bitmapToFloatRgb 转引擎格式时
        // 会再 copy 一份 8888，峰值 264MB 高于直接 8888 解码的 240MB，还白丢 2-3bit 色深
        // （冲洗强拉对比后暗部/天空会出现色带）。inMutable 供日期戳就地绘制。
        val decodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            inMutable = true
            inSampleSize = sample
        }
        val tDecode0 = android.os.SystemClock.elapsedRealtime()
        var bmp = stream.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
            ?: throw IllegalStateException("decodeStream 失败: $roll/$index")

        // 方向：拍摄侧直传字节不旋转像素，这里按帧记录的角度旋转
        // （90° 整数倍 + filter=false → 纯像素搬运，无插值无色差）
        val rotation = UndevelopedFilmStore.frameOrientation(roll.rollId, index)
        if (rotation != 0) {
            val rotated = rotateBitmap(bmp, rotation)
            bmp.recycle()   // 旧位图立即回收，否则 48MB 挂到 GC 才释放
            bmp = rotated
        }

        // 拍摄快照提前读一次：这一帧是 135 还是 120 6×6 决定片门形状。
        // 老帧没有记录 → 回落 135，取景 / 成片形状与升级前完全一致。
        val frameShotJson = UndevelopedFilmStore.frameShot(roll.rollId, index)

        // 导入帧（用户相册/系统相机进来的 RAW/JPEG）保留原始画幅：机身拍摄的帧
        // 才按 135 片门（3:2）/ 120 6×6 裁，因为取景框就是按裁后画面画的；
        // 导入照片的构图是用户自己的，套片门裁切会切掉画面一圈。
        val importedFrame = com.filmcam.app.film.ShotMeta.isImportedShot(frameShotJson)

        // 裁到片门：真机也是这么回事 —— 镜头成像圈是圆的，机身只取中间那一格。
        // 135 横拍 36×24（3:2）/ 竖拍 24×36（2:3）；腰平方窗 120 6×6 = 1:1。
        // 引擎同样按片门形状校验输入，所以必须先裁再送进去。
        val crop = if (importedFrame) {
            FilmStockMapper.GateCrop(0, 0, bmp.width, bmp.height)
        } else {
            FilmStockMapper.gateCrop(
                bmp.width, bmp.height, frameGateAspect(frameShotJson, bmp.width < bmp.height)
            )
        }
        if (crop.cropped) {
            val srcW = bmp.width
            val srcH = bmp.height
            val gated = Bitmap.createBitmap(crop.w, crop.h, Bitmap.Config.ARGB_8888)
            Canvas(gated).drawBitmap(bmp, -crop.x.toFloat(), -crop.y.toFloat(), Paint())
            bmp.recycle()
            bmp = gated
            Log.d(TAG, "片门裁切 ${crop.w}x${crop.h}（源 ${srcW}x${srcH}）")
        }

        var writtenOk = false
        var inW = 0
        var inH = 0
        var outW = 0
        var outH = 0
        var wasDownscaled = false
        var fellBack = false
        var tDecodeMs = 0L
        var tEngineMs = 0L
        var tIoMs = 0L
        try {
            val takenAt = try {
                UndevelopedFilmStore.frameTakenAt(roll.rollId, index)
            } catch (_: Throwable) {
                System.currentTimeMillis()
            }
            val iso = UndevelopedFilmStore.frameIso(roll.rollId, index)
            // 这一帧的拍摄参数（闪光/白平衡/EV/快门/失焦/画幅）随成片 EXIF 保存，供「拍摄同款」复现
            val shotJson = frameShotJson

            // 日期戳：已改为**引擎原生** `date_imprint_*`（见调用点的 DateImprint 注入）。
            // 这里不再用 Canvas 补画 —— 手绘只能叠在成片上，融不进镜头柔度/颗粒/印相曲线，
            // 无论怎么调参数都像贴纸（用户 11-18：「越来越丑」）。
            // 顺序上日期在引擎内先印、这里的暗角后压，与真机「日期同样透过这支镜头」一致。

            // 镜头光学：暗角压在日期戳之后（真机的日期也是透过同一支镜头曝在底片上的）
            try {
                applySonnarVignette(bmp)
            } catch (e: Throwable) {
                Log.e(TAG, "暗角绘制失败（跳过）: ${e.message}", e)
            }

            // 输入层曝光（v46）：曝光补偿在这里施加，引擎的 print_exposure 恒定 →
            // 片基/齿孔/暗边印刷的浓度不随曝光变（用户 11-07 的定调）。
            // 放在日期戳与暗角之后：日期戳是真机曝在底片上的字，该跟着底片一起变亮变暗。
            // v50：JPEG 通路专属的输入侧反 ISP 归一化。RAW 通路在上面已提前 return，
            // 所以这里只会是 HAL 直出 JPEG 或导入照片；片基/齿孔由引擎后叠，不受影响。
            // 强度 0 时严格走旧路径（包括 ev=0 时一个像素都不动），可随时回退。
            if (jpegNormStrength > 1e-4f) {
                val norm = app.spektralab.engine.JpegNormalizer
                val baseline = rollNormBaseline[0]
                val isFirst = baseline < 0f
                // 整卷只采样一次：首帧定基准，后续帧沿用，避免同卷浓淡跳变
                val stats = if (isFirst) norm.measure(bmp) else null
                val adaptive = if (isFirst) {
                    val k = norm.suggestStrength(stats!!)
                    rollNormBaseline[0] = k
                    k
                } else baseline
                val effectiveK = norm.effectiveStrength(adaptive, jpegNormStrength)
                outNormK?.set(0, effectiveK)   // v2：回传供片边重渲复刻，与母片同色
                val ok = norm.apply(bmp, inputEv.toDouble(), effectiveK)
                val tail = "倍率=${"%.2f".format(jpegNormStrength)} " +
                    "实际=${"%.3f".format(effectiveK)} " +
                    "曝光=${if (inputEv >= 0) "+" else ""}$inputEv EV（${if (ok) "已施加" else "跳过"}）"
                Log.i(
                    TAG,
                    if (isFirst) "帧 $index 输入校正【整卷基准】hi=${"%.3f".format(stats!!.hi)} " +
                        "暗部=${"%.2f".format(stats.darkRatio)} 自适应=${"%.3f".format(adaptive)} $tail"
                    else "帧 $index 输入校正 沿用整卷基准=${"%.3f".format(adaptive)} $tail"
                )
            } else if (kotlin.math.abs(inputEv) > 1e-3) {
                val ok = app.spektralab.engine.InputExposure.apply(bmp, inputEv.toDouble())
                Log.i(TAG, "帧 $index 输入曝光 ${if (inputEv >= 0) "+" else ""}$inputEv EV（${if (ok) "已施加" else "跳过"}）")
            }

            // 引擎冲洗到临时 JPEG（全分辨率）
            // recycleInput=true：像素转入 float 缓冲后立即回收位图，把 48MB 堆让给 solve 阶段
            tDecodeMs = android.os.SystemClock.elapsedRealtime() - tDecode0
            // 参数对照实验：只在外部私有目录放了 spektra_matrix.json 时才跑（跑完即删）
            runMatrixProbe(bmp, matrixBaseJson)
            inW = bmp.width
            inH = bmp.height
            val tEngine0 = android.os.SystemClock.elapsedRealtime()
            // 竖帧能不能带片框：引擎认不认竖置片门是冲洗前自检问来的，
            // 不认就这一帧只出画面（画幅照样是竖片门那一格），别为一片片基把画面毁了。
            // 6×6 帧方画幅无横竖之分，改走 120_6x6 那套自检过的参数。
            // 闪光帧（BUILT_IN / EXTERNAL）换用直闪变体：底片上它们就是另一种东西。
            val shotMeta = com.filmcam.app.film.ShotMeta.fromJson(shotJson)
            val isFlash = shotMeta?.flash?.let { it != "OFF" } == true
            val isMf66 = frameGate(shotJson).isMediumFormat
            val portrait = bmp.width < bmp.height
            val useFrame = if (isMf66) mf66FrameParamsJson != null
            else frameParamsJson != null && (!portrait || frameOkPortrait)
            val baseJson = when {
                isMf66 && useFrame && isFlash -> mf66FlashFrameParamsJson ?: mf66FrameParamsJson!!
                isMf66 && useFrame -> mf66FrameParamsJson!!
                isMf66 && isFlash -> mf66FlashParamsJson ?: paramsJson
                isMf66 -> mf66ParamsJson ?: paramsJson
                useFrame && isFlash -> flashFrameParamsJson ?: frameParamsJson!!
                useFrame -> frameParamsJson!!
                isFlash -> flashParamsJson ?: paramsJson
                else -> paramsJson
            }
            // 直闪参数万一被引擎拒，先兜回同一帧的普通参数 —— 味道丢了，帧不能丢。
            // 6×6 帧优先兜回 6×6 纯画面那份（片门/幅宽才对得上），再退整卷基线。
            val effectiveFallbacks =
                if (isMf66) listOfNotNull(mf66ParamsJson, paramsJson) + fallbackParamsJsons
                else if (isFlash && baseJson != paramsJson) listOf(paramsJson) + fallbackParamsJsons
                else fallbackParamsJsons
            val frameParamsJsonOrNull =
                if (useFrame && frameNumber > 0) {
                    FilmStockMapper.withFrameNumber(baseJson, frameNumber)
                } else baseJson
            val result = SpektraProcessor.processFrame(
                applicationContext, bmp, frameParamsJsonOrNull, tmpJpeg.absolutePath,
                recycleInput = true, fallbackParamsJsons = effectiveFallbacks
            )
            tEngineMs = android.os.SystemClock.elapsedRealtime() - tEngine0
            outW = result.width
            outH = result.height
            wasDownscaled = result.downscaled
            if (!result.ok) {
                throw IllegalStateException("processFrame 失败: ${result.message}")
            }
            fellBack = result.fellBack

            // v66 白边相框：本档引擎输出的是纯画面（无片基 / 齿孔），在 EXIF 与落盘之前
            // 外扩四边等宽的纸白边。日期戳、暗角是在进引擎前就画在画面内的，外扩后
            // 自然留在画面右下角，不会印到白边上。代价是多一次 JPEG 编解码（95 质量）。
            val effectiveWhiteBorder = whiteBorder && !motherMode
            val finalSize = if (effectiveWhiteBorder) {
                WhiteBorderRenderer.applyToJpeg(tmpJpeg)
            } else {
                WhiteBorderRenderer.Size(result.width, result.height)
            }
            if (effectiveWhiteBorder) {
                outW = finalSize.width
                outH = finalSize.height
            }

            // 混合光白平衡（只作用于内置直闪帧；EXIF 在之后写，不受重编码影响）
            if (FlashMixedWb.enabled(this, shotJson)) {
                runCatching { FlashMixedWb.applyToJpeg(tmpJpeg) }
                    .onSuccess { Log.i(TAG, "帧 $index 混合光白平衡已应用=$it") }
            }

            // EXIF（用成片最终尺寸；镜头/胶卷元数据）
            // DateTimeOriginal 记**冲洗完成时刻**而不是拍摄时刻：成片是刚从暗房拿出来的，
            // 拿旧照片的拍摄时间去当文件时间，系统相册会把它排到几个月前，等于冲了个看不见。
            // 真正的拍摄日期刻在画面日期戳上（上面 drawOnBitmap 用的 takenAt），并留一份
            // orig_taken_at 进 EXIF 快照。
            ContaxExif.write(
                tmpJpeg, iso, finalSize.width, finalSize.height, takenAt,
                metadataAtMs = System.currentTimeMillis(),
                filmDisplayName = filmDisplayName,
                filmStockId = roll.filmStockId,
                printStockId = roll.printStockId,
                rollId = roll.rollId,
                paramsJson = exifParamsJson,
                shotJson = shotJson,
            )

            // 落盘前校验临时 JPEG 非空
            check(tmpJpeg.exists() && tmpJpeg.length() > 0) {
                "冲洗后临时 JPEG 为空: ${tmpJpeg.absolutePath}"
            }

            // 落地：v2 母片模式只登记母片+预览（不进相册），否则照旧写成片
            val tIo0 = android.os.SystemClock.elapsedRealtime()
            if (motherMode) {
                landAsMother(roll, index, tmpJpeg, motherRecipeJson, shotJson,
                    inputEv = inputEv, normK = outNormK?.get(0) ?: 0f)
            } else {
                val uri = UndevelopedFilmStore.writeDevelopedFrame(roll.rollId, index, tmpJpeg)
                Log.d(TAG, "帧 $index 落盘完成 uri=$uri")
            }
            tIoMs = android.os.SystemClock.elapsedRealtime() - tIo0
            // 方案A：成片反馈闭环取样（tmpJpeg 删前；非直闪帧内部自跳过，
            // 统计失败静默降级，绝不影响冲洗落盘）
            runCatching {
                com.filmcam.app.camera.FlashFeedbackLoop.onDevelopedFrame(tmpJpeg, shotJson)
                // 闭环状态落盘：装机/重启后由 MainActivity 恢复，避免每轮首批偏暗
                getSharedPreferences("filmcam", MODE_PRIVATE).edit()
                    .putFloat("flash_fb_corr_ev", com.filmcam.app.camera.FlashFeedbackLoop.correctionEv())
                    .putInt("flash_fb_updates", com.filmcam.app.camera.FlashFeedbackLoop.updates())
                    .apply()
            }
            writtenOk = true
        } finally {
            bmp.recycle()
            // 只有成功落地后才删 tmpJpeg；失败时保留以便诊断或手动重试
            if (writtenOk) {
                tmpJpeg.delete()
            }
            val tTotal = android.os.SystemClock.elapsedRealtime() - tTotal0
            tDecodeMs = tDecodeMs.coerceAtMost(tTotal)
            // 每帧打一条分段耗时：慢机上到底慢在哪一段（解码 / 引擎 / 落盘），
            // 抓个 logcat 就能看出来，不用猜。
            Log.i(
                TAG,
                "帧 $index 用时 ${tTotal}ms：解码 ${tDecodeMs}ms（sample=$sample）· " +
                    "引擎 ${tEngineMs}ms · 落盘 ${tIoMs}ms · ${outW}x${outH}"
            )
            DevDiagnostics.frame(
                tTotal, tDecodeMs, tEngineMs, tIoMs, inW, inH, outW, outH, wasDownscaled
            )
        }
        return fellBack
    }

    /**
     * P3 RAW 通路的一帧冲洗：DNG 底片 → 引擎 RAW 会话出图 → 后处理（旋转 / 片门 /
     * 日期戳 / 暗角）→ EXIF → 落盘成片。返回值语义与 [processOneFrame] 一致（fellBack）。
     *
     * 后处理说明：JPEG 通路是「画在进引擎的位图上」（日期戳透过镜头曝在底片上、暗角
     * 长在底片上），RAW 通路进引擎的是 DNG 文件没法画，所以改画在**引擎输出**上——
     * 等于把日期戳和暗角印在相纸上，顺序近似，等真机观感定夺要不要再挪。
     */
    private fun developFrameFromRaw(
        roll: RollInfo,
        index: Int,
        dngPath: String,
        paramsJson: String,
        exifParamsJson: String,
        filmDisplayName: String,
        tmpJpeg: File,
        fallbackParamsJsons: List<String>,
        frameNumber: Int,
        gate: FilmStockMapper.FrameFormat,
        frameParamsJson: String?,
        frameOkPortrait: Boolean,
        flashParamsJson: String?,
        flashFrameParamsJson: String?,
        /** 用户输入层曝光补偿（EV）。RAW 的绝对曝光仍由 ISP 引导决定，这里只叠偏移。 */
        userInputEv: Float = 0f,
        /** v66：白边相框档（并入已有的那一次 `compress(JPEG, 95)`，不额外压一次）。 */
        whiteBorder: Boolean = false,
        /** 6×6 帧的 120 参数四变体；null = 这卷没有中画幅帧。 */
        mf66ParamsJson: String? = null,
        mf66FlashParamsJson: String? = null,
        mf66FrameParamsJson: String? = null,
        mf66FlashFrameParamsJson: String? = null,
        motherMode: Boolean = false,
        motherRecipeJson: String = "",
        /** 片边重渲复刻用：回传本帧 RAW 的实际输入增益 EV / 最终参数串（长度1槽）。 */
        outRawGainEv: FloatArray? = null,
        outRawParamsJson: Array<String?>? = null,
    ): Boolean {
        val takenAt = try {
            UndevelopedFilmStore.frameTakenAt(roll.rollId, index)
        } catch (_: Throwable) { System.currentTimeMillis() }
        val iso = UndevelopedFilmStore.frameIso(roll.rollId, index)
        val shotJson = UndevelopedFilmStore.frameShot(roll.rollId, index)
        val rotation = UndevelopedFilmStore.frameOrientation(roll.rollId, index)

        // 参数选择与 JPEG 通路同一套规则（片框/直闪/竖片门），portrait 由帧记录的方向推。
        // 顺带取出这一帧的变焦比：拍摄时随帧落盘，冲洗按帧补裁 RAW（老帧 = 0，回落设备默认）。
        val shotMeta = com.filmcam.app.film.ShotMeta.fromJson(shotJson)
        val isFlash = shotMeta?.flash?.let { it != "OFF" } == true
        // 导入帧不套机身 T3 变焦裁切：zoom=1 时 zoomCrop 全幅不裁；同样不套片门裁切。
        val importedFrame = com.filmcam.app.film.ShotMeta.isImportedShot(shotJson)
        val frameZoom = if (importedFrame) 1f else shotMeta?.zoom ?: 0f
        val isMf66 = frameGate(shotJson).isMediumFormat && !importedFrame
        val portrait = rotation == 90 || rotation == 270
        // 6×6 方画幅走 120_6x6 自检过的那份参数，横竖片门的限制对它不适用。
        // 导入帧也不套带片框参数：overscan 按 135 片门校验输入形状，4:3 原图会被拒。
        val useFrame = if (importedFrame) false
        else if (isMf66) mf66FrameParamsJson != null
        else frameParamsJson != null && (!portrait || frameOkPortrait)
        val baseJson = when {
            isMf66 && useFrame && isFlash -> mf66FlashFrameParamsJson ?: mf66FrameParamsJson!!
            isMf66 && useFrame -> mf66FrameParamsJson!!
            isMf66 && isFlash -> mf66FlashParamsJson ?: paramsJson
            isMf66 -> mf66ParamsJson ?: paramsJson
            useFrame && isFlash -> flashFrameParamsJson ?: frameParamsJson!!
            useFrame -> frameParamsJson!!
            isFlash -> flashParamsJson ?: paramsJson
            else -> paramsJson
        }
        val effectiveFallbacks =
            if (isMf66) listOfNotNull(mf66ParamsJson, paramsJson) + fallbackParamsJsons
            else if (isFlash && baseJson != paramsJson) listOf(paramsJson) + fallbackParamsJsons
            else fallbackParamsJsons
        val frameParamsJsonOrNull =
            if (useFrame && frameNumber > 0) {
                FilmStockMapper.withFrameNumber(baseJson, frameNumber)
            } else baseJson

        // RAW 专属默认测光方式（v32 / 11-07 两场景定量标定）：只改本通路的参数链，
        // 主参数与所有兜底档统一注入，避免主参数失败掉兜底时又退回 center_weighted。
        // 绝不碰 buildParamsJson 基础串 —— JPEG/RAW 共用，改了会破坏「JPEG 回归旧水平」。
        val rawParamsJson = SpektraProcessor.withRawExposureMethod(frameParamsJsonOrNull, isFlash)
        val rawFallbacks = effectiveFallbacks.map {
            SpektraProcessor.withRawExposureMethod(it, isFlash)
        }

        // v33：设备定标。同一次快门三星 ISP 已经渲出一张「曝光正确」的 JPEG，
        // 用它的亮度分位当目标，程序自己选放大机曝光，取代引擎逐张猜曝光。
        // 任何一步失败都回落 v32 参数链，绝不阻断冲洗；直闪帧跳过（v31 已固定曝光）。
        // v40：设备定标。同一次快门三星 ISP 已渲出「曝光正确」的 JPEG，用它的
        // 亮度分位当目标，逐档渲不同**输入层曝光**的小图选最接近的一档。
        // 曝光改在 DNG 线性 Bayer 上做，引擎的 print_exposure 恒定 → 片框颜色恒定。
        // 任何一步失败都回落 v32 参数链，绝不阻断冲洗；直闪帧跳过（v31 已固定曝光）。
        // v46：导入的 RAW 没有可信的 ISP 参考 —— 入卷时随帧存的那张 JPEG 是引擎
        // 自己渲的兜底图（已过整条胶片链 + 印相），拿它当曝光目标等于印相两次，
        // 成片发闷发暗（用户：「导入照片冲洗的照片也比较暗」）。这类帧跳过引导。
        val importedRaw = com.filmcam.app.film.ShotMeta.isImportedShot(shotJson)
        val ispGainEv =
            if (!importedRaw && SpektraProcessor.shouldUseIspGuide(isFlash, ispGuideEnabled())) {
                runCatching {
                    guideRawExposureByIsp(roll.rollId, index, dngPath, rawParamsJson, frameZoom)
                }.onFailure {
                    Log.w(TAG, "ISP 输入曝光定标失败，回落 v32 参数链（不影响冲洗）", it)
                }.getOrNull()
            } else null
        // 空白底片探测（11-17 真机取证）：冷启动立刻抢拍会产出整帧黑电平的 DNG，
        // 引擎忠实渲染就是黑底颗粒的品红噪点。只告警不阻断，导出侧验真兜底不入册。
        runCatching {
            com.filmcam.app.develop.DngQuickProbe.probe(java.io.File(dngPath))
        }.getOrNull()?.let { probe ->
            if (probe.garbage) {
                Log.w(TAG, "帧 $index [RAW] 疑似废片底片: ${probe.summary} · ${probe.reason}")
            }
        }
        // 绝对曝光：相机 RAW 由 ISP 引导定标，导入 RAW 用固定基准（没有参考可追）。
        // 用户补偿在两支上都叠加 —— 但必须在输入层（印相层会连片框一起冲浓）。
        val baseGainEv = if (importedRaw) {
            FilmStockMapper.RAW_IMPORT_BASE_EV.toDouble()
        } else ispGainEv ?: 0.0
        // 下限 12-06 从 -1.5 放宽到 -3.0：ISP 引导新增负档（最深 -1.3）后，
        // 用户旋钮（±1.8）叠加会被旧下限吞掉 —— 引导 -1.3 + 旋钮 -0.5 实际只生效
        // -1.5，旋钮等于半失效。压暗只是线性增益、没有引擎拒参风险（v34 那条禁令
        // 只针对 print_exposure 印相层），与 withIspGuidedExposure 的 ±3 钳同口径。
        val totalGainEv = (baseGainEv + userInputEv).coerceIn(-3.0, 2.5)
        // 只要输入层承载了曝光（引导成功 / 导入 / 用户拖过旋钮），就必须关掉引擎的
        // 自动打试条：否则 auto_exposure 会把输入层的补偿重新归一回去，旋钮等于无效。
        val lockPrint = importedRaw || ispGainEv != null || kotlin.math.abs(userInputEv) > 1e-3
        val finalParamsJson = if (lockPrint) {
            SpektraProcessor.withFixedPrintExposure(rawParamsJson)
        } else rawParamsJson
        val finalFallbacks = if (lockPrint) {
            rawFallbacks.map { SpektraProcessor.withFixedPrintExposure(it) }
        } else rawFallbacks
        // 片边重渲复刻槽：无论是否 lockPrint 都回传「引擎实际收到的参数 + 增益」，
        // 保证片边档与母片同一曝光/印相口径（11-18 RAW 片边偏暗根因修复）。
        outRawGainEv?.set(0, totalGainEv.toFloat())
        outRawParamsJson?.set(0, finalParamsJson)
        if (lockPrint) {
            Log.i(
                TAG,
                "帧 $index [RAW] 输入曝光 ${if (totalGainEv >= 0) "+" else ""}${"%.2f".format(totalGainEv)} EV" +
                    "（ISP ${ispGainEv ?: "无"} · 导入=$importedRaw · 用户 +$userInputEv）" +
                    " · print_exposure 恒定 ${SpektraProcessor.basePrintExposure(rawParamsJson)}"
            )
        }

        // RAW 影调 A/B 探针：只在外部私有目录放了 raw_tone_ab.json 且是第一帧时跑，
        // 全程吞异常、不影响本帧正常冲洗。仍用 v32 参数链，保持历轮 A/B 的实验口径。
        runCatching { runRawToneProbe(dngPath, rawParamsJson, index, frameZoom) }
            .onFailure { Log.w(TAG, "RAW 影调探针异常（不影响冲洗）", it) }

        // RAW 竖拍方向：试过 io.geometry.quarter_turns（让引擎解码后先转画面再按
        // 竖置片门渲染，齿孔就能落上下）——真机实测被拒：与 crop_* 同组整组不收，
        // 竖拍帧全部掉兜底档（冲洗完成页报「有帧未按要求出图」）。已撤回，见
        // FilmStockMapper 白名单注释。
        // 引擎 RAW 会话出图（主参数 + 兜底链；主参数失败整个会话重开）
        Log.d(TAG, "帧 $index [RAW] 帧记录变焦比=$frameZoom（0=老帧回落设备默认）")
        val result = SpektraProcessor.processRawFrame(
            applicationContext, dngPath, finalParamsJson, tmpJpeg.absolutePath,
            fallbackParamsJsons = finalFallbacks,
            zoomRatio = frameZoom,
            gainEv = totalGainEv
        )
        check(result.ok) { "processRawFrame 失败: ${result.message}" }
        // v66：白边外扩后的最终尺寸，EXIF 要用它而不是引擎原始尺寸
        var finalW = result.width
        var finalH = result.height

        // ---- 后处理：旋转 / 片门 / 日期戳 / 暗角 / 白边 ----
        // v37：必须像 JPEG 通路（:578）那样显式 inMutable —— 否则 rotation=0 的横拍
        // 拿到的是不可变 Bitmap，FrameBorderLock.setPixels 与日期戳 Canvas 都会抛
        // IllegalStateException，被 runCatching 静默吞掉，表现为「片框校色 0 像素」
        // 和「横拍根本没有日期戳」。竖拍因为走 rotateBitmap（createBitmap 可变）
        // 侥幸正常，所以这个洞藏了很久。
        val rawDecodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            inMutable = true
        }
        var bmp = BitmapFactory.decodeFile(tmpJpeg.absolutePath, rawDecodeOpts)
            ?: throw IllegalStateException("RAW 输出解码失败: $tmpJpeg")
        try {
            // v35：先把片框颜色校回固定浓度，再旋转/裁片门。参考图是引擎原始
            // 输出同几何的 ev=0 小图，旋转后两者坐标系就不一致了，故放在最前。
            // 只调边框区域的暗片基/橙色印刷，画面像素与帧号文字一个不动。
            // v40：确定性固定色表恢复印刷字颜色（不依赖 CDF / 参考图 / 统计）
            runCatching { applyFrameBorderLock(bmp, finalParamsJson, index) }
                .onFailure { Log.w(TAG, "片框颜色恢复异常（不影响冲洗）", it) }
            // 2027-01-01 末端影调曲线：单调保色展开高光（白点 206→245）+ 两端去青去脏。
            // 放在片框校色后、银盐颗粒前，颗粒按新亮度算权重，高光颗粒不会被放大。
            // 工程控制台「引擎原生基线」开启时跳过，用于同机 A/B 对照引擎原生输出。
            runCatching {
                val strength = ToneCurve.highlightStrengthFor(roll.filmStockId)
                val nativeBaseline = com.filmcam.app.camera.NativeBaseline.isOn(applicationContext)
                if (!motherMode && !nativeBaseline && strength > 0f) {
                    val frameOn = FrameBorderLock.shouldApply(finalParamsJson, false)
                    val changed = ToneCurve.apply(bmp, strength, skipFrameBand = frameOn)
                    Log.d(TAG, "帧 $index [RAW] 末端影调曲线 strength=$strength 改动像素=$changed")
                } else if (!motherMode && nativeBaseline) {
                    Log.d(TAG, "帧 $index [RAW] 引擎原生基线：跳过末端影调曲线")
                }
            }.onFailure { Log.w(TAG, "末端影调曲线异常（不影响冲洗）", it) }
            // 12-27 AB-B 标定（用户拍板光晕 1.5 + 末端银盐颗粒 sigma 7.5）：
            // 片框校色后、旋转前注入亮度相关银盐颗粒，坐标系与 FrameBorderLock 一致，
            // 135 片框齿孔带由 skipFrameBand 排除；母片模式留干净原片。
            runCatching {
                val sigma = FilmStockMapper.readSilverGrainSigma(applicationContext, roll.filmStockId)
                if (!motherMode && sigma > 0f) {
                    val zoom = if (importedFrame) 1f
                        else runCatching { com.filmcam.app.film.ShotMeta.fromJson(shotJson)?.zoom }.getOrNull() ?: 0f
                    val (tw, th) = RawUpscaler.targetSize(bmp.width, bmp.height, zoom)
                    val finalLongEdge = maxOf(tw, th)
                    val frameOn = FrameBorderLock.shouldApply(finalParamsJson, false)
                    val changed = SilverGrainInjector.apply(
                        bmp, sigma, finalLongEdge = finalLongEdge, skipFrameBand = frameOn
                    )
                    Log.d(TAG, "帧 $index [RAW] 末端银盐颗粒 sigma=$sigma " +
                        "团簇=${SilverGrainInjector.clusterFor(finalLongEdge)} 改动像素=$changed")
                }
            }.onFailure { Log.w(TAG, "末端银盐颗粒异常（不影响冲洗）", it) }
            // 方向启发式：引擎的 LibRaw 解码多半不应用 DNG 的方向标签——
            // 竖拍（rotation 90/270）而输出是横的 → 按帧记录旋转；输出已是竖的 = 引擎转过了
            if ((rotation == 90 || rotation == 270) && bmp.width > bmp.height) {
                val rotated = rotateBitmap(bmp, rotation)
                bmp.recycle()
                bmp = rotated
                Log.d(TAG, "帧 $index [RAW] 输出按记录旋转 $rotation°")
            } else if (rotation == 180) {
                val rotated = rotateBitmap(bmp, 180)
                bmp.recycle()
                bmp = rotated
            }
            // 片门：只裁真正的 4:3 裸画面（片框关闭时引擎输出原画幅）。带片框的
            // 出图总比例远离 4:3（画面外有片基+齿孔 / 120 纸背），按片门比例硬裁会把片框裁烂
            // ——真机实锤：竖拍旋转后右侧残留一条齿孔带、左侧被裁没、剩半块边缘文字。
            // 画面比例已在 prepareGateDng 用 ActiveArea 预裁过，理论上不会走到这。
            // 6×6 帧这里按 1:1 裁（片框开着时不会进这个分支）。
            val r = bmp.width.toFloat() / bmp.height.toFloat()
            val isBare43 = kotlin.math.abs(r - 3f / 4f) < 0.02f ||
                kotlin.math.abs(r - 4f / 3f) < 0.03f
            if (isBare43 && !importedFrame) {
                val crop = FilmStockMapper.gateCrop(
                    bmp.width, bmp.height, frameGateAspect(shotJson, bmp.width < bmp.height)
                )
                if (crop.cropped) {
                    val gated = Bitmap.createBitmap(crop.w, crop.h, Bitmap.Config.ARGB_8888)
                    Canvas(gated).drawBitmap(bmp, -crop.x.toFloat(), -crop.y.toFloat(), Paint())
                    bmp.recycle()
                    bmp = gated
                    Log.d(TAG, "帧 $index [RAW] 片门裁切 ${crop.w}x${crop.h}")
                }
            }
            // 日期戳已在引擎内印（`date_imprint_*`），此处不再补画。
            runCatching { applySonnarVignette(bmp) }
            // v66 白边相框必须是最后一步：日期戳与暗角已经画在画面内，外扩后
            // 它们留在纯画面右下角，不会印到纸白边上。白边档没有 `overscan_active`，
            // 上面的 FrameBorderLock 会自动跳过，不会把白边当片基去校色。
            if (whiteBorder && !motherMode) {
                val expanded = WhiteBorderRenderer.apply(bmp)
                bmp.recycle()
                bmp = expanded
                finalW = bmp.width
                finalH = bmp.height
            }
            // 混合光白平衡（只作用于内置直闪帧）：直闪画面里近处主体由日光灯主导、
            // 远处墙面由室内冷/暖光源主导，AWB 钉日光后环境色温没有补偿通道，
            // 同批照片会出现一张青蓝/一张暖黄。按「中心闪光主导、外围环境主导」
            // 分权把外围收回中性，中心主体不动。非直闪帧内部自跳过。
            if (FlashMixedWb.enabled(this, shotJson)) {
                runCatching { FlashMixedWb.applyToBitmap(bmp) }
                    .onSuccess { Log.i(TAG, "帧 $index [RAW] 混合光白平衡已应用=$it") }
            }
            // 回写 tmpJpeg（引擎输出被后处理替换）
            // v2 RAW 尺寸补偿：T3 视角裁切把传感器 4080×3060 裁到 2596×1947(5MP)，
            // 这里按同一 ratio 放大回去（≈4080×3060），补回成片分辨率。JPEG 帧不走本函数。
            // 放在所有后处理之后、回写之前，母片 full.jpg / 白边 fast-path 一起受益。
            bmp = com.filmcam.app.develop.RawUpscaler.upscale(bmp, shotJson)
            finalW = bmp.width
            finalH = bmp.height
            java.io.FileOutputStream(tmpJpeg).use { out ->
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, out)
            }
        } finally {
            bmp.recycle()
        }

        // EXIF + 落盘成片（与 JPEG 通路同一收尾）
        ContaxExif.write(
            tmpJpeg, iso, finalW, finalH, takenAt,
            metadataAtMs = System.currentTimeMillis(),
            filmDisplayName = filmDisplayName,
            filmStockId = roll.filmStockId,
            printStockId = roll.printStockId,
            rollId = roll.rollId,
            paramsJson = exifParamsJson,
            shotJson = shotJson,
        )
        check(tmpJpeg.exists() && tmpJpeg.length() > 0) { "RAW 冲洗后临时 JPEG 为空: ${tmpJpeg}" }
        if (motherMode) {
            landAsMother(
                roll, index, tmpJpeg, motherRecipeJson, shotJson,
                rawGainEv = outRawGainEv?.get(0) ?: 0f,
                rawParamsJson = outRawParamsJson?.get(0) ?: "",
            )
        } else {
            val uri = UndevelopedFilmStore.writeDevelopedFrame(roll.rollId, index, tmpJpeg)
            Log.d(TAG, "帧 $index [RAW] 落盘完成 uri=$uri")
        }
        // 方案A：成片反馈闭环取样（非内置直闪帧内部自跳过）
        runCatching {
            com.filmcam.app.camera.FlashFeedbackLoop.onDevelopedFrame(tmpJpeg, shotJson)
            // 闭环状态落盘：装机/重启后由 MainActivity 恢复，避免每轮首批偏暗
            getSharedPreferences("filmcam", MODE_PRIVATE).edit()
                .putFloat("flash_fb_corr_ev", com.filmcam.app.camera.FlashFeedbackLoop.correctionEv())
                .putInt("flash_fb_updates", com.filmcam.app.camera.FlashFeedbackLoop.updates())
                .apply()
        }
        tmpJpeg.delete()
        return result.fellBack
    }

    /**
     * 参数对照实验：**只有**外部私有目录里存在 `spektra_matrix.json` 时才跑（跑完即删）。
     *
     * 为什么要它：肉眼反馈「偏暖 / 偏冷」太粗 —— 翻了滤色片符号还说一样，
     * 就无法判断到底是这个键没生效、还是被别的参数盖过去了。这里用同一张帧、
     * 同一套基线参数，逐个键各渲一张小图，拉回来做像素统计就能定量看出
     * 哪个键真有作用、方向朝哪、量级多大。
     *
     * 配置格式（值写 JSON 字面量）：
     * ```json
     * [{"name":"y_plus","extra":{"y_filter_shift":"1.0"}}, ...]
     * ```
     */
    /**
     * RAW 影调 A/B 探针：外部私有目录存在 `raw_tone_ab.json` 时，用同一张 DNG
     * 逐组参数各渲一张小图到 `raw_tone_out/`，拉回来做像素统计即可定量选出
     * RAW 通路该用的曝光 / 影调 / 调色值。跑一次即删配置，默认路径零影响。
     *
     * 配置格式与 spektra_matrix.json 相同（extra 的值是 JSON 字面量）：
     * `[{"name":"base","extra":{},"long_edge":640}, ...]`
     *
     * 为什么非做不可：RAW 是线性 scene-referred 输入，而所有胶片参数都是对着
     * 「三星 ISP 渲染过的 JPEG」标定的；v22 取消冻结校色后 RAW 连补偿都没有，
     * 成片冷、硬、平。正确值只能靠真机 A/B 定量，凭观感猜必翻车。
     */
    private fun runRawToneProbe(dngPath: String, baseJson: String?, index: Int, zoomRatio: Float) {
        if (baseJson == null || index != 1) return
        val dir = getExternalFilesDir(null) ?: return
        val spec = java.io.File(dir, "raw_tone_ab.json")
        if (!spec.exists()) return
        val cases = runCatching {
            val arr = org.json.JSONArray(spec.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val ex = o.optJSONObject("extra")
                val map = LinkedHashMap<String, String>()
                if (ex != null) {
                    val keys = ex.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        map[k] = ex.get(k).toString()   // 数字/布尔/字符串都吃
                    }
                }
                Triple(o.getString("name"), map, o.optInt("long_edge", 640).coerceIn(320, 2048))
            }
        }.onFailure { Log.w(TAG, "RAW 影调探针配置解析失败", it) }.getOrNull()
        if (cases.isNullOrEmpty()) {
            runCatching { spec.delete() }
            return
        }
        val outDir = java.io.File(dir, "raw_tone_out")
        runCatching { outDir.deleteRecursively() }
        outDir.mkdirs()
        val report = StringBuilder()
        try {
            for ((name, extra, longEdge) in cases) {
                val json = SpektraProcessor.mergeParams(baseJson, extra)
                val out = java.io.File(outDir, "$name.jpg")
                val dims = runCatching {
                    SpektraProcessor.renderRawProbeFrame(
                        applicationContext, dngPath, json, out.absolutePath, longEdge, zoomRatio
                    )
                }.onFailure { Log.w(TAG, "RAW 影调探针 $name 失败", it) }.getOrNull()
                val label = dims?.let { "${it.first}x${it.second}" } ?: "FAIL"
                val kb = if (out.exists()) out.length() / 1024 else 0
                report.append(name).append(' ').append(label).append(' ').append(kb).append("KB\n")
                Log.i(TAG, "RAW 影调探针 $name -> $label ${kb}KB")
            }
        } finally {
            runCatching { java.io.File(dir, "raw_tone_ab_report.txt").writeText(report.toString()) }
            runCatching { spec.delete() }   // 跑一次就删，别每卷都来一遍
        }
        Log.i(TAG, "RAW 影调探针完成: ${outDir.absolutePath} (${cases.size} 张)")
    }

    /**
     * v40 设备定标：用同快门的 ISP JPEG 给这张 RAW 选**输入层曝光**。
     *
     * 同一次快门 HAL 同时给了 JPEG（三星 ZSL/HDR/AE/AWB 全处理完）和 RAW_SENSOR，
     * `UndevelopedFilmStore.saveFrame` 两样都随帧落盘。JPEG 就是「设备认为曝光
     * 正确」的参考：拿它的中心区亮度分位当目标，逐档对 DNG 线性 Bayer 施加
     * 不同的 2^EV 增益并渲 320px 小图比一次，选最接近的一档。
     * 引擎参数（尤其 print_exposure）在所有档里完全相同，片框颜色因此恒定。
     *
     * 只比亮度分位数 —— 不叠 JPEG 像素、不叠二次 tone mapper、不对齐 JPEG 风格。
     * 任何异常返回 null，调用侧回落 v32 参数链，绝不阻断冲洗。
     */
    private fun guideRawExposureByIsp(
        rollId: String,
        index: Int,
        dngPath: String,
        baseJson: String,
        zoomRatio: Float,
    ): Double? {
        // 参考图是**本帧专用**：先清掉上一帧残留，否则直闪帧 / 引导回落帧会拿
        // 旧帧的标准浓度去校正，比不校更糟。
        runCatching { File(cacheDir, "isp_guide/frame_border_ref.jpg").delete() }
        val targetHist = runCatching { ispJpegHistogram(rollId, index) }.getOrNull() ?: return null
        val rawTarget = SpektraProcessor.luminancePercentiles(targetHist)
        if (rawTarget.first < 8.0) return null   // 全黑 / 解码异常，别拿它定标
        // v34：ISP 参考自己过曝时不能照抄（v33 #2 target 203/256 → 成片全白）
        val target = SpektraProcessor.clampIspTarget(rawTarget.first, rawTarget.second)

        val outDir = File(cacheDir, "isp_guide").apply { runCatching { mkdirs() } }
        val gains = SpektraProcessor.ISP_GUIDE_GAIN_EVS
        val points = ArrayList<SpektraProcessor.IspGuidePoint>()
        val report = StringBuilder(
            "帧$index rawTarget p50=${rawTarget.first} p90=${rawTarget.second} " +
                "clamped=${target.first}/${target.second}\n"
        )
        // v40：所有档参数完全相同（固定 print_exposure），差别只在 DNG 输入曝光
        fun renderBatch(batch: List<Double>) {
            if (batch.isEmpty()) return
            val outs = batch.map { File(outDir, "g_$it.jpg") }
            val dims = SpektraProcessor.renderIspGuideBatch(
                applicationContext, dngPath,
                batch.map { SpektraProcessor.withFixedPrintExposure(baseJson) },
                outs.map { it.absolutePath }, 320, zoomRatio, batch
            )
            batch.forEachIndexed { i, ev ->
                val out = outs[i]
                val hist = if (dims.getOrNull(i) != null && out.exists()) {
                    runCatching { jpegHistogram(out) }.getOrNull()
                } else null
                if (hist == null) {
                    report.append("  gainEV=$ev FAIL\n")
                } else {
                    val st = SpektraProcessor.luminancePercentiles(hist)
                    points.add(SpektraProcessor.IspGuidePoint(ev, st.first, st.second))
                    report.append("  gainEV=$ev p50=${st.first} p90=${st.second}\n")
                }
                runCatching { out.delete() }
            }
        }
        // 第一批：0 档与正档 —— 这就是 vc121 的全部行为，绝大多数帧到此为止。
        renderBatch(gains.filter { it >= 0.0 })
        // 12-06：只有「0 档 p50 已经高于目标」才追加负档。需要负增益的帧是少数
        // （正式包 315 帧里 31 帧 = 9.8%），每多渲一档都要多拷一份 25MB DNG 工作副本，
        // 让所有帧都多花 50% 定标时间不划算。0 档缺失（渲染失败）时不追加，
        // 行为与 vc121 完全一致。
        val zeroP50 = points.firstOrNull { kotlin.math.abs(it.ev) < 1e-6 }?.p50
        if (zeroP50 != null && zeroP50 > target.first) {
            renderBatch(gains.filter { it < 0.0 })
        }
        // 相邻档按 p50 线性插值出精确 EV，超范围才退回离散选优
        val rawChosen = SpektraProcessor.interpolateIspGuideEv(target.first, points)
            ?: SpektraProcessor.pickIspGuideEv(target, points)
        // 12-29：高光肩部 + DNG 负增益 (< -0.2EV) 会在白墙染紫，钳到非负；
        // 肩部已接管高光压缩，0 档即能把最亮帧压到 p99≈204。
        val chosen = rawChosen?.let { SpektraProcessor.clampIspGuideEv(it) }
        // 12-06 层 2：0 档已顶到白位且增益无响应 = 传感器饱和，冲洗端救不回来。
        // 只标记不改成像 —— 让这类帧在报告里可查（真正修复在拍摄端测光）。
        val saturated = SpektraProcessor.isSensorSaturated(points)
        report.append("  chosenGainEV=${chosen ?: "NONE 回落 v32"}\n")
        if (saturated) report.append("  SATURATED 传感器高光饱和：本帧冲洗端无法追回\n")
        runCatching {
            getExternalFilesDir(null)?.let {
                File(it, "isp_guide_report.txt").appendText(report.toString())
            }
        }
        Log.i(
            TAG,
            "ISP 曝光定标 帧$index target p50/p90=${target.first}/${target.second} " +
                "候选=${points.size} 选中=$chosen" + if (saturated) " · SATURATED" else ""
        )
        return chosen
    }

    /** 同快门 ISP JPEG → 中心区灰度直方图（冲洗后才删除，此处仍在卷里）。 */
    private fun ispJpegHistogram(rollId: String, index: Int): IntArray? {
        val stream = UndevelopedFilmStore.openFrameStream(rollId, index) ?: return null
        val bmp = stream.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 8 })
        } ?: return null
        return runCatching { centerHistogram(bmp) }.also { bmp.recycle() }.getOrNull()
    }

    /** 定标小图 → 中心区灰度直方图。 */
    private fun jpegHistogram(file: File): IntArray? {
        val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        return runCatching { centerHistogram(bmp) }.also { bmp.recycle() }.getOrNull()
    }

    /** 中心 80% 区域的 256 桶亮度直方图：四边各裁 10% 去掉片框白边差异。 */
    private fun centerHistogram(bmp: Bitmap): IntArray {
        val x0 = (bmp.width * 0.10f).toInt()
        val y0 = (bmp.height * 0.10f).toInt()
        val w = (bmp.width * 0.80f).toInt().coerceAtLeast(1)
        val h = (bmp.height * 0.80f).toInt().coerceAtLeast(1)
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, x0, y0, w, h)
        val hist = IntArray(256)
        for (p in px) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            hist[(r * 77 + g * 150 + b * 29) shr 8]++
        }
        return hist
    }

    /** 热关开关：外部私有目录放 isp_guide_off 即停用，出问题不用重装。 */
    private fun ispGuideEnabled(): Boolean =
        getExternalFilesDir(null)?.let { !File(it, "isp_guide_off").exists() } ?: true

    /** v35 热关开关：放 frame_lock_off 即停用片框颜色锁定（行为回到 v34）。 */
    private fun frameLockOff(): Boolean =
        getExternalFilesDir(null)?.let { File(it, "frame_lock_off").exists() } ?: false

    /** v40：确定性固定色表恢复片框印刷字颜色，不依赖参考图或任何统计。 */
    private fun applyFrameBorderLock(bmp: Bitmap, paramsJson: String, index: Int) {
        if (!FrameBorderLock.shouldApply(paramsJson, frameLockOff())) return
        val changed = FrameBorderLock.apply(bmp)
        Log.i(TAG, "帧 $index [RAW] 片框颜色恢复：$changed 像素")
    }

    private fun runMatrixProbe(bmp: Bitmap, baseJson: String?) {
        if (baseJson == null) return
        val dir = getExternalFilesDir(null) ?: return
        val specFile = java.io.File(dir, "spektra_matrix.json")
        if (!specFile.exists()) return
        val cases = runCatching {
            val arr = org.json.JSONArray(specFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val extra = o.optJSONObject("extra")
                val map = LinkedHashMap<String, String>()
                if (extra != null) {
                    val it = extra.keys()
                    while (it.hasNext()) {
                        val k = it.next()
                        map[k] = extra.getString(k)
                    }
                }
                // 可选渲染长边：默认 640（看色彩方向够用）。
                // lens_blur_um 这类**胶片尺度**的量纲参数必须渲大图才能显形：
                // 36mm→640px 时 1px≈56μm，10μm 级的镜头柔度会被缩没；2048px 时 1px≈17.6μm。
                val longEdge = o.optInt("long_edge", 640).coerceIn(320, 4096)
                Triple(o.getString("name"), map, longEdge)
            }
        }.onFailure { Log.w(TAG, "矩阵配置解析失败", it) }.getOrNull()
        if (cases.isNullOrEmpty()) {
            runCatching { specFile.delete() }
            return
        }
        val outDir = java.io.File(dir, "matrix_out")
        runCatching { outDir.deleteRecursively() }
        outDir.mkdirs()
        // 小图渲染只为看色彩方向，640px 足够，跑一组不至于让冲洗慢到不能忍；
        // 个别**胶片尺度**量纲的参数（lens_blur_um）按 spec 里的 long_edge 放大渲
        var small: android.graphics.Bitmap? = null
        val body = baseJson.trimEnd().removeSuffix("}")
        val report = StringBuilder()
        try {
            for ((name, extra, longEdge) in cases) {
                // 覆盖语义：基线里已有的同名键必须被替换。直接追加会写出重复键，
                // 引擎取第一个 → 那组实验等于没跑（上一轮 max_lift / print_exposure
                // 就是这么白测的，出图和 base 字节级相同）。
                val json = runCatching {
                    val o = org.json.JSONObject(baseJson)
                    extra.forEach { (k, v) -> o.put(k, org.json.JSONTokener(v).nextValue()) }
                    o.toString()
                }.getOrElse {
                    buildString {
                        append(body)
                        extra.forEach { (k, v) -> append(",\"").append(k).append("\":").append(v) }
                        append('}')
                    }
                }
                if (small == null || small!!.width != longEdge) {
                    small?.recycle()
                    val h = (longEdge.toFloat() * bmp.height / bmp.width).toInt().coerceAtLeast(1)
                    small = android.graphics.Bitmap.createScaledBitmap(bmp, longEdge, h, true)
                }
                val out = java.io.File(outDir, "$name.jpg")
                val r = runCatching {
                    SpektraProcessor.processFrame(
                        applicationContext, small!!, json, out.absolutePath, recycleInput = false
                    )
                }.getOrNull()
                report.append(name).append(' ').append(r?.ok).append(' ').append(r?.message).append('\n')
                Log.i(TAG, "矩阵 $name -> ok=${r?.ok} ${r?.message}")
            }
        } finally {
            small?.recycle()
            runCatching { java.io.File(dir, "spektra_matrix_report.txt").writeText(report.toString()) }
            runCatching { specFile.delete() }   // 跑一次就删，别每次冲洗都来一遍
        }
        Log.i(TAG, "参数对照实验完成: ${outDir.absolutePath} (${cases.size} 张)")
    }

    /**
     * 挑一个能出图的片框版式，并问清楚**横竖两个朝向**各自认不认。
     *
     * 为什么必须真跑：片框的版式与底片尺寸匹配是渲染期校验，setParams 会爽快收下参数，
     * 冲到 solve 才抛 `overscan: a 1440 x 1080 frame is not the 135 gate's shape (36 x 24)`。
     * 只做参数预检的话，结果是整档掉回兜底档 —— 用户看到的就是「1 帧未能按所选风格冲洗」。
     *
     * 为什么横竖都要测：竖拍走的是竖置片门（画面在底片上本来就是竖的），引擎未必认。
     * 认横不认竖时，横帧照常带片框、竖帧只出画面，别为了一片片基把竖照片毁掉。
     *
     * 只剩 135 一格，没有可退的版式：这一格不认就本次不带片框，总好过整卷没有片框。
     */
    private fun pickFrameFormat(
        filmStockId: String,
        printStockId: String,
        settings: FilmStockMapper.DevSettings,
    ): FrameCheck {
        val notes = ArrayList<String>()
        var chosen: String? = null
        var okLandscape = false
        var okPortrait = false
        for (format in FilmStockMapper.overscanCandidates(settings.frameFormat)) {
            val frame = FilmStockMapper.FrameFormat.fromOverscanFormat(format)
            val lErr = probeGate(filmStockId, printStockId, settings, format, frame, false)
            val pErr = probeGate(filmStockId, printStockId, settings, format, frame, true)
            notes.add("$format 横 -> ${lErr ?: "OK"}")
            notes.add("$format 竖 -> ${pErr ?: "OK"}")
            if (lErr == null || pErr == null) {
                Log.i(TAG, "片框版式可用: $format（横 ${lErr ?: "OK"} / 竖 ${pErr ?: "OK"}）")
                chosen = format
                okLandscape = lErr == null
                okPortrait = pErr == null
                break
            }
            Log.w(TAG, "片框版式 $format 不可用: 横=$lErr | 竖=$pErr")
        }
        // 落盘：logcat 不一定抓得到（无线调试经常断），留个文件随时能 pull；
        // 工程师模式关着就不写（那不是给用户看的东西），日志照常
        if (com.filmcam.app.DevDump.enabled(this)) runCatching {
            val dir = getExternalFilesDir(null) ?: filesDir
            java.io.File(dir, "spektra_frame_probe.txt").writeText(
                notes.joinToString("\n") + "\nchosen=" + (chosen ?: "none")
            )
        }
        return FrameCheck(chosen, okLandscape, okPortrait)
    }

    // ---------- 逐帧画幅（135 全幅 / 120 6×6 中画幅） ----------

    /** 这一帧是哪一格片门：老帧没有 shot 记录 → 回落 135，行为与升级前一致。 */
    private fun frameGate(shotJson: String?): FilmStockMapper.FilmGate =
        FilmStockMapper.FilmGate.fromKey(
            com.filmcam.app.film.ShotMeta.fromJson(shotJson)?.gate
        )

    /** 这一帧的成片片门比例：6×6 恒 1:1；135 按帧横竖取向 3:2 / 2:3。 */
    private fun frameGateAspect(shotJson: String?, portrait: Boolean): Float =
        FilmStockMapper.gateAspectOf(frameGate(shotJson), portrait)

    /** 整卷里有没有 6×6 帧 —— 没有就完全走老路径，一次引擎预检都不多跑。 */
    private fun rollHasMediumFormat(roll: RollInfo): Boolean =
        (1..roll.shotCount).any { idx ->
            runCatching {
                com.filmcam.app.film.ShotMeta
                    .fromJson(UndevelopedFilmStore.frameShot(roll.rollId, idx))
                    ?.gate == FilmStockMapper.FilmGate.MF6x6.key
            }.getOrDefault(false)
        }

    /** 120 6×6 可用的片框参数 + 实际能出图的底片幅宽（mm）。 */
    private data class MediumFrameCheck(
        val entries: List<Pair<String, String>>?,
        val filmFormatMm: Float,
    )

    /**
     * 120 6×6 片门是**渲染期**才校验的（与 135 一样）：拿 96×96 小图真跑一遍，
     * 分别试 36mm / 56mm 的底片幅宽，挑引擎真能出图的那一档。
     * [framed] = 片框档开着时顺带验证 120_6x6 版式；片框关 / 白边档也跑一次，
     * 用来确认这台引擎真的接受 1:1 输入（设备兼容兜底，不能只靠理论推断）。
     * 所有候选（版式键组 × 36/56mm）都不认 → 6×6 帧退回 135 老参数
     * （片门仍是 1:1；逐帧兜底链保出片），同时写日志便于真机复盘。
     */
    private fun pickMediumFrame(
        filmStockId: String,
        printStockId: String,
        settings: FilmStockMapper.DevSettings,
        framed: Boolean,
    ): MediumFrameCheck {
        val base = FilmStockMapper.frameBorderEntries(
            filmStockId, 1, FilmStockMapper.FilmGate.MF6x6.overscanFormat
        )
        // 120 是纸背卷，没有 135 那种齿孔带：引擎可能拒收 overscan_holes / leaks / pair
        // 这类只属于 135 的键。按「全量 → 去齿孔 → 只留片框骨架」逐级试，
        // 每组再各试 36 / 56mm 幅宽，挑第一个真能出图的组合。
        val candidateEntries = if (framed) listOf(
            base,
            base.filter { it.first != "overscan_holes" },
            base.filter {
                it.first !in setOf("overscan_holes", "overscan_leaks", "overscan_fog", "overscan_pair")
            },
        ) else listOf(emptyList())
        for (entries in candidateEntries) {
            for (mm in listOf(36f, 56f)) {
                val json = FilmStockMapper.buildParamsJson(
                    filmStockId, printStockId, settings,
                    includeStyleMark = false,
                    extraEntries = entries,
                    filmFormatMm = mm,
                )
                val err = SpektraProcessor.probeRenderOk(this, json, 96, 96)
                Log.i(
                    TAG,
                    "120_6x6 片门自检 framed=$framed keys=${entries.size} mm=$mm -> ${err ?: "OK"}"
                )
                if (err == null) {
                    return MediumFrameCheck(if (framed) entries else null, mm)
                }
            }
        }
        Log.w(TAG, "120_6x6 片门不可用（framed=$framed），本卷 6×6 帧回落 135 参数保出片")
        return MediumFrameCheck(null, 36f)
    }

    /** 自检结果：用的版式 + 横/竖两个朝向各自能不能出图。 */
    private data class FrameCheck(
        val format: String?,
        val okLandscape: Boolean,
        val okPortrait: Boolean,
    )

    /** 拿该版式这个朝向的片门比例跑一遍小图（96px 长边），返回引擎报错原文或 null。 */
    private fun probeGate(
        filmStockId: String,
        printStockId: String,
        settings: FilmStockMapper.DevSettings,
        format: String,
        frame: FilmStockMapper.FrameFormat,
        portrait: Boolean,
    ): String? {
        val aspect = frame.gateAspectFor(portrait).coerceAtLeast(0.1f)
        val long = 96
        val w = if (portrait) (long * aspect).toInt() else long
        val h = if (portrait) long else (long / aspect).toInt()
        val json = FilmStockMapper.buildParamsJson(
            filmStockId, printStockId, settings,
            includeStyleMark = false,
            extraEntries = FilmStockMapper.frameBorderEntries(filmStockId, 1, format),
        )
        return SpektraProcessor.probeRenderOk(this, json, w.coerceAtLeast(1), h.coerceAtLeast(1))
    }

    /** 按 90° 整数倍旋转位图。整数倍旋转无插值，旋转后立即回收原图。 */
    private fun rotateBitmap(src: Bitmap, degrees: Int): Bitmap {
        val swap = degrees % 180 != 0
        val outW = if (swap) src.height else src.width
        val outH = if (swap) src.width else src.height
        // 必须新建 mutable 位图：后面要在上面叠暗角（只读位图无法就地绘制）
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.translate(outW / 2f, outH / 2f)
        canvas.rotate(degrees.toFloat())
        canvas.translate(-src.width / 2f, -src.height / 2f)
        canvas.drawBitmap(src, 0f, 0f, Paint())
        src.recycle()
        return out
    }

    /**
     * 蔡司 Sonnar 35/2.8 全开的轻微暗角。
     *
     * 手机 HAL 会把镜头阴影校正得很干净，四角衰减几乎为零 —— 这也是「数码味」的一部分：
     * 真机全开时四角约 -0.25 EV，收到 f/5.6 才基本消失。这里按全开还原一个很轻的衰减，
     * 只在四角动手（中心 58% 半径内完全不动），不会压暗主体。
     *
     * 就地叠加，不额外分配位图 —— 12MP 再来一张 48MB 会顶爆堆。
     */
    private fun applySonnarVignette(bmp: Bitmap) {
        if (bmp.isRecycled || !bmp.isMutable) return
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return
        val cx = w / 2f
        val cy = h / 2f
        val r = kotlin.math.hypot(cx.toDouble(), cy.toDouble()).toFloat()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx, cy, r,
                intArrayOf(0x00000000, 0x00000000, 0x2A000000),
                floatArrayOf(0f, 0.58f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        Canvas(bmp).drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
    }

    /**
     * 日期水印开关（与拍摄侧共用 "filmcam" 偏好）。
     * 11-13 起新装默认**关闭**，与 MainActivity 同一口径；老用户手动存过的 true 不被覆盖。
     * JPEG 与 RAW 两条通路都走这里，改一处即可。
     */
    private fun isDateStampEnabled(): Boolean =
        getSharedPreferences("filmcam", MODE_PRIVATE)
            .getBoolean("dateStamp", DefaultSettings.DATE_STAMP_ENABLED)

    private fun finishWithError(msg: String) {
        DevelopmentState.phase = DevelopmentState.PHASE_ERROR
        DevelopmentState.lastError = msg
        notifyStateToMain()
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildErrorNotification(msg.take(500)))
        // 错误路径立即释放引擎（可能是引擎初始化失败，保留无意义）
        try { SpektraProcessor.releaseEngine() } catch (_: Throwable) {}
        stopSelf(currentStartId)
    }

    private fun notifyStateToMain() {
        mainHandler.post { DevelopmentState.notifyListeners() }
    }

    // ---------- 通知 ----------

    private fun buildProgressNotification(done: Int, total: Int, text: String): Notification {
        val tapIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, GalleryActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b
            .setContentTitle(getString(R.string.dev_darkroom))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_develop)
            .setOngoing(true)
            .setProgress(if (total > 0) total else 1, done, total <= 0)
            .setContentIntent(tapIntent)
            .build()
    }

    private fun updateProgressNotification(done: Int, total: Int, text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildProgressNotification(done, total, text))
    }

    private fun buildDoneNotification(roll: RollInfo): Notification {
        val tapIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, GalleryActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val name = runCatching { FilmStockMapper.stockDisplayName(roll.filmStockId) }
            .getOrDefault(roll.filmStockId)
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b
            .setContentTitle(getString(R.string.dev_notif_done_title))
            .setContentText(getString(R.string.dev_notif_done_text, name, roll.shotCount))
            .setSmallIcon(R.drawable.ic_develop_done)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(tapIntent)
            .build()
    }

    private fun buildErrorNotification(msg: String): Notification {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b
            .setContentTitle(getString(R.string.dev_failed_title))
            .setContentText(msg)
            .setSmallIcon(R.drawable.ic_develop_error)
            .setOngoing(false)
            .setAutoCancel(true)
            .build()
    }

    override fun onDestroy() {
        worker?.interrupt()
        worker = null
        super.onDestroy()
    }
}
