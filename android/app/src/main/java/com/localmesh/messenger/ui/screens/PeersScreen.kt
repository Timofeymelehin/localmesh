package com.localmesh.messenger.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.localmesh.messenger.data.local.PeerEntity
import com.localmesh.messenger.protocol.TransportType
import com.localmesh.messenger.transport.DiscoveredPeer

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PeersScreen(
    myPeerId: String,
    inviteCode: String?,
    onlinePeers: Map<String, List<DiscoveredPeer>>,
    savedPeers: List<PeerEntity>,
    onBack: () -> Unit,
    onStartChat: (String) -> Unit,
    onAddByCode: (String) -> Unit,
) {
    val context = LocalContext.current
    var showAddDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                },
                title = { Text("Устройства и контакты") },
                actions = {
                    IconButton(onClick = { showAddDialog = true }) {
                        Icon(Icons.Default.PersonAdd, contentDescription = "Добавить по коду")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Мой ID: $myPeerId", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                        Text(
                            "Поделитесь кодом приглашения для добавления контакта через интернет или офлайн.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    if (!inviteCode.isNullOrBlank()) {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("LocalMesh Invite", inviteCode))
                                        Toast.makeText(context, "Код скопирован", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = null)
                                Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                                Text("Копировать")
                            }
                            OutlinedButton(
                                onClick = {
                                    if (!inviteCode.isNullOrBlank()) {
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_TEXT, inviteCode)
                                        }
                                        context.startActivity(Intent.createChooser(share, "Поделиться кодом LocalMesh"))
                                    }
                                },
                            ) {
                                Icon(Icons.Default.Share, contentDescription = null)
                                Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                                Text("Поделиться")
                            }
                        }
                    }
                }
            }

            item {
                Text("Обнаружены рядом / в сети (${onlinePeers.size})", style = MaterialTheme.typography.titleMedium)
            }

            if (onlinePeers.isEmpty()) {
                item {
                    Text(
                        "Устройства пока не найдены. Убедитесь, что собеседник в той же Wi-Fi сети, включил Bluetooth/P2P или подключён к тому же Relay-серверу.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.65f),
                    )
                }
            } else {
                items(onlinePeers.entries.toList(), key = { "online_${it.key}" }) { (peerId, list) ->
                    val best = list.first()
                    val tags = list.joinToString(", ") {
                        when (it.transport) {
                            TransportType.LAN -> "LAN"
                            TransportType.NEARBY_P2P -> "P2P"
                            TransportType.RELAY -> "Web"
                        }
                    }
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable { onStartChat(peerId) },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(best.displayName, fontWeight = FontWeight.SemiBold)
                                Text(peerId, style = MaterialTheme.typography.labelSmall)
                            }
                            Text(tags, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(8.dp))
                Text("Сохранённые контакты (${savedPeers.size})", style = MaterialTheme.typography.titleMedium)
            }

            items(savedPeers, key = { "saved_${it.peerId}" }) { peer ->
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { onStartChat(peer.peerId) },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(peer.displayName, fontWeight = FontWeight.SemiBold)
                            Text(peer.peerId, style = MaterialTheme.typography.labelSmall)
                        }
                        val isOnline = onlinePeers.containsKey(peer.peerId)
                        Text(
                            text = if (isOnline) "В сети" else "Офлайн",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isOnline) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        var code by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Добавить контакт по коду") },
            text = {
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    label = { Text("Код localmesh://...") },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 4,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showAddDialog = false
                        onAddByCode(code)
                    },
                    enabled = code.isNotBlank(),
                ) {
                    Text("Добавить")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("Отмена") }
            },
        )
    }
}
