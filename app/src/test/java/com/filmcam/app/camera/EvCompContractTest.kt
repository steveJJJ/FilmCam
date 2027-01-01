package com.filmcam.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EV 拨盘 → 硬件 AE 补偿 steps 的契约测试（12-30 根因修复）。
 *
 * S25U 实测 `CONTROL_AE_COMPENSATION_RANGE=[-20,20]`、`STEP=(1/10)`；
 * 此前把 ±3 档直接当 steps 下发，实际只有 ±0.3 EV，而取景器快门刻度按整 EV
 * 计算，二者差 10 倍。现在拨盘档位 × 0.5 EV → 真实 EV → 按设备步长换算 steps。
 */
class EvCompContractTest {

    @Test
    fun evStepIsHalfEvAndThreeDialsStayInsideDeviceRange() {
        assertEquals(0.5f, FilmExposure.EV_STEP_EV, 1e-6f)
        // ±3 档 = ±1.5 EV，落在 S25U 的 ±2 EV 硬件上限内
        assertTrue(3 * FilmExposure.EV_STEP_EV <= 2f)
    }

    @Test
    fun aeCompStepsFor_samsungOneTenthStep() {
        val step = 0.1f
        assertEquals(0, FilmExposure.aeCompStepsFor(0f, step))
        assertEquals(-15, FilmExposure.aeCompStepsFor(-1.5f, step))
        assertEquals(5, FilmExposure.aeCompStepsFor(0.5f, step))
        assertEquals(-7, FilmExposure.aeCompStepsFor(-0.7f, step))
        assertEquals(-10, FilmExposure.aeCompStepsFor(-1.0f, step))
    }

    @Test
    fun aeCompStepsFor_otherDeviceSteps() {
        assertEquals(0, FilmExposure.aeCompStepsFor(-1.5f, 0f))
        assertEquals(2, FilmExposure.aeCompStepsFor(1f, 0.5f))
        assertEquals(5, FilmExposure.aeCompStepsFor(1.5f, 1f / 3f))
    }

    @Test
    fun filmShutter_halfEvCompIsSqrtTwoSlower() {
        val base = FilmExposure.filmShutterSec(8f, 400, 0f)
        val half = FilmExposure.filmShutterSec(8f, 400, FilmExposure.EV_STEP_EV)
        assertEquals(base * kotlin.math.sqrt(2f), half, base * 0.01f)
    }

    @Test
    fun sceneAdaptiveBias_boundedWithinDeviceRangeForAllDials() {
        val step = 0.1f
        assertEquals(-1.0f, SceneAdaptiveBias.BASE_BIAS_EV, 1e-6f)
        assertEquals(-2.0f, SceneAdaptiveBias.MAX_BRIGHT_BIAS_EV, 1e-6f)
        // 暗/中场景 0 EV：拨盘 -3 档 = -1.5 EV，+3 档 = +1.5 EV，均在设备 ±2 EV 内
        assertEquals(-15, FilmExposure.aeCompStepsFor(
            -3 * FilmExposure.EV_STEP_EV, step))
        assertEquals(15, FilmExposure.aeCompStepsFor(
            3 * FilmExposure.EV_STEP_EV, step))
        // 亮场景顶格 -2.0 EV：拨盘归零时正是设备 -20 steps 下限；再负的组合由
        // 控制器 aeCompRange 钳住，不会越界下发
        assertEquals(-20, FilmExposure.aeCompStepsFor(
            SceneAdaptiveBias.MAX_BRIGHT_BIAS_EV, step))
        assertEquals(-35, FilmExposure.aeCompStepsFor(
            -3 * FilmExposure.EV_STEP_EV + SceneAdaptiveBias.MAX_BRIGHT_BIAS_EV, step))
        assertEquals(-5, FilmExposure.aeCompStepsFor(
            3 * FilmExposure.EV_STEP_EV + SceneAdaptiveBias.MAX_BRIGHT_BIAS_EV, step))
    }
}
