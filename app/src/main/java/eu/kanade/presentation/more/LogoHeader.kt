package eu.kanade.presentation.more

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Fireon wordmark header. The upstream Tadami vector logo was replaced
 * so the visible identity of the app is Fireon everywhere, with
 * Julian's "by: J" signature under the name.
 */
@Composable
fun LogoHeader(
    onClick: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Fireon",
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 34.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "by: J",
            color = MaterialTheme.colorScheme.primary,
            fontSize = 14.sp,
            fontStyle = FontStyle.Italic,
        )
        HorizontalDivider(modifier = Modifier.padding(top = 12.dp))
    }
}
