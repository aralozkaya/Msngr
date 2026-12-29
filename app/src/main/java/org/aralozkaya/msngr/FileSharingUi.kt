@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package org.aralozkaya.msngr

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.view.View
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.rounded.DashboardCustomize
import androidx.compose.material3.*
import androidx.compose.material3.carousel.CarouselDefaults
import androidx.compose.material3.carousel.HorizontalUncontainedCarousel
import androidx.compose.material3.carousel.rememberCarouselState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.aralozkaya.msngr.pages.components.MsngrCircularWavyProgressIndicator
import org.aralozkaya.msngr.pages.components.MsngrLinearWavyProgressIndicator
import org.aralozkaya.msngr.data.*
import org.aralozkaya.msngr.protocol.MsnBase64
import org.aralozkaya.msngr.protocol.MsnFileContext
import org.aralozkaya.msngr.pages.components.DestructiveOutlinedButton
import kotlinx.coroutines.flow.distinctUntilChanged
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

private fun Context.sharingRepository() = (applicationContext as MsngrApplication).container.messengerRepository

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun hideKeyboardAndClearFocus(
    view: View,
    focusManager: FocusManager,
    keyboardController: SoftwareKeyboardController?,
    context: Context = view.context,
) {
    val activity = view.context.findActivity() ?: context.findActivity()
    view.findFocus()?.clearFocus()
    activity?.currentFocus?.clearFocus()
    focusManager.clearFocus()
    keyboardController?.hide()
    val window = activity?.window
    if (window != null) {
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
    } else {
        SoftwareKeyboardControllerCompat(view).hide()
    }
}

@Composable
internal fun SharingMenu(
    contactId: String,
    enabled: Boolean,
    photosEnabled: Boolean = enabled,
    filesEnabled: Boolean = enabled,
    activitiesEnabled: Boolean = enabled,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var gamesOpen by rememberSaveable(contactId) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val anyActionEnabled = enabled && (photosEnabled || filesEnabled || activitiesEnabled)
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            try {
                val selected = withContext(Dispatchers.IO) { stageSharedFile(context, uri) }
                val result = context.sharingRepository().sendFile(contactId, selected.first, selected.second)
                error = result.exceptionOrNull()?.message
                if (result.isFailure) selected.first.delete()
            } catch (failure: Exception) { error = failure.message ?: resources.getString(R.string.file_sharing_open_selected_file_failed) }
            finally { busy = false }
        }
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(32)) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            busy = true
            try {
                require(uris.size <= 32) { resources.getNumberSentence(R.string.photo_sharing_limit_before_number, 32, R.string.photo_sharing_limit_after_number) }
                val prepared = withContext(Dispatchers.IO) { prepareSharedPhotos(context, uris) }
                error = context.sharingRepository().sharePhotos(contactId, prepared).exceptionOrNull()?.message
            } catch (failure: Exception) { error = failure.message ?: resources.getString(R.string.photo_sharing_open_selected_failed) }
            finally { busy = false }
        }
    }
    Box {
        if (busy) MsngrCircularWavyProgressIndicator(Modifier.padding(12.dp).size(24.dp))
        else IconButton(onClick = { expanded = true }, enabled = anyActionEnabled) {
            Icon(
                Icons.Rounded.DashboardCustomize,
                contentDescription = stringResource(R.string.chat_share_menu_description),
            )
        }
        DropdownMenuPopup(
            expanded = expanded && anyActionEnabled && !busy,
            onDismissRequest = { expanded = false },
            modifier = Modifier.testTag("sharing_menu"),
        ) {
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(0, 2),
                modifier = Modifier.testTag("sharing_menu_transfers"),
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_share_menu_photos)) },
                    leadingIcon = { Icon(Icons.Default.PhotoLibrary, contentDescription = null) },
                    shape = MenuDefaults.leadingItemShape,
                    enabled = enabled && photosEnabled,
                    modifier = Modifier.testTag("sharing_menu_photos"),
                    onClick = {
                        expanded = false
                        hideKeyboardAndClearFocus(view, focusManager, keyboardController, context)
                        photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_share_menu_files_plural)) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.InsertDriveFile, contentDescription = null) },
                    shape = MenuDefaults.middleItemShape,
                    enabled = enabled && filesEnabled,
                    modifier = Modifier.testTag("sharing_menu_files"),
                    onClick = { expanded = false; files.launch(arrayOf("*/*")) },
                )
            }
            Spacer(Modifier.height(MenuDefaults.GroupSpacing))
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(1, 2),
                modifier = Modifier.testTag("sharing_menu_activities"),
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_share_menu_games)) },
                    leadingIcon = { Icon(Icons.Default.SportsEsports, contentDescription = null) },
                    shape = MenuDefaults.trailingItemShape,
                    enabled = enabled && activitiesEnabled,
                    modifier = Modifier.testTag("sharing_menu_games"),
                    onClick = { expanded = false; gamesOpen = true },
                )
            }
        }
    }
    LaunchedEffect(anyActionEnabled, busy) { if (!anyActionEnabled || busy) expanded = false }
    LaunchedEffect(enabled, activitiesEnabled) { if (!enabled || !activitiesEnabled) gamesOpen = false }
    if (gamesOpen && enabled && activitiesEnabled) {
        GameCatalogDialog(
            contactId = contactId,
            onDismiss = { gamesOpen = false },
        )
    }
    error?.let { message -> AlertDialog(onDismissRequest = { error = null }, title = { Text(stringResource(R.string.file_sharing_error_title)) },
        text = { Text(localizeUserMessage(message)) }, confirmButton = { TextButton(onClick = { error = null }) { Text(stringResource(R.string.common_ok)) } }) }
}

@Composable
internal fun FileTransferMessage(message: ChatMessage,
    onAccept: (suspend () -> Result<Unit>)? = null,
    onCancel: (suspend () -> Result<Unit>)? = null,
) {
    val transfer = message.fileTransfer ?: return
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var error by remember(transfer.id) { mutableStateOf<String?>(null) }
    var saved by remember(transfer.id) { mutableStateOf(false) }
    var busy by remember(transfer.id) { mutableStateOf(false) }
    var destination by rememberSaveable(transfer.id) { mutableStateOf<String?>(null) }
    val saveRevision by context.receivedTransferStorage.revisions.collectAsState()
    val saveState = remember(transfer.id, saveRevision) {
        context.receivedTransferStorage.state(SessionPrefs.preferenceAccount(context), "file:${transfer.id}")
    }
    suspend fun accept() {
        busy = true
        try { error = (onAccept?.invoke() ?: context.sharingRepository().acceptFile(message.contactId, transfer.id)).exceptionOrNull()?.message }
        finally { busy = false }
    }
    suspend fun export(uri: Uri) {
        busy = true
        try {
            withContext(Dispatchers.IO) {
                val file = File(requireNotNull(transfer.localPath))
                file.inputStream().use { input -> requireNotNull(context.contentResolver.openOutputStream(uri)).use { input.copyTo(it) } }
            }
            saved = true
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { error = resources.getString(R.string.file_sharing_save_failed) }
        finally { busy = false }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) scope.launch {
            if (transfer.status == FileTransferStatus.Offered) { destination = uri.toString(); accept() }
            else export(uri)
        }
    }
    LaunchedEffect(transfer.status, destination) {
        if (transfer.status == FileTransferStatus.Complete && destination != null) {
            val target = Uri.parse(destination)
            try { export(target) } finally { destination = null }
        }
    }
    Column(Modifier.widthIn(min = 180.dp).testTag("file_transfer_${transfer.id}"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            FileTransferThumbnail(transfer)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(transfer.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(android.text.format.Formatter.formatFileSize(context, transfer.size), style = MaterialTheme.typography.bodySmall)
            }
        }
        Text(when (transfer.status) {
            FileTransferStatus.Offered -> stringResource(if (transfer.outgoing) R.string.file_sharing_waiting_acceptance else R.string.file_sharing_wants_to_send_you_singular)
            FileTransferStatus.Transferring -> stringResource(
                if (transfer.outgoing) R.string.file_sharing_sending else R.string.file_sharing_receiving,
                android.text.format.Formatter.formatFileSize(context, transfer.transferred),
            )
            FileTransferStatus.Complete -> stringResource(
                if (saved || saveState.uri != null) R.string.file_sharing_saved
                else if (transfer.outgoing) R.string.file_sharing_send_complete
                else R.string.file_sharing_receive_complete,
            )
            FileTransferStatus.Declined -> stringResource(R.string.file_sharing_declined)
            FileTransferStatus.Cancelled -> stringResource(R.string.file_sharing_canceled)
            FileTransferStatus.Failed -> transfer.error?.let { localizeUserMessage(it) } ?: stringResource(R.string.file_sharing_failed)
        }, style = MaterialTheme.typography.bodySmall)
        if (transfer.status == FileTransferStatus.Transferring) MsngrLinearWavyProgressIndicator(
            progress = { if (transfer.size == 0L) 0f else (transfer.transferred.toDouble() / transfer.size).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        else if (busy) MsngrLinearWavyProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(localizeUserMessage(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        saveState.error?.let { Text(localizeUserMessage(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!transfer.outgoing && transfer.status == FileTransferStatus.Offered) Button(shapes = ButtonDefaults.shapes(), enabled = !busy, onClick = {
                scope.launch { accept() }
            }) { Text(stringResource(R.string.common_accept)) }
            if (!transfer.outgoing && transfer.status == FileTransferStatus.Offered)
                OutlinedButton(shapes = ButtonDefaults.shapes(), enabled = !busy, onClick = { save.launch(transfer.name) }) { Text(stringResource(R.string.file_sharing_save_as)) }
            if (transfer.active) DestructiveOutlinedButton(enabled = !busy, onClick = {
                scope.launch { error = (onCancel?.invoke() ?: context.sharingRepository().cancelFile(message.contactId, transfer.id)).exceptionOrNull()?.message }
            }) { Text(stringResource(if (!transfer.outgoing && transfer.status == FileTransferStatus.Offered) R.string.common_decline else R.string.common_cancel)) }
            if (!transfer.outgoing && transfer.status == FileTransferStatus.Complete && transfer.localPath != null)
                Button(shapes = ButtonDefaults.shapes(), enabled = !busy, onClick = { save.launch(transfer.name) }) { Text(stringResource(R.string.file_sharing_save_as)) }
            if (!transfer.outgoing && transfer.status == FileTransferStatus.Complete && transfer.localPath != null)
                OutlinedButton(shapes = ButtonDefaults.shapes(), enabled = !busy, onClick = {
                    try {
                        val uri = FileSharingProvider.uri(context, File(transfer.localPath), transfer.name)
                        context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW)
                            .setDataAndType(uri, FileSharingProvider.mime(transfer.name))
                            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    } catch (_: Exception) { error = resources.getString(R.string.file_sharing_no_open_app_you_singular) }
                }) { Text(stringResource(R.string.common_open)) }
        }
    }
}

@Composable
private fun FileTransferThumbnail(transfer: FileTransfer) {
    val imageFile = FileSharingProvider.mime(transfer.name).startsWith("image/")
    val bitmap by produceState<Bitmap?>(null, transfer.localPath, transfer.name) {
        value = null
        if (imageFile) transfer.localPath?.let { path ->
            value = withContext(Dispatchers.IO) { runCatching { decodeFileTransferThumbnail(path) }.getOrNull() }
        }
    }
    Surface(modifier = Modifier.size(64.dp), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
        Box(contentAlignment = Alignment.Center) {
            if (imageFile && bitmap != null) Image(bitmap!!.asImageBitmap(), contentDescription = null,
                modifier = Modifier.fillMaxSize().testTag("file_thumbnail_${transfer.id}"), contentScale = ContentScale.Fit)
            else Icon(Icons.AutoMirrored.Filled.InsertDriveFile, contentDescription = stringResource(R.string.file_sharing_file_icon_desc_singular),
                modifier = Modifier.size(32.dp).testTag("file_icon_${transfer.id}"))
        }
    }
}

@Composable
internal fun PhotoSharingHost(contactId: String, share: PhotoShare?,
    canAddPhotos: Boolean = true,
    openSheetRequest: Int = 0,
    onAccept: (suspend () -> Result<Unit>)? = null,
    onStop: (suspend () -> Result<Unit>)? = null,
    onSelect: (suspend (String) -> Result<Unit>)? = null,
    onRequestOriginal: (suspend (String) -> Result<Unit>)? = null,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val ongoing = share?.status in listOf(PhotoShareStatus.Invited, PhotoShareStatus.Active)
    var visible by rememberSaveable(contactId, share?.id) {
        mutableStateOf(ongoing)
    }
    var closed by rememberSaveable(contactId, share?.id) { mutableStateOf(!ongoing) }
    LaunchedEffect(openSheetRequest, share?.id) {
        if (openSheetRequest > 0 && share != null) {
            closed = false
            visible = true
        }
    }
    var error by remember(share?.id) { mutableStateOf<String?>(null) }
    var savePhotoId by rememberSaveable(share?.id) { mutableStateOf<String?>(null) }
    var saveRequested by rememberSaveable(share?.id) { mutableStateOf(false) }
    var requestingOriginal by remember(share?.id) { mutableStateOf(false) }
    var savedPhotoId by remember { mutableStateOf<String?>(null) }
    var preparing by remember { mutableStateOf(false) }
    val addPhotos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(32)) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            preparing = true
            try {
                val prepared = withContext(Dispatchers.IO) { prepareSharedPhotos(context, uris) }
                error = context.sharingRepository().sharePhotos(contactId, prepared).exceptionOrNull()?.message
            } catch (failure: Exception) { error = failure.message ?: resources.getString(R.string.photo_sharing_open_selected_failed) }
            finally { preparing = false }
        }
    }
    fun requestSave() {
        val selected = share?.photos?.firstOrNull { it.id == savePhotoId }
        if (selected != null) scope.launch {
            saveRequested = true
            if (selected.originalPath == null) {
                requestingOriginal = true
                try {
                    error = (onRequestOriginal?.invoke(selected.id) ?: context.sharingRepository()
                        .requestPhotoOriginal(contactId, share.id, selected.id)).exceptionOrNull()?.message
                    if (error != null) saveRequested = false
                } finally { requestingOriginal = false }
            }
        }
    }
    val savePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasDefaultTransferStorageAccess(context)) requestSave() else error = resources.getNumberSentence(R.string.transfer_storage_access_photos_before_number, 9, R.string.transfer_storage_access_photos_after_number)
    }
    val requestedOriginal = share?.photos?.firstOrNull { it.id == savePhotoId }
    LaunchedEffect(requestedOriginal?.originalPath, requestedOriginal?.originalError, requestedOriginal?.originalPending, saveRequested, requestingOriginal) {
        if (requestingOriginal) return@LaunchedEffect
        if (requestedOriginal?.originalError != null && !requestedOriginal.originalPending) saveRequested = false
        if (requestedOriginal?.originalPath != null && saveRequested) {
            try {
                context.receivedTransferStorage.savePhoto(SessionPrefs.preferenceAccount(context), share.id, requestedOriginal).getOrThrow()
                savedPhotoId = savePhotoId
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: resources.getString(R.string.photo_sharing_save_failed) }
            finally { saveRequested = false }
        }
    }
    val saveRevision by context.receivedTransferStorage.revisions.collectAsState()
    if (share == null || closed) return
    LaunchedEffect(visible) {
        if (visible) {
            hideKeyboardAndClearFocus(view, focusManager, keyboardController, context)
        }
    }
    val dismiss = {
        visible = false
        if (!ongoing) closed = true
    }
    val stop: () -> Unit = { scope.launch { error = (onStop?.invoke() ?: context.sharingRepository().stopPhotos(contactId, share.id)).exceptionOrNull()?.message } }
    // Keep the FAB composed behind the sheet so Material can animate both directions.
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(stringResource(R.string.photo_sharing_view_photos)) } },
        state = rememberTooltipState(),
    ) {
        FloatingActionButton(
            onClick = {
                hideKeyboardAndClearFocus(view, focusManager, keyboardController, context)
                visible = true
            },
            shape = FloatingActionButtonDefaults.shape,
            modifier = Modifier.animateFloatingActionButton(
                visible = !visible,
                alignment = Alignment.BottomEnd,
            ).then(if (visible) Modifier.clearAndSetSemantics {} else
                Modifier.let { baseModifier ->
                    val fabState = when (share.status) {
                        PhotoShareStatus.Invited -> stringResource(R.string.photo_sharing_invitation_state)
                        PhotoShareStatus.Active -> quantityNumberSentenceResource(
                            count = share.photos.size,
                            oneBeforeRes = R.string.photo_sharing_count_singular_before_number,
                            oneAfterRes = R.string.photo_sharing_count_singular_after_number,
                            otherBeforeRes = R.string.photo_sharing_count_plural_before_number,
                            otherAfterRes = R.string.photo_sharing_count_plural_after_number,
                        )
                        else -> stringResource(R.string.photo_sharing_ended_state)
                    }
                    baseModifier.testTag("reopen_photo_share").semantics {
                        stateDescription = fabState
                    }
                }),
        ) {
            BadgedBox(badge = {
                if (share.photos.isNotEmpty()) Badge { Text(share.photos.size.toString()) }
            }) {
                Icon(Icons.Default.PhotoLibrary, contentDescription = stringResource(R.string.photo_sharing_view_photos))
            }
        }
    }
    if (!visible) return
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        contentWindowInsets = {
            WindowInsets.systemBars.union(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Bottom + WindowInsetsSides.Top)
        },
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 28.dp).testTag("photo_share"),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.chat_share_menu_photos), style = MaterialTheme.typography.headlineSmall)
            when (share.status) {
                PhotoShareStatus.Invited -> {
                    Text(stringResource(if (share.outgoing) R.string.photo_sharing_waiting_peer else R.string.photo_sharing_invited_you_singular))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!share.outgoing) Button(shapes = ButtonDefaults.shapes(), onClick = { scope.launch {
                            error = (onAccept?.invoke() ?: context.sharingRepository().acceptPhotos(contactId, share.id)).exceptionOrNull()?.message
                        } }) { Text(stringResource(R.string.common_accept)) }
                        DestructiveOutlinedButton(onClick = stop) { Text(stringResource(if (share.outgoing) R.string.common_cancel else R.string.common_decline)) }
                    }
                }
                PhotoShareStatus.Stopped -> Text(stringResource(if (share.remoteStopped) R.string.photo_sharing_stopped_remote else R.string.photo_sharing_stopped_local_you_singular))
                PhotoShareStatus.Declined -> Text(stringResource(R.string.photo_sharing_declined))
                PhotoShareStatus.Failed -> Text(share.error?.let { localizeUserMessage(it) } ?: stringResource(R.string.photo_sharing_failed))
                PhotoShareStatus.Active -> Text(stringResource(R.string.photo_sharing_active), style = MaterialTheme.typography.labelMedium)
            }
            error?.let { Text(localizeUserMessage(it), color = MaterialTheme.colorScheme.error) }
            if (share.photos.isNotEmpty()) key(share.id) {
                val selectedIndex = share.photos.indexOfFirst { it.id.equals(share.selectedId, true) }.coerceAtLeast(0)
                val carousel = rememberCarouselState(initialItem = selectedIndex) { share.photos.size }
                val latestShare by rememberUpdatedState(share)
                val latestOnSelect by rememberUpdatedState(onSelect)
                var followingPeer by remember { mutableStateOf(false) }
                LaunchedEffect(share.selectedId, share.photos.map { it.id }) {
                    followingPeer = true
                    try {
                        if (carousel.currentItem != selectedIndex) carousel.animateScrollToItem(selectedIndex)
                    } finally { followingPeer = false }
                }
                LaunchedEffect(carousel) {
                    var didScroll = false
                    snapshotFlow { carousel.isScrollInProgress }.distinctUntilChanged().collect { scrolling ->
                        if (scrolling) didScroll = true
                        else {
                            val current = latestShare
                            val photo = current.photos.getOrNull(carousel.currentItem)
                            if (didScroll && !followingPeer && current.status == PhotoShareStatus.Active &&
                                photo != null && !photo.id.equals(current.selectedId, true)) {
                                error = (latestOnSelect?.invoke(photo.id) ?: context.sharingRepository()
                                    .selectPhoto(contactId, current.id, photo.id)).exceptionOrNull()?.message
                            }
                            didScroll = false
                        }
                    }
                }
                val index = carousel.currentItem.coerceIn(share.photos.indices)
                val selected = share.photos[index]
                val saveState = remember(share.id, selected.id, saveRevision) {
                    context.receivedTransferStorage.state(SessionPrefs.preferenceAccount(context), "photo:${share.id}:${selected.id}")
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    HorizontalUncontainedCarousel(
                        state = carousel,
                        itemWidth = if (share.photos.size == 1) maxWidth else (maxWidth - 32.dp).coerceAtLeast(1.dp),
                        itemSpacing = 8.dp,
                        flingBehavior = CarouselDefaults.singleAdvanceFlingBehavior(carousel),
                        modifier = Modifier.fillMaxWidth().testTag("photo_carousel"),
                    ) { itemIndex ->
                        val photo = share.photos[itemIndex]
                        val bitmap by produceState<Bitmap?>(null, photo.localPath) {
                            value = withContext(Dispatchers.IO) { photo.localPath?.let(::decodeSharedPreview) }
                        }
                        Box(Modifier.fillMaxWidth().height(320.dp).maskClip(MaterialTheme.shapes.extraLarge)
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .clickable { scope.launch { carousel.animateScrollToItem(itemIndex) } }
                            .semantics { this.selected = itemIndex == index }
                            .testTag("photo_carousel_item_${photo.id}"), contentAlignment = Alignment.Center) {
                            if (bitmap != null) Image(bitmap!!.asImageBitmap(), photo.name,
                                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                            else Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                when {
                                    photo.previewError != null -> Text(localizeUserMessage(photo.previewError), color = MaterialTheme.colorScheme.error)
                                    photo.localPath != null -> Text(stringResource(R.string.photo_sharing_preview_unavailable))
                                    else -> { MsngrLinearWavyProgressIndicator(Modifier.fillMaxWidth()); Text(stringResource(R.string.photo_sharing_receiving_photo)) }
                                }
                            }
                        }
                    }
                }
                Text(selected.name, style = MaterialTheme.typography.bodyMedium)
                Text(
                    twoNumbersSentenceResource(
                        R.string.photo_sharing_counter_before_first_number,
                        index + 1,
                        R.string.photo_sharing_counter_between_numbers,
                        share.photos.size,
                        R.string.photo_sharing_counter_after_second_number,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                )
                if (selected.previewError != null && share.status == PhotoShareStatus.Active) OutlinedButton(shapes = ButtonDefaults.shapes(), onClick = { scope.launch {
                    error = (onSelect?.invoke(selected.id) ?: context.sharingRepository().selectPhoto(contactId, share.id, selected.id)).exceptionOrNull()?.message
                } }) { Text(stringResource(R.string.photo_sharing_retry_photo)) }
                if (selected.originalPending) MsngrLinearWavyProgressIndicator(Modifier.fillMaxWidth())
                if (selected.localPath != null) FilledTonalButton(shapes = ButtonDefaults.shapes(), onClick = {
                    savePhotoId = selected.id; savedPhotoId = null
                    if (TransferPrefs.read(context).photoTree != null || hasDefaultTransferStorageAccess(context)) requestSave()
                    else savePermission.launch(legacyTransferStoragePermissions)
                }, enabled = !selected.originalPending && !saveRequested) {
                    Text(stringResource(if (selected.originalPending || saveRequested) R.string.photo_sharing_saving else if (savedPhotoId == selected.id || saveState.uri != null) R.string.file_sharing_saved else R.string.photo_sharing_save_photo))
                }
                selected.originalError?.let { Text(localizeUserMessage(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                saveState.error?.let { Text(localizeUserMessage(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
            if (preparing) MsngrLinearWavyProgressIndicator(Modifier.fillMaxWidth())
            if (share.status == PhotoShareStatus.Active) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(shapes = ButtonDefaults.shapes(), enabled = canAddPhotos && !preparing && share.photos.size < 32, onClick = { addPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                    Text(stringResource(if (preparing) R.string.photo_sharing_preparing else R.string.photo_sharing_add_photos))
                }
                DestructiveOutlinedButton(onClick = stop) { Text(stringResource(R.string.photo_sharing_stop_sharing)) }
            }
            if (!ongoing) TextButton(onClick = dismiss) { Text(stringResource(R.string.common_close)) }
        }
    }
}

private fun decodeSharedPreview(path: String, maxDimension: Int = 1600): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDimension) sample *= 2
    return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
}

internal fun decodeFileTransferThumbnail(path: String): Bitmap? {
    val decoded = decodeSharedPreview(path, maxDimension = 256) ?: return null
    return try {
        orientSharedPhoto(File(path), decoded).also { if (it !== decoded) decoded.recycle() }
    } catch (_: Exception) { decoded.recycle(); null }
}

internal fun prepareSharedPhotos(context: Context, uris: List<Uri>): List<PhotoToShare> {
    require(uris.size in 1..32) { context.getNumberSentence(R.string.photo_sharing_limit_before_number, 32, R.string.photo_sharing_limit_after_number) }
    val prepared = mutableListOf<PhotoToShare>()
    try {
        for (uri in uris) prepared += prepareSharedPhoto(context, uri)
        return prepared
    } catch (failure: Exception) {
        prepared.forEach { it.originalPath?.let(::File)?.delete() }
        throw failure
    }
}

internal fun stageSharedFile(context: Context, uri: Uri): Pair<File, String> {
    val name = context.queryDocumentDisplayName(uri) ?: "shared-file"
    require(MsnFileContext.validName(name)) { context.getString(R.string.file_sharing_unsupported_name) }
    require(!MsnFileContext.isExecutable(name)) { context.getString(R.string.file_sharing_executable_unsupported) }
    val area = File(context.cacheDir, "outgoing-files").apply { mkdirs() }
    val target = File.createTempFile("send-", ".bin", area)
    try {
        requireNotNull(context.contentResolver.openInputStream(uri)).use { input -> target.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024); var total = 0L
            while (true) {
                val count = input.read(buffer); if (count < 0) break
                total += count
                require(total <= MsnFileContext.MAX_FILE_BYTES) { context.getNumberSentence(R.string.file_sharing_size_limit_before_number, 2, R.string.file_sharing_size_limit_after_number) }
                output.write(buffer, 0, count)
            }
        } }
        return target to name
    } catch (failure: Exception) { target.delete(); throw failure }
}

internal fun prepareSharedPhoto(context: Context, uri: Uri): PhotoToShare {
    val (file, name) = stageSharedFile(context, uri)
    var keepOriginal = false
    try {
        val decoded = requireNotNull(decodeSharedPreview(file.absolutePath)) {
            context.getString(R.string.photo_sharing_unsupported_image)
        }
        val bitmap = try { orientSharedPhoto(file, decoded) } catch (failure: Exception) { decoded.recycle(); throw failure }
        if (bitmap !== decoded) decoded.recycle()
        fun scaled(max: Int): ByteArray {
            val ratio = minOf(1f, max.toFloat() / maxOf(bitmap.width, bitmap.height))
            val resized = Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).toInt().coerceAtLeast(1), (bitmap.height * ratio).toInt().coerceAtLeast(1), true)
            return try { ByteArrayOutputStream().use { output -> check(resized.compress(Bitmap.CompressFormat.JPEG, 85, output)); output.toByteArray() } }
            finally { if (resized !== bitmap) resized.recycle() }
        }
        try {
            val digest = MessageDigest.getInstance("SHA-1")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    digest.update(buffer, 0, count)
                }
            }
            val photo = PhotoToShare(name, MsnBase64.encode(digest.digest()), scaled(96), scaled(1600), file.absolutePath)
            keepOriginal = true
            return photo
        } finally {
            bitmap.recycle()
        }
    } finally { if (!keepOriginal) file.delete() }
}

private fun orientSharedPhoto(file: File, source: Bitmap): Bitmap {
    val orientation = runCatching { ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    return source.withExifOrientation(orientation)
}
