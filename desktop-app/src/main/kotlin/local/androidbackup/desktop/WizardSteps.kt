package local.androidbackup.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp

internal val backupSteps = listOf("Select", "Review", "Back up", "Results")

@Composable
internal fun WizardSteps(steps: List<String>, current: Int, finished: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.padding(vertical = 4.dp).clearAndSetSemantics {
            contentDescription =
                steps
                    .mapIndexed { index, name ->
                        val state =
                            when {
                                finished || index < current -> "completed"
                                index == current -> "current"
                                else -> "remaining"
                            }
                        "$name, $state"
                    }
                    .joinToString(". ")
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        steps.forEachIndexed { index, name ->
            if (index > 0) {
                Spacer(
                    Modifier.padding(horizontal = 6.dp)
                        .width(12.dp)
                        .height(1.dp)
                        .background(if (index <= current) colors.primary else colors.outlineVariant)
                )
            }
            val completed = finished || index < current
            val active = index == current && !finished
            val background =
                when {
                    active -> colors.primary
                    completed -> colors.primaryContainer
                    else -> colors.surface
                }
            Box(
                Modifier.size(22.dp)
                    .background(background, CircleShape)
                    .border(
                        1.dp,
                        if (active || completed) colors.primary else colors.outlineVariant,
                        CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "${index + 1}",
                    style = MaterialTheme.typography.labelSmall,
                    color =
                        if (active) colors.onPrimary
                        else if (completed) colors.onPrimaryContainer else colors.onSurface,
                )
            }
            Spacer(Modifier.width(4.dp))
            Text(name, style = MaterialTheme.typography.labelSmall)
        }
    }
}
