package com.simon.harmonichackernews.ui.settings

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.simon.harmonichackernews.network.AiSummaryProviders
import com.simon.harmonichackernews.presentation.WebContentPolicy
import com.simon.harmonichackernews.resources.*
import com.simon.harmonichackernews.settings.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun CloudProfileSettings(repository: AiSummarySettingsRepository, state: AiSummarySettingsSnapshot) {
    var editing by remember { mutableStateOf<CloudProvider?>(null) }
    var adding by remember { mutableStateOf(false) }
    var language by remember { mutableStateOf(false) }
    var translation by remember { mutableStateOf<Boolean?>(null) }
    var selected by remember { mutableStateOf<CloudProvider?>(null) }
    Column {
        state.providers.forEach { profile ->
            val format = if (profile.anthropic) "Anthropic" else "OpenAI"
            SettingRow(profile.name, "$format · ${profile.baseUrl}", Res.drawable.ic_key,
                onClick = { editing = profile })
            SettingsDivider()
        }
        SettingRow("Add provider", icon = Res.drawable.ic_add, onClick = { adding = true })
        SettingsDivider()
        SettingRow("Summaries & Ask", "${state.summaryProvider.name} · ${state.requestModel.ifBlank { "Choose model" }}",
            Res.drawable.ic_hard_drive, onClick = { translation = false })
        SettingsDivider()
        SettingRow("Article translation", "${state.translationProvider.name} · ${state.translationModel.ifBlank { "Choose model" }}",
            Res.drawable.ic_translate, onClick = { translation = true })
        SettingsDivider()
        SettingRow("Translate to", state.targetLanguage.label, Res.drawable.ic_translate, onClick = { language = true })
        SettingsDivider()
        SwitchSettingRow(title = "Translate when opening comments",
            summary = "Send article text to ${state.translationProvider.name} when you pull up comments in the browser. Turn off to translate manually.",
            icon = Res.drawable.ic_auto_awesome, checked = state.autoTranslate, onCheckedChange = repository::setAutoTranslate)
    }
    if (language) SingleChoiceDialog("Translate to", ArticleLanguage.entries.map { it.code to it.label },
        state.targetLanguage.code, onDismiss = { language = false }) { code ->
        repository.setTargetLanguage(ArticleLanguage.entries.first { it.code == code })
        language = false
    }
    translation?.let { translating ->
        val profile = selected ?: state.providers.singleOrNull()
        val dismiss = { translation = null; selected = null }
        if (profile == null) {
            SingleChoiceDialog(if (translating) "Translation provider" else "Summaries & Ask provider",
                state.providers.map { it.id to it.name },
                if (translating) state.translationProvider.id else state.summaryProvider.id,
                onDismiss = dismiss) { id -> selected = state.providers.first { it.id == id } }
        } else AiModelSelectorRoute(dismiss, profile, translating)
    }
    if (adding || editing != null) ProviderEditor(repository, editing, state) { adding = false; editing = null }
}

@Composable
private fun ProviderEditor(
    repository: AiSummarySettingsRepository,
    profile: CloudProvider?,
    state: AiSummarySettingsSnapshot,
    dismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(profile?.name.orEmpty()) }
    var url by remember { mutableStateOf(profile?.baseUrl.orEmpty()) }
    var anthropic by remember { mutableStateOf(profile?.anthropic == true) }
    var key by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun save() {
        if (saving) return
        if (!removing) {
            error = when {
                name.isBlank() -> "Enter a provider name"
                state.providers.any { it != profile && it.name.equals(name.trim(), true) } -> "Choose a unique name"
                WebContentPolicy.validatedHttpUrl(url.trim()) == null -> "Enter an HTTP or HTTPS base URL"
                key.isBlank() && profile?.baseUrl != url.trim() -> "Enter a key for this endpoint"
                else -> null
            }
            if (error != null) return
        }
        saving = true
        scope.launch {
            try {
                val saved = if (removing) repository.removeProvider(checkNotNull(profile))
                    else repository.saveProvider(profile, name.trim(), url.trim(), anthropic, key.trim())
                if (saved) dismiss() else error = "Check your API key and try again"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "Couldn’t securely update this provider"
            } finally {
                saving = false
            }
        }
    }
    SettingsAlertDialog(
        onDismissRequest = { if (!saving) dismiss() },
        title = { SettingsDialogTitle(if (removing) "Remove $name?" else if (profile == null) "Add provider" else "Edit provider") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (removing) Text("This deletes its saved API key.") else {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AiSummaryProviders.PROVIDERS.forEach { preset ->
                            FilterChip(url == preset.baseUrl, onClick = {
                                name = preset.label
                                url = preset.baseUrl
                                anthropic = preset == AiSummaryProviders.ANTHROPIC
                                key = ""
                            }, label = { Text(preset.label) })
                        }
                    }
                    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name") })
                    OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Base URL") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    SegmentedSetting(options = listOf(false to "OpenAI", true to "Anthropic"), selected = anthropic,
                        contentPadding = PaddingValues(0.dp), onSelected = { anthropic = it })
                    OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("API key") }, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        supportingText = { if (profile?.baseUrl == url.trim()) Text("Leave blank to keep a saved key") })
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { SettingsDialogTextButton(onClick = ::save, enabled = !saving) { Text(if (removing) "Remove" else "Save") } },
        dismissButton = { SettingsDialogTextButton(onClick = dismiss, enabled = !saving) { Text("Cancel") } },
        neutralButton = if (!removing && profile != null && profile != state.summaryProvider && profile != state.translationProvider) {
            { SettingsDialogTextButton(onClick = { removing = true }, enabled = !saving) { Text("Remove") } }
        } else null,
    )
}
