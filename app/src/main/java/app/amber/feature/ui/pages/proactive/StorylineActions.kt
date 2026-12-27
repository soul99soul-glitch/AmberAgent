package app.amber.feature.ui.pages.proactive

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import app.amber.feature.macgateway.CloudStoryline
import com.composables.icons.lucide.Ellipsis
import com.composables.icons.lucide.Lucide

@Composable
internal fun StorylineMenu(line: CloudStoryline, busy: Boolean, stop: (CloudStoryline, Boolean) -> Unit) {
    var expanded by remember(line.id) { mutableStateOf(false) }
    Box {
        IconButton(enabled = !busy, onClick = { expanded = true }) { Icon(Lucide.Ellipsis, "管理跟进") }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("停止跟进") }, onClick = { expanded = false; stop(line, false) })
            DropdownMenuItem(text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                onClick = { expanded = false; stop(line, true) })
        }
    }
}
