package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.blur.material3.Material3
import dev.chrisbanes.haze.glass.GlassDefaults
import dev.chrisbanes.haze.glass.GlassStyle
import dev.chrisbanes.haze.glass.GlassStyleScope
import dev.chrisbanes.haze.glass.OpticalSizeValue
import dev.chrisbanes.haze.glass.hazeGlass
import dev.chrisbanes.haze.glass.material3.material3
import me.rerere.rikkahub.data.datastore.BackgroundEffectType
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.ui.theme.LocalDarkMode

/**
 * 输入框容器的背景效果（模糊或玻璃），未开启时原样返回。
 *
 * 开启后容器本身需要保持透明，[containerColor] 由效果负责铺底和着色。
 */
@Composable
internal fun Modifier.chatInputHaze(
    hazeState: HazeState,
    displaySetting: DisplaySetting,
    containerColor: Color,
    shape: Shape,
): Modifier {
    if (!displaySetting.enableBlurEffect) return this
    return when (displaySetting.backgroundEffectType) {
        BackgroundEffectType.BLUR -> hazeBlur(
            input = HazeInput.Sources(hazeState),
            style = HazeBlurStyle.Material3 {
                blurRadius(12.dp)
            },
        )

        BackgroundEffectType.GLASS -> {
            val darkMode = LocalDarkMode.current
            // 玻璃的 shape 只接受 Rounded/ContinuousRounded，其它 Shape 退化成默认轮廓
            val roundedShape = shape as? RoundedCornerShape ?: RoundedCornerShape(16.dp)
            val baseStyle = GlassStyle.material3(
                containerColor = containerColor,
                tint = containerColor.copy(alpha = 0.3f),
            )
            // 2.1.0 起样式按实例比较，记住它，避免每次重组都换一个新样式
            val style = remember(baseStyle, darkMode, roundedShape) {
                baseStyle.then {
                    appearanceResponse(dark = darkMode)
                    // Keep background text from competing with the input text.
                    optics {
                        copy(
                            blurRadius = OpticalSizeValue.Fixed(16.dp),
                            depth = OpticalSizeValue.Fixed(0.5f),
                        )
                    }
                    shape(roundedShape)
                }
            }
            hazeGlass(
                input = HazeInput.Sources(hazeState),
                style = style,
            )
        }
    }
}

// Haze 按系统夜间模式选玻璃的明暗预设，应用内单独设置主题时会选错（深色主题下被提亮发白），
// 所以按应用主题显式写入。深色数值对应库里 internal 的 GlassStyle.regularDark。
private fun GlassStyleScope.appearanceResponse(dark: Boolean) {
    if (dark) {
        specularIntensity(0.38f)
        edgeShadow(Color.Black.copy(alpha = 0.32f))
        ambientResponse(0.08f)
        contrast(0.08f)
        whitePoint(-0.22f)
        chromaMultiplier(1.1f)
    } else {
        specularIntensity(GlassDefaults.specularIntensity)
        edgeShadow(GlassDefaults.edgeShadow)
        ambientResponse(GlassDefaults.ambientResponse)
        contrast(GlassDefaults.contrast)
        whitePoint(GlassDefaults.whitePoint)
        chromaMultiplier(GlassDefaults.chromaMultiplier)
    }
}

/**
 * 玻璃效果是否已接管描边。
 *
 * `hazeGlass` 会沿形状自己绘制一圈自然的高光边（外侧暗描边 + 上下内侧亮带，
 * 左右比上下更强），而 `hazeBlur` 只做模糊、不画边。所以开启玻璃时再叠一层
 * 均匀的 `BorderStroke` 会跟玻璃边打架，看起来生硬；模糊/无效果时才需要手动描边。
 */
@Composable
internal fun chatEffectDrawsOwnEdge(displaySetting: DisplaySetting): Boolean {
    return displaySetting.enableBlurEffect &&
        displaySetting.backgroundEffectType == BackgroundEffectType.GLASS
}

/**
 * 输入框 / 顶栏胶囊的描边。
 *
 * 玻璃生效时返回 `null`，交给玻璃自己的边缘；否则用一条竖向渐变描边代替平铺单色，
 * 顶部略亮、侧面收暗、底部回补一点，模拟液态玻璃受上方光照的轮廓，而不是均匀的一圈硬线。
 */
@Composable
internal fun chatInputBorder(displaySetting: DisplaySetting): BorderStroke? {
    if (chatEffectDrawsOwnEdge(displaySetting)) return null
    val outline = MaterialTheme.colorScheme.outlineVariant
    return BorderStroke(
        width = 1.dp,
        brush = Brush.verticalGradient(
            colors = listOf(
                outline.copy(alpha = 0.6f),
                outline.copy(alpha = 0.22f),
                outline.copy(alpha = 0.45f),
            ),
        ),
    )
}
