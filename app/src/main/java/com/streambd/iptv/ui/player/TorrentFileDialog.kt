package com.streambd.iptv.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.streambd.iptv.torrent.MagnetUtil
import com.streambd.iptv.torrent.TorrentFileInfo
import com.streambd.iptv.ui.theme.Accent

/** সিজন-প্যাক টরেন্টে কোন ফাইল (এপিসোড) চালাবে তা বাছার ডায়ালগ। TV রিমোটে ↑↓ ও OK কাজ করে। */
@Composable
fun TorrentFileDialog(
    choices: List<TorrentFileInfo>,
    onPick: (Int) -> Unit,
    onCancel: () -> Unit,
) {
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val firstFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

        Column(
            Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth(0.92f)
                .heightIn(max = 440.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF14181F))
                .padding(16.dp),
        ) {
            Text("Choose episode / file", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.fillMaxWidth()) {
                itemsIndexed(choices, key = { _, c -> c.key }) { i, c ->
                    var focused by remember { mutableStateOf(false) }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (focused) Accent.copy(alpha = 0.35f) else Color.Transparent)
                            .then(if (i == 0) Modifier.focusRequester(firstFocus) else Modifier)
                            .onFocusChanged { focused = it.isFocused }
                            .clickable { onPick(c.key) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            c.name,
                            color = Color.White,
                            fontSize = 14.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(MagnetUtil.humanSize(c.size), color = Color(0xFFB0B7C3), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}
