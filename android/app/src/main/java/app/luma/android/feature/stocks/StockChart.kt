package app.luma.android.feature.stocks

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.luma.android.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 涨跌配色（移植 Mac 端 `StockStyle.swift`）。 */
internal object StockStyle {
    val RisingGreen = Color(0xFF16A34A)
    val FallingRed = Color(0xFFDC2626)

    fun risingColor(theme: StockColorTheme): Color = when (theme) {
        StockColorTheme.GREEN_UP_RED_DOWN -> RisingGreen
        StockColorTheme.RED_UP_GREEN_DOWN -> FallingRed
    }

    fun fallingColor(theme: StockColorTheme): Color = when (theme) {
        StockColorTheme.GREEN_UP_RED_DOWN -> FallingRed
        StockColorTheme.RED_UP_GREEN_DOWN -> RisingGreen
    }

    fun color(theme: StockColorTheme, isRising: Boolean): Color =
        if (isRising) risingColor(theme) else fallingColor(theme)
}

/** 折线降采样（移植 Mac 端 `StockChartSampler`）。 */
internal object StockChartSampler {
    fun downsample(points: List<StockPoint>, maximumCount: Int): List<StockPoint> {
        if (maximumCount < 2 || points.size <= maximumCount) return points
        val step = (points.size - 1).toDouble() / (maximumCount - 1)
        return (0 until maximumCount).map { offset ->
            points[min((offset * step).roundToInt(), points.size - 1)]
        }
    }
}

/**
 * A 股交易时段时间轴（移植 Mac 端 `StockTradingTimeline`）：
 * 09:15–15:30，午休网格位 11:30 / 13:00；分时图按真实时刻定 x 坐标。
 */
internal object StockTradingTimeline {
    const val START_MINUTE: Int = 9 * 60 + 15
    const val END_MINUTE: Int = 15 * 60 + 30

    val GRID_RATIOS: List<Double> = listOf(
        0.0,
        ratioForMinute(11 * 60 + 30),
        ratioForMinute(13 * 60),
        1.0,
    )

    /** "20251210 0930" / "09:30" 等标签 → 时间轴比例；解析失败返回 null。 */
    fun ratio(label: String): Double? {
        val minute = minuteValue(label) ?: return null
        return ratioForMinute(minute)
    }

    private fun ratioForMinute(minute: Int): Double {
        val span = (END_MINUTE - START_MINUTE).toDouble()
        return ((minute - START_MINUTE) / span).coerceIn(0.0, 1.0)
    }

    private fun minuteValue(label: String): Int? {
        val time = label.split(" ").lastOrNull() ?: return null
        if (time.contains(":")) {
            val fields = time.split(":")
            val hour = fields.getOrNull(0)?.toIntOrNull() ?: return null
            val minute = fields.getOrNull(1)?.toIntOrNull() ?: return null
            return hour * 60 + minute
        }
        val digits = time.filter { it.isDigit() }
        if (digits.length < 4) return null
        val hour = digits.take(2).toIntOrNull() ?: return null
        val minute = digits.substring(2, 4).toIntOrNull() ?: return null
        return hour * 60 + minute
    }
}

/**
 * Compose Canvas 折线/蜡烛图（移植 Mac 端 `StockChart`）。
 *
 * - 分时/五日：面积渐变折线（≤360 点降采样）；日/周/月：蜡烛（缺 OHLC 自动回退折线）；
 * - 4 条水平网格 + 右侧价格标签；分时叠加午休竖网格；
 * - 最后价标线（虚线 + 右侧现价标签，与最近的网格标签避让）；
 * - 涨跌着色跟随 colorTheme；数据少于 2 个点显示空态。
 */
@Composable
internal fun StockChart(
    points: List<StockPoint>,
    period: StockChartPeriod,
    rising: Boolean,
    colorTheme: StockColorTheme,
    modifier: Modifier = Modifier,
) {
    if (points.size < 2) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = stringResource(R.string.stocks_chart_no_data),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val density = LocalDensity.current
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val labelPaint = remember(labelColor) {
        Paint().apply {
            isAntiAlias = true
            color = labelColor.toArgb()
            textAlign = Paint.Align.RIGHT
            with(density) { textSize = 9.sp.toPx() }
        }
    }
    val lineColor = StockStyle.color(colorTheme, rising)
    val pricePaint = remember(lineColor) {
        Paint().apply {
            isAntiAlias = true
            color = lineColor.toArgb()
            textAlign = Paint.Align.RIGHT
            isFakeBoldText = true
            with(density) { textSize = 9.sp.toPx() }
        }
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        val renderPoints =
            if (period.isCandlestick) points else StockChartSampler.downsample(points, MAX_LINE_POINTS)
        val values = if (period.isCandlestick) {
            renderPoints.flatMap { listOf(it.high ?: it.close, it.low ?: it.close) }
        } else {
            renderPoints.map { it.close }
        }
        val minimum = values.minOrNull() ?: 0.0
        val maximum = values.maxOrNull() ?: 1.0
        val spread = max(maximum - minimum, 0.0001)

        val leftInset = 10.dp.toPx()
        val rightInset = 54.dp.toPx()
        val topInset = 12.dp.toPx()
        val bottomInset = 12.dp.toPx()
        val plotWidth = max(1f, size.width - leftInset - rightInset)
        val plotHeight = max(1f, size.height - topInset - bottomInset)

        fun yFor(value: Double): Float =
            size.height - bottomInset - plotHeight * ((value - minimum) / spread).toFloat()

        fun xPosition(index: Int, point: StockPoint): Float {
            if (period == StockChartPeriod.INTRADAY) {
                val ratio = StockTradingTimeline.ratio(point.date)
                if (ratio != null) return leftInset + plotWidth * ratio.toFloat()
            }
            return plotWidth * index / (renderPoints.size - 1) + leftInset
        }

        val lastPoint = renderPoints.last()
        val lastY = yFor(lastPoint.close)

        // 水平网格 + 价格标签（避让最后价标签）。
        val labelSkipBand = 9.dp.toPx()
        for (index in 0..3) {
            val y = topInset + plotHeight * index / 3
            drawLine(
                color = labelColor.copy(alpha = 0.08f),
                start = Offset(leftInset, y),
                end = Offset(leftInset + plotWidth, y),
                strokeWidth = 1f,
                pathEffect = dashEffect,
            )
            if (abs(y - lastY) > labelSkipBand) {
                val value = maximum - spread * index / 3
                drawContext.canvas.nativeCanvas.drawText(
                    StockFormat.price(value),
                    size.width - 4.dp.toPx(),
                    y + labelPaint.textSize / 3,
                    labelPaint,
                )
            }
        }

        // 分时竖网格（开盘/午休/收盘）。
        if (period == StockChartPeriod.INTRADAY) {
            for (ratio in StockTradingTimeline.GRID_RATIOS) {
                val x = leftInset + plotWidth * ratio.toFloat()
                drawLine(
                    color = labelColor.copy(alpha = 0.07f),
                    start = Offset(x, topInset),
                    end = Offset(x, size.height - bottomInset),
                    strokeWidth = 1f,
                    pathEffect = dashEffect,
                )
            }
        }

        if (period.isCandlestick && renderPoints.all { it.hasOHLC }) {
            val candleWidth = max(2f, min(8.dp.toPx(), plotWidth / renderPoints.size * 0.62f))
            for ((index, point) in renderPoints.withIndex()) {
                val x = xPosition(index, point)
                val open = point.open ?: point.close
                val high = point.high ?: point.close
                val low = point.low ?: point.close
                val candleColor = StockStyle.color(colorTheme, point.close >= open)
                val openY = yFor(open)
                val closeY = yFor(point.close)
                val highY = yFor(high)
                val lowY = yFor(low)
                drawLine(
                    color = candleColor,
                    start = Offset(x, highY),
                    end = Offset(x, lowY),
                    strokeWidth = 1f,
                )
                drawRect(
                    color = candleColor,
                    topLeft = Offset(x - candleWidth / 2, min(openY, closeY)),
                    size = Size(candleWidth, max(1.5f, abs(closeY - openY))),
                )
            }
        } else {
            val line = Path()
            val area = Path()
            for ((index, point) in renderPoints.withIndex()) {
                val x = xPosition(index, point)
                val y = yFor(point.close)
                if (index == 0) {
                    line.moveTo(x, y)
                    area.moveTo(x, size.height - bottomInset)
                    area.lineTo(x, y)
                } else {
                    line.lineTo(x, y)
                    area.lineTo(x, y)
                }
            }
            val lastX = xPosition(renderPoints.size - 1, renderPoints.last())
            area.lineTo(lastX, size.height - bottomInset)
            area.close()

            drawPath(
                path = area,
                brush = Brush.verticalGradient(
                    colors = listOf(lineColor.copy(alpha = 0.18f), lineColor.copy(alpha = 0.015f)),
                    startY = topInset,
                    endY = size.height - bottomInset,
                ),
            )
            drawPath(
                path = line,
                color = lineColor,
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
            )
        }

        // 最后价标线：横向虚线 + 右侧现价标签。
        drawLine(
            color = lineColor.copy(alpha = 0.55f),
            start = Offset(leftInset, lastY),
            end = Offset(leftInset + plotWidth, lastY),
            strokeWidth = 1f,
            pathEffect = dashEffect,
        )
        drawContext.canvas.nativeCanvas.drawText(
            StockFormat.price(lastPoint.close),
            size.width - 4.dp.toPx(),
            lastY + pricePaint.textSize / 3,
            pricePaint,
        )
    }
}

/** 折线图最多渲染点数（对齐 Mac downsample 上限）。 */
internal const val MAX_LINE_POINTS = 360

private val dashEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 4f))
