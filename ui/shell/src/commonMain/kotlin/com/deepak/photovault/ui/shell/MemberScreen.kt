package com.deepak.photovault.ui.shell

import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.deepak.photovault.core.household.Member
import com.deepak.photovault.core.media.DetailsFormat
import com.deepak.photovault.designsystem.GlassButton
import com.deepak.photovault.designsystem.GlassCard
import com.deepak.photovault.designsystem.GlassDialog
import com.deepak.photovault.designsystem.GlassIconButton
import com.deepak.photovault.designsystem.GlassProgressBar
import com.deepak.photovault.designsystem.LocalGlassTheme
import com.deepak.photovault.designsystem.SectionHeader
import com.deepak.photovault.designsystem.WarningNote
import kotlinx.coroutines.launch

/**
 * One family member (24 Oct): a big picture (tap it to add, change or remove it), their space as a full bar with
 * "used of total, left" beside it, and their phones. The owner sees everyone's space and can change it, remove
 * phones or remove the person; everyone else sees their own space only.
 */
@Composable
fun MemberScreen(
    userId: String,
    state: ShellState,
    drive: DriveState,
    actions: MediaActions,
    /** This person's backup that is only on the drive, or null when the drive's list isn't read yet (A1, 11 Dec 2026). */
    onlyOnDrive: () -> DriveOnlyCount? = { null },
) {
    val theme = LocalGlassTheme.current
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val joined = drive.joined
    val member = joined?.household?.member(userId)
    if (joined == null || member == null) {
        GlassListScreen(title = "Family member", subtitle = null, onBack = { state.back() }) {
            item { Text("This person is no longer in the family.", color = theme.onGlassSecondary, modifier = Modifier.cardWidth()) }
        }
        return
    }
    val isMe = member.userId == joined.me.userId
    val isOwnerMember = member.userId == joined.household.ownerUserId
    val canSeeSpace = drive.isOwner || isMe
    var message by remember { mutableStateOf<String?>(null) }
    var pictureMenu by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<PickedImage?>(null) }
    var pinFor by remember { mutableStateOf<(() -> Unit)?>(null) }
    var limitOpen by remember { mutableStateOf(false) }
    var askSpace by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    var confirmLeave by remember { mutableStateOf(false) }
    var confirmDeleteFamily by remember { mutableStateOf(false) }
    // Not counted yet (a new member): count now instead of showing "Counting..." until the next hourly check (10 Nov).
    LaunchedEffect(member.userId) { if (drive.usage[member.userId]?.usedBytes == null) drive.refreshUsage(force = true) }
    var removePhone by remember { mutableStateOf<Pair<String, String>?>(null) }
    // Family roles (16 Nov): the choice shows at once and stays until the drive has it.
    var pendingRole by remember { mutableStateOf<com.deepak.photovault.core.household.MemberRole?>(null) }
    LaunchedEffect(member.role) { if (pendingRole == member.role) pendingRole = null }
    fun asOwner(action: () -> Unit) {
        if (drive.ownerUnlocked) action() else pinFor = action
    }
    // A1 (11 Dec 2026): after leaving, removing someone or closing the family this page has nothing left to show, so a
    // problem (a backup that couldn't move) is said on the way out instead of being lost with the page.
    fun finish(error: String?, done: String? = null) {
        when {
            error == null -> {
                done?.let(toast)
                state.back()
            }
            drive.joined?.household?.member(userId) == null -> {
                toast(error)
                state.back()
            }
            else -> message = error
        }
    }
    // Whose picture changes (24 Oct): your own, everyone's view of you; the owner, everyone's view of anyone
    // (with the PIN); anyone else, a private picture only they see.
    val sharedChange = drive.canChangePhoto(member.userId)
    fun forPicture(action: () -> Unit) = if (isMe || !sharedChange) action() else asOwner(action)

    GlassListScreen(title = member.name, subtitle = if (isOwnerMember) "Owner" else null, onBack = { state.back() }) {
        item {
            Column(Modifier.cardWidth().padding(top = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box {
                    Avatar(
                        member, drive, size = 132.dp,
                        modifier = Modifier.clickable(onClickLabel = "Picture options", onClick = com.deepak.photovault.designsystem.hapticClick { forPicture { pictureMenu = true } }),
                    )
                    if (true) {
                        Box(
                            Modifier.align(Alignment.BottomEnd).size(36.dp).clip(CircleShape).background(theme.onGlass),
                            contentAlignment = Alignment.Center,
                        ) { Icon(Icons.Rounded.PhotoCamera, contentDescription = null, tint = theme.glassFallback.copy(alpha = 1f), modifier = Modifier.size(20.dp)) }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(member.name, color = theme.onGlass, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    listOfNotNull(if (isMe) "You" else null, if (isOwnerMember) "Owner" else null, "${member.devices.size} ${if (member.devices.size == 1) "phone" else "phones"}").joinToString(" · "),
                    color = theme.onGlassSecondary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        message?.let { item { WarningNote(it, Modifier.cardWidth()) } }
        if (canSeeSpace) {
            item {
                GlassCard(Modifier.cardWidth()) {
                    SectionHeader("Space")
                    val usage = drive.usage[member.userId]
                    val limit = usage?.limitBytes ?: (member.limitGb * DriveState.GB)
                    val used = usage?.usedBytes
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SpaceBar(usage, member, Modifier.weight(1f))
                        Spacer(Modifier.width(12.dp))
                        if (used == null) com.deepak.photovault.designsystem.SkeletonLine(96.dp, 14.dp, label = "Counting the space") else Text(
                            "${DetailsFormat.size(used)} of ${member.limitGb} GB",
                            color = theme.onGlass,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    if (used != null) {
                        Text(
                            "${DetailsFormat.size((limit - used).coerceAtLeast(0))} left",
                            color = theme.onGlassSecondary,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    if (drive.isOwner) {
                        GlassButton("Change space", icon = Icons.Rounded.Storage, modifier = Modifier.padding(top = 10.dp), onClick = { asOwner { limitOpen = true } })
                    }
                    // Not the owner, on your own page: ask the owner for more (24 Oct).
                    if (isMe && !drive.isOwner) {
                        val asked = drive.mySpaceRequest
                        when {
                            asked != null -> {
                                Text("Asked the owner for ${asked.wantGb} GB in total. Waiting for an answer.", color = theme.onGlassSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                                GlassButton("Cancel request", modifier = Modifier.padding(top = 6.dp), onClick = { scope.launch { message = drive.cancelSpaceRequest() } })
                            }
                            else -> {
                                if (drive.mySpaceDeclined) Text("The owner said no to your last request.", color = theme.onGlassSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                                GlassButton("Ask for more space", icon = Icons.Rounded.Storage, modifier = Modifier.padding(top = 10.dp), onClick = { askSpace = true })
                            }
                        }
                        GlassButton("Leave family", icon = Icons.AutoMirrored.Rounded.Logout, modifier = Modifier.padding(top = 10.dp), onClick = { confirmLeave = true })
                    }
                    // The owner alone in the family can close it (10 Nov), keeping or deleting their backup.
                    if (isMe && drive.isOwner && (drive.joined?.household?.members?.size ?: 0) <= 1) {
                        GlassButton("Delete family", icon = Icons.AutoMirrored.Rounded.Logout, modifier = Modifier.padding(top = 10.dp), onClick = { confirmDeleteFamily = true })
                    }
                    drive.deletingFiles?.let { n ->
                        Text("Deleting from the drive… $n files", color = theme.onGlassSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
        // Family roles (16 Nov): what this person can do in the Family Album. The owner chooses; the person sees it.
        if (!isOwnerMember && (drive.isOwner || isMe)) {
            item {
                GlassCard(Modifier.cardWidth()) {
                    SectionHeader("Family Album")
                    val role = pendingRole ?: member.role
                    val viewOnly = role == com.deepak.photovault.core.household.MemberRole.VIEW_ONLY
                    if (drive.isOwner) {
                        com.deepak.photovault.designsystem.GlassSegmented(
                            listOf("Can add photos", "View only"),
                            if (viewOnly) 1 else 0,
                            { i ->
                                val next = if (i == 1) com.deepak.photovault.core.household.MemberRole.VIEW_ONLY else com.deepak.photovault.core.household.MemberRole.CAN_ADD
                                if (next != role) asOwner {
                                    pendingRole = next
                                    scope.launch {
                                        message = drive.setRole(member.userId, next)
                                        if (message != null) pendingRole = null
                                        else toast(if (next == com.deepak.photovault.core.household.MemberRole.VIEW_ONLY) "${member.name} can now only look at the Family Album." else "${member.name} can add photos to the Family Album.")
                                    }
                                }
                            },
                            Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 6.dp),
                        )
                    }
                    Text(
                        when {
                            isMe && viewOnly -> "You can see the Family Album. The owner has set you to View only, so you can't add photos to it."
                            isMe -> "You can add your own photos to the Family Album."
                            viewOnly -> "${member.name} sees the Family Album but can't add photos. Photos they added before stay, and they can still take those out."
                            else -> "${member.name} sees the Family Album and can add their own photos to it."
                        },
                        color = theme.onGlassSecondary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        item {
            // Each phone with its last backup (moved here from Settings > Backup, 24 Oct).
            var last by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
            LaunchedEffect(member.userId, canSeeSpace) { if (canSeeSpace) last = drive.lastBackups(member.userId) }
            GlassCard(Modifier.cardWidth()) {
                SectionHeader("Phones")
                member.devices.forEach { d ->
                    Row(Modifier.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.PhoneAndroid, contentDescription = null, tint = theme.onGlassSecondary, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
                            Text(
                                d.name + if (d.deviceId == drive.deviceId) " (this phone)" else "",
                                color = theme.onGlass,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (canSeeSpace) {
                                Text(
                                    last[d.deviceId]?.let { "Last backup ${whenText(it, drive.now())}" } ?: "No backups yet",
                                    color = theme.onGlassSecondary,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        if (drive.isOwner && d.deviceId != drive.deviceId) {
                            GlassIconButton(Icons.Rounded.Close, "Remove ${d.name}", onClick = { asOwner { removePhone = d.deviceId to d.name } })
                        }
                    }
                    // 18 Nov: with more than one device, the owner decides which may delete the others' backups.
                    if (member.devices.size > 1) {
                        if (drive.isOwner) {
                            com.deepak.photovault.designsystem.GlassSwitchRow(
                                "May delete backups from other devices",
                                !d.viewOnly,
                                { on -> asOwner { scope.launch { message = drive.setDeviceViewOnly(d.deviceId, !on) } } },
                                description = if (d.viewOnly) "View only: it sees all of ${member.name}'s backups and deletes only its own." else null,
                            )
                        } else if (d.viewOnly) {
                            Text(
                                "View only: sees all your backups, deletes only its own",
                                color = theme.onGlassSecondary,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(start = 32.dp, bottom = 6.dp),
                            )
                        }
                    }
                }
            }
        }
        if (isMe) {
            item {
                // Your own backups on the drive: see, sort, save back or delete them (24 Oct).
                GlassButton(
                    "Manage my backup",
                    icon = Icons.Rounded.Storage,
                    modifier = Modifier.cardWidth(),
                    onClick = { state.open(Overlay.Settings(SettingsPage.STORAGE, startOnDrive = true)) },
                )
            }
        }
        if (drive.isOwner && !isOwnerMember) {
            item {
                GlassButton("Remove from family", icon = Icons.Rounded.PersonRemove, modifier = Modifier.cardWidth(), onClick = { asOwner { confirmRemove = true } })
            }
        }
    }

    if (pictureMenu) {
        val privateOnly = !sharedChange
        PictureOptions(
            member = member,
            privateOnly = privateOnly,
            hasPicture = if (privateOnly) member.userId in drive.privatePhotos else member.photo != null,
            onDismiss = { pictureMenu = false },
            onChoose = {
                pictureMenu = false
                actions.pickProfilePhoto { image -> picked = image }
            },
            onRemove = {
                pictureMenu = false
                scope.launch { message = if (privateOnly) drive.clearPrivatePhoto(member.userId) else drive.clearPhoto(member.userId) }
            },
        )
    }
    picked?.let { image ->
        PhotoCropDialog(
            image = image,
            onDismiss = { picked = null },
            onSave = { left, top, side ->
                picked = null
                actions.cropProfilePhoto(image, left, top, side) { jpeg ->
                    scope.launch { message = if (sharedChange) drive.setPhoto(member.userId, jpeg) else drive.setPrivatePhoto(member.userId, jpeg) }
                }
            },
        )
    }
    pinFor?.let { action ->
        PinDialog(drive, onDismiss = { pinFor = null }, onUnlocked = {
            pinFor = null
            action()
        })
    }
    if (askSpace) {
        AskSpaceDialog(member, onDismiss = { askSpace = false }) { gb, note ->
            askSpace = false
            scope.launch { message = drive.askForSpace(gb, note) ?: "Sent to the owner." }
        }
    }
    if (limitOpen) {
        LimitDialog(member, onDismiss = { limitOpen = false }) { gb ->
            // Closes at once; the drive is updated in the background (23 Oct: the dialog hung while it saved).
            limitOpen = false
            scope.launch { message = drive.setLimit(member.userId, gb); if (message == null) toast("Space set to $gb GB.") }
        }
    }
    if (confirmLeave) {
        // 10 Nov: everyone who leaves chooses what happens to their backup on the drive. A1 (11 Dec 2026): what is only
        // on the drive is said first, keeping the backup is the main choice, and a deleted one waits 30 days.
        val only = remember { onlyOnDrive() }
        GlassDialog(
            title = "Leave the family?",
            onDismiss = { confirmLeave = false },
            buttons = {
                GlassButton("Cancel", onClick = { confirmLeave = false })
                GlassButton("Leave, keep backup", primary = true, onClick = {
                    confirmLeave = false
                    scope.launch { finish(drive.leaveFamily(deleteBackup = false)) }
                })
                // A view-only device (18 Nov) can't delete the backups the person's other devices made.
                if (!drive.viewOnlyHere) GlassButton("Leave and delete backup", danger = true, onClick = {
                    confirmLeave = false
                    scope.launch { finish(drive.leaveFamily(deleteBackup = true)) }
                })
            },
        ) {
            Text(
                "Your phones stop backing up to the family drive and you no longer see the Family Album. You can ask to join again later.",
                color = theme.onGlass,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (!drive.viewOnlyHere) OnlyOnDriveNote(only)
            Text(
                "Keep backup: your photos stay on the drive, where the owner can open them from a computer (not Private ones). " +
                    "Delete backup: your whole backup, " +
                    "with your Secured folder's copy and its recovery file, moves to Deleted people on the drive. The owner can bring it " +
                    "back for 30 days; then it is deleted for good. The photos on your phone stay.",
                color = theme.onGlassSecondary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
    if (confirmDeleteFamily) {
        val only = remember { onlyOnDrive() }
        GlassDialog(
            title = "Delete the family?",
            onDismiss = { confirmDeleteFamily = false },
            buttons = {
                GlassButton("Cancel", onClick = { confirmDeleteFamily = false })
                GlassButton("Delete, keep backup", primary = true, onClick = {
                    confirmDeleteFamily = false
                    asOwner { scope.launch { finish(drive.deleteFamily(deleteBackup = false)) } }
                })
                GlassButton("Delete with backup", danger = true, onClick = {
                    confirmDeleteFamily = false
                    asOwner { scope.launch { finish(drive.deleteFamily(deleteBackup = true)) } }
                })
            },
        ) {
            Text(
                "You're the only one in it. The family's settings, invites and requests are deleted from the drive, and this phone stops backing up. You can start a new family on the drive later.",
                color = theme.onGlass,
                style = MaterialTheme.typography.bodyMedium,
            )
            OnlyOnDriveNote(only)
            Text(
                "Keep backup: your photos stay in the drive's Pixallery folder. Delete with backup: your whole backup, with your " +
                    "Secured folder's copy and its recovery file, moves to the drive's deleted-people folder. If you start a family on " +
                    "this drive again within 30 days, you can bring it back from Storage. The photos on your phone stay.",
                color = theme.onGlassSecondary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
    if (confirmRemove) {
        // 16 Nov: removing someone properly, with the same choice about their backup as leaving.
        fun remove(deleteBackup: Boolean) {
            confirmRemove = false
            scope.launch { finish(drive.removeMember(member.userId, deleteBackup), done = "Removed from the family.") }
        }
        GlassDialog(
            title = "Remove ${member.name}?",
            onDismiss = { confirmRemove = false },
            buttons = {
                GlassButton("Cancel", onClick = { confirmRemove = false })
                // A1 (11 Dec 2026): keeping their backup is the main choice.
                GlassButton("Remove, keep backup", primary = true, onClick = { remove(false) })
                GlassButton("Remove and delete backup", danger = true, onClick = { remove(true) })
            },
        ) {
            Text(
                "${member.name}'s phones stop backing up, forget the drive's details and no longer see the Family Album. " +
                    "Photos they added to the Family Album leave it. Spare keys others left for them are deleted, so they can't open anyone's Private photos.",
                color = theme.onGlass,
                style = MaterialTheme.typography.bodyMedium,
            )
            // A1: this phone can't see theirs, so it can't count what is only on the drive; it says so instead.
            val used = drive.usage[member.userId]?.usedBytes
            Text(
                "Their backup${used?.let { " (${com.deepak.photovault.core.media.DetailsFormat.size(it)})" }.orEmpty()} may hold the only copies of some of their photos and videos.",
                color = theme.onGlass,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                "Keep backup: their photos stay on the drive, where you can open them from a computer (not Private ones). " +
                    "Delete backup: their whole backup, with " +
                    "their Secured folder's copy and its recovery file, moves to Deleted people. You can bring it back from Storage " +
                    "for 30 days; then it is deleted for good.",
                color = theme.onGlassSecondary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                "To be completely sure, you can also change the drive's own password later. Everyone else then enters the new one once.",
                color = theme.onGlassSecondary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
    removePhone?.let { (id, name) ->
        ConfirmDialog(
            title = "Remove $name?",
            body = "This phone stops backing up and forgets the drive's details the next time it opens Pixallery. Photos already backed up are kept.",
            confirm = "Remove",
            onDismiss = { removePhone = null },
        ) {
            scope.launch {
                message = drive.removeDevice(id)
                removePhone = null
            }
        }
    }
}

/** Add (no picture yet) or change and remove: full-width buttons, one under another, so nothing wraps. */
@Composable
private fun PictureOptions(member: Member, privateOnly: Boolean, hasPicture: Boolean, onDismiss: () -> Unit, onChoose: () -> Unit, onRemove: () -> Unit) {
    val theme = LocalGlassTheme.current
    GlassDialog(
        title = "${member.name}'s picture",
        onDismiss = onDismiss,
        buttons = { GlassButton("Cancel", onClick = onDismiss) },
    ) {
        Text(
            if (privateOnly) "Only you will see this picture. Without one, you see the family's picture." else "Shown to everyone in the family.",
            color = theme.onGlassSecondary,
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(4.dp))
        if (!hasPicture) {
            GlassButton("Add picture", primary = true, onClick = onChoose, modifier = Modifier.fillMaxWidth())
        } else {
            GlassButton("Change picture", primary = true, onClick = onChoose, modifier = Modifier.fillMaxWidth())
            GlassButton("Remove picture", onClick = onRemove, modifier = Modifier.fillMaxWidth())
        }
    }
}

/**
 * Position the picked photo in the circle: pinch to zoom, drag to move (24 Oct). Saves the square inside the circle.
 */
@Composable
private fun PhotoCropDialog(image: PickedImage, onDismiss: () -> Unit, onSave: (Int, Int, Int) -> Unit) {
    val theme = LocalGlassTheme.current
    var box by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val w = image.width.toFloat()
    val h = image.height.toFloat()
    fun crop(): Triple<Int, Int, Int>? = ProfileCrop.square(w, h, box.width.toFloat(), scale, offset)?.let { (l, t, s) ->
        Triple(l.toInt(), t.toInt(), s.toInt())
    }
    GlassDialog(
        title = "Move and zoom",
        onDismiss = onDismiss,
        buttons = {
            GlassButton("Cancel", onClick = onDismiss)
            GlassButton("Save", primary = true, onClick = { crop()?.let { (l, t, s) -> onSave(l, t, s) } })
        },
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(280.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(260.dp)
                    .clip(CircleShape)
                    .background(theme.onGlass.copy(alpha = 0.08f))
                    .border(2.dp, theme.accent, CircleShape)
                    .onSizeChanged { box = it }
                    .pointerInput(image) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val nextScale = (scale * zoom).coerceIn(1f, ProfileCrop.MAX_ZOOM)
                            scale = nextScale
                            offset = ProfileCrop.clamp(offset + pan, w, h, box.width.toFloat(), nextScale)
                        }
                    },
            ) {
                AsyncImage(
                    model = image.jpeg,
                    contentDescription = "Picked photo",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )
            }
        }
        Text(
            "Pinch to zoom, drag to move.",
            color = theme.onGlassSecondary,
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** The maths behind [PhotoCropDialog], kept pure so it is tested. */
object ProfileCrop {
    const val MAX_ZOOM = 5f

    /** Keeps the photo covering the whole circle: it can't be dragged so far that an edge shows. */
    fun clamp(offset: Offset, w: Float, h: Float, box: Float, scale: Float): Offset {
        if (box <= 0f || w <= 0f || h <= 0f) return Offset.Zero
        val k = box / minOf(w, h) * scale
        val maxX = ((w * k - box) / 2f).coerceAtLeast(0f)
        val maxY = ((h * k - box) / 2f).coerceAtLeast(0f)
        return Offset(offset.x.coerceIn(-maxX, maxX), offset.y.coerceIn(-maxY, maxY))
    }

    /** The square of the photo (left, top, side, in its pixels) that shows inside the circle. */
    fun square(w: Float, h: Float, box: Float, scale: Float, offset: Offset): Triple<Float, Float, Float>? {
        if (box <= 0f || w <= 0f || h <= 0f) return null
        val k = box / minOf(w, h) * scale
        val side = box / k
        val cx = w / 2f - offset.x / k
        val cy = h / 2f - offset.y / k
        val left = (cx - side / 2f).coerceIn(0f, w - side)
        val top = (cy - side / 2f).coerceIn(0f, h - side)
        return Triple(left, top, side)
    }
}

/** Ask the owner for more space: how much in total, and an optional note (24 Oct). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AskSpaceDialog(member: com.deepak.photovault.core.household.Member, onDismiss: () -> Unit, onSend: (Int, String) -> Unit) {
    val theme = LocalGlassTheme.current
    // Extra space on top of what they have now (25 Oct): the request still carries the new total.
    val options = listOf(25, 50, 100, 200, 1000)
    var extra by remember { mutableStateOf(options.first()) }
    var note by remember { mutableStateOf("") }
    com.deepak.photovault.designsystem.GlassDialog(
        title = "Ask for more space",
        onDismiss = onDismiss,
        buttons = {
            GlassButton("Cancel", onClick = onDismiss)
            GlassButton("Send", primary = true, onClick = { onSend(member.limitGb + extra, note) })
        },
    ) {
        Text("You have ${member.limitGb} GB. How much more would you like? It is added on top of that, if the owner agrees.", color = theme.onGlassSecondary, style = MaterialTheme.typography.bodyMedium)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
            options.forEach { option ->
                com.deepak.photovault.designsystem.GlassChip("+" + (if (option >= 1000) "${option / 1000} TB" else "$option GB"), selected = extra == option, onClick = { extra = option })
            }
        }
        Text("New total: ${member.limitGb + extra} GB", color = theme.onGlass, style = MaterialTheme.typography.bodyMedium)
        com.deepak.photovault.designsystem.GlassTextField(note, { note = it.take(300) }, "Note (optional)", placeholder = "Holiday videos")
    }
}

/**
 * What is only on the drive, said before a whole backup is deleted (A1, 11 Dec 2026, audit UX-201). With no count (the
 * drive's list isn't read yet) it can only say "may".
 */
@Composable
private fun OnlyOnDriveNote(count: DriveOnlyCount?) {
    val theme = LocalGlassTheme.current
    val keep = "Before you delete your backup, keep the ones you want with Backup > Restore to this phone."
    val text = when {
        count == null -> "Some of your photos and videos may be only on the drive. $keep"
        count.items == 0 -> "Every photo and video in your backup is also on this phone."
        else -> {
            val size = com.deepak.photovault.core.media.DetailsFormat.size(count.bytes)
            val what = if (count.items == 1) "1 photo or video ($size) is" else
                "${com.deepak.photovault.core.media.LibraryCounts.grouped(count.items)} photos and videos ($size) are"
            "$what only on the drive, not on this phone. $keep"
        }
    }
    Text(text, color = theme.onGlass, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
}
