package network.zamolxis.app.ui.screens.settings.cards

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.launch
import network.zamolxis.app.R
import network.zamolxis.app.security.AppLockRepository
import network.zamolxis.app.security.PinVerdict
import network.zamolxis.app.security.ScreenSecurity
import network.zamolxis.app.ui.components.CollapsibleSettingsCard
import network.zamolxis.app.ui.components.findActivity
import network.zamolxis.app.ui.screens.settings.dialogs.PinEntryDialog

/**
 * Configures the unlock PIN and the duress PIN.
 *
 * The duress option only appears once an unlock PIN exists, because on its own
 * it would be a PIN that does nothing but destroy data.
 */
@Composable
fun AppLockCard(
    isExpanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    repository: AppLockRepository,
    onConfigurationChanged: () -> Unit,
) {
    // Read through a counter so the card redraws after a dialog writes to the
    // repository — the repository is backed by SharedPreferences, which is not
    // observable on its own.
    var revision by remember { mutableStateOf(0) }
    val configured = remember(revision) { repository.isConfigured }
    val hasDuress = remember(revision) { repository.hasDuressPin }

    var editing by remember { mutableStateOf<PinEditTarget?>(null) }
    var protectedAction by remember { mutableStateOf<ProtectedAction?>(null) }

    protectedAction?.let { action ->
        CurrentUnlockPinDialog(
            repository = repository,
            onVerified = {
                when (action) {
                    ProtectedAction.CHANGE_UNLOCK -> editing = PinEditTarget.UNLOCK
                    ProtectedAction.CHANGE_DURESS -> editing = PinEditTarget.DURESS
                    ProtectedAction.REMOVE_DURESS -> {
                        repository.clearDuressPin()
                        revision++
                        onConfigurationChanged()
                    }
                    ProtectedAction.DISABLE -> {
                        repository.clearAll()
                        revision++
                        onConfigurationChanged()
                    }
                }
                protectedAction = null
            },
            onDismiss = { protectedAction = null },
        )
    }

    editing?.let { target ->
        PinEntryDialog(
            title =
                stringResource(
                    when (target) {
                        PinEditTarget.UNLOCK ->
                            if (configured) R.string.app_lock_change_unlock else R.string.app_lock_set_unlock
                        PinEditTarget.DURESS ->
                            if (hasDuress) R.string.app_lock_change_duress else R.string.app_lock_set_duress
                    },
                ),
            explainer = if (target == PinEditTarget.DURESS) stringResource(R.string.app_lock_duress_explainer) else null,
            warning = if (target == PinEditTarget.DURESS) stringResource(R.string.app_lock_duress_warning) else null,
            onConfirm = { pin ->
                val accepted =
                    when (target) {
                        PinEditTarget.UNLOCK -> repository.setUnlockPin(pin)
                        PinEditTarget.DURESS -> repository.setDuressPin(pin)
                    }
                if (accepted) {
                    revision++
                    editing = null
                    onConfigurationChanged()
                }
                accepted
            },
            onDismiss = { editing = null },
        )
    }

    CollapsibleSettingsCard(
        title = stringResource(R.string.app_lock_settings_title),
        icon = Icons.Default.Lock,
        isExpanded = isExpanded,
        onExpandedChange = onExpandedChange,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ScreenCaptureToggle()

            HorizontalDivider()

            Text(
                text = stringResource(R.string.app_lock_settings_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedButton(
                onClick = {
                    if (configured) {
                        protectedAction = ProtectedAction.CHANGE_UNLOCK
                    } else {
                        editing = PinEditTarget.UNLOCK
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    stringResource(
                        if (configured) R.string.app_lock_change_unlock else R.string.app_lock_set_unlock,
                    ),
                )
            }

            if (configured) {
                HorizontalDivider()

                Text(
                    text = stringResource(R.string.app_lock_duress_explainer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedButton(
                    // Changing it is protected too: replaced quietly, the PIN the
                    // owner would enter under coercion becomes an ordinary wrong
                    // one, and the wipe it exists for never happens.
                    onClick = {
                        protectedAction =
                            if (hasDuress) ProtectedAction.CHANGE_DURESS else null
                        if (!hasDuress) editing = PinEditTarget.DURESS
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        stringResource(
                            if (hasDuress) R.string.app_lock_change_duress else R.string.app_lock_set_duress,
                        ),
                    )
                }

                if (hasDuress) {
                    TextButton(
                        onClick = { protectedAction = ProtectedAction.REMOVE_DURESS },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.app_lock_remove_duress))
                    }
                }

                TextButton(
                    onClick = { protectedAction = ProtectedAction.DISABLE },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.app_lock_disable))
                }
            }
        }
    }
}

/**
 * The screenshot / screen-recording switch.
 *
 * Applies the change to the window it is drawn in, not just to storage. The
 * setting is read once per activity at `onCreate`, so without this the user
 * would flip the switch, see nothing happen, and have to restart the app to
 * find out whether it worked.
 */
@Composable
private fun ScreenCaptureToggle() {
    val context = LocalContext.current
    var blocked by remember { mutableStateOf(ScreenSecurity.isBlocked(context)) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = stringResource(R.string.app_lock_block_screenshots),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = stringResource(R.string.app_lock_block_screenshots_sub),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = blocked,
            onCheckedChange = { enabled ->
                blocked = enabled
                ScreenSecurity.setBlocked(context, enabled)
                // findActivity throws when the composable is previewed outside an
                // Activity; the setting is still stored, so failing quietly here
                // costs nothing but a restart.
                runCatching { ScreenSecurity.apply(context.findActivity().window, enabled) }
            },
        )
    }
}

/** Which of the two PINs a dialog is currently editing. */
enum class PinEditTarget {
    UNLOCK,
    DURESS,
}

/** Destructive or sensitive changes that need the unlock PIN first. */
private enum class ProtectedAction {
    CHANGE_UNLOCK,
    CHANGE_DURESS,
    REMOVE_DURESS,
    DISABLE,
}

/**
 * Asks for the current unlock PIN before a protected settings action.
 *
 * Uses [AppLockRepository.verify] — same constant-time check and lockout ladder
 * as the lock screen. A duress PIN must not unlock settings: [PinVerdict.DURESS]
 * is shown as a wrong entry, with no wipe.
 */
@Composable
private fun CurrentUnlockPinDialog(
    repository: AppLockRepository,
    onVerified: () -> Unit,
    onDismiss: () -> Unit,
) {
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var verifying by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    val incorrectMessage = stringResource(R.string.app_lock_incorrect)
    val pinPrompt = stringResource(R.string.app_lock_confirm_current)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pinPrompt) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { new ->
                        if (new.length <= AppLockRepository.MAX_PIN_LENGTH && new.all { it.isDigit() }) {
                            pin = new
                            error = null
                        }
                    },
                    label = { Text(pinPrompt) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !verifying,
                )
                error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !verifying && pin.length >= AppLockRepository.MIN_PIN_LENGTH,
                onClick = {
                    verifying = true
                    scope.launch {
                        val verdict = repository.verify(pin)
                        when (verdict) {
                            PinVerdict.UNLOCK -> {
                                pin = ""
                                onVerified()
                            }
                            PinVerdict.LOCKED_OUT -> {
                                pin = ""
                                val remaining = repository.lockoutRemainingMs()
                                error =
                                    context.getString(
                                        R.string.app_lock_locked_out,
                                        formatLockoutRemaining(remaining),
                                    )
                            }
                            PinVerdict.DURESS, PinVerdict.WRONG -> {
                                pin = ""
                                error = incorrectMessage
                            }
                        }
                        verifying = false
                    }
                },
            ) {
                Text(stringResource(R.string.app_lock_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !verifying) {
                Text(stringResource(R.string.common_back))
            }
        },
    )
}

private fun formatLockoutRemaining(remainingMs: Long): String {
    val seconds = ((remainingMs + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).coerceAtLeast(0L)
    return String.format(
        Locale.ROOT,
        "%d:%02d",
        seconds / SECONDS_PER_MINUTE,
        seconds % SECONDS_PER_MINUTE,
    )
}

private const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L
