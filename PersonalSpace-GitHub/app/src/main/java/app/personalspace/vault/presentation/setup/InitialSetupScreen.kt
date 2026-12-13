package app.personalspace.vault.presentation.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.personalspace.vault.core.designsystem.BauhausColors
import app.personalspace.vault.core.designsystem.BauhausDimens
import app.personalspace.vault.core.designsystem.BauhausSurfaceCard
import app.personalspace.vault.core.designsystem.PersonalSpaceLogo

@Composable
fun InitialSetupScreen(
    isBusy: Boolean,
    errorMessage: String?,
    actionsEnabled: Boolean,
    onCreateNewSpace: () -> Unit,
    onRestoreExistingSpace: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BauhausColors.Background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(
                    horizontal = BauhausDimens.PageHorizontalPadding,
                    vertical = 24.dp
                )
                .padding(top = 64.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            PersonalSpaceLogo(
                emblemSize = 165.dp,
                showWordmark = false
            )


            errorMessage?.let { message ->
                BauhausSurfaceCard {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = BauhausColors.Red
                    )
                }
            }

            SetupActionButton(
                background = BauhausColors.Red,
                text = "Create New",
                onClick = onCreateNewSpace,
                enabled = actionsEnabled && !isBusy,
                modifier = Modifier.fillMaxWidth()
            )

            SetupActionButton(
                background = BauhausColors.Black,
                text = "Restore Existing",
                onClick = onRestoreExistingSpace,
                enabled = actionsEnabled && !isBusy,
                modifier = Modifier.fillMaxWidth()
            )

            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.height(24.dp),
                    color = BauhausColors.Red,
                    strokeWidth = 2.dp
                )
            }
        }
    }
}

@Composable
private fun SetupActionButton(
    text: String,
    background: Color,
    onClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .height(56.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .clip(CircleShape)
            .background(background)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = BauhausColors.Background
            )
        }
        Box(
            modifier = Modifier.size(46.dp).background(BauhausColors.Background, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Canvas(Modifier.size(20.dp)) {
                val y = size.height / 2
                val end = size.width * 0.85f
                val start = size.width * 0.15f
                val wing = size.width * 0.28f
                val stroke = 2.dp.toPx()
                drawLine(background, Offset(start, y), Offset(end, y), stroke)
                drawLine(background, Offset(end - wing, y - wing), Offset(end, y), stroke)
                drawLine(background, Offset(end - wing, y + wing), Offset(end, y), stroke)
            }
        }
    }
}
