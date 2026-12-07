// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.share

import android.content.ClipData
import android.content.Intent
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.heartline.logging.HLog
import com.heartline.phone.R
import com.heartline.phone.data.ProfileRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.phone.share.AiShare
import com.heartline.phone.share.AiTarget
import com.heartline.phone.share.FileNames
import com.heartline.phone.share.ResultSummary
import com.heartline.phone.ui.theme.HeartlineTheme
import com.heartline.shared.profile.UserProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.androidx.compose.koinViewModel
import java.io.File

/** One file a screen can produce, built on demand under the chosen name. */
data class ShareFormat(
    val extension: String,
    val mime: String,
    @param:StringRes val label: Int,
    /** Writes the file; [name] is the name to print (the user's Settings choice) or null. */
    val build: suspend (fileName: String, name: String?, profile: UserProfile?) -> File,
)

/** What one screen can share: files in one or more formats (optional) and a text summary. */
data class ShareRequest(
    /** "ECG", "BloodPressure"… used in the default file name. */
    val kind: String,
    val formats: List<ShareFormat> = emptyList(),
    /** The summary for AI apps: prompt + values; name included only when allowed. */
    val text: (prompt: String, person: String?) -> String,
    /** Offer AI apps (not for raw data exports). */
    val allowAi: Boolean = true,
)

class ShareViewModel(private val settings: SettingsRepository, profiles: ProfileRepository) : ViewModel() {
    val sharing: StateFlow<SettingsRepository.SharingPrefs> = settings.sharing.stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.SharingPrefs())
    val profile: StateFlow<UserProfile?> = profiles.profile.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun consent() = viewModelScope.launch { settings.setAiConsent() }

    suspend fun prefs() = settings.sharing.first()
}

/**
 * Hosts the share sheet for a screen. Call the returned function to open it for a request.
 * Handles: file name → build → save (system "create document") or share; AI apps (first-time
 * consent, text + attachment when the app takes it).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun rememberShareSheet(vm: ShareViewModel = koinViewModel()): (ShareRequest) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val profile by vm.profile.collectAsStateWithLifecycle()
    val prefs by vm.sharing.collectAsStateWithLifecycle()
    var request by remember { mutableStateOf<ShareRequest?>(null) }
    var targets by remember { mutableStateOf(emptyList<AiTarget>()) }
    var pendingAi by remember { mutableStateOf<Pair<AiTarget, Boolean>?>(null) }
    var pendingSavePath by rememberSaveable { mutableStateOf<String?>(null) }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val file = pendingSavePath?.let(::File)
        pendingSavePath = null
        if (uri != null && file != null) {
            scope.launch {
                val ok = runCatching {
                    withContext(Dispatchers.IO) {
                        try {
                            val out = context.contentResolver.openOutputStream(uri)
                                ?: error("Unable to open output stream for $uri")
                            out.use { stream -> file.inputStream().use { it.copyTo(stream) } }
                        } finally {
                            file.delete()
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    HLog.w("Heartline/Share", "save failed", err)
                }.isSuccess
                Toast.makeText(context, if (ok) R.string.share_saved else R.string.share_failed, Toast.LENGTH_SHORT).show()
            }
        } else if (file != null) {
            scope.launch(Dispatchers.IO) { file.delete() }
        }
    }

    val name = profile?.reportName(prefs.reportName)

    fun fileName(req: ShareRequest, format: ShareFormat, typed: String) =
        FileNames.sanitize(typed, format.extension, FileNames.default(req.kind, null, java.time.LocalDateTime.now()))

    suspend fun build(req: ShareRequest, format: ShareFormat, typed: String) =
        withContext(Dispatchers.IO) { format.build(fileName(req, format, typed), name, profile) }

    fun sendToAi(req: ShareRequest, target: AiTarget, includeName: Boolean) = scope.launch {
        var built: File? = null
        runCatching {
            val p = vm.prefs()
            val person = name.takeIf { includeName }
            val text = req.text(ResultSummary.prompt(context.resources, p.prompt), person)
            // The report goes along when the app takes it: PDF first, else the image.
            val format = if (p.attachPdf) req.formats.firstOrNull { target.accepts(it.mime) } else null
            val file = format?.let {
                withContext(Dispatchers.IO) { it.build(fileName(req, it, defaultName(req, person)), person, profile) }
            }
            built = file
            context.startActivity(AiShare.intent(context, target, text, file, format?.mime))
            request = null
        }.onFailure { err ->
            if (err is CancellationException) throw err
            withContext(Dispatchers.IO) { built?.delete() }
            HLog.w("Heartline/Share", "AI share failed", err)
            Toast.makeText(context, R.string.share_failed, Toast.LENGTH_SHORT).show()
        }
    }

    request?.let { req ->
        val formats = req.formats
        ModalBottomSheet(onDismissRequest = { request = null }, containerColor = HeartlineTheme.colors.surface) {
            ShareSheetContent(
                defaultName = if (formats.isNotEmpty()) defaultName(req, name) else null,
                aiTargets = targets,
                formats = formats.map { FormatOption(context.getString(it.label), it.extension) },
                showAi = req.allowAi,
                includeNameDefault = name != null,
                onSave = { typed, i ->
                    scope.launch {
                        runCatching {
                            val file = build(req, formats[i], typed)
                            pendingSavePath = file.path
                            runCatching { save.launch(file.name) }
                                .onFailure { err ->
                                    pendingSavePath = null
                                    withContext(Dispatchers.IO) { file.delete() }
                                    throw err
                                }
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            HLog.w("Heartline/Share", "export save failed", err)
                            Toast.makeText(context, R.string.share_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onShare = { typed, i ->
                    scope.launch {
                        var built: File? = null
                        runCatching {
                            val format = formats[i]
                            val file = build(req, format, typed)
                            built = file
                            val uri = AiShare.uriFor(context, file)
                            val intent = Intent(Intent.ACTION_SEND)
                                .setType(format.mime)
                                .putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                .apply { clipData = ClipData.newRawUri(file.name, uri) }
                            context.startActivity(Intent.createChooser(intent, context.getString(R.string.share_via)))
                            request = null
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            withContext(Dispatchers.IO) { built?.delete() }
                            HLog.w("Heartline/Share", "export share failed", err)
                            Toast.makeText(context, R.string.share_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onAi = { target, includeName ->
                    if (prefs.consent) sendToAi(req, target, includeName) else pendingAi = target to includeName
                },
            )
        }
    }
    pendingAi?.let { (target, includeName) ->
        AiConsentDialog(
            target.label,
            onConfirm = {
                vm.consent()
                pendingAi = null
                request?.let { sendToAi(it, target, includeName) }
            },
            onDismiss = { pendingAi = null },
        )
    }
    return { req ->
        targets = AiShare.available(context)
        request = req
    }
}

private fun defaultName(req: ShareRequest, name: String?) = FileNames.default(req.kind, name, java.time.LocalDateTime.now())
