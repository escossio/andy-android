package io.github.escossio.andy

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModelProvider
import io.github.escossio.andy.features.approvals.ApprovalPanel
import io.github.escossio.andy.features.command.CommandExportPayload
import io.github.escossio.andy.features.command.CommandPanel
import io.github.escossio.andy.features.onboarding.ClientLocationFailure
import io.github.escossio.andy.features.onboarding.ClientSessionState
import io.github.escossio.andy.features.onboarding.OnboardingCoordinator
import io.github.escossio.andy.features.onboarding.OnboardingScreen
import io.github.escossio.andy.sdk.clientapi.ClientApprovalDecision
import kotlinx.coroutines.launch

internal const val BOOTSTRAP_TEXT = "Andy"

private fun exportConversation(
    context: Context,
    payload: CommandExportPayload,
) {
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, payload.subject)
        putExtra(Intent.EXTRA_TEXT, payload.text)
    }
    context.startActivity(
        Intent.createChooser(shareIntent, "Exportar conversa"),
    )
}

class MainActivity : ComponentActivity() {
    private lateinit var sessionViewModel: AndySessionViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionViewModel = ViewModelProvider(
            this,
            AndySessionViewModel.factory(applicationContext),
        )[AndySessionViewModel::class.java]
        sessionViewModel.attachActivity(this)

        setContent {
            AndyBootstrap(sessionViewModel)
        }
    }

    override fun onResume() {
        super.onResume()
        sessionViewModel.enterForeground()
    }

    override fun onPause() {
        sessionViewModel.leaveForeground()
        super.onPause()
    }

    override fun onDestroy() {
        sessionViewModel.detachActivity(this)
        super.onDestroy()
    }
}

@Composable
private fun AndyBootstrap(
    viewModel: AndySessionViewModel,
) {
    val coordinator: OnboardingCoordinator = viewModel.coordinator
    val approvalCoordinator = viewModel.approvalCoordinator
    val commandCoordinator = viewModel.commandCoordinator
    val scope = rememberCoroutineScope()
    val state by coordinator.state.collectAsState()
    val bootstrapState by coordinator.bootstrapState.collectAsState()
    val sessionState by coordinator.sessionState.collectAsState()
    val locationState by coordinator.locationState.collectAsState()
    val gmailState by coordinator.gmailState.collectAsState()
    val contactsState by coordinator.contacts.state.collectAsState()
    val tenantDirectoryState by coordinator.tenantDirectoryState.collectAsState()
    val approvalState by approvalCoordinator.state.collectAsState()
    val commandState by commandCoordinator.state.collectAsState()
    val context = LocalContext.current
    var cameraPermissionGranted by remember {
        mutableStateOf(
            context.checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var cameraPrompted by remember { mutableStateOf(false) }
    var locationContextTrackingEnabled by remember {
        mutableStateOf(LocationContextTrackingService.isEnabled(context))
    }
    var pendingLocationConsentScope by remember {
        mutableStateOf<LocationContextScope?>(null)
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        cameraPermissionGranted = granted
    }

    LaunchedEffect(sessionState, cameraPermissionGranted) {
        if (
            sessionState is io.github.escossio.andy.features.onboarding.ClientSessionState.Connected &&
            !cameraPermissionGranted &&
            !cameraPrompted
        ) {
            cameraPrompted = true
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    LaunchedEffect(sessionState) {
        if (sessionState is io.github.escossio.andy.features.onboarding.ClientSessionState.Connected) {
            coordinator.refreshTenantDirectory()
            coordinator.refreshGmailConnection()
            approvalCoordinator.refresh()
            commandCoordinator.refresh()
        } else {
            approvalCoordinator.reset()
            commandCoordinator.reset()
        }
    }

    LaunchedEffect(sessionState) {
        if (sessionState is io.github.escossio.andy.features.onboarding.ClientSessionState.Connected) {
            while (true) {
                coordinator.contacts.refresh()
                kotlinx.coroutines.delay(30_000)
            }
        } else coordinator.contacts.reset()
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.values.any { it }) {
            scope.launch { viewModel.shareCurrentLocation() }
        } else {
            coordinator.failLocation(ClientLocationFailure.PERMISSION_DENIED)
        }
    }

    val trackingPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val locationOk =
            grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        val notificationsOk =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            grants[Manifest.permission.POST_NOTIFICATIONS] == true ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        val selected = pendingLocationConsentScope
        pendingLocationConsentScope = null
        val active = (coordinator.sessionState.value as? ClientSessionState.Connected)
            ?.bootstrap?.let {
                LocationContextScope(
                    humanIdentityId = it.humanIdentityId,
                    deviceId = it.device.deviceId,
                    tenantId = it.activeTenantId,
                )
            }
        if (locationOk && notificationsOk && selected?.isValid() == true &&
            active == selected
        ) {
            val intent = Intent(context, LocationContextTrackingService::class.java)
                .setAction(LocationContextTrackingService.ACTION_START)
                .putExtra(LocationContextTrackingService.EXTRA_CONSENTED_HUMAN, selected.humanIdentityId)
                .putExtra(LocationContextTrackingService.EXTRA_CONSENTED_DEVICE, selected.deviceId)
                .putExtra(LocationContextTrackingService.EXTRA_CONSENTED_TENANT, selected.tenantId)
            try {
                context.startForegroundService(intent)
                locationContextTrackingEnabled = true
            } catch (_: Exception) {
                locationContextTrackingEnabled = false
            }
        }
    }

    fun stopTrackingForAuthorityChange() {
        pendingLocationConsentScope = null
        val stop = Intent(context, LocationContextTrackingService::class.java)
            .setAction(LocationContextTrackingService.ACTION_STOP)
        context.startService(stop)
        locationContextTrackingEnabled = false
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        OnboardingScreen(
            state = state,
            bootstrapState = bootstrapState,
            sessionState = sessionState,
            locationState = locationState,
            gmailState = gmailState,
            contactsContent = {
                io.github.escossio.andy.features.onboarding.ContactsCard(
                    state = contactsState,
                    onConnect = { scope.launch { coordinator.contacts.connect() } },
                    onDisconnect = { scope.launch { coordinator.contacts.disconnect() } },
                    onSync = { scope.launch { coordinator.contacts.sync() } },
                )
            },
            tenantDirectoryState = tenantDirectoryState,
            cameraPermissionGranted = cameraPermissionGranted,
            onRequestCameraPermission = {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            },
            onContinue = {
                scope.launch { coordinator.continueWithGoogle() }
            },
            onContinueSession = {
                scope.launch { coordinator.continueWithExistingDevice() }
            },
            onRetryHuman = {
                stopTrackingForAuthorityChange()
                scope.launch { coordinator.restartAuthentication() }
            },
            onRetryBootstrap = {
                scope.launch { coordinator.retryDeviceBootstrap() }
            },
            onRetrySession = {
                scope.launch { coordinator.retryClientSession() }
            },
            onSelectTenant = { tenantId ->
                stopTrackingForAuthorityChange()
                scope.launch { coordinator.selectTenantForSession(tenantId) }
            },
            onShareLocation = {
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    ),
                )
            },
            locationContextTrackingEnabled = locationContextTrackingEnabled,
            onToggleLocationContextTracking = {
                if (locationContextTrackingEnabled) {
                    val stop = Intent(
                        context, LocationContextTrackingService::class.java,
                    ).setAction(LocationContextTrackingService.ACTION_STOP)
                    context.startService(stop)
                    locationContextTrackingEnabled = false
                } else {
                    val active = (coordinator.sessionState.value as? ClientSessionState.Connected)
                        ?.bootstrap
                    pendingLocationConsentScope = active?.let {
                        LocationContextScope(
                            humanIdentityId = it.humanIdentityId,
                            deviceId = it.device.deviceId,
                            tenantId = it.activeTenantId,
                        )
                    }
                    if (pendingLocationConsentScope == null) {
                        locationContextTrackingEnabled = false
                        return@OnboardingScreen
                    }
                    val required = mutableListOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        required.add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    trackingPermissionLauncher.launch(required.toTypedArray())
                }
            },
            onConnectGmail = {
                scope.launch { coordinator.connectGmail() }
            },
            onDisconnectGmail = {
                scope.launch { coordinator.disconnectGmail() }
            },
            onSwitchTenant = { tenantId ->
                stopTrackingForAuthorityChange()
                scope.launch { coordinator.switchActiveTenant(tenantId) }
            },
            commandContent = {
                CommandPanel(
                    state = commandState,
                    voiceListening = false,
                    microphoneEnabled = false,
                    onSend = { text ->
                        scope.launch { commandCoordinator.submit(text) }
                    },
                    onRefresh = {
                        scope.launch { commandCoordinator.refresh() }
                    },
                    onExport = { payload ->
                        exportConversation(context, payload)
                    },
                    onMicrophone = {},
                )
            },
            approvalContent = {
                ApprovalPanel(
                    state = approvalState,
                    onRefresh = {
                        scope.launch { approvalCoordinator.refresh() }
                    },
                    onApprove = { approvalId ->
                        scope.launch {
                            approvalCoordinator.decide(
                                approvalId,
                                ClientApprovalDecision.APPROVE,
                            )
                        }
                    },
                    onDeny = { approvalId ->
                        scope.launch {
                            approvalCoordinator.decide(
                                approvalId,
                                ClientApprovalDecision.DENY,
                            )
                        }
                    },
                )
            },
        )
    }
}
