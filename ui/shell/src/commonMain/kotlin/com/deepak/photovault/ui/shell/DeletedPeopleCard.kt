package com.deepak.photovault.ui.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.deepak.photovault.core.household.DeletedPeople
import com.deepak.photovault.core.media.DetailsFormat
import com.deepak.photovault.designsystem.GlassButton
import com.deepak.photovault.designsystem.GlassCard
import com.deepak.photovault.designsystem.GlassDialog
import com.deepak.photovault.designsystem.GlassTextField
import com.deepak.photovault.designsystem.LocalGlassTheme
import com.deepak.photovault.designsystem.SectionHeader
import com.deepak.photovault.designsystem.WarningNote
import com.deepak.photovault.designsystem.hapticClick
import com.deepak.photovault.designsystem.motionSpec
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * Storage > Deleted people (A1, 11 Dec 2026, audit UX-201). A backup deleted when someone left, was removed or closed
 * the family waits here for 30 days. The owner can bring it back, or delete it for good at once after typing DELETE.
 * Only on the owner's phone, and only when there is something here.
 */
@Composable
internal fun DeletedPeopleCard(drive: DriveState) {
    val theme = LocalGlassTheme.current
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    LaunchedEffect(drive.isOwner) { drive.loadDeletedPeople() }
    val entries = drive.deletedPeople.orEmpty()
    var chosen by remember { mutableStateOf<DeletedPeople.Entry?>(null) }
    var typing by remember { mutableStateOf<DeletedPeople.Entry?>(null) }
    var pinFor by remember { mutableStateOf<(() -> Unit)?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    fun asOwner(action: () -> Unit) {
        if (drive.ownerUnlocked) action() else pinFor = action
    }

    AnimatedVisibility(
        visible = drive.isOwner && entries.isNotEmpty(),
        enter = fadeIn(motionSpec()) + expandVertically(motionSpec()),
        exit = fadeOut(motionSpec()) + shrinkVertically(motionSpec()),
    ) {
        GlassCard(Modifier.fillMaxWidth()) {
            SectionHeader("Deleted people")
            Text(
                "Backups deleted when someone left or was removed. Each one stays here for 30 days, then it is deleted for good.",
                color = theme.onGlassSecondary,
                style = MaterialTheme.typography.bodySmall,
            )
            for (e in entries) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClickLabel = "Bring back or delete", onClick = hapticClick {
                            message = null
                            chosen = e
                        })
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(whoseBackup(e), color = theme.onGlass, style = MaterialTheme.typography.bodyLarge)
                        Text(entryNote(e, drive.now()), color = theme.onGlassSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = theme.onGlassSecondary)
                }
            }
            drive.deletingFiles?.let { n ->
                Text("Deleting from the drive… $n files", color = theme.onGlassSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            }
            message?.let { WarningNote(it, Modifier.padding(top = 8.dp)) }
        }
    }

    chosen?.let { e ->
        GlassDialog(
            title = whoseBackup(e),
            onDismiss = { chosen = null },
            buttons = {
                GlassButton("Cancel", onClick = { chosen = null })
                if (e.restorable) GlassButton("Bring back", primary = true, onClick = {
                    chosen = null
                    asOwner {
                        scope.launch {
                            message = drive.restoreDeletedPerson(e)
                            if (message == null) toast("Brought back to the drive.")
                        }
                    }
                })
                GlassButton("Delete now", danger = true, onClick = {
                    chosen = null
                    typing = e
                })
            },
        ) {
            Text(
                if (e.restorable) {
                    "Bring back puts the folder back on the drive as it was, where you can open its photos from a computer (not " +
                        "Private ones). It doesn't add the person back to the family: if they join again, they get a new folder."
                } else {
                    "This backup was part way through being deleted, so it can only be deleted now."
                },
                color = theme.onGlass,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }

    typing?.let { e ->
        var word by remember(e) { mutableStateOf("") }
        var askedWithoutWord by remember(e) { mutableStateOf(false) }
        val ready = word.trim().equals("DELETE", ignoreCase = true)
        GlassDialog(
            title = "Delete for good?",
            onDismiss = { typing = null },
            buttons = {
                GlassButton("Cancel", onClick = { typing = null })
                GlassButton("Delete", danger = true, onClick = {
                    if (!ready) {
                        askedWithoutWord = true
                        return@GlassButton
                    }
                    typing = null
                    asOwner {
                        scope.launch {
                            message = drive.deleteDeletedPersonNow(e)
                            if (message == null) toast("Deleted for good.")
                        }
                    }
                })
            },
        ) {
            Text(
                "${whoseBackup(e)} is deleted from the drive at once and can't come back. Type DELETE to go on.",
                color = theme.onGlass,
                style = MaterialTheme.typography.bodyMedium,
            )
            GlassTextField(word, { word = it }, label = "Type DELETE", modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
            // In the dialog, not a toast: a toast is dimmed behind it and easy to miss (seen on the emulator, 11 Dec).
            if (askedWithoutWord && !ready) WarningNote("Type the word DELETE first.")
        }
    }

    pinFor?.let { action ->
        PinDialog(drive, onDismiss = { pinFor = null }, onUnlocked = {
            pinFor = null
            action()
        })
    }
}

private fun whoseBackup(e: DeletedPeople.Entry): String =
    e.name?.takeIf { it.isNotBlank() }?.let { "$it's backup" } ?: "Backup of ${e.userId}"

private fun entryNote(e: DeletedPeople.Entry, now: Long): String {
    val day = 24L * 60 * 60 * 1000
    val t = Instant.fromEpochMilliseconds(e.deletedAtMillis).toLocalDateTime(TimeZone.currentSystemDefault())
    val month = t.month.name.lowercase().replaceFirstChar { it.uppercase() }.take(3)
    val left = (DeletedPeople.KEEP_DAYS - (now - e.deletedAtMillis) / day).coerceIn(0L, DeletedPeople.KEEP_DAYS.toLong())
    val parts = listOfNotNull(
        "Deleted ${t.dayOfMonth} $month",
        e.bytes?.let { DetailsFormat.size(it) },
        when {
            !e.restorable -> "Part way through being deleted"
            // One put here by hand, without its own note, is never deleted by itself: only the owner can.
            !e.hasNote -> "Kept until you delete it"
            left <= 1 -> "Deleted for good in a day"
            else -> "$left days left"
        },
    )
    return parts.joinToString(" · ")
}
