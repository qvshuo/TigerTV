package art.anjing.tigertv.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Shapes
import androidx.tv.material3.Surface
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme

private val Ink = Color(0xFF101012)
private val Raised = Color(0xFF27272B)
private val Panel = Color(0xEB242426)
private val Edge = Brush.verticalGradient(listOf(Color.White.copy(alpha = .16f), Color.White.copy(alpha = .05f)))

private val TvColors = darkColorScheme(
    primary = Color.White, onPrimary = Ink,
    primaryContainer = Color(0xFF414146), onPrimaryContainer = Color.White,
    secondary = Color(0xFFDBDBDD), onSecondary = Ink,
    secondaryContainer = Color(0xFF36363B), onSecondaryContainer = Color.White,
    background = Ink, onBackground = Color.White,
    surface = Ink, onSurface = Color.White,
    surfaceVariant = Raised, onSurfaceVariant = Color.White.copy(alpha = .68f),
    inverseSurface = Color.White, inverseOnSurface = Ink,
    border = Color.White.copy(alpha = .4f), borderVariant = Color.White.copy(alpha = .1f),
    error = Color(0xFFF27C7C), onError = Color(0xFF2B1214),
    errorContainer = Color(0xFF332022), onErrorContainer = Color(0xFFF27C7C)
)

private val TvShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

private val TvTypography = Typography().run {
    copy(
        headlineMedium = headlineMedium.copy(fontWeight = FontWeight.SemiBold),
        headlineSmall = headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = labelLarge.copy(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    )
}

@Composable
internal fun FloatingPanel(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.extraLarge,
    content: @Composable BoxScope.() -> Unit,
) {
    Surface(
        modifier = modifier.shadow(8.dp, shape, clip = false).background(Panel, shape).border(1.dp, Edge, shape),
        shape = shape,
        colors = SurfaceDefaults.colors(containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onSurface),
        content = content,
    )
}

@Composable
fun TigerTVTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = TvColors, shapes = TvShapes, typography = TvTypography, content = content)
}
