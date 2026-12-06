package com.anycam.mobile.color

/**
 * The "four classic cameras" AnyCam opened up (Fuji X100VI, Leica M9,
 * Leica M Typ 240, Leica M10-R) plus their key film modes.
 *
 * Each preset encodes the *character* described in AnyCam's analysis:
 *  - Leica M9: cool/cyan AWB, blue self-gain + strong green subtraction,
 *    saturated red/blue, deep crushed shadows.
 *  - Classic Chrome: lifted shadows, rolled highlights, desaturated, cool.
 *  - Velvia: vivid saturation + contrast.
 *  - etc.
 *
 * These are approximations built from the described math, not the
 * proprietary DCP / RAW pipeline data.
 */
object Looks {

    /** No processing — pass-through. */
    val NONE = LookPreset(
        id = "none", name = "原图", category = "关闭",
        description = "不施加任何色彩引擎，直出。",
    )

    // ---- Color matrices (row-major 3x3, applied in gamma display space) ----
    // Values are deliberately gentle: strong cross-channel terms in display space
    // push channels negative and break hues (verified on real Xiaomi 15 Ultra DNGs).
    private val MATRIX_RICH_RB = floatArrayOf(
        1.05f, -0.025f, -0.025f,
        -0.035f, 1.035f, -0.025f,
        -0.035f, -0.05f, 1.085f,  // mild blue lift (M9) — kept gentle to avoid purple sky
    )
    private val MATRIX_PUNCH = floatArrayOf(
        1.06f, -0.03f, -0.03f,
        -0.03f, 1.06f, -0.03f,
        -0.03f, -0.03f, 1.06f,
    )
    private val MATRIX_M240 = floatArrayOf(
        1.025f, -0.012f, -0.012f,
        -0.012f, 1.025f, -0.012f,
        -0.012f, -0.012f, 1.025f,
    )

    // ---- Monochrome colour-filter approximations (applied before luma) ----
    private val MATRIX_FILTER_YE = floatArrayOf(1.12f, 0f, 0f, 0f, 1.08f, 0f, 0f, 0f, 0.80f)
    private val MATRIX_FILTER_R = floatArrayOf(1.30f, 0f, 0f, 0f, 0.85f, 0f, 0f, 0f, 0.60f)
    private val MATRIX_FILTER_G = floatArrayOf(0.85f, 0f, 0f, 0f, 1.28f, 0f, 0f, 0f, 0.78f)

    // ---- Leica M9 ----
    val M9 = LookPreset(
        id = "m9", name = "徕卡 M9", category = "徕卡",
        description = "冷青 AWB、红蓝浓郁、暗部深沉。",
        temperature = -0.14f, tint = 0.04f,
        matrix = MATRIX_RICH_RB, saturation = 1.20f, contrast = 1.10f,
        curveR = Curves.builder().crushBlacks(0.25f).sCurve(0.30f).build(),
        curveG = Curves.builder().crushBlacks(0.25f).sCurve(0.30f).build(),
        curveB = Curves.builder().crushBlacks(0.20f).sCurve(0.25f).build(),
        grain = 0.12f,
    )
    val M9_MONO = LookPreset(
        id = "m9_mono", name = "M9 黑白", category = "徕卡",
        description = "M9 的五段曲线黑白模式，高反差。",
        temperature = -0.10f, tint = 0.03f,
        matrix = MATRIX_RICH_RB, saturation = 0f, contrast = 1.20f,
        curveR = Curves.builder().crushBlacks(0.35f).sCurve(0.45f).build(),
        curveG = Curves.builder().crushBlacks(0.35f).sCurve(0.45f).build(),
        curveB = Curves.builder().crushBlacks(0.35f).sCurve(0.45f).build(),
        grain = 0.20f,
    )

    // ---- Leica M (Typ 240) ----
    val M240_STANDARD = LookPreset(
        id = "m240_std", name = "M240 Standard", category = "徕卡",
        description = "标准胶片模式，自然通透。",
        matrix = MATRIX_M240, saturation = 1.05f, contrast = 1.10f,
        curveR = Curves.builder().sCurve(0.18f).build(),
        curveG = Curves.builder().sCurve(0.18f).build(),
        curveB = Curves.builder().sCurve(0.18f).build(),
    )
    val M240_VIVID = LookPreset(
        id = "m240_vivid", name = "M240 Vivid", category = "徕卡",
        description = "鲜艳胶片模式，饱和浓郁。",
        matrix = MATRIX_M240, saturation = 1.22f, contrast = 1.10f,
        curveR = Curves.builder().sCurve(0.28f).build(),
        curveG = Curves.builder().sCurve(0.28f).build(),
        curveB = Curves.builder().sCurve(0.28f).build(),
    )
    val M240_NATURAL = LookPreset(
        id = "m240_nat", name = "M240 Natural", category = "徕卡",
        description = "自然模式，柔和低饱和。",
        saturation = 0.85f, contrast = 0.92f,
        curveR = Curves.builder().liftShadows(0.12f).build(),
        curveG = Curves.builder().liftShadows(0.12f).build(),
        curveB = Curves.builder().liftShadows(0.12f).build(),
    )
    val M240_MONO = LookPreset(
        id = "m240_mono", name = "M240 黑白", category = "徕卡",
        description = "M240 Monochrome 黑白。",
        saturation = 0f, contrast = 1.20f,
        curveR = Curves.builder().sCurve(0.30f).build(),
        curveG = Curves.builder().sCurve(0.30f).build(),
        curveB = Curves.builder().sCurve(0.30f).build(),
        grain = 0.20f,
    )

    // ---- Leica M10-R ----
    val M10R_STANDARD = LookPreset(
        id = "m10r_std", name = "M10-R 标准", category = "徕卡",
        description = "现代高像素 M 机身，干净中性。",
        saturation = 1.00f, contrast = 1.05f,
        curveR = Curves.builder().sCurve(0.10f).build(),
        curveG = Curves.builder().sCurve(0.10f).build(),
        curveB = Curves.builder().sCurve(0.10f).build(),
    )
    val M10R_VIVID = LookPreset(
        id = "m10r_vivid", name = "M10-R 鲜艳", category = "徕卡",
        description = "高像素下的浓郁色彩。",
        saturation = 1.25f, contrast = 1.10f,
        curveR = Curves.builder().sCurve(0.22f).build(),
        curveG = Curves.builder().sCurve(0.22f).build(),
        curveB = Curves.builder().sCurve(0.22f).build(),
    )
    val M10R_MONO = LookPreset(
        id = "m10r_mono", name = "M10-R 黑白", category = "徕卡",
        description = "M10-R Monochrome，干净黑白。",
        saturation = 0f, contrast = 1.15f,
        curveR = Curves.builder().sCurve(0.25f).build(),
        curveG = Curves.builder().sCurve(0.25f).build(),
        curveB = Curves.builder().sCurve(0.25f).build(),
        grain = 0.15f,
    )

    // ---- Fuji X100VI film simulations ----
    val FUJI_PROVIA = LookPreset(
        id = "fuji_provia", name = "Provia 标准", category = "富士 X100VI",
        description = "富士标准反转片，自然均衡。",
        saturation = 1.05f, contrast = 1.08f,
        curveR = Curves.builder().sCurve(0.20f).build(),
        curveG = Curves.builder().sCurve(0.20f).build(),
        curveB = Curves.builder().sCurve(0.20f).build(),
    )
    val FUJI_VELVIA = LookPreset(
        id = "fuji_velvia", name = "Velvia 鲜艳", category = "富士 X100VI",
        description = "高饱和高反差，色彩浓烈。",
        temperature = 0.04f, matrix = MATRIX_PUNCH, saturation = 1.30f, contrast = 1.12f,
        curveR = Curves.builder().crushBlacks(0.15f).sCurve(0.40f).build(),
        curveG = Curves.builder().crushBlacks(0.15f).sCurve(0.40f).build(),
        curveB = Curves.builder().crushBlacks(0.15f).sCurve(0.40f).build(),
        grain = 0.08f,
    )
    val FUJI_CLASSIC_CHROME = LookPreset(
        id = "fuji_cc", name = "Classic Chrome", category = "富士 X100VI",
        description = "提暗部、压高光、低饱和，纪实冷调。",
        temperature = -0.12f, tint = 0.08f, saturation = 0.82f, contrast = 1.08f,
        curveR = Curves.builder().liftShadows(0.08f).rollHighlights(0.14f).build(),
        curveG = Curves.builder().liftShadows(0.09f).rollHighlights(0.14f).build(),
        curveB = Curves.builder().liftShadows(0.06f).rollHighlights(0.12f).build(),
    )
    val FUJI_ASTIA = LookPreset(
        id = "fuji_astia", name = "Astia 柔和", category = "富士 X100VI",
        description = "柔和反差，肤色友好，略暖。",
        temperature = 0.12f, saturation = 0.90f, contrast = 0.95f,
        curveR = Curves.builder().liftShadows(0.06f).rollHighlights(0.16f).build(),
        curveG = Curves.builder().liftShadows(0.06f).rollHighlights(0.16f).build(),
        curveB = Curves.builder().liftShadows(0.06f).rollHighlights(0.16f).build(),
    )
    val FUJI_ETERNA = LookPreset(
        id = "fuji_eterna", name = "Eterna 影院", category = "富士 X100VI",
        description = "低反差低饱和，青调阴影，电影感。",
        temperature = -0.18f, saturation = 0.90f, contrast = 1.00f,
        curveR = Curves.builder().liftShadows(0.10f).rollHighlights(0.18f).build(),
        curveG = Curves.builder().liftShadows(0.10f).rollHighlights(0.18f).shadowTint(0.08f).build(),
        curveB = Curves.builder().liftShadows(0.10f).rollHighlights(0.16f).shadowTint(0.18f).build(),
    )
    val FUJI_CLASSIC_NEG = LookPreset(
        id = "fuji_cneg", name = "Classic Neg.", category = "富士 X100VI",
        description = "暖调高饱和，提暗部，复古负片。",
        temperature = 0.15f, saturation = 1.25f, contrast = 1.15f,
        curveR = Curves.builder().liftShadows(0.15f).sCurve(0.25f).build(),
        curveG = Curves.builder().liftShadows(0.15f).sCurve(0.25f).build(),
        curveB = Curves.builder().liftShadows(0.15f).sCurve(0.25f).build(),
    )
    val FUJI_ACROS = LookPreset(
        id = "fuji_acros", name = "Acros 黑白", category = "富士 X100VI",
        description = "硬反差黑白银盐，带颗粒。",
        saturation = 0f, contrast = 1.22f,
        curveR = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        curveG = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        curveB = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        grain = 0.20f,
    )

    // ---- Fuji X100VI: remaining film simulations (to complete all 20) ----

    // Acros variants differ only by the monochrome colour filter (applied before luma).
    val FUJI_ACROS_YE = LookPreset(
        id = "fuji_acros_ye", name = "Acros + Ye", category = "富士 X100VI",
        description = "Acros 加黄色滤镜，压暗天空、过渡更细。",
        matrix = MATRIX_FILTER_YE, saturation = 0f, contrast = 1.22f,
        curveR = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        curveG = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        curveB = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        grain = 0.20f,
    )
    val FUJI_ACROS_R = LookPreset(
        id = "fuji_acros_r", name = "Acros + R", category = "富士 X100VI",
        description = "Acros 加红色滤镜，蓝天接近黑，戏剧反差。",
        matrix = MATRIX_FILTER_R, saturation = 0f, contrast = 1.24f,
        curveR = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        curveG = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        curveB = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        grain = 0.20f,
    )
    val FUJI_ACROS_G = LookPreset(
        id = "fuji_acros_g", name = "Acros + G", category = "富士 X100VI",
        description = "Acros 加绿色滤镜，植物更亮、天空更深。",
        matrix = MATRIX_FILTER_G, saturation = 0f, contrast = 1.22f,
        curveR = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        curveG = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        curveB = Curves.builder().crushBlacks(0.20f).sCurve(0.45f).build(),
        grain = 0.20f,
    )

    val FUJI_MONO = LookPreset(
        id = "fuji_mono", name = "Monochrome", category = "富士 X100VI",
        description = "干净中性的黑白，反差适中。",
        saturation = 0f, contrast = 1.12f,
        curveR = Curves.builder().sCurve(0.22f).build(),
        curveG = Curves.builder().sCurve(0.22f).build(),
        curveB = Curves.builder().sCurve(0.22f).build(),
        grain = 0.10f,
    )
    val FUJI_MONO_YE = LookPreset(
        id = "fuji_mono_ye", name = "Monochrome + Ye", category = "富士 X100VI",
        description = "黑白加黄滤镜，天空略暗、层次自然。",
        matrix = MATRIX_FILTER_YE, saturation = 0f, contrast = 1.12f,
        curveR = Curves.builder().sCurve(0.22f).build(),
        curveG = Curves.builder().sCurve(0.22f).build(),
        curveB = Curves.builder().sCurve(0.22f).build(),
        grain = 0.10f,
    )
    val FUJI_MONO_R = LookPreset(
        id = "fuji_mono_r", name = "Monochrome + R", category = "富士 X100VI",
        description = "黑白加红滤镜，蓝天深黑、对比强烈。",
        matrix = MATRIX_FILTER_R, saturation = 0f, contrast = 1.16f,
        curveR = Curves.builder().sCurve(0.24f).build(),
        curveG = Curves.builder().sCurve(0.24f).build(),
        curveB = Curves.builder().sCurve(0.24f).build(),
        grain = 0.10f,
    )
    val FUJI_MONO_G = LookPreset(
        id = "fuji_mono_g", name = "Monochrome + G", category = "富士 X100VI",
        description = "黑白加绿滤镜，植物提亮、天空变深。",
        matrix = MATRIX_FILTER_G, saturation = 0f, contrast = 1.12f,
        curveR = Curves.builder().sCurve(0.22f).build(),
        curveG = Curves.builder().sCurve(0.22f).build(),
        curveB = Curves.builder().sCurve(0.22f).build(),
        grain = 0.10f,
    )
    val FUJI_SEPIA = LookPreset(
        id = "fuji_sepia", name = "Sepia 棕褐", category = "富士 X100VI",
        description = "暖棕褐色调黑白，怀旧质感。",
        saturation = 0f, contrast = 1.08f,
        curveR = Curves.builder().sCurve(0.18f).gamma(1.06f).build(),
        curveG = Curves.builder().sCurve(0.18f).gamma(0.94f).build(),
        curveB = Curves.builder().sCurve(0.18f).gamma(0.72f).build(),
        grain = 0.08f,
    )

    val FUJI_PN_HI = LookPreset(
        id = "fuji_pn_hi", name = "PRO Neg. Hi", category = "富士 X100VI",
        description = "人像负片高反差，肤色通透。",
        temperature = 0.04f, saturation = 1.06f, contrast = 1.12f,
        curveR = Curves.builder().sCurve(0.18f).rollHighlights(0.10f).build(),
        curveG = Curves.builder().sCurve(0.18f).rollHighlights(0.10f).build(),
        curveB = Curves.builder().sCurve(0.16f).rollHighlights(0.10f).build(),
    )
    val FUJI_PN_STD = LookPreset(
        id = "fuji_pn_std", name = "PRO Neg. Std", category = "富士 X100VI",
        description = "人像负片低反差，柔和低饱和。",
        temperature = 0.03f, saturation = 0.92f, contrast = 0.96f,
        curveR = Curves.builder().liftShadows(0.06f).rollHighlights(0.16f).build(),
        curveG = Curves.builder().liftShadows(0.06f).rollHighlights(0.16f).build(),
        curveB = Curves.builder().liftShadows(0.06f).rollHighlights(0.16f).build(),
    )
    val FUJI_NOSTALGIC = LookPreset(
        id = "fuji_nostalgic", name = "Nostalgic Neg.", category = "富士 X100VI",
        description = "琥珀高光、青调阴影，暖调浓郁负片。",
        temperature = 0.12f, saturation = 1.16f, contrast = 1.06f,
        curveR = Curves.builder().liftShadows(0.10f).sCurve(0.16f).rollHighlights(0.06f).build(),
        curveG = Curves.builder().liftShadows(0.14f).sCurve(0.16f).shadowTint(0.10f).rollHighlights(0.10f).build(),
        curveB = Curves.builder().liftShadows(0.16f).sCurve(0.12f).shadowTint(0.16f).rollHighlights(0.16f).build(),
    )
    val FUJI_REALA = LookPreset(
        id = "fuji_reala", name = "REALA ACE", category = "富士 X100VI",
        description = "自然准确的色彩，柔和通透。",
        temperature = 0.02f, saturation = 1.02f, contrast = 1.04f,
        curveR = Curves.builder().sCurve(0.12f).build(),
        curveG = Curves.builder().sCurve(0.12f).build(),
        curveB = Curves.builder().sCurve(0.12f).build(),
    )
    val FUJI_BLEACH = LookPreset(
        id = "fuji_bleach", name = "Eterna Bleach Bypass", category = "富士 X100VI",
        description = "漂白旁路，低饱和高反差，银盐质感。",
        temperature = -0.06f, saturation = 0.45f, contrast = 1.28f,
        curveR = Curves.builder().crushBlacks(0.12f).sCurve(0.30f).rollHighlights(0.10f).build(),
        curveG = Curves.builder().crushBlacks(0.12f).sCurve(0.30f).rollHighlights(0.10f).build(),
        curveB = Curves.builder().crushBlacks(0.12f).sCurve(0.30f).rollHighlights(0.10f).build(),
        grain = 0.10f,
    )

    // ---- Hasselblad X2D II 100C HNCS (v1.4.0) ----
    val X2D_STANDARD = LookPreset(
        id = "x2d_standard", name = "X2D 标准", category = "哈苏 X2D",
        description = "Phocus HNCS 2D 色彩映射与标准 HDR 胶片曲线。",
        x2dLook = "standard",
    )
    val X2D_SATURATED = LookPreset(
        id = "x2d_saturated", name = "X2D 鲜艳", category = "哈苏 X2D",
        description = "HNCS 标准影调，饱和度增强 10%。",
        x2dLook = "saturated",
    )
    val X2D_EXTRA_CONTRAST = LookPreset(
        id = "x2d_extra_contrast", name = "X2D 高对比", category = "哈苏 X2D",
        description = "加强反差与中间调 gamma，保留 HNCS 色相。",
        x2dLook = "extra_contrast",
    )
    val X2D_LIGHTEN = LookPreset(
        id = "x2d_lighten", name = "X2D 明亮", category = "哈苏 X2D",
        description = "Phocus Lighten 渐变表，提升明度而保留色彩。",
        x2dLook = "lighten",
    )
    val X2D_OLD_STANDARD = LookPreset(
        id = "x2d_old_standard", name = "X2D 经典", category = "哈苏 X2D",
        description = "旧版 HNCS 标准曲线与 companding gamma。",
        x2dLook = "old_standard",
    )
    val X2D_REPRODUCTION = LookPreset(
        id = "x2d_reproduction", name = "X2D 复制", category = "哈苏 X2D",
        description = "Reproduction 线性复制表，关闭 HighlightStrength。",
        x2dLook = "reproduction",
    )

    // ---- OPPO Master Mode (v1.3.0) ----
    val OPPO_X9U = LookPreset(
        id = "oppo_x9u", name = "Find X9 Ultra 大师", category = "OPPO 大师",
        description = "X9U 23mm 主摄矩阵、ProProc 编码与场景自适应六槽 LMT。",
        oppoLook = "x9u",
    )
    val OPPO_X8U = LookPreset(
        id = "oppo_x8u", name = "Find X8 Ultra 大师", category = "OPPO 大师",
        description = "Find X8 Ultra 原厂 LMT 映射到六槽 BasicTone。",
        oppoLook = "x8u",
    )
    val OPPO_X7U = LookPreset(
        id = "oppo_x7u", name = "Find X7 Ultra 大师", category = "OPPO 大师",
        description = "Find X7 Ultra 大师色彩 LMT。",
        oppoLook = "x7u",
    )

    /** Ordered catalog shown in the picker. */
    val ALL: List<LookPreset> = listOf(
        NONE,
        // OPPO Master Mode
        OPPO_X9U, OPPO_X8U, OPPO_X7U,
        // Hasselblad X2D II 100C HNCS
        X2D_STANDARD, X2D_SATURATED, X2D_EXTRA_CONTRAST,
        X2D_LIGHTEN, X2D_OLD_STANDARD, X2D_REPRODUCTION,
        // Fuji — all 20 X100VI film simulations
        FUJI_PROVIA, FUJI_VELVIA, FUJI_CLASSIC_CHROME, FUJI_ASTIA,
        FUJI_ETERNA, FUJI_CLASSIC_NEG,
        FUJI_ACROS, FUJI_ACROS_YE, FUJI_ACROS_R, FUJI_ACROS_G,
        FUJI_MONO, FUJI_MONO_YE, FUJI_MONO_R, FUJI_MONO_G, FUJI_SEPIA,
        FUJI_PN_HI, FUJI_PN_STD, FUJI_NOSTALGIC, FUJI_REALA, FUJI_BLEACH,
        // Leica
        M9, M9_MONO,
        M240_STANDARD, M240_VIVID, M240_NATURAL, M240_MONO,
        M10R_STANDARD, M10R_VIVID, M10R_MONO,
    ) + FilmLooks.ALL

    /** Distinct category labels for the category tabs. */
    val CATEGORIES: List<String> = ALL.map { it.category }.distinct()
}
