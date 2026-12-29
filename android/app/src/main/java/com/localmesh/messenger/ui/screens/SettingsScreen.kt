package com.localmesh.messenger.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.localmesh.messenger.BuildConfig
import com.localmesh.messenger.data.local.LocalProfileEntity
import com.localmesh.messenger.protocol.TransportType
import com.localmesh.messenger.transport.NearbyP2pTransport
import com.localmesh.messenger.transport.TransportStatus
import com.localmesh.messenger.update.ReleaseInfo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    profile: LocalProfileEntity?,
    transportStatuses: Map<TransportType, TransportStatus>,
    conversationCount: Int,
    messageCount: Int,
    pendingOutboxCount: Int,
    meshRelayCount: Int,
    storageBytes: Long,
    updateRepo: String,
    updateChecking: Boolean,
    updateDownloading: Boolean,
    updateStatusText: String?,
    availableRelease: ReleaseInfo?,
    onBack: () -> Unit,
    onSave: (String, String, Boolean, Boolean, Boolean) -> Unit,
    onPermissionsGranted: () -> Unit,
    onCheckUpdates: (String) -> Unit,
    onInstallUpdate: (ReleaseInfo) -> Unit,
) {
    var displayName by remember(profile) { mutableStateOf(profile?.displayName ?: "") }
    var relayUrl by remember(profile) { mutableStateOf(profile?.relayUrl ?: LocalProfileEntity.DEFAULT_RELAY_URL) }
    var lanEnabled by remember(profile) { mutableStateOf(profile?.lanEnabled ?: true) }
    var nearbyEnabled by remember(profile) { mutableStateOf(profile?.nearbyEnabled ?: true) }
    var relayEnabled by remember(profile) { mutableStateOf(profile?.relayEnabled ?: true) }
    var repoInput by remember(updateRepo) { mutableStateOf(updateRepo) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        onPermissionsGranted()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                },
                title = { Text("Настройки") },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Профиль (хранится локально)", fontWeight = FontWeight.Bold)
                    Text("Peer ID: ${profile?.peerId ?: "—"}", style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(
                        value = displayName,
                        onValueChange = { displayName = it },
                        label = { Text("Отображаемое имя") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Транспорты связи", fontWeight = FontWeight.Bold)

                    TransportToggleRow(
                        title = "Локальная Wi-Fi сеть (LAN / mDNS)",
                        subtitle = "Статус: ${statusLabel(transportStatuses[TransportType.LAN])}",
                        checked = lanEnabled,
                        onCheckedChange = { lanEnabled = it },
                    )

                    TransportToggleRow(
                        title = "Прямой P2P (Bluetooth + Wi-Fi Direct)",
                        subtitle = "Статус: ${statusLabel(transportStatuses[TransportType.NEARBY_P2P])}",
                        checked = nearbyEnabled,
                        onCheckedChange = { nearbyEnabled = it },
                    )

                    OutlinedButton(
                        onClick = { permLauncher.launch(NearbyP2pTransport.requiredPermissions()) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Запросить разрешения Bluetooth / Wi-Fi / Гео")
                    }

                    TransportToggleRow(
                        title = "Интернет Relay (E2EE, ntfy / WebSocket)",
                        subtitle = "Статус: ${statusLabel(transportStatuses[TransportType.RELAY])}",
                        checked = relayEnabled,
                        onCheckedChange = { relayEnabled = it },
                    )

                    OutlinedTextField(
                        value = relayUrl,
                        onValueChange = { relayUrl = it },
                        label = { Text("URL Relay-сервера") },
                        placeholder = { Text("https://ntfy.sh (или ws://...)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Локальное хранилище телефона", fontWeight = FontWeight.Bold)
                    Text("Чатов: $conversationCount", style = MaterialTheme.typography.bodyMedium)
                    Text("Сообщений: $messageCount", style = MaterialTheme.typography.bodyMedium)
                    Text("В очереди отправки: $pendingOutboxCount", style = MaterialTheme.typography.bodyMedium)
                    Text("Mesh-транзит (DTN): $meshRelayCount пакетов", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Вложения: ${(storageBytes / 1024)} КБ (filesDir/attachments)",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            Button(
                onClick = { onSave(displayName, relayUrl, lanEnabled, nearbyEnabled, relayEnabled) },
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text("Сохранить настройки")
            }

            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Обновления (GitHub Releases)", fontWeight = FontWeight.Bold)
                    Text(
                        "Текущая версия: v${BuildConfig.VERSION_NAME} (код ${BuildConfig.VERSION_CODE})",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = repoInput,
                        onValueChange = { repoInput = it },
                        label = { Text("Репозиторий GitHub (owner/repo)") },
                        placeholder = { Text("например: username/localmesh") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = { onCheckUpdates(repoInput) },
                        enabled = !updateChecking && !updateDownloading && repoInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (updateChecking) "Проверка..." else "Проверить обновления")
                    }
                    if (!updateStatusText.isNullOrBlank()) {
                        Text(
                            updateStatusText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (availableRelease != null && availableRelease.apkUrl != null) {
                        if (availableRelease.releaseNotes.isNotBlank()) {
                            Text(
                                availableRelease.releaseNotes.take(300),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                            )
                        }
                        Button(
                            onClick = { onInstallUpdate(availableRelease) },
                            enabled = !updateDownloading,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (updateDownloading) "Загрузка APK..." else "Скачать и установить ${availableRelease.tagName}"
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun TransportToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun statusLabel(status: TransportStatus?): String = when (status) {
    TransportStatus.ACTIVE -> "активен"
    TransportStatus.STARTING -> "запуск..."
    TransportStatus.CONNECTING -> "подключение..."
    TransportStatus.NEEDS_PERMISSION -> "нужны разрешения"
    TransportStatus.UNAVAILABLE -> "недоступен на устройстве"
    TransportStatus.ERROR -> "нет связи / ошибка"
    TransportStatus.STOPPED, null -> "выключен"
}
