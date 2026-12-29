package com.localmesh.messenger

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.localmesh.messenger.ui.MainViewModel
import com.localmesh.messenger.ui.screens.ChatScreen
import com.localmesh.messenger.ui.screens.ChatsListScreen
import com.localmesh.messenger.ui.screens.OnboardingScreen
import com.localmesh.messenger.ui.screens.PeersScreen
import com.localmesh.messenger.ui.screens.SettingsScreen
import com.localmesh.messenger.ui.theme.LocalMeshTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels {
        MainViewModel.Factory((application as LocalMeshApplication).container)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            LocalMeshTheme {
                val profileLoaded by viewModel.profileLoaded.collectAsStateWithLifecycle()
                val profile by viewModel.profile.collectAsStateWithLifecycle()
                val conversations by viewModel.conversations.collectAsStateWithLifecycle()
                val peers by viewModel.peers.collectAsStateWithLifecycle()
                val onlinePeers by viewModel.onlinePeers.collectAsStateWithLifecycle()
                val transportStatuses by viewModel.transportStatuses.collectAsStateWithLifecycle()
                val pendingOutbox by viewModel.pendingOutboxCount.collectAsStateWithLifecycle()
                val meshRelayCount by viewModel.meshRelayCount.collectAsStateWithLifecycle()
                val totalMessages by viewModel.totalMessageCount.collectAsStateWithLifecycle()
                val totalConversations by viewModel.totalConversationCount.collectAsStateWithLifecycle()
                val inviteCode by viewModel.inviteCode.collectAsStateWithLifecycle()
                val activeConversation by viewModel.activeConversation.collectAsStateWithLifecycle()
                val activeMessages by viewModel.activeMessages.collectAsStateWithLifecycle()
                val updateRepo by viewModel.updateRepo.collectAsStateWithLifecycle()
                val updateChecking by viewModel.updateChecking.collectAsStateWithLifecycle()
                val updateDownloading by viewModel.updateDownloading.collectAsStateWithLifecycle()
                val updateStatusText by viewModel.updateStatusText.collectAsStateWithLifecycle()
                val availableRelease by viewModel.availableRelease.collectAsStateWithLifecycle()

                LaunchedEffect(Unit) {
                    viewModel.toastEvents.collect { message ->
                        Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
                    }
                }

                if (!profileLoaded) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else if (profile == null) {
                    OnboardingScreen(onCreateProfile = { name -> viewModel.createProfile(name) })
                } else {
                    val navController = rememberNavController()
                    NavHost(navController = navController, startDestination = "chats") {
                        composable("chats") {
                            ChatsListScreen(
                                conversations = conversations,
                                peers = peers,
                                transportStatuses = transportStatuses,
                                pendingOutboxCount = pendingOutbox,
                                onOpenChat = { convId ->
                                    viewModel.openConversation(convId)
                                    navController.navigate("chat/$convId")
                                },
                                onOpenPeers = { navController.navigate("peers") },
                                onOpenSettings = { navController.navigate("settings") },
                                onCreateGroup = { title, members ->
                                    viewModel.createGroup(title, members) { convId ->
                                        viewModel.openConversation(convId)
                                        navController.navigate("chat/$convId")
                                    }
                                },
                                onFlushOutbox = { viewModel.flushOutboxNow() },
                            )
                        }

                        composable(
                            route = "chat/{conversationId}",
                            arguments = listOf(navArgument("conversationId") { type = NavType.StringType }),
                        ) { backStackEntry ->
                            val convId = backStackEntry.arguments?.getString("conversationId") ?: ""
                            LaunchedEffect(convId) {
                                if (convId.isNotBlank()) viewModel.openConversation(convId)
                            }
                            ChatScreen(
                                conversation = activeConversation,
                                messages = activeMessages,
                                myPeerId = profile?.peerId ?: "",
                                onBack = {
                                    viewModel.closeConversation()
                                    navController.popBackStack()
                                },
                                onSendText = { text -> viewModel.sendText(convId, text) },
                                onSendAttachment = { uri -> viewModel.sendAttachment(convId, uri) },
                            )
                        }

                        composable("peers") {
                            PeersScreen(
                                myPeerId = profile?.peerId ?: "",
                                inviteCode = inviteCode,
                                onlinePeers = onlinePeers,
                                savedPeers = peers,
                                onBack = { navController.popBackStack() },
                                onStartChat = { peerId ->
                                    viewModel.startChatWithPeer(peerId) { convId ->
                                        viewModel.openConversation(convId)
                                        navController.navigate("chat/$convId")
                                    }
                                },
                                onAddByCode = { code ->
                                    viewModel.addPeerByCode(code) { convId ->
                                        viewModel.openConversation(convId)
                                        navController.navigate("chat/$convId")
                                    }
                                },
                            )
                        }

                        composable("settings") {
                            SettingsScreen(
                                profile = profile,
                                transportStatuses = transportStatuses,
                                conversationCount = totalConversations,
                                messageCount = totalMessages,
                                pendingOutboxCount = pendingOutbox,
                                meshRelayCount = meshRelayCount,
                                storageBytes = viewModel.getStorageBytes(),
                                updateRepo = updateRepo,
                                updateChecking = updateChecking,
                                updateDownloading = updateDownloading,
                                updateStatusText = updateStatusText,
                                availableRelease = availableRelease,
                                onBack = { navController.popBackStack() },
                                onSave = { name, relayUrl, lan, nearby, relay ->
                                    viewModel.updateSettings(name, relayUrl, lan, nearby, relay)
                                },
                                onPermissionsGranted = { viewModel.refreshTransportsAfterPermission() },
                                onCheckUpdates = { repo ->
                                    viewModel.checkForUpdates(BuildConfig.VERSION_NAME, repo)
                                },
                                onInstallUpdate = { release ->
                                    viewModel.downloadAndInstallUpdate(release)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
