package com.dogecoding.android_components.cloud

import android.app.Activity
import android.app.Application
import android.content.Context
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dogecoding.android_components.cloud.preferences.CloudPreferences
import com.dogecoding.android_components.cloud.storage.CloudFolderUsage
import com.dogecoding.android_components.cloud.storage.CloudStorageProvider
import com.dogecoding.android_components.cloud.storage.CloudStorageUsage
import com.microsoft.identity.client.ISingleAccountPublicClientApplication
import com.microsoft.identity.client.exception.MsalException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

abstract class CloudStorageViewModel(application: Application) : AndroidViewModel(application) {
    protected val cloudPreferences = CloudPreferences(application)
    private val setupMutex = Mutex()

    val activeProvider: StateFlow<CloudStorageProvider?> = CloudManager.activeProvider

    private val _cloudProvider = MutableStateFlow(cloudPreferences.getCloudProvider())
    val cloudProvider: StateFlow<String> = _cloudProvider.asStateFlow()

    private val _cloudUsername = MutableStateFlow(cloudPreferences.getCloudUsername())
    val cloudUsername: StateFlow<String?> = _cloudUsername.asStateFlow()

    private val _cloudPath = MutableStateFlow(cloudPreferences.getCloudPath())
    val cloudPath: StateFlow<String?> = _cloudPath.asStateFlow()

    private val _errorEvents = MutableSharedFlow<String>()
    val errorEvents: SharedFlow<String> = _errorEvents.asSharedFlow()

    private val _successEvents = MutableSharedFlow<String>()
    val successEvents: SharedFlow<String> = _successEvents.asSharedFlow()

    private val scopes = listOf("Files.ReadWrite")

    private val _isLoggingIn = MutableStateFlow(false)
    val isLoggingIn: StateFlow<Boolean> = _isLoggingIn.asStateFlow()

    private val _storageUsage = MutableStateFlow<CloudStorageUsage?>(null)
    val storageUsage: StateFlow<CloudStorageUsage?> = _storageUsage.asStateFlow()

    private val _isLoadingStorage = MutableStateFlow(false)
    val isLoadingStorage: StateFlow<Boolean> = _isLoadingStorage.asStateFlow()

    abstract fun getRootName(): String
    open fun getSubPath(): String = "Log"
    open fun getSubPaths(): List<String> = listOf("Log", "Replays")

    init {
        // Migration: If previous path was saved with trailing /Log, normalize to root
        val savedPath = cloudPreferences.getCloudPath()
        if (savedPath != null && (savedPath.endsWith("/Log") || savedPath.endsWith("/Logs"))) {
            val root = savedPath.substringBeforeLast("/")
            cloudPreferences.saveCloudPath(root)
            _cloudPath.value = root
        }

        tryAutoLogin()
        viewModelScope.launch {
            combine(activeProvider, cloudPath) { provider, path ->
                if (provider != null && !path.isNullOrEmpty()) {
                    Pair(provider, path)
                } else {
                    null
                }
            }.collectLatest { pair ->
                if (pair != null) {
                    refreshStorageUsage()
                } else {
                    _storageUsage.value = null
                }
            }
        }
    }

    private fun tryAutoLogin() {
        val savedProvider = cloudPreferences.getCloudProvider()
        val savedUsername = cloudPreferences.getCloudUsername()
        
        Log.i("CloudStorageViewModel", "tryAutoLogin: savedProvider=$savedProvider, savedUsername=$savedUsername")
        
        if (savedProvider == CloudPreferences.PROVIDER_GOOGLE && savedUsername != null) {
            if (activeProvider.value == null) {
                CloudManager.initGoogleDrive(getApplication(), savedUsername)
                setupDefaultFolder()
            }
        } else {
            viewModelScope.launch {
                CloudManager.restoreOneDriveSession(
                    getApplication(),
                    scopes,
                    onSuccess = { result ->
                        val email = result.account.username
                        _cloudUsername.value = email
                        _cloudProvider.value = CloudPreferences.PROVIDER_ONEDRIVE
                        cloudPreferences.saveCloudProvider(CloudPreferences.PROVIDER_ONEDRIVE)
                        cloudPreferences.saveCloudUsername(email)
                        setupDefaultFolder()
                    },
                    onError = { exception ->
                        val isTerminal = exception.errorCode == "invalid_grant" || 
                                       exception.errorCode == "interaction_required" ||
                                       exception.message?.contains("interaction", ignoreCase = true) == true
                        
                        if (isTerminal && savedProvider == CloudPreferences.PROVIDER_ONEDRIVE) {
                            logout()
                        }
                    }
                )
            }
        }
    }

    fun loginGoogle(context: Context) {
        if (_isLoggingIn.value) return
        _isLoggingIn.value = true
        viewModelScope.launch {
            try {
                val credentialManager = CloudManager.getCredentialManager(context)
                val result = credentialManager.getCredential(
                    context,
                    CloudManager.getCredentialRequest(context)
                )

                val account = CloudManager.getAccountFromCredential(result)
                val email = CloudManager.getEmailFromCredential(result)

                if (account != null) {
                    CloudManager.initGoogleDrive(context, account)
                    cloudPreferences.saveCloudProvider(CloudPreferences.PROVIDER_GOOGLE)
                    cloudPreferences.saveCloudUsername(email)

                    _cloudProvider.value = CloudPreferences.PROVIDER_GOOGLE
                    _cloudUsername.value = email

                    setupDefaultFolder()
                    _successEvents.emit("Signed into Google Drive")
                }
            } catch (e: Exception) {
                _errorEvents.emit("Sign-in failed: ${e.message}")
            } finally {
                _isLoggingIn.value = false
            }
        }
    }

    fun loginOneDrive(activity: Activity) {
        if (_isLoggingIn.value) return
        _isLoggingIn.value = true
        
        viewModelScope.launch {
            CloudManager.signInOneDrive(
                activity,
                scopes,
                onSuccess = { result ->
                    _isLoggingIn.value = false
                    val email = result.account.username
                    cloudPreferences.saveCloudProvider(CloudPreferences.PROVIDER_ONEDRIVE)
                    cloudPreferences.saveCloudUsername(email)
                    _cloudProvider.value = CloudPreferences.PROVIDER_ONEDRIVE
                    _cloudUsername.value = email
                    setupDefaultFolder()
                    viewModelScope.launch { _successEvents.emit("Signed into OneDrive") }
                },
                onError = { exception ->
                    _isLoggingIn.value = false
                    viewModelScope.launch { _errorEvents.emit("OneDrive sign-in failed: ${exception.message}") }
                },
                onCancel = {
                    _isLoggingIn.value = false
                    viewModelScope.launch { _errorEvents.emit("OneDrive sign-in cancelled") }
                }
            )
        }
    }

    fun logoutCloud(context: Context) {
        viewModelScope.launch {
            if (cloudProvider.value == CloudPreferences.PROVIDER_GOOGLE) {
                CloudManager.signOut(context)
            } else if (cloudProvider.value == CloudPreferences.PROVIDER_ONEDRIVE) {
                val msalApp = CloudManager.getMsalApp(context)
                msalApp?.signOut(object : ISingleAccountPublicClientApplication.SignOutCallback {
                    override fun onSignOut() { Log.d("CloudStorageViewModel", "OneDrive signed out") }
                    override fun onError(exception: MsalException) { Log.e("CloudStorageViewModel", "OneDrive sign out error", exception) }
                })
            }
            logout()
        }
    }

    private fun setupDefaultFolder() {
        val root = getRootName()
        setupFolderStructure(root, getSubPaths())
    }

    fun setupFolderStructure(rootName: String, subPaths: List<String>) {
        viewModelScope.launch {
            setupMutex.withLock {
                if (cloudProvider.value == CloudPreferences.PROVIDER_NONE) return@withLock

                val provider = withTimeoutOrNull(15000) {
                    activeProvider.first { it != null }
                }

                if (provider != null) {
                    try {
                        provider.createFolder(rootName)
                        for (sub in subPaths) {
                            val subFolder = if (sub.isEmpty()) rootName else "$rootName/$sub"
                            provider.createFolder(subFolder)
                        }
                        updateCloudPath(rootName)
                    } catch (e: Exception) {
                        handleCloudError(e, "folder setup ($rootName)")
                    }
                }
            }
        }
    }

    fun setupFolderByName(folderName: String) {
        viewModelScope.launch {
            setupMutex.withLock {
                if (cloudPath.value == folderName || cloudProvider.value == CloudPreferences.PROVIDER_NONE) return@withLock

                val provider = withTimeoutOrNull(15000) {
                    activeProvider.first { it != null }
                }

                if (provider != null) {
                    try {
                        provider.createFolder(folderName)
                        updateCloudPath(folderName)
                    } catch (e: Exception) {
                        handleCloudError(e, "folder setup ($folderName)")
                    }
                }
            }
        }
    }

    protected open fun handleCloudError(e: Exception, operation: String) {
        Log.e("CloudStorageViewModel", "Error during $operation: ${e.message}", e)
        val message = e.message?.lowercase() ?: ""

        val isTerminalError = message.contains("auth") || message.contains("token") ||
                             message.contains("sign in") || message.contains("unauthorized") ||
                             message.contains("forbidden") || message.contains("msal") ||
                             message.contains("expired") || message.contains("invalid_grant") ||
                             message.contains("interaction_required") || message.contains("401") ||
                             message.contains("403")

        if (isTerminalError) {
            logout()
        }
    }

    fun updateCloudPath(path: String?) {
        cloudPreferences.saveCloudPath(path)
        _cloudPath.value = path
    }

    open fun refreshStorageUsage() {
        val currentProvider = activeProvider.value ?: return
        val root = getRootName()
        if (cloudProvider.value == CloudPreferences.PROVIDER_NONE) return

        viewModelScope.launch {
            if (_isLoadingStorage.value) return@launch
            _isLoadingStorage.value = true
            try {
                val subPaths = getSubPaths()
                val breakdowns = mutableListOf<CloudFolderUsage>()
                var totalBytes = 0L
                var totalFiles = 0
                var accountUsed: Long? = null
                var accountLimit: Long? = null

                coroutineScope {
                    val deferredList = subPaths.map { sub ->
                        async {
                            val folderPath = if (sub.isEmpty()) root else "$root/$sub"
                            var usage = try {
                                currentProvider.getStorageUsage(folderPath)
                            } catch (e: Exception) {
                                Log.w("CloudStorageViewModel", "Error fetching usage for $folderPath: ${e.message}")
                                CloudStorageUsage()
                            }
                            // Universal fallback: if files exist but provider size is 0 (e.g. pending async server aggregation)
                            if (usage.fileCount > 0 && usage.usedBytes == 0L) {
                                try {
                                    val files = currentProvider.listFiles(folderPath)
                                    val actualBytes = files.filter { !it.isFolder }.sumOf { it.size ?: 0L }
                                    if (actualBytes > 0L) {
                                        usage = usage.copy(usedBytes = actualBytes, fileCount = files.count { !it.isFolder })
                                    }
                                } catch (e: Exception) {
                                    Log.w("CloudStorageViewModel", "Fallback listFiles failed for $folderPath: ${e.message}")
                                }
                            }
                            val displayName = when {
                                sub.equals("Log", ignoreCase = true) || sub.equals("Logs", ignoreCase = true) -> "Logs"
                                sub.equals("Replays", ignoreCase = true) || sub.equals("Recordings", ignoreCase = true) -> "Replays"
                                else -> sub
                            }
                            Pair(displayName, usage)
                        }
                    }

                    for (deferred in deferredList) {
                        val (name, usage) = deferred.await()
                        breakdowns.add(CloudFolderUsage(name, usage.usedBytes, usage.fileCount))
                        totalBytes += usage.usedBytes
                        totalFiles += usage.fileCount
                        if (usage.totalAccountUsedBytes != null) accountUsed = usage.totalAccountUsedBytes
                        if (usage.totalAccountLimitBytes != null) accountLimit = usage.totalAccountLimitBytes
                    }
                }

                _storageUsage.value = CloudStorageUsage(
                    usedBytes = totalBytes,
                    fileCount = totalFiles,
                    totalAccountUsedBytes = accountUsed,
                    totalAccountLimitBytes = accountLimit,
                    folderBreakdown = breakdowns
                )
            } catch (e: Exception) {
                Log.w("CloudStorageViewModel", "Failed to refresh storage usage: ${e.message}")
            } finally {
                _isLoadingStorage.value = false
            }
        }
    }

    fun logout() {
        CloudManager.logout()
        cloudPreferences.clearCloudSession()

        _cloudProvider.value = CloudPreferences.PROVIDER_NONE
        _cloudUsername.value = null
        _cloudPath.value = null
        _storageUsage.value = null
        _isLoadingStorage.value = false

        viewModelScope.launch {
            try {
                val msalApp = CloudManager.getMsalApp(getApplication())
                msalApp?.signOut(object : ISingleAccountPublicClientApplication.SignOutCallback {
                    override fun onSignOut() {}
                    override fun onError(exception: MsalException) {}
                })
            } catch (e: Exception) {}
        }
    }
}
