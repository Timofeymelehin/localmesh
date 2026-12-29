package com.localmesh.messenger.ui

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.localmesh.messenger.data.local.ConversationEntity
import com.localmesh.messenger.data.local.LocalProfileEntity
import com.localmesh.messenger.data.local.MessageEntity
import com.localmesh.messenger.data.local.PeerEntity
import com.localmesh.messenger.protocol.TransportType
import com.localmesh.messenger.transport.DiscoveredPeer
import com.localmesh.messenger.transport.TransportStatus
import com.localmesh.messenger.update.ReleaseInfo
import com.localmesh.messenger.update.UpdateCheckResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(private val container: AppContainer) : ViewModel() {
    private val db = container.database
    private val engine = container.engine
    private val appUpdater = container.appUpdater

    val profile: StateFlow<LocalProfileEntity?> = db.profileDao().observeProfile()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val profileLoaded = MutableStateFlow(false)

    val conversations: StateFlow<List<ConversationEntity>> = db.conversationDao().observeConversations()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val peers: StateFlow<List<PeerEntity>> = db.peerDao().observePeers()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val pendingOutboxCount: StateFlow<Int> = db.outboxDao().observePendingCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val meshRelayCount: StateFlow<Int> = db.meshRelayDao().observeBundleCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val totalMessageCount: StateFlow<Int> = db.messageDao().observeMessageCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val totalConversationCount: StateFlow<Int> = db.conversationDao().observeConversationCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val transportStatuses: StateFlow<Map<TransportType, TransportStatus>> = engine.transportStatuses
    val onlinePeers: StateFlow<Map<String, List<DiscoveredPeer>>> = engine.onlinePeers

    private val _activeConversationId = MutableStateFlow<String?>(null)
    val activeConversationId: StateFlow<String?> = _activeConversationId.asStateFlow()

    val activeConversation: StateFlow<ConversationEntity?> = _activeConversationId
        .flatMapLatest { id ->
            if (id == null) flowOf(null) else db.conversationDao().observeConversation(id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val activeMessages: StateFlow<List<MessageEntity>> = _activeConversationId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else db.messageDao().observeMessages(id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _inviteCode = MutableStateFlow<String?>(null)
    val inviteCode: StateFlow<String?> = _inviteCode.asStateFlow()

    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

    private val _updateRepo = MutableStateFlow(appUpdater.getConfiguredRepo())
    val updateRepo: StateFlow<String> = _updateRepo.asStateFlow()

    private val _updateChecking = MutableStateFlow(false)
    val updateChecking: StateFlow<Boolean> = _updateChecking.asStateFlow()

    private val _updateDownloading = MutableStateFlow(false)
    val updateDownloading: StateFlow<Boolean> = _updateDownloading.asStateFlow()

    private val _updateStatusText = MutableStateFlow<String?>(null)
    val updateStatusText: StateFlow<String?> = _updateStatusText.asStateFlow()

    private val _availableRelease = MutableStateFlow<ReleaseInfo?>(null)
    val availableRelease: StateFlow<ReleaseInfo?> = _availableRelease.asStateFlow()

    init {
        viewModelScope.launch {
            val p = db.profileDao().getProfile()
            profileLoaded.value = true
            if (p != null) {
                engine.bootstrapTransports()
                _inviteCode.value = engine.buildInviteCode()
            }
        }
    }

    fun createProfile(name: String) {
        viewModelScope.launch {
            engine.createLocalProfile(name)
            _inviteCode.value = engine.buildInviteCode()
            _toastEvents.emit("Локальный профиль и E2EE-ключи созданы")
        }
    }

    fun openConversation(conversationId: String) {
        _activeConversationId.value = conversationId
        engine.setActiveConversation(conversationId)
    }

    fun closeConversation() {
        _activeConversationId.value = null
        engine.setActiveConversation(null)
    }

    fun startChatWithPeer(peerId: String, onReady: (String) -> Unit) {
        viewModelScope.launch {
            runCatching { engine.openOrCreateDirectChat(peerId) }
                .onSuccess { convId -> onReady(convId) }
                .onFailure { e -> _toastEvents.emit(e.message ?: "Ошибка открытия чата") }
        }
    }

    fun addPeerByCode(code: String, onAdded: (String) -> Unit) {
        viewModelScope.launch {
            engine.addPeerByInviteCode(code)
                .onSuccess { peer ->
                    _toastEvents.emit("Контакт добавлен: ${peer.displayName}")
                    val convId = engine.openOrCreateDirectChat(peer.peerId)
                    onAdded(convId)
                }
                .onFailure { e ->
                    _toastEvents.emit(e.message ?: "Неверный код приглашения")
                }
        }
    }

    fun createGroup(title: String, memberPeerIds: List<String>, onCreated: (String) -> Unit) {
        viewModelScope.launch {
            engine.createGroupChat(title, memberPeerIds)
                .onSuccess { convId ->
                    _toastEvents.emit("Группа «$title» создана")
                    onCreated(convId)
                }
                .onFailure { e ->
                    _toastEvents.emit(e.message ?: "Ошибка создания группы")
                }
        }
    }

    fun sendText(conversationId: String, text: String) {
        viewModelScope.launch {
            engine.sendTextMessage(conversationId, text)
                .onFailure { e -> _toastEvents.emit(e.message ?: "Ошибка отправки") }
        }
    }

    fun sendAttachment(conversationId: String, uri: Uri) {
        viewModelScope.launch {
            engine.sendAttachmentMessage(conversationId, uri)
                .onFailure { e -> _toastEvents.emit(e.message ?: "Ошибка отправки файла") }
        }
    }

    fun updateSettings(
        displayName: String,
        relayUrl: String,
        lanEnabled: Boolean,
        nearbyEnabled: Boolean,
        relayEnabled: Boolean,
    ) {
        viewModelScope.launch {
            engine.updateSettings(displayName, relayUrl, lanEnabled, nearbyEnabled, relayEnabled)
            _inviteCode.value = engine.buildInviteCode()
            _toastEvents.emit("Настройки сохранены")
        }
    }

    fun flushOutboxNow() {
        viewModelScope.launch {
            engine.flushOutbox()
            _toastEvents.emit("Очередь отправки проверена")
        }
    }

    fun refreshTransportsAfterPermission() {
        viewModelScope.launch {
            engine.bootstrapTransports()
        }
    }

    fun getStorageBytes(): Long = engine.getStorageStatsBytes()

    fun checkForUpdates(currentVersion: String, repo: String) {
        appUpdater.saveConfiguredRepo(repo)
        _updateRepo.value = appUpdater.getConfiguredRepo()
        viewModelScope.launch {
            _updateChecking.value = true
            _updateStatusText.value = "Проверка релизов на GitHub..."
            _availableRelease.value = null
            when (val res = appUpdater.checkForUpdate(currentVersion, _updateRepo.value)) {
                is UpdateCheckResult.UpdateAvailable -> {
                    _availableRelease.value = res.release
                    _updateStatusText.value = if (res.release.apkUrl != null) {
                        "Доступна новая версия: ${res.release.tagName}"
                    } else {
                        "Найдена версия ${res.release.tagName}, но APK не прикреплён к релизу"
                    }
                }
                is UpdateCheckResult.UpToDate -> {
                    _updateStatusText.value = "Установлена актуальная версия (${res.latestTag})"
                }
                is UpdateCheckResult.Error -> {
                    _updateStatusText.value = res.message
                }
            }
            _updateChecking.value = false
        }
    }

    fun downloadAndInstallUpdate(release: ReleaseInfo) {
        val url = release.apkUrl ?: return
        viewModelScope.launch {
            _updateDownloading.value = true
            _updateStatusText.value = "Загрузка ${release.assetName ?: release.tagName}..."
            appUpdater.downloadAndInstall(url, release.tagName)
                .onSuccess {
                    _updateStatusText.value = "APK загружен — открыт системный установщик"
                }
                .onFailure { e ->
                    _updateStatusText.value = "Ошибка загрузки: ${e.message}"
                    _toastEvents.emit("Ошибка загрузки обновления")
                }
            _updateDownloading.value = false
        }
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MainViewModel(container) as T
        }
    }
}
