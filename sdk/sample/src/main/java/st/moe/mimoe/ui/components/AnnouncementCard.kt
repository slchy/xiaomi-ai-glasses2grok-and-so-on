package st.moe.mimoe.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import st.moe.mimoe.ui.state.OfflineAnnouncement
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AnnouncementCard(
    announcement: OfflineAnnouncement,
    modifier: Modifier = Modifier
) {
    // 时间戳不变时不要每次重组都新建一遍 SimpleDateFormat
    val time = remember(announcement.timestamp) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(announcement.timestamp))
    }
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        shape = RoundedCornerShape(16.dp)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.NotificationsActive,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(text = "离线期间宠物记忆", style = MaterialTheme.typography.labelSmall)
                    Text(text = time, style = MaterialTheme.typography.labelSmall)
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(text = announcement.summary, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
