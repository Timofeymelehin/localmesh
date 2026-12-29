package com.localmesh.messenger.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.GroupAdd
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.localmesh.messenger.data.local.ConversationEntity
import com.localmesh.messenger.data.local.PeerEntity
import com.localmesh.messenger.protocol.ConversationType
import com.localmesh.messenger.protocol.TransportType
import com.localmesh.messenger.transport.TransportStatus
import com.localmesh.messenger.ui.theme.AmberConnecting
import com.localmesh.messenger.ui.theme.EmeraldOnline
import com.localmesh.messenger.ui.theme.RoseOffline
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatsListScreen(
    conversations: List<ConversationEntity>,
    peers: List<PeerEntity>,
    transportStatuses: Map<TransportType, TransportStatus>,
    pendingOutboxCount: Int,
    onOpenChat: (String) -> Unit,
    onOpenPeers: () -> Unit,
    onOpenSettings: () -> Unit,
    onCreateGroup: (String, List<String>) -> Unit,
    onFlushOutbox: () -> Unit,
) {
    var showCreateGroup by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("LocalMesh", fontWeight = FontWeight.Bold)
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TransportPill("LAN", transportStatuses[TransportType.LAN])
                            TransportPill("P2P", transportStatuses[TransportType.NEARBY_P2P])
                            TransportPill("Web", transportStatuses[TransportType.RELAY])
                        }
                    }
                },
                actions = {
                    if (pendingOutboxCount > 0) {
                        IconButton(onClick = onFlushOutbox) {
                            Icon(Icons.Default.Sync, contentDescription = "Отправить очередь ($pendingOutboxCount)")
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Настройки")
                    }
                },
            )
        },
        floatingActionButton = {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SmallFloatingActionButton(
                    onClick = { showCreateGroup = true },
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Icon(Icons.Default.GroupAdd, contentDescription = "Создать группу")
                }
                FloatingActionButton(onClick = onOpenPeers) {
                    Icon(Icons.Default.Radar, contentDescription = "Найти устройства и контакты")
                }
            }
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (pendingOutboxCount > 0) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth().clickable { onFlushOutbox() },
                ) {
                    Text(
                        text = "В очереди отправки: $pendingOutboxCount сообщ. Уйдут автоматически при появлении связи.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }

            if (conversations.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            Icons.Default.Radar,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp),
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                        )
                        Text("Пока нет чатов", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Нажмите кнопку радара, чтобы найти устройства по Wi-Fi/Bluetooth или добавить контакт по коду приглашения.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f),
                        )
                    }
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(conversations, key = { it.conversationId }) { conv ->
                        ConversationRow(conv = conv, onClick = { onOpenChat(conv.conversationId) })
                        HorizontalDivider(modifier = Modifier.padding(start = 72.dp), thickness = 0.5.dp)
                    }
                }
            }
        }
    }

    if (showCreateGroup) {
        CreateGroupDialog(
            peers = peers,
            onDismiss = { showCreateGroup = false },
            onCreate = { title, selectedIds ->
                showCreateGroup = false
                onCreateGroup(title, selectedIds)
            },
        )
    }
}

@Composable
private fun TransportPill(label: String, status: TransportStatus?) {
    val dotColor: Color = when (status) {
        TransportStatus.ACTIVE -> EmeraldOnline
        TransportStatus.STARTING, TransportStatus.CONNECTING -> AmberConnecting
        TransportStatus.ERROR, TransportStatus.NEEDS_PERMISSION -> RoseOffline
        else -> Color.Gray
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(dotColor))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
    }
}

@Composable
private fun ConversationRow(conv: ConversationEntity, onClick: () -> Unit) {
    val isGroup = conv.type == ConversationType.GROUP.name
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isGroup) Icons.Default.Group else Icons.Default.Person,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = conv.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (conv.lastMessageAtMs > 0L) {
                    Text(
                        text = formatShortTime(conv.lastMessageAtMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    )
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = conv.lastMessagePreview.ifBlank { "E2EE чат создан" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (conv.unreadCount > 0) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Badge { Text(conv.unreadCount.toString()) }
                }
            }
        }
    }
}

@Composable
private fun CreateGroupDialog(
    peers: List<PeerEntity>,
    onDismiss: () -> Unit,
    onCreate: (String, List<String>) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    val selected = remember { mutableStateListOf<String>() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Новая группа (E2EE)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Название группы") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (peers.isEmpty()) {
                    Text(
                        "Сначала добавьте контакты через радар или код приглашения.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    Text("Участники:", style = MaterialTheme.typography.labelSmall)
                    peers.forEach { peer ->
                        val checked = selected.contains(peer.peerId)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (checked) selected.remove(peer.peerId) else selected.add(peer.peerId)
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = {
                                    if (it) selected.add(peer.peerId) else selected.remove(peer.peerId)
                                },
                            )
                            Text(peer.displayName, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onCreate(title, selected.toList()) },
                enabled = title.isNotBlank() && selected.isNotEmpty(),
            ) {
                Text("Создать")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        },
    )
}

internal fun formatShortTime(timestampMs: Long): String {
    return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestampMs))
}
