package tv.orbit.shield

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Surface
import androidx.tv.material3.Text

// The current section stays marked when focus moves to a different control.
@Composable internal fun LauncherTab(tab: String, active: Boolean, compact: Boolean, onClick: () -> Unit) {
    val lime = Color(0xFFCCFF00)
    Surface(
        onClick = onClick,
        modifier = Modifier.touchSurface(onClick = onClick).semantics { selected = active },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(4.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (active) Color(0xFF26282A) else Color.Transparent,
            contentColor = if (active) lime else Color(0xFFC8C8CC),
            focusedContainerColor = lime, focusedContentColor = Color(0xFF0A0A0A)
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Row(Modifier.heightIn(min = 40.dp).padding(horizontal = if (compact) 10.dp else 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!compact) TabMark(tab, LocalContentColor.current)
                Text(tabTitle(tab).uppercase(), fontSize = if (compact) 12.sp else 13.sp,
                    fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp, maxLines = 1)
            }
            if (active) Box(Modifier.align(Alignment.BottomCenter).size(24.dp, 3.dp).background(LocalContentColor.current))
        }
    }
}

@Composable private fun TabMark(tab: String, color: Color) {
    Canvas(Modifier.size(18.dp)) {
        val u = size.width / 20f
        fun block(x: Int, y: Int, w: Int, h: Int) = drawRect(color, Offset(x * u, y * u), Size(w * u, h * u))
        when (tab) {
            "home" -> {
                val outline = Path().apply {
                    moveTo(2*u, 9*u); lineTo(10*u, 2*u); lineTo(18*u, 9*u)
                    lineTo(18*u, 18*u); lineTo(12*u, 18*u); lineTo(12*u, 12*u)
                    lineTo(8*u, 12*u); lineTo(8*u, 18*u); lineTo(2*u, 18*u); close()
                }
                drawPath(outline, color, style = Stroke(2*u, join = StrokeJoin.Round))
            }
            "library" -> {
                block(1, 3, 3, 15); block(7, 3, 3, 15)
                drawLine(color, Offset(13*u, 3*u), Offset(18*u, 18*u), 3*u)
            }
            "movies" -> {
                drawRect(color, Offset(u, 3*u), Size(18*u, 14*u), style = Stroke(2*u))
                drawPath(Path().apply { moveTo(8*u, 6*u); lineTo(14*u, 10*u); lineTo(8*u, 14*u); close() }, color)
            }
            "apps" -> for (x in 1..11 step 10) for (y in 1..11 step 10) block(x, y, 8, 8)
        }
    }
}
