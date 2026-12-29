package tv.orbit.shield

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text

/** Keep the primary action reachable even in a short split-screen window. */
@Composable internal fun LauncherEmptyState(
    media: Boolean, title: String, description: String, modifier: Modifier = Modifier,
    hint: String? = null, action: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val compact = maxWidth < 680.dp || maxHeight < 240.dp
        Row(Modifier.widthIn(max = if (compact) 560.dp else 800.dp).fillMaxWidth()
            .verticalScroll(rememberScrollState()).padding(horizontal = if (compact) 20.dp else 36.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (!compact) {
                CollectionMark(media)
                Spacer(Modifier.width(44.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(title, color = Color.White, fontSize = if (compact) 22.sp else 28.sp,
                    fontWeight = FontWeight.Bold, lineHeight = 34.sp)
                Spacer(Modifier.height(10.dp))
                Text(description, color = Color(0xFFCBCBD0), fontSize = 16.sp, lineHeight = 23.sp)
                Spacer(Modifier.height(20.dp))
                action()
                if (!compact && hint != null) {
                    Spacer(Modifier.height(18.dp))
                    Text(hint, color = Color(0xFFADADB0), fontSize = 13.sp, lineHeight = 18.sp)
                }
            }
        }
    }
}

// Static pixel marks for wide layouts, drawn without bitmap loading or idle animation.
@Composable private fun CollectionMark(media: Boolean) {
    Canvas(Modifier.size(168.dp, 140.dp)) {
        val u = size.width / 24f
        val accent = Color(0xFFCCFF00)
        val shadow = Color(0xFF34363B)
        val face = Color(0xFFE2E3E6)
        val ink = Color(0xFF151619)
        fun block(x: Int, y: Int, width: Int, height: Int, color: Color) =
            drawRect(color, Offset(x * u, y * u), Size(width * u, height * u))
        if (media) {
            block(3, 6, 18, 12, shadow)
            block(3, 6, 18, 2, face)
            block(3, 4, 6, 2, accent)
            block(9, 3, 6, 2, accent)
            block(15, 2, 6, 2, accent)
            for (x in 5..17 step 4) block(x, 6, 2, 2, ink)
            for (i in 0..4) block(10 + i, 9 + i / 2, 1, 7 - 2 * (i / 2), accent)
            block(15, 12, 1, 1, accent)
        } else {
            block(4, 5, 16, 10, shadow)
            block(2, 7, 6, 10, shadow); block(16, 7, 6, 10, shadow)
            block(4, 4, 16, 9, face)
            block(2, 6, 6, 9, face); block(16, 6, 6, 9, face)
            block(3, 15, 4, 1, face); block(17, 15, 4, 1, face)
            block(5, 7, 2, 6, ink); block(3, 9, 6, 2, ink)
            block(15, 9, 3, 3, ink); block(18, 6, 3, 3, ink)
            block(15, 9, 2, 2, accent); block(18, 6, 2, 2, accent)
            block(10, 6, 4, 1, shadow)
        }
    }
}
