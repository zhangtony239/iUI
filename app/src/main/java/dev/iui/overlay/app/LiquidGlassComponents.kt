package dev.iui.overlay.app

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.drawPlainBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedRectangle

@Immutable
internal data class IOSSettingsPalette(
    val isDark: Boolean,
    val groupedBackground: Color,
    val cardBackground: Color,
    val pressedRow: Color,
    val primaryText: Color,
    val secondaryText: Color,
    val sectionHeaderText: Color,
    val separator: Color,
    val navBarSurfaceTint: Color,
    val glassSurfaceTint: Color,
    val glassBorder: Color,
    val glassHighlightAlpha: Float,
    val glassShadowAlpha: Float,
    val blue: Color,
    val green: Color,
    val orange: Color,
    val indigo: Color,
)

@Composable
internal fun rememberIOSSettingsPalette(isDark: Boolean): IOSSettingsPalette {
    return remember(isDark) {
        if (isDark) {
            IOSSettingsPalette(
                isDark = true,
                groupedBackground = Color(0xFF000000),
                cardBackground = Color(0xFF1C1C1E),
                pressedRow = Color(0xFF2C2C2E),
                primaryText = Color(0xFFFFFFFF),
                secondaryText = Color(0xFF8E8E93),
                sectionHeaderText = Color(0xFF8E8E93),
                separator = Color(0xFF38383A),
                navBarSurfaceTint = Color(0xFF1C1C1E).copy(alpha = 0.72f),
                glassSurfaceTint = Color(0xFF2C2C2E).copy(alpha = 0.56f),
                glassBorder = Color.White.copy(alpha = 0.16f),
                glassHighlightAlpha = 0.36f,
                glassShadowAlpha = 0.30f,
                blue = Color(0xFF0A84FF),
                green = Color(0xFF30D158),
                orange = Color(0xFFFF9F0A),
                indigo = Color(0xFF5E5CE6),
            )
        } else {
            IOSSettingsPalette(
                isDark = false,
                groupedBackground = Color(0xFFF2F2F7),
                cardBackground = Color(0xFFFFFFFF),
                pressedRow = Color(0xFFE5E5EA),
                primaryText = Color(0xFF000000),
                secondaryText = Color(0xFF8E8E93),
                sectionHeaderText = Color(0xFF6C6C70),
                separator = Color(0xFFC6C6C8).copy(alpha = 0.75f),
                navBarSurfaceTint = Color(0xFFFFFFFF).copy(alpha = 0.74f),
                glassSurfaceTint = Color.White.copy(alpha = 0.66f),
                glassBorder = Color.Black.copy(alpha = 0.08f),
                glassHighlightAlpha = 0.85f,
                glassShadowAlpha = 0.09f,
                blue = Color(0xFF007AFF),
                green = Color(0xFF34C759),
                orange = Color(0xFFFF9500),
                indigo = Color(0xFF5856D6),
            )
        }
    }
}

/**
 * Standard iOS Inset Grouped section container with G2 continuous rounded corners.
 */
@Composable
internal fun SettingsGroupCard(
    palette: IOSSettingsPalette,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedRectangle(22.dp))
            .background(palette.cardBackground),
        content = content,
    )
}

@Composable
internal fun SettingsSectionHeader(
    text: String,
    palette: IOSSettingsPalette,
    modifier: Modifier = Modifier,
) {
    BasicText(
        text = text,
        modifier = modifier.padding(start = 16.dp, end = 16.dp, bottom = 7.dp),
        style = TextStyle(
            color = palette.sectionHeaderText,
            fontSize = 13.sp,
            fontWeight = FontWeight.Normal,
        ),
    )
}

@Composable
internal fun SettingsSectionFooter(
    text: String,
    palette: IOSSettingsPalette,
    modifier: Modifier = Modifier,
) {
    BasicText(
        text = text,
        modifier = modifier.padding(start = 16.dp, end = 16.dp, top = 7.dp),
        style = TextStyle(
            color = palette.sectionHeaderText,
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
            fontWeight = FontWeight.Normal,
        ),
    )
}

@Composable
internal fun SettingsSeparator(
    palette: IOSSettingsPalette,
    startIndent: Dp = 16.dp,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = startIndent)
            .height(0.5.dp)
            .background(palette.separator),
    )
}

/**
 * Classic iOS Settings row with optional 29dp colored rounded icon square,
 * right-aligned secondary value, and subtle disclosure chevron.
 */
@Composable
internal fun SettingsRow(
    title: String,
    palette: IOSSettingsPalette,
    modifier: Modifier = Modifier,
    value: String? = null,
    valueColor: Color = palette.secondaryText,
    iconBackground: Color? = null,
    icon: (@Composable () -> Unit)? = null,
    showChevron: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val bgColor = if (onClick != null && isPressed) palette.pressedRow else Color.Transparent

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(bgColor)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        role = Role.Button,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (iconBackground != null && icon != null) {
            Box(
                modifier = Modifier
                    .size(29.dp)
                    .clip(RoundedRectangle(7.dp))
                    .background(iconBackground),
                contentAlignment = Alignment.Center,
            ) {
                icon()
            }
            Spacer(modifier = Modifier.width(12.dp))
        }

        BasicText(
            text = title,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = palette.primaryText,
                fontSize = 16.sp,
                fontWeight = FontWeight.Normal,
            ),
        )

        Spacer(modifier = Modifier.width(12.dp))

        if (!value.isNullOrEmpty()) {
            BasicText(
                text = value,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = valueColor,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Normal,
                    textAlign = TextAlign.End,
                ),
            )
        } else {
            Spacer(modifier = Modifier.weight(1f))
        }

        if (showChevron) {
            Spacer(modifier = Modifier.width(6.dp))
            ChevronRightIcon(
                color = palette.secondaryText.copy(alpha = 0.65f),
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

/**
 * Full-width frosted iOS navigation bar backdrop using lightweight single-pass blur
 * (drawPlainBackdrop: no lens, no highlight, no shadow AGSL overhead).
 */
@Composable
internal fun FrostedNavBarSurface(
    backdrop: Backdrop,
    palette: IOSSettingsPalette,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .drawPlainBackdrop(
                backdrop = backdrop,
                shape = { RectangleShape },
                effects = {
                    blur(14f.dp.toPx())
                },
                onDrawSurface = {
                    drawRect(palette.navBarSurfaceTint)
                },
            ),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(0.5.dp)
                .background(palette.separator),
        )
    }
}

/**
 * Lightweight circular Liquid Glass back button matching iOS Settings header.
 * Drops chromaticAberration / depthEffect / vibrancy to stay silky smooth while scrolling.
 */
@Composable
internal fun LiquidGlassBackButton(
    backdrop: Backdrop,
    palette: IOSSettingsPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressProgress by animateFloatAsState(
        targetValue = if (isPressed) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 520f),
        label = "backPress",
    )

    Box(
        modifier = modifier
            .size(size)
            .drawBackdrop(
                backdrop = backdrop,
                shape = { Capsule() },
                effects = {
                    blur(6f.dp.toPx())
                    lens(
                        refractionHeight = 6f.dp.toPx(),
                        refractionAmount = 10f.dp.toPx(),
                        depthEffect = false,
                        chromaticAberration = false,
                    )
                },
                highlight = {
                    Highlight.Default.copy(
                        width = 0.75.dp,
                        blurRadius = 0.25.dp,
                        alpha = palette.glassHighlightAlpha,
                    )
                },
                shadow = {
                    Shadow(
                        radius = 8.dp,
                        offset = DpOffset(0.dp, 2.dp),
                        color = Color.Black.copy(alpha = palette.glassShadowAlpha),
                    )
                },
                innerShadow = {
                    if (pressProgress > 0.01f) {
                        InnerShadow(
                            radius = 4.dp * pressProgress,
                            alpha = pressProgress * 0.28f,
                        )
                    } else {
                        null
                    }
                },
                layerBlock = {
                    val scale = 1f - 0.06f * pressProgress
                    scaleX = scale
                    scaleY = scale
                },
                onDrawSurface = {
                    drawRect(palette.glassSurfaceTint)
                    drawCircle(
                        color = palette.glassBorder,
                        style = Stroke(width = 0.6.dp.toPx()),
                    )
                    if (pressProgress > 0.01f) {
                        drawRect(Color.White.copy(alpha = 0.14f * pressProgress))
                    }
                },
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        ChevronLeftIcon(
            color = palette.primaryText,
            modifier = Modifier.size(18.dp),
        )
    }
}

// ---------------------------------------------------------------------------
// Clean geometric SF-Symbol-inspired icons (Canvas strokes, zero extra deps).
// ---------------------------------------------------------------------------

@Composable
internal fun ChevronLeftIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = Stroke(width = size.minDimension * 0.12f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path().apply {
            moveTo(size.width * 0.60f, size.height * 0.18f)
            lineTo(size.width * 0.30f, size.height * 0.50f)
            lineTo(size.width * 0.60f, size.height * 0.82f)
        }
        drawPath(path = path, color = color, style = stroke)
    }
}

@Composable
internal fun ChevronRightIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = Stroke(width = size.minDimension * 0.15f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path().apply {
            moveTo(size.width * 0.34f, size.height * 0.18f)
            lineTo(size.width * 0.68f, size.height * 0.50f)
            lineTo(size.width * 0.34f, size.height * 0.82f)
        }
        drawPath(path = path, color = color, style = stroke)
    }
}

@Composable
internal fun LayersIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = Stroke(width = size.minDimension * 0.11f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val top = Path().apply {
            moveTo(size.width * 0.50f, size.height * 0.18f)
            lineTo(size.width * 0.84f, size.height * 0.38f)
            lineTo(size.width * 0.50f, size.height * 0.58f)
            lineTo(size.width * 0.16f, size.height * 0.38f)
            close()
        }
        val bottom = Path().apply {
            moveTo(size.width * 0.18f, size.height * 0.60f)
            lineTo(size.width * 0.50f, size.height * 0.79f)
            lineTo(size.width * 0.82f, size.height * 0.60f)
        }
        drawPath(path = top, color = color, style = stroke)
        drawPath(path = bottom, color = color, style = stroke)
    }
}

@Composable
internal fun AccessibilityIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.11f
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawCircle(
            color = color,
            radius = size.minDimension * 0.10f,
            center = Offset(size.width * 0.50f, size.height * 0.24f),
        )
        drawLine(
            color = color,
            start = Offset(size.width * 0.20f, size.height * 0.44f),
            end = Offset(size.width * 0.80f, size.height * 0.44f),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(size.width * 0.50f, size.height * 0.44f),
            end = Offset(size.width * 0.50f, size.height * 0.62f),
            strokeWidth = sw,
            cap = StrokeCap.Round,
        )
        val legs = Path().apply {
            moveTo(size.width * 0.34f, size.height * 0.84f)
            lineTo(size.width * 0.50f, size.height * 0.62f)
            lineTo(size.width * 0.66f, size.height * 0.84f)
        }
        drawPath(path = legs, color = color, style = stroke)
    }
}

@Composable
internal fun HapticWaveIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.13f
        val center = size.height * 0.50f
        val bars = listOf(0.20f to 0.26f, 0.40f to 0.56f, 0.60f to 0.40f, 0.80f to 0.68f)
        for ((xFrac, hFrac) in bars) {
            val half = size.height * hFrac * 0.5f
            drawLine(
                color = color,
                start = Offset(size.width * xFrac, center - half),
                end = Offset(size.width * xFrac, center + half),
                strokeWidth = sw,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
internal fun AppProfileIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val r = CornerRadius(size.minDimension * 0.24f, size.minDimension * 0.24f)
        drawRoundRect(
            color = Color(0xFF1C1C1E),
            cornerRadius = r,
        )
        drawRoundRect(
            color = Color.White.copy(alpha = 0.28f),
            topLeft = Offset(size.width * 0.40f, size.height * 0.20f),
            size = Size(size.width * 0.20f, size.height * 0.48f),
            cornerRadius = CornerRadius(size.width * 0.10f, size.width * 0.10f),
        )
        drawRoundRect(
            color = Color.White.copy(alpha = 0.94f),
            topLeft = Offset(size.width * 0.40f, size.height * 0.42f),
            size = Size(size.width * 0.20f, size.height * 0.26f),
            cornerRadius = CornerRadius(size.width * 0.10f, size.width * 0.10f),
        )
        drawRoundRect(
            color = Color.White.copy(alpha = 0.92f),
            topLeft = Offset(size.width * 0.26f, size.height * 0.80f),
            size = Size(size.width * 0.48f, size.height * 0.06f),
            cornerRadius = CornerRadius(size.height * 0.03f, size.height * 0.03f),
        )
    }
}
