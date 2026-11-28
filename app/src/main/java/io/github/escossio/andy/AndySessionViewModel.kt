package io.github.escossio.andy

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import io.github.escossio.andy.core.deviceidentity.DeviceBootstrapPublicKeyResult
import io.github.escossio.andy.core.deviceidentity.DeviceBootstrapSignatureResult
import io.github.escossio.andy.core.deviceidentity.DeviceIdentityResult
import io.github.escossio.andy.data.clientsession.AndroidKeystoreClientSessionStore
import io.github.escossio.andy.data.deviceidentity.AndroidDeviceIdentityFactory
import io.github.escossio.andy.data.location.AndroidForegroundLocationProvider
import io.github.escossio.andy.data.location.ForegroundLocationResult
import io.github.escossio.andy.features.approvals.ApprovalCoordinator
import io.github.escossio.andy.features.command.CommandCoordinator
import io.github.escossio.andy.features.onboarding.ClientLocationFailure
import io.github.escossio.andy.features.onboarding.ClientSessionState
import io.github.escossio.andy.features.onboarding.OnboardingConfiguration
import io.github.escossio.andy.features.onboarding.OnboardingCoordinator
import io.github.escossio.andy.integrations.googleidentity.AndroidGoogleCredentialAcquirer
import io.github.escossio.andy.integrations.googleidentity.GoogleCredentialAcquirer
import io.github.escossio.andy.integrations.googleidentity.ProviderCredentialResult
import io.github.escossio.andy.integrations.googleauthorization.AndroidGoogleAuthorizationAcquirer
import io.github.escossio.andy.integrations.googleauthorization.GoogleAuthorizationAcquirer
import io.github.escossio.andy.integrations.googleauthorization.GoogleAuthorizationResult
import io.github.escossio.andy.sdk.clientapi.AttentionRouterClientApprovalClient
import io.github.escossio.andy.sdk.clientapi.AttentionRouterClientCommandClient
import io.github.escossio.andy.sdk.clientapi.AttentionRouterClientLocationClient
import io.github.escossio.andy.sdk.clientapi.ClientLocationObservation
import io.github.escossio.andy.sdk.clientapi.AttentionRouterClientSessionClient
import io.github.escossio.andy.sdk.clientapi.AttentionRouterDeviceBootstrapClient
import io.github.escossio.andy.sdk.clientapi.AttentionRouterHumanAuthClient
import io.github.escossio.andy.sdk.clientapi.AttentionRouterGmailConnectionClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

class AndySessionViewModel private constructor(
    context: Context,
) : ViewModel() {
    private val applicationContext = context.applicationContext
    private val credentialBridge =
        ActivityGoogleCredentialAcquirer(BuildConfig.GOOGLE_WEB_CLIENT_ID)
    private val authorizationBridge =
        ActivityGoogleAuthorizationBridge(BuildConfig.GOOGLE_WEB_CLIENT_ID)
    private val bootstrapIdentity = AndroidDeviceIdentityFactory.createBootstrapIdentity()
    private val locationProvider = AndroidForegroundLocationProvider(applicationContext)
    private val sessionStore = AndroidKeystoreClientSessionStore(applicationContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var foregroundSessionMaintenanceJob: Job? = null

    private val labOrigin = io.github.escossio.andy.sdk.clientapi.LabMemoryConfiguration.resolveOrigin(
        BuildConfig.MEMORY_LAB, BuildConfig.ATTENTION_ROUTER_BASE_URL, BuildConfig.NON_LAB_BASE_URL,
    )
    private val memoryConfiguration = if (BuildConfig.MEMORY_LAB) {
        io.github.escossio.andy.sdk.clientapi.LabMemoryConfiguration.resolve(
            true, BuildConfig.ATTENTION_ROUTER_BASE_URL,
            BuildConfig.MEMORY_SCOPE_REF, BuildConfig.NON_LAB_BASE_URL,
        )?.let {
            io.github.escossio.andy.sdk.clientapi.OwnerMemoryConfiguration.resolve(it.endpoint, it.scopeRef)
        }
    } else if (BuildConfig.MEMORY_SCOPE_REF.isBlank()) {
        io.github.escossio.andy.sdk.clientapi.OwnerMemoryConfiguration.forConsent(BuildConfig.ATTENTION_ROUTER_BASE_URL)
    } else io.github.escossio.andy.sdk.clientapi.OwnerMemoryConfiguration.resolve(
        BuildConfig.ATTENTION_ROUTER_BASE_URL, BuildConfig.MEMORY_SCOPE_REF,
    )
    // Every lab client, including session/onboarding, fails closed without a valid lab origin.
    private val apiBaseUrl = if (BuildConfig.MEMORY_LAB) labOrigin.orEmpty()
        else BuildConfig.ATTENTION_ROUTER_BASE_URL
    val contextCoordinator = memoryConfiguration?.let { configuration ->
        ContextQueryCoordinator(
            client = io.github.escossio.andy.sdk.clientapi.AttentionRouterClientContextClient(configuration.endpoint),
            scopeRef = configuration.scopeRef,
            sessionProvider = { sessionStore.load() },
            workScope = scope,
        )
    }

    val approvalCoordinator = ApprovalCoordinator(
        client = AttentionRouterClientApprovalClient(
            apiBaseUrl,
        ),
        sessionProvider = { sessionStore.load() },
    )

    val commandCoordinator = CommandCoordinator(
        client = AttentionRouterClientCommandClient(
            apiBaseUrl,
        ),
        sessionProvider = { sessionStore.load() },
    )

    val coordinator = OnboardingCoordinator(
        ready = ensureDeviceIdentity(),
        config = OnboardingConfiguration(
            clientApiBaseUrl = apiBaseUrl,
            googleWebClientId = BuildConfig.GOOGLE_WEB_CLIENT_ID,
            canonicalDeviceName = Build.MODEL.take(160).ifBlank { "Android" },
        ),
        client = if (BuildConfig.MEMORY_LAB)
            io.github.escossio.andy.sdk.clientapi.labHumanAuthClient(apiBaseUrl)
            else AttentionRouterHumanAuthClient(apiBaseUrl),
        provider = credentialBridge,
        bootstrapClient = if (BuildConfig.MEMORY_LAB)
            io.github.escossio.andy.sdk.clientapi.labDeviceBootstrapClient(apiBaseUrl)
            else AttentionRouterDeviceBootstrapClient(apiBaseUrl),
        sessionClient = if (BuildConfig.MEMORY_LAB)
            io.github.escossio.andy.sdk.clientapi.labClientSessionClient(apiBaseUrl)
            else AttentionRouterClientSessionClient(apiBaseUrl),
        locationClient = AttentionRouterClientLocationClient(
            apiBaseUrl,
        ),
        gmailClient = AttentionRouterGmailConnectionClient(
            apiBaseUrl,
        ),
        gmailAuthorization = authorizationBridge,
        contactsClient = io.github.escossio.andy.sdk.clientapi.AttentionRouterContactsClient(
            apiBaseUrl,
        ),
        devicePublicKeySpki = {
            when (val result = bootstrapIdentity.publicKey()) {
                is DeviceBootstrapPublicKeyResult.Ready ->
                    result.publicKeySpkiB64Url
                DeviceBootstrapPublicKeyResult.Unavailable -> null
            }
        },
        signDeviceChallenge = { challenge ->
            when (val result = bootstrapIdentity.signChallenge(challenge)) {
                is DeviceBootstrapSignatureResult.Signed ->
                    result.signatureB64Url
                DeviceBootstrapSignatureResult.Unavailable -> null
            }
        },
        sessionStore = sessionStore,
    )

    init {
        scope.launch {
            coordinator.sessionState.collect { contextCoordinator?.invalidate() }
        }
        scope.launch {
            coordinator.restoreClientSessionOnStartup()
        }
    }

    fun enterForeground() {
        foregroundSessionMaintenanceJob?.cancel()
        foregroundSessionMaintenanceJob = scope.launch {
            coordinator.maintainClientSession()
            if (!BuildConfig.MEMORY_LAB && coordinator.sessionState.value is ClientSessionState.Connected) {
                approvalCoordinator.refresh()
                commandCoordinator.refresh()
            }

            while (isActive) {
                delay(SESSION_MAINTENANCE_INTERVAL_MILLIS)
                coordinator.maintainClientSession()
            }
        }
    }

    fun leaveForeground() {
        contextCoordinator?.invalidate()
        foregroundSessionMaintenanceJob?.cancel()
        foregroundSessionMaintenanceJob = null
    }

    fun refreshApprovalsIfConnected() {
        if (!BuildConfig.MEMORY_LAB && coordinator.sessionState.value is ClientSessionState.Connected) {
            scope.launch { approvalCoordinator.refresh() }
        }
    }

    fun refreshCommandsIfConnected() {
        if (!BuildConfig.MEMORY_LAB && coordinator.sessionState.value is ClientSessionState.Connected) {
            scope.launch { commandCoordinator.refresh() }
        }
    }

    suspend fun shareCurrentLocation() {
        coordinator.beginLocationAcquisition()
        when (val result = locationProvider.current()) {
            is ForegroundLocationResult.Success -> {
                val snapshot = result.snapshot
                coordinator.shareCurrentLocation(
                    ClientLocationObservation(
                        latitude = snapshot.latitude,
                        longitude = snapshot.longitude,
                        accuracyM = snapshot.accuracyM,
                        capturedAt = snapshot.capturedAt,
                        precision = snapshot.precision.name,
                    ),
                )
            }
            ForegroundLocationResult.PermissionMissing ->
                coordinator.failLocation(ClientLocationFailure.PERMISSION_DENIED)
            ForegroundLocationResult.Unavailable ->
                coordinator.failLocation(ClientLocationFailure.LOCATION_UNAVAILABLE)
            ForegroundLocationResult.Timeout ->
                coordinator.failLocation(ClientLocationFailure.LOCATION_TIMEOUT)
        }
    }

    fun attachActivity(activity: ComponentActivity) {
        credentialBridge.attach(activity)
        authorizationBridge.attach(activity)
    }

    fun detachActivity(activity: ComponentActivity) {
        authorizationBridge.detach(activity)
        credentialBridge.detach(activity)
    }

    override fun onCleared() {
        leaveForeground()
        authorizationBridge.close()
        scope.cancel()
        super.onCleared()
    }

    private fun ensureDeviceIdentity(): Boolean =
        when (val result = AndroidDeviceIdentityFactory.create(applicationContext).ensureIdentity()) {
            is DeviceIdentityResult.Ready -> {
                Log.i(LOG_TAG, "DEVICE_IDENTITY_READY")
                true
            }
            is DeviceIdentityResult.Unavailable -> {
                Log.w(LOG_TAG, "DEVICE_IDENTITY_UNAVAILABLE:${result.reason.name}")
                false
            }
        }

    companion object {
        private const val LOG_TAG = "AndyDeviceIdentity"
        private const val SESSION_MAINTENANCE_INTERVAL_MILLIS = 30_000L

        fun factory(context: Context): ViewModelProvider.Factory {
            val applicationContext = context.applicationContext
            return object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(AndySessionViewModel::class.java))
                    @Suppress("UNCHECKED_CAST")
                    return AndySessionViewModel(applicationContext) as T
                }
            }
        }
    }
}

private class ActivityGoogleCredentialAcquirer(
    private val serverClientId: String,
) : GoogleCredentialAcquirer {
    @Volatile
    private var contextReference: WeakReference<Context>? = null

    fun attach(context: Context) {
        contextReference = WeakReference(context)
    }

    fun detach(context: Context) {
        if (contextReference?.get() === context) {
            contextReference = null
        }
    }

    override suspend fun acquire(nonce: String): ProviderCredentialResult {
        val context = contextReference?.get()
            ?: return ProviderCredentialResult.Unavailable
        return AndroidGoogleCredentialAcquirer(
            context = context,
            serverClientId = serverClientId,
        ).acquire(nonce)
    }
}


private class ActivityGoogleAuthorizationBridge(
    private val serverClientId: String,
) : GoogleAuthorizationAcquirer, AutoCloseable {
    @Volatile
    private var activityReference: WeakReference<ComponentActivity>? = null

    @Volatile
    private var delegate: AndroidGoogleAuthorizationAcquirer? = null

    @Synchronized
    fun attach(activity: ComponentActivity) {
        if (
            activityReference?.get() === activity &&
            delegate != null
        ) {
            return
        }
        delegate?.close()
        activityReference = WeakReference(activity)
        delegate = AndroidGoogleAuthorizationAcquirer(
            activity = activity,
            serverClientId = serverClientId,
        )
    }

    @Synchronized
    fun detach(activity: ComponentActivity) {
        if (activityReference?.get() === activity) {
            delegate?.close()
            delegate = null
            activityReference = null
        }
    }

    override suspend fun acquire(
        requestedScopes: Set<String>,
        forceConsent: Boolean,
    ): GoogleAuthorizationResult {
        val current = delegate
            ?: return GoogleAuthorizationResult.Unavailable
        return current.acquire(requestedScopes, forceConsent)
    }

    @Synchronized
    override fun close() {
        delegate?.close()
        delegate = null
        activityReference = null
    }
}
