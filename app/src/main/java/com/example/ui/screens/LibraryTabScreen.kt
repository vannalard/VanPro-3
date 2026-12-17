package com.example.ui.screens

import android.Manifest
import android.os.Build
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import coil.compose.AsyncImage
import com.example.model.AppLanguage
import com.example.model.VideoItem
import com.example.ui.i18n.AppStrings

private fun createRemoteQrBitmap(value: String): androidx.compose.ui.graphics.ImageBitmap {
    val hints = mapOf(
        EncodeHintType.MARGIN to 1,
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M
    )
    val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 384, 384, hints)
    val bitmap = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
    for (y in 0 until matrix.height) {
        for (x in 0 until matrix.width) {
            bitmap.setPixel(
                x,
                y,
                if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
            )
        }
    }
    return bitmap.asImageBitmap()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LibraryTabScreen(
    savedSongs: List<VideoItem>,
    savedFilter: String,
    showDeleteButtons: Boolean,
    isLightTheme: Boolean,
    language: AppLanguage,
    customApiKey: String,
    openApiDrawerTrigger: Int,
    remoteControlUrl: String?,
    remoteControlError: String?,
    bluetoothRemoteRunning: Boolean,
    bluetoothRemoteError: String?,
    strings: AppStrings,
    onFilterChange: (String) -> Unit,
    onAddSongToQueue: (VideoItem) -> Unit,
    onDeleteSong: (String) -> Unit,
    onExportClick: () -> Unit,
    onImportClick: () -> Unit,
    onToggleDeleteButtons: () -> Unit,
    onToggleTheme: () -> Unit,
    onSelectLanguage: (AppLanguage) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onStartRemoteControl: () -> Unit,
    onStopRemoteControl: () -> Unit,
    onStartBluetoothRemote: () -> Unit,
    onStopBluetoothRemote: () -> Unit,
    modifier: Modifier = Modifier
) {
    var langDrawerOpen by remember { mutableStateOf(false) }
    var apiDrawerOpen by remember { mutableStateOf(false) }
    var remoteControlOpen by remember { mutableStateOf(false) }
    var bluetoothControlOpen by remember { mutableStateOf(false) }
    var bluetoothPermissionError by remember { mutableStateOf<String?>(null) }
    var apiKeyDraft by remember(customApiKey) { mutableStateOf(customApiKey) }
    val context = LocalContext.current
    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            bluetoothPermissionError = null
            onStartBluetoothRemote()
        } else {
            bluetoothPermissionError = "Nearby devices permission is required for Bluetooth remote."
        }
    }

    fun startBluetoothRemoteWithPermission() {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            bluetoothPermissionError = null
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            onStartBluetoothRemote()
        }
    }

    LaunchedEffect(openApiDrawerTrigger) {
        if (openApiDrawerTrigger > 0) {
            apiDrawerOpen = true
        }
    }

    val filteredSongs = remember(savedSongs, savedFilter) {
        val keyword = savedFilter.trim().lowercase()
        savedSongs.mapIndexedNotNull { idx, item ->
            val matched = keyword.isNotEmpty() && item.title.lowercase().contains(keyword)
            if (keyword.isEmpty() || matched) {
                Triple(idx, item, matched)
            } else {
                null
            }
        }
    }

    LazyColumn(
        contentPadding = PaddingValues(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .testTag("library_list")
    ) {
        item(key = "library_controls_card") {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp)),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // Filter Search Box
                    OutlinedTextField(
                        value = savedFilter,
                        onValueChange = onFilterChange,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("saved_filter_input"),
                        placeholder = {
                            Text(
                                text = strings.savedFilterPlaceholder,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            focusedBorderColor = MaterialTheme.colorScheme.secondary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline
                        )
                    )

                    // Action Toolbar
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Button(
                            onClick = onExportClick,
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier
                                .testTag("export_json_button")
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(strings.exportBtn, style = MaterialTheme.typography.labelMedium)
                        }

                        FilterChip(
                            selected = false,
                            onClick = onImportClick,
                            label = { Text(strings.importBtn, style = MaterialTheme.typography.labelSmall) },
                            leadingIcon = {
                                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(14.dp))
                            },
                            modifier = Modifier.testTag("import_json_button")
                        )

                        FilterChip(
                            selected = showDeleteButtons,
                            onClick = onToggleDeleteButtons,
                            label = {
                                Text(
                                    if (showDeleteButtons) strings.delBtnShown else strings.delBtnHidden,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            leadingIcon = {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(14.dp))
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer
                            ),
                            modifier = Modifier.testTag("toggle_delete_buttons_chip")
                        )

                        FilterChip(
                            selected = isLightTheme,
                            onClick = onToggleTheme,
                            label = {
                                Text(
                                    if (isLightTheme) strings.themeToDark else strings.themeToLight,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (isLightTheme) Icons.Rounded.DarkMode else Icons.Rounded.LightMode,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                            },
                            modifier = Modifier.testTag("toggle_theme_chip")
                        )

                        FilterChip(
                            selected = langDrawerOpen,
                            onClick = { langDrawerOpen = !langDrawerOpen },
                            label = {
                                Text(
                                    "${strings.langDrawerPrefix} (${language.nativeLabel})",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            leadingIcon = {
                                Icon(Icons.Rounded.Language, contentDescription = null, modifier = Modifier.size(14.dp))
                            },
                            modifier = Modifier.testTag("toggle_language_drawer_chip")
                        )

                        FilterChip(
                            selected = apiDrawerOpen,
                            onClick = { apiDrawerOpen = !apiDrawerOpen },
                            label = { Text(strings.apiDrawerLabel, style = MaterialTheme.typography.labelSmall) },
                            leadingIcon = {
                                Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(14.dp))
                            },
                            modifier = Modifier.testTag("toggle_api_drawer_chip")
                        )

                        FilterChip(
                            selected = remoteControlOpen,
                            onClick = {
                                remoteControlOpen = !remoteControlOpen
                                if (remoteControlOpen) onStartRemoteControl() else onStopRemoteControl()
                            },
                            label = { Text(strings.remoteControlBtn, style = MaterialTheme.typography.labelSmall) },
                            leadingIcon = {
                                Icon(Icons.Rounded.QrCode2, contentDescription = null, modifier = Modifier.size(14.dp))
                            },
                            modifier = Modifier.testTag("toggle_remote_control_chip")
                        )

                        FilterChip(
                            selected = bluetoothControlOpen,
                            onClick = {
                                bluetoothControlOpen = !bluetoothControlOpen
                                if (!bluetoothControlOpen) onStopBluetoothRemote()
                            },
                            label = { Text(strings.bluetoothRemoteTitle, style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.testTag("toggle_bluetooth_remote_chip")
                        )
                    }

                    // Language Drawer
                    AnimatedVisibility(visible = langDrawerOpen) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp)),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            FlowRow(
                                modifier = Modifier.padding(8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                AppLanguage.entries.forEach { langOption ->
                                    FilterChip(
                                        selected = language == langOption,
                                        onClick = { onSelectLanguage(langOption) },
                                        label = { Text(langOption.nativeLabel) },
                                        modifier = Modifier.testTag("lang_option_${langOption.code}")
                                    )
                                }
                            }
                        }
                    }

                    // API Key Drawer
                    AnimatedVisibility(visible = apiDrawerOpen) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp)),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = apiKeyDraft,
                                    onValueChange = { apiKeyDraft = it },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("api_key_input"),
                                    placeholder = {
                                        Text(
                                            text = strings.apiKeyPlaceholder,
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(10.dp)
                                )
                                Button(
                                    onClick = { onSaveApiKey(apiKeyDraft) },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("save_api_key_button")
                                ) {
                                    Text(strings.saveKeyBtn, fontWeight = FontWeight.Bold)
                                }
                            }

                        }
                    }

                    AnimatedVisibility(visible = remoteControlOpen) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp)),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = strings.remoteControlTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center
                                )
                                Text(
                                    text = strings.remoteControlHint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                                when {
                                    remoteControlUrl != null -> {
                                        val qrBitmap = remember(remoteControlUrl) {
                                            createRemoteQrBitmap(remoteControlUrl)
                                        }

                                        androidx.compose.foundation.Image(
                                            bitmap = qrBitmap,
                                            contentDescription = strings.remoteControlTitle,
                                            modifier = Modifier
                                                .size(200.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(Color.White)
                                                .padding(8.dp)
                                        )
                                        Text(
                                            text = remoteControlUrl,
                                            style = MaterialTheme.typography.labelSmall,
                                            textAlign = TextAlign.Center,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    remoteControlError != null -> Text(
                                        text = remoteControlError,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        textAlign = TextAlign.Center
                                    )
                                    else -> CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                }
                                FilterChip(
                                    selected = false,
                                    onClick = {
                                        remoteControlOpen = false
                                        onStopRemoteControl()
                                    },
                                    label = { Text(strings.remoteStopBtn, style = MaterialTheme.typography.labelSmall) },
                                    modifier = Modifier.testTag("stop_remote_control_chip")
                                )
                            }
                        }
                    }

                    AnimatedVisibility(visible = bluetoothControlOpen) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp)),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = strings.bluetoothRemoteHint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                                when {
                                    bluetoothPermissionError != null || bluetoothRemoteError != null -> Text(
                                        text = bluetoothPermissionError ?: bluetoothRemoteError.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        textAlign = TextAlign.Center
                                    )
                                    bluetoothRemoteRunning -> Text(
                                        text = strings.bluetoothRemoteRunning,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                        textAlign = TextAlign.Center
                                    )
                                }
                                Button(
                                    onClick = {
                                        if (bluetoothRemoteRunning) onStopBluetoothRemote()
                                        else startBluetoothRemoteWithPermission()
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.testTag("bluetooth_remote_action_button")
                                ) {
                                    Text(
                                        if (bluetoothRemoteRunning) strings.bluetoothRemoteStopBtn
                                        else strings.bluetoothRemoteStartBtn
                                    )
                                }
                            }
                        }
                    }

                    // Auto-Saved Header
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = strings.autoListBadge,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.secondary,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "${savedSongs.size} ${strings.songsUnit}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        if (savedSongs.isEmpty()) {
            item(key = "empty_saved") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp, horizontal = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LibraryMusic,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier.size(44.dp)
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = strings.emptySavedMsg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else if (filteredSongs.isEmpty()) {
            item(key = "no_match_saved") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = strings.noMatchMsg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            itemsIndexed(
                items = filteredSongs,
                key = { _, triple -> triple.second.videoId }
            ) { _, (originalIndex, song, matched) ->
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onAddSongToQueue(song) }
                        .testTag("saved_song_row_${song.videoId}"),
                    color = if (matched) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface
                ) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            AsyncImage(
                                model = song.thumbUrl,
                                contentDescription = song.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .width(104.dp)
                                    .aspectRatio(16f / 9f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color.Black)
                            )

                            Text(
                                text = "${originalIndex + 1}. ${song.title}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )

                            Button(
                                onClick = { onAddSongToQueue(song) },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                    contentColor = MaterialTheme.colorScheme.onSurface
                                ),
                                modifier = Modifier
                                    .height(40.dp)
                                    .testTag("add_saved_song_${song.videoId}")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Add,
                                    contentDescription = strings.addCardBtn,
                                    modifier = Modifier.size(18.dp)
                                )
                            }

                            AnimatedVisibility(visible = showDeleteButtons) {
                                Button(
                                    onClick = { onDeleteSong(song.videoId) },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.errorContainer,
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                                    ),
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("delete_saved_song_${song.videoId}")
                                ) {
                                    Text(
                                        text = strings.deleteSongBtn,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                            thickness = 0.5.dp
                        )
                    }
                }
            }
        }
    }
}
