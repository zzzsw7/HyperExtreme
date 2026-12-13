package com.frederic22.hyperextreme.hook

import android.view.animation.PathInterpolator

/** 各样式独立控制遮罩几何、照片缩放与模糊，遮罩帧仍走线性时间轴。 */
internal enum class AliveMaskMotion(
    val scaleAod: Float, val blurAod: Float, val toAod: Long, val toLock: Long, val toDesktop: Long,
) {
    MOON(.986f, 22f, 743, 533, 553),
    DOOR(.917f, 100f, 733, 717, 717),
    MOUNTAIN(.833f, 100f, 684, 750, 750),
    GALAXY(.833f, 100f, 800, 950, 950);

    companion object {
        const val CONTENT = 2.34f
        private val expandScale = PathInterpolator(.32f, .03f, .1f, .99f)
        private val collapseScale = PathInterpolator(.32f, -.04f, .1f, 1.01f)
        private val move = PathInterpolator(.32f, .01f, .1f, 1f)
        private val expand = PathInterpolator(.37f, .01f, .34f, 1f)
        private val collapse = PathInterpolator(.33f, 0f, .67f, 1f)
        private val standard = PathInterpolator(.25f, 0f, .25f, 1f)
        private val doorOpen = PathInterpolator(.06f, .12f, .25f, 1f)
        private val doorPhoto = PathInterpolator(.17f, 0f, .25f, 1f)
        private val mountainMove = PathInterpolator(.14f, 0f, .33f, .95f)
        private val mountainScale = PathInterpolator(.14f, 0f, .67f, 1f)
        private val galaxyClose = PathInterpolator(.14f, 0f, .1f, 1f)
    }

    fun sample(
        out: AliveLiuguang.State, elapsed: Long, enter: Boolean, duration: Long,
        scale: Float, center: Float, content: Float, blur: Float, fullScale: Float, aspect: Float,
    ) {
        fun progress(curve: PathInterpolator, ms: Long, delay: Long = 0L) =
            curve.getInterpolation(((elapsed - delay) / ms.toFloat()).coerceIn(0f, 1f))
        val scaleT: Float
        val moveT: Float
        val photoT: Float
        val blurT: Float
        when (this) {
            MOON -> {
                scaleT = if (enter) progress(collapseScale, 567, 176) else progress(expandScale, 367)
                moveT = if (enter) progress(move, 467, 176) else progress(move, 367)
                photoT = if (enter) progress(collapse, 600) else progress(expand, duration)
                blurT = photoT
            }
            DOOR -> {
                scaleT = if (enter) progress(standard, 533, 200) else progress(doorOpen, 267, 133)
                moveT = if (enter) progress(standard, 433, 200) else progress(doorOpen, 250, 133)
                photoT = if (enter) progress(collapse, 667) else progress(doorPhoto, 717)
                blurT = if (enter) photoT else progress(standard, 717)
            }
            MOUNTAIN -> {
                scaleT = if (enter) progress(mountainScale, 467, 217) else progress(standard, 483)
                moveT = if (enter) progress(mountainMove, 433, 217) else scaleT
                photoT = progress(standard, if (enter) 667 else 750)
                blurT = photoT
            }
            GALAXY -> {
                scaleT = if (enter) progress(galaxyClose, 533, 267) else progress(standard, 517, 317)
                moveT = if (enter) progress(galaxyClose, 433, 267) else progress(standard, 450, 383)
                photoT = progress(standard, 600, if (enter) 0 else 350)
                blurT = photoT
            }
        }
        out.scale = scale + ((if (enter) scaleAod else fullScale) - scale) * scaleT
        val targetY = if (enter) AliveLiuguang.CENTER_Y_AOD else AliveLiuguang.CENTER_Y_FULL
        out.centerY = center + (targetY - center) * moveT
        out.content = content + ((if (enter) CONTENT else aspect / fullScale) - content) * photoT
        out.blur = blur + ((if (enter) blurAod else 0f) - blur) * blurT
        out.rot = 0f
    }
}
