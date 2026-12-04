package com.frederic22.hyperextreme.hook

import kotlin.math.abs

/**
 * 光栅壁纸的**渲染常量与着色器**（2026-11-04，2026-11-06 按 vivo 原版重写）。
 *
 * 与空间的 [SpatialGlCore] 分开：那边是「两层纹理 + 双通道位移场 + 逐像素 k」，
 * 这边是「两张全屏图 + 一条擦除带」，公式与 uniform 完全不重叠，硬塞进一份只会互相拖累。
 *
 * ## 2026-11-06：对齐 vivo 原版（`engine.apk` 的 `assets/raster/d1~d4.glsl`）
 *
 * 旧版是「线性 alpha + refract() 双重折射」，与 vivo 差得远。现在整段照 vivo 的公式重写：
 *
 * ```
 * pa        = P × (1 + 2·TransWidth) − TransWidth        // 擦除边界
 * pam       = 同值（多图模型里单次擦除的 frac 就是 0..1，不需要 vivo 的反向镜像）
 * pMask     = smoothstep(pam − MaskTransWidth, pam, e) × smoothstep(pam + MaskTransWidth, pam, e)
 * mixFactor = smoothstep(pa − AlphaTransWidth, pa + AlphaTransWidth, e)
 * dxy       = normal.xy × RefractionScale × pMask
 * 色散       = (refractedUV − uv) × (DispersionFactor × 0.16 × pMask × 208.333)
 * 阴影       = heightRGB × pMask × ShadowStrength   （d1：从色里减）
 * 光照       = 1 − (1 − dot(n, L)) × ShadowStrength × pMask （d4：乘）
 * ```
 *
 * **高度场全部程序化**，不带 vivo 的三张 png（AGPL 仓库不放厂商资源）：
 * * d1 条纹：`0.5 + 0.5·cos(2πx)`（15×12 图实测就是一条单半圆柱）
 * * d3 磨砂：2D value-noise（256×256 图实测是纯随机噪点）
 * * d4 扭曲：`0.5 + 0.46·cos(2πx) + 10% 噪声`（108 点波形谐波分解：k=1 占 0.231，
 *   k=2..8 全部只有 0.017~0.024）
 *
 * ## 五档与 vivo 的参数（`DrawNConfigure.<init>` 里的 const，已逐条核对）
 *
 * | 参数 | d1 条纹 | d3 磨砂 | d4 扭曲 |
 * |---|---|---|---|
 * | bumpScale | 3.0 | 3.0 | **10.0** |
 * | refractionScale | 0.04 | 0.045 | **0.25** |
 * | dispersionFactor | 0.03 | 0.03 | 0.01 |
 * | shadowStrengthFactor | 0.03 | 0 | **0.5** |
 * | lightDir | (0,0,1) | (0,0,1) | **(0.3,0,1)** |
 *
 * 公共项：`transWidth = 0.8`、`alphaTransWidth = 0.4`、`maskTransWidth = 0.8`。
 */
internal object RasterGlCore {

    /**
     * 默认满量程角位移 = **25°**（用户 2026-11-04 定；最初定的 15° 太容易扫到底）。
     *
     * ⚠️ 2026-11-04 起它只是**默认值**：真正生效的是 `MaskPrefs.rasterMaxAngle`
     * （15~45°，UI 可调），渲染器启动时换算成弧度存进 `panMaxRad`。
     * 这条常量留给"读不到属性时"兜底，以及作为两处默认值的唯一来源。
     */
    const val PAN_MAX_RAD = 0.4363323f

    /** 度数 → 弧度（运行时口径；`PAN_MAX_RAD` 就是 `radOf(25)`）。 */
    fun radOf(deg: Int): Float = Math.toRadians(deg.toDouble()).toFloat()

    /**
     * 陀螺一阶低通的时间常数（秒）—— 与空间壁纸 `SpatialGlCore.GYRO_TAU_MS` 同一个量级。
     */
    const val GYRO_TAU_S = 0.05f

    /**
     * **静止门限**（rad/s）：低通后的角速度低于它**一滴都不积分**。
     *
     * 这是"不归位"能成立的前提：没有绝对基准，只要静止时还在累加，噪声就会让画面
     * 一格格往前爬。参考项目 `tianyinwallpaper` 用的也是这个值（0.01）。
     */
    const val GYRO_GATE = 0.01f

    /** 停在半擦状态时，多久后自动补完这一擦（毫秒）。 */
    const val SNAP_DELAY_MS = 80L

    /** 补完这一擦的时长（毫秒）。 */
    const val SNAP_MS = 200L

    /** 从 AOD / 解锁恢复时「擦回第一张」的时长（毫秒）。 */
    const val HOME_WIPE_MS = 350L

    /** 等待"恢复后第一个运动方向"的上限（毫秒）；超时就用最后一次的运动方向。 */
    const val HOME_WAIT_MS = 1500L

    /** 重绘死区（以"图号"为单位）：小于它不重绘。 */
    const val DRAW_EPS = 1e-4f

    // ───────────────────── 「左右镜像展示」与归位点（2026-11-13）─────────────────────
    //
    // 归位点 = 开始转动时停在哪张图上。两条链（hook / 服务）必须用**同一套**函数算，
    // 否则同一组图在两种挂载模式下会从不同的一张开始、并且每张的角度也不一样。

    /**
     * 中点下标：奇数取正中，偶数取**索引 n/2**（4 张 ⇒ 2 = 第 3 张，5 张 ⇒ 2 = 第 3 张）。
     *
     * 用户 2026-11-13 明确「偶数向上取整」按索引口径 = n/2，不是序号 ceil(n/2)。
     */
    fun midOf(n: Int): Int = if (n < 2) 0 else n / 2

    /**
     * 本次运行的**归位点下标**。
     *
     * 开镜像（默认）/ 不足 3 张 ⇒ 0（= 加这个选项之前的行为）；
     * 关且 ≥3 张 ⇒ [midOf]。不足 3 张时中点没有意义，渲染层自己也兜一道。
     */
    fun baseOf(n: Int, mirror: Boolean): Int = if (!mirror && n >= 3) midOf(n) else 0

    /**
     * 每张图对应的转角（弧度）—— **整段（第 1 张 ↔ 最后一张）= `panMaxRad`**，与镜像开关无关。
     *
     * 16 张、60° ⇒ 4°/张（用户 2026-11-13 把上限从 45° 抬到 60° 就是为了这个手感）。
     */
    fun stepOf(panMaxRad: Float, n: Int): Float =
        if (n < 2) panMaxRad else panMaxRad / (n - 1f)

    /**
     * 累计角 → 连续图号（0..n−1）。
     *
     * * 开：`|pan| / step` —— 两侧共用同一序列（左转右转都往后翻，只有擦除方向相反）；
     * * 关：`base + pan / step` —— 一侧索引递增、另一侧递减。
     *
     * `base == 0` 就是镜像口径（关镜像且 ≥3 张时 base 恒 ≥ 1）。
     */
    fun posOf(pan: Float, n: Int, base: Int, panMaxRad: Float): Float {
        if (n < 2) return 0f
        val step = stepOf(panMaxRad, n)
        val raw = if (base <= 0) abs(pan) / step else base + pan / step
        return raw.coerceIn(0f, (n - 1).toFloat())
    }

    /**
     * 图号 → 累计角（[posOf] 的逆）。
     *
     * @param dir 开镜像时必须给符号（+1 / −1），否则反算出来永远是正的一侧；
     *   关镜像时符号由 `pos − base` 自己决定，忽略它。
     */
    fun panOf(pos: Float, n: Int, base: Int, panMaxRad: Float, dir: Float): Float {
        if (n < 2) return 0f
        val step = stepOf(panMaxRad, n)
        return if (base <= 0) pos * step * (if (dir < 0f) -1f else 1f) else (pos - base) * step
    }

    /**
     * 累计角的合法范围。开镜像是对称的 ±panMaxRad；关镜像时两侧各只有半程
     * （合计仍是 `panMaxRad`，所以「最大幅度角度」的语义不变）。
     */
    fun panRangeOf(n: Int, base: Int, panMaxRad: Float): ClosedFloatingPointRange<Float> {
        if (n < 2 || base <= 0) return -panMaxRad..panMaxRad
        val step = stepOf(panMaxRad, n)
        return (-(base * step))..((n - 1 - base) * step)
    }

    // ───────────────────── 「过渡效果」五档（2026-11-06 / 11-26 加第 5 档）─────────────────────

    /**
     * 0 = 默认（纯擦除，对应 vivo 的 d2）；1 = 条纹玻璃（d1）；2 = 磨砂玻璃（d3）；
     * 3 = 条纹玻璃·扭曲（d4 的参数 + 等宽余弦）；**4 = 细线玻璃（vivo d4 的真实贴图波形）**。
     *
     * ⚠️ 3 和 4 的参数**完全相同**（都是 `Draw4Configure` 那一组），区别只在高度场：
     * 3 是我们自己的等宽余弦，4 是 d4 贴图实测的「两段抛物线 + 中央尖峰」。
     */
    const val STYLE_STRIPE = 1
    const val STYLE_FROST = 2
    const val STYLE_TWIST = 3
    const val STYLE_FINE = 4

    // vivo 公共项（DrawNConfigure 构造函数）
    const val VIVO_TRANS_WIDTH = 0.8f
    const val VIVO_ALPHA_TRANS_WIDTH = 0.4f
    const val VIVO_MASK_TRANS_WIDTH = 0.8f

    // d1 条纹
    const val STRIPE_BUMP = 3.0f
    const val STRIPE_REFRACT = 0.04f
    const val STRIPE_DISP = 0.03f
    const val STRIPE_SHADOW = 0.03f

    // d3 磨砂（无阴影；色散因子仍有值，会被公共分支读走 —— 见《02》§3.14.7 的待确认项）
    const val FROST_BUMP = 3.0f
    const val FROST_REFRACT = 0.045f
    const val FROST_DISP = 0.03f
    const val FROST_SHADOW = 0.0f

    // d4 扭曲条纹（强折射 + 强阴影 + 漫反射）
    const val TWIST_BUMP = 10.0f
    const val TWIST_REFRACT = 0.25f
    const val TWIST_DISP = 0.01f
    const val TWIST_SHADOW = 0.5f

    /** d4 的 lightDir = (0.3, 0, 1)（dex `Draw4Configure.<init>` 的 float[3] 实测）。 */
    const val TWIST_LIGHT_X = 0.3f
    const val TWIST_LIGHT_Y = 0.0f
    const val TWIST_LIGHT_Z = 1.0f

    /**
     * 参数基准屏宽（像素）。周期 / 磨砂颗粒都按它等比，AOD 的 5% leash 缩放不会变形。
     */
    const val STRIPE_BASE_W = 1200f

    /** 条纹周期：1200 宽屏上 19 px（862 宽截图实测 14 px，换算到 1200）。 */
    const val STRIPE_PERIOD_PX_1200 = 19f

    /**
     * **细线玻璃**的周期：d1 的 `108/15 = 7.2` 倍 ⇒ 136.8 px @1200。
     *
     * vivo 的两张贴图是同一套 `u_RasterTextureSize`（贴图宽度 = 屏幕上的一个周期）：
     * `d1_15x15.png` 实测 **15×12**，`d4_15x15.png` 实测 **108×200**（文件名是复制遗留）。
     * 所以 d4 一个周期天然是 d1 的 108/15 —— 用同一个 19px 会把它的波形压扁 7.2 倍。
     */
    const val FINE_PERIOD_PX_1200 = STRIPE_PERIOD_PX_1200 * 108f / 15f

    /**
     * 按档位取屏幕上的条纹周期（px）—— **三条渲染链共用**（hook / 服务 / AGSL 主体）。
     *
     * 只有细线玻璃用自己的 136.8，其余四档仍是 19（含默认档，它不用高度场，取值无妨）。
     */
    fun periodPxOf(style: Int, screenW: Float): Float {
        val base = if (style == STYLE_FINE) FINE_PERIOD_PX_1200 else STRIPE_PERIOD_PX_1200
        return screenW * (base / STRIPE_BASE_W)
    }

    /** 磨砂颗粒：1200 宽屏上一格约 2 px（d3 的 256×256 图平铺后约 0.5~1 px，取 2 更稳）。 */
    const val FROST_CELL_PX_1200 = 2.0f

    // ───────────────────── 视频模式（2026-11-28）─────────────────────
    //
    // 视频光栅**不是**图片那种「from/to 两张图 + 擦除过渡」，也不是"同一帧采样两次做视差"。
    // 2026-11-28 用户纠正过一次，这里记下来避免再走回头路：
    //
    // | 层 | 画在哪 | 内容 |
    // |---|---|---|
    // | 背景 | 壁纸 leash 的 SurfaceControl（本文件的 [VIDEO_FRAG]） | 整帧视频，**不位移** |
    // | 主体 | `keyguard_foreground_layer` 第 3 层的 TextureView（[VIDEO_SUBJECT_FRAG]） | 同一帧 × alpha，**压住时钟** |
    //
    // ⚠️ 「景深」在本项目里的定义是**主体压在时钟之上**（见《02》§3.14.5 与 `agent.md`），
    // 不是「主体和背景分离位移」—— 后者是系统另一条链（`TYPE_FRONT_BACK_*`）。
    // 背景层因此**不做任何位移**：位移属于视差，和景深是两回事，混在一起会互相干扰。
    //
    // 主体层为什么用 TextureView 而不是 AGSL：AGSL 的输入只能是 `Bitmap`，而视频帧是
    // YUV 的 GPU 纹理（`Bitmap.wrapHardwareBuffer` 只吃 RGBA 类格式）⇒ 走 AGSL 必须
    // 每帧 CPU 转 Bitmap（10~20ms，上限 30fps）。TextureView 拿 `SurfaceTexture` 直接进
    // 同一个 EGL 上下文，零拷贝。

    // 顶点着色器与图片链**共用** [VERT]（属性只有 aPos/aUv，没有区别）；片元着色器另起两份。

    /**
     * 视频**背景层**的片元着色器：整帧采样，不做任何位移。
     *
     * `samplerExternalOES` 要求扩展声明**在 precision 之前**，否则编译期直接失败。
     * `uCrop` 是 cover 裁剪（`xy` 缩放 / `zw` 偏移）：CPU 侧裁不了（每帧一张 Bitmap 太贵），
     * 只能在采样时做。`SurfaceTexture` 的 transform matrix 叠在它后面，负责处理
     * 解码器的对齐 padding 与翻转。
     */
    const val VIDEO_FRAG = """
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vUv;
uniform samplerExternalOES uFrame;
uniform mat4 uFrameMat;
uniform vec4 uCrop;
uniform float uDim;

vec2 mapUv(vec2 uv) {
    vec2 c = uv * uCrop.xy + uCrop.zw;
    return (uFrameMat * vec4(c, 0.0, 1.0)).xy;
}

void main() {
    // ⚠️ 顶点属性 `aUv` 是**给图片链用的**：Bitmap 第 0 行在顶部 ⇒ 屏幕顶部 uv.y = 0。
    // 而 `SurfaceTexture.getTransformMatrix` 按标准 GL 约定（0,0 = 左下）取值，
    // 直接喂 vUv 会让画面上下颠倒 —— 这里先翻回来。
    vec2 uv = vec2(vUv.x, 1.0 - vUv.y);
    gl_FragColor = vec4(texture2D(uFrame, mapUv(uv)).rgb * uDim, 1.0);
}
"""

    /**
     * 视频**主体层**的片元着色器（TextureView 的 EGLSurface 上用）。
     *
     * 和背景层采样**同一个 `uFrame`**（同一个 EGL 上下文，纹理是同一份，不重新解码），
     * 只多采一次 alpha 轨。输出必须**预乘**：TextureView 的 Surface 是
     * premultiplied-alpha，不预乘会在边缘出一圈白边。
     */
    const val VIDEO_SUBJECT_FRAG = """
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vUv;
uniform samplerExternalOES uFrame;
uniform samplerExternalOES uAlpha;
uniform mat4 uFrameMat;
uniform mat4 uAlphaMat;
uniform vec4 uCrop;
uniform float uDim;

vec2 mapUv(vec2 uv, mat4 m) {
    vec2 c = uv * uCrop.xy + uCrop.zw;
    return (m * vec4(c, 0.0, 1.0)).xy;
}

void main() {
    vec2 uv = vec2(vUv.x, 1.0 - vUv.y);
    vec3 c = texture2D(uFrame, mapUv(uv, uFrameMat)).rgb;
    // alpha 轨是灰度 h264（Y = 遮罩，U/V 恒 128）⇒ 三通道同值，取 r 即可。
    float a = texture2D(uAlpha, mapUv(uv, uAlphaMat)).r;
    gl_FragColor = vec4(c * a * uDim, a);
}
"""

    /**
     * 视频光栅的满量程角（弧度）—— **vivo 同构**（2026-11-28 用户定）。
     *
     * vivo 的 `RVEffectConfigure.updateRasterParams()`：
     * ```
     * endAngle = round(时长秒) × 17.65° + 3°      // 6 秒 → 108.9°
     * ```
     * 语义是「转满这么多度，视频正好放完」。**不看「最大幅度角度」选项** ——
     * 那项从此只服务图片光栅（用户 2026-11-28 明确）。
     *
     * ⚠️ 顺带解决了一个性能问题：视频是 60fps / 360 帧，用 25° 满量程时帧密度是
     * 0.069°/帧；改成 108.9° 后是 0.3°/帧，**转动时的解码需求直接降到 1/4.36**。
     */
    fun videoEndAngleRad(durMs: Long): Float {
        if (durMs <= 0L) return PAN_MAX_RAD
        val sec = Math.round(durMs / 1000f)
        return radOf2(sec * VIDEO_DEG_PER_SEC + VIDEO_NOT_RESPONSE_DEG)
    }

    /** vivo `RVEffectConfigure` 的每秒角度。 */
    const val VIDEO_DEG_PER_SEC = 17.65f

    /** vivo `RVEffectConfigure` 的死区角（3°）。 */
    const val VIDEO_NOT_RESPONSE_DEG = 3f

    private fun radOf2(deg: Float): Float = Math.toRadians(deg.toDouble()).toFloat()

    /** 五档的着色参数（vivo `DrawNConfigure` 构造函数里的 const）。 */
    class StyleParams(
        val bump: Float,
        val refract: Float,
        val dispersion: Float,
        val shadow: Float,
        val lightX: Float,
    )

    /** 按档位取参数 —— **两条挂载链共用**（hook 链与服务链必须逐字一致）。 */
    fun paramsOf(style: Int): StyleParams = when (style) {
        STYLE_STRIPE -> StyleParams(STRIPE_BUMP, STRIPE_REFRACT, STRIPE_DISP, STRIPE_SHADOW, 0f)
        STYLE_FROST -> StyleParams(FROST_BUMP, FROST_REFRACT, FROST_DISP, FROST_SHADOW, 0f)
        // 3 / 4 是**同一组参数**（vivo d4）：扭曲变形用等宽余弦，细线玻璃用 d4 真实波形。
        STYLE_TWIST, STYLE_FINE ->
            StyleParams(TWIST_BUMP, TWIST_REFRACT, TWIST_DISP, TWIST_SHADOW, TWIST_LIGHT_X)
        else -> StyleParams(0f, 0f, 0f, 0f, 0f)
    }

    const val VERT = """
attribute vec2 aPos;
attribute vec2 aUv;
varying vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

    /**
     * 片元着色器（**无字符串插值，可以是 const val**）。
     *
     * 所有 vivo 参数都从 uniform 进来（一个 shader 服务五档），
     * 公式里的 `0.16` / `208.333` 是 vivo 原版的常数，不是可调项。
     */
    const val FRAG = """
precision highp float;
varying vec2 vUv;
uniform sampler2D uFrom;
uniform sampler2D uTo;
// xy = uv 缩放，zw = uv 平移。用来做 **cover**：按比例铺满屏幕、多出来的居中裁掉。
// from / to 两张图比例可能不同，所以各带一套。
uniform vec4 uFromUv;
uniform vec4 uToUv;
uniform float uT;
uniform float uDir;
uniform float uDim;
// ───────── vivo 五档参数（2026-11-06；11-26 加细线玻璃）─────────
uniform float uStyle;              // 0 默认 / 1 条纹 / 2 磨砂 / 3 扭曲 / 4 细线
uniform float uTransWidth;
uniform float uAlphaTransWidth;
uniform float uMaskTransWidth;
uniform float uBumpScale;
uniform float uRefractionScale;
uniform float uDispersionFactor;
uniform float uShadowStrength;
uniform float uStripePeriodPx;
uniform float uFrostCellPx;
uniform float uScreenW;
uniform float uScreenH;
uniform vec3  uLightDir;

float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float noise2(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + vec2(1.0, 0.0));
    float c = hash21(i + vec2(0.0, 1.0));
    float d = hash21(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

// 程序化高度场：替代 vivo 的 d1_15x15 / d3_256x256 / d4_15x15 三张 png。
float rasterHeight(vec2 uv) {
    float x = uv.x * uScreenW / max(uStripePeriodPx, 1.0);
    if (uStyle < 1.5) {
        // d1：15x12 图实测是一条单半圆柱
        return 0.5 + 0.5 * cos(6.2831853 * x);
    } else if (uStyle < 2.5) {
        // d3：256x256 图实测是纯随机噪点
        vec2 p = vec2(uv.x * uScreenW, uv.y * uScreenH) / max(uFrostCellPx, 0.5);
        return noise2(p);
    } else if (uStyle < 3.5) {
        // 扭曲变形：108 点波形 ≈ 余弦 + 10% 扰动（中间那个小鼓包由噪声项带出来）
        float n = noise2(vec2(x * 5.0, 7.3));
        return clamp(0.5 + 0.46 * cos(6.2831853 * x) + 0.10 * (n - 0.5), 0.0, 1.0);
    }
    // ───── 细线玻璃：vivo d4 贴图（实测 108x200，纯一维）逐像素解出的波形 ─────
    // 一个周期内是「两段抛物线 + 谷底一个尖峰」，法线只在尖峰两侧各出一条细线：
    //   u < 48   → 1 - (u/48)^2                        缓降 48 px
    //   48..54   → 0.5 * smoothstep(0,1,(u-48)/6)       陡升
    //   54..59   → 0.5 * (1 - smoothstep(0,1,(u-54)/5)) 陡降
    //   u >= 59  → 1 - ((108-u)/48)^2                   缓升
    // 解析式对 108 点实测：RMS 0.031 / 最大偏差 4.7/255。
    float u = fract(x) * 108.0;
    if (u < 48.0) {
        float t = u / 48.0;
        return 1.0 - t * t;
    } else if (u < 54.0) {
        return 0.5 * smoothstep(0.0, 1.0, (u - 48.0) / 6.0);
    } else if (u < 59.0) {
        return 0.5 * (1.0 - smoothstep(0.0, 1.0, (u - 54.0) / 5.0));
    }
    float t2 = (108.0 - u) / 48.0;
    return 1.0 - t2 * t2;
}

// vivo 的 Tx3 色散：三采样错开 0 / 0.2 / 0.4 倍，RGB 各取一套权重。
vec4 sampleDisperse(sampler2D tex, vec4 uvRect, vec2 uv0, float s) {
    vec2 dxy = (uv0 - vUv) * s;
    if (abs(dxy.x) > 0.001) {
        vec4 c0 = texture2D(tex, (uv0 + dxy * 0.0) * uvRect.xy + uvRect.zw);
        vec4 c1 = texture2D(tex, (uv0 + dxy * 0.2) * uvRect.xy + uvRect.zw);
        vec4 c2 = texture2D(tex, (uv0 + dxy * 0.4) * uvRect.xy + uvRect.zw);
        return vec4(
            c0.r * 0.9 + c1.r * 0.08 + c2.r * 0.02,
            c0.g * 0.1 + c1.g * 0.8  + c2.g * 0.1,
            c0.b * 0.02 + c1.b * 0.08 + c2.b * 0.9,
            c0.a
        );
    }
    return texture2D(tex, uv0 * uvRect.xy + uvRect.zw);
}

// vivo d4 自己的色散（`applyDispersionEffect`，STEPS=1）：R 不偏移、G 偏 1.0 倍、B 偏 1.5 倍。
// 与 d1 的 Tx3「三采样错开 0/0.2/0.4 + RGB 加权」**不是一套算法**，细线玻璃必须走这个分支。
// ⚠️ vivo 原版 `rColor.g` 没赋初值就直接 `+=`（UB）；这里按它的意图取单次采样，结果等价。
vec4 sampleDisperseFine(sampler2D tex, vec4 uvRect, vec2 uv0, float s) {
    vec2 dxy = (uv0 - vUv) * s;
    if (abs(dxy.x) > 0.001) {
        vec4 c0 = texture2D(tex, uv0 * uvRect.xy + uvRect.zw);
        vec4 c1 = texture2D(tex, (uv0 + dxy * 1.0) * uvRect.xy + uvRect.zw);
        vec4 c2 = texture2D(tex, (uv0 + dxy * 1.5) * uvRect.xy + uvRect.zw);
        return vec4(c0.r, c1.g, c2.b, c0.a);
    }
    return texture2D(tex, uv0 * uvRect.xy + uvRect.zw);
}

void main() {
    vec2 uv = vUv;
    // 方向与主体层（`RasterOverlay.AGSL`）**逐字一致**：dir>0 ⇒ uv.x。
    // 2026-11-06 修正：之前写成 (1 − uv.x)，与主体层相反（真机发现背景反了、主体是对的）。
    float e = (uDir > 0.5) ? uv.x : (1.0 - uv.x);

    // vivo：pa/pam 各自独立；我们多图模型里单次擦除的 frac 就是 0..1，A/M 同值。
    float pa = uT * (1.0 + 2.0 * uTransWidth) - uTransWidth;
    float pam = pa;

    float pMask = smoothstep(pam - uMaskTransWidth, pam, e)
                * smoothstep(pam + uMaskTransWidth, pam, e);
    float mixFactor = smoothstep(pa - uAlphaTransWidth, pa + uAlphaTransWidth, e);

    vec2 ruv = uv;
    vec3 normal = vec3(0.0, 0.0, 1.0);
    float h0 = 0.0;
    float band = (uStyle > 0.5) ? pMask : 0.0;
    if (band > 0.001) {
        // 法线：差分步长 = 1 屏幕像素（与 vivo 的 1/designW 同量级）
        float px = 1.0 / max(uScreenW, 1.0);
        float l = rasterHeight(uv - vec2(px, 0.0));
        float r = rasterHeight(uv + vec2(px, 0.0));
        float dx = (r - l) * 0.5;
        float dy = 0.0;
        if (uStyle > 1.5 && uStyle < 2.5) {
            float t = rasterHeight(uv + vec2(0.0, px));
            float b = rasterHeight(uv - vec2(0.0, px));
            dy = (t - b) * 0.5 * (uScreenW / max(uScreenH, 1.0));
        }
        normal = normalize(vec3(dx * uBumpScale, dy * uBumpScale, 1.0));
        h0 = rasterHeight(uv);
        ruv = clamp(uv + normal.xy * uRefractionScale * pMask, 0.0, 1.0);
    }

    float disp = uDispersionFactor * 0.16 * pMask * 208.333;
    vec4 from;
    vec4 to;
    if (band > 0.001) {
        // 带内才走色散（2 图 × 3 次），带外仍是 2 次 ⇒ 静止不重绘时不会多出常驻开销。
        // 细线玻璃走 d4 自己的 STEPS=1 三段位移，其余四档走 d1 的 Tx3 加权。
        if (uStyle > 3.5) {
            from = sampleDisperseFine(uFrom, uFromUv, ruv, disp);
            to   = sampleDisperseFine(uTo,   uToUv,   ruv, disp);
        } else {
            from = sampleDisperse(uFrom, uFromUv, ruv, disp);
            to   = sampleDisperse(uTo,   uToUv,   ruv, disp);
        }
    } else {
        from = texture2D(uFrom, ruv * uFromUv.xy + uFromUv.zw);
        to   = texture2D(uTo,   ruv * uToUv.xy   + uToUv.zw);
    }
    vec3 c = mix(to.rgb, from.rgb, mixFactor);

    if (band > 0.001) {
        if (uStyle < 1.5) {
            // d1：阴影直接从色里减（vivo 的 shadowColor 是高度图 RGB）
            c -= vec3(h0) * pMask * uShadowStrength;
        } else if (uStyle > 2.5) {
            // d4：漫反射乘性光照
            float diffuse = max(dot(normal, normalize(uLightDir)), 0.0);
            c *= (1.0 - (1.0 - diffuse) * uShadowStrength * pMask);
        }
    }
    // 压暗只乘 RGB（AOD 用；`Transaction#setColor` 在 HyperOS 上会发白，已封死）。
    gl_FragColor = vec4(c * uDim, 1.0);
}
"""
}
