package cn.srv0.sshinjector.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 设置页状态统计行：左标签右数值，AdBlock / 域名列表两屏共用。 */
@Composable
fun StatusRow(
    label: String,
    value: String,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 两侧都加权 (fill=false): 短文本保持自然宽度, 长文本按比例分到有界宽度,
        // 旧的 `SpaceBetween + 固定 Spacer` 在长错误文本下会让 value 溢出/被裁掉。
        // 标签常是"远程规则订阅"这类长状态名, 只给 1 行会被省略号吃掉关键信息 → 允许 2 行。
        Text(
            label,
            modifier = Modifier.weight(1f, fill = false),
            fontSize = 14.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            value,
            modifier = Modifier.weight(1f, fill = false),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 列表项更新时间：`yyyy-MM-dd HH:mm`。 */
internal fun formatTime(timestamp: Long): String =
    SimpleDateFormat(
        "yyyy-MM-dd HH:mm",
        Locale.getDefault(),
    ).format(Date(timestamp))
