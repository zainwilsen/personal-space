package app.personalspace.vault.core.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun PersonalSpaceLogo(
    modifier: Modifier = Modifier,
    emblemSize: Dp = 96.dp,
    showWordmark: Boolean = true,
    redProgress: Float = 1f,
    blueProgress: Float = 1f,
    yellowProgress: Float = 1f,
    lineProgress: Float = 1f,
    blackProgress: Float = 1f,
    wordmarkAlpha: Float = 1f
) {
    Column(
        modifier = modifier.semantics {
            contentDescription = "Notex paper stack emblem"
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        androidx.compose.foundation.Image(
            painter = androidx.compose.ui.res.painterResource(app.personalspace.vault.R.drawable.notex_paper_stack),
            contentDescription = null,
            modifier = Modifier.size(emblemSize)
        )

        if (showWordmark && wordmarkAlpha > 0f) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Personal Space",
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.4.sp,
                    color = BauhausColors.Black.copy(alpha = wordmarkAlpha.coerceIn(0f, 1f))
                )
            )
        }
    }
}
