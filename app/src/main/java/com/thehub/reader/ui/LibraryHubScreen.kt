package com.thehub.reader.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.thehub.reader.model.LibraryComicEntry
import com.thehub.reader.model.PageReaderUiState
import com.thehub.reader.ui.theme.LaTienditaColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

@Composable
fun LibraryHubScreen(
    state: PageReaderUiState,
    onImportComicClick: () -> Unit,
    onOpenDemoClick: () -> Unit,
    onOpenLibraryEntry: (LibraryComicEntry) -> Unit,
    onRemoveLibraryEntry: (LibraryComicEntry) -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier
) {
    var pendingDelete by remember { mutableStateOf<LibraryComicEntry?>(null) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(LaTienditaColors.CanvasBackground)
            .systemBarsPadding()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top editorial header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "La Tiendita",
                        style = MaterialTheme.typography.headlineMedium,
                        color = LaTienditaColors.TextPrimary
                    )
                    Text(
                        text = "Estantería offline • Guided View IA",
                        style = MaterialTheme.typography.bodyMedium,
                        color = LaTienditaColors.TextSecondary
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = onOpenDemoClick,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoStories,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Demo")
                    }
                    Button(
                        onClick = onImportComicClick,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Importar")
                    }
                }
            }

            if (state.libraryComics.isEmpty()) {
                LibraryEmptyState(
                    onImportComicClick = onImportComicClick,
                    onOpenDemoClick = onOpenDemoClick,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp)
                )
            } else {
                var searchQuery by remember { mutableStateOf("") }
                val recentComic = state.libraryComics.first()
                val filteredComics = remember(state.libraryComics, searchQuery) {
                    val q = searchQuery.trim()
                    if (q.isEmpty()) state.libraryComics
                    else state.libraryComics.filter {
                        it.title.contains(q, ignoreCase = true) ||
                            it.formatLabel.contains(q, ignoreCase = true)
                    }
                }

                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 152.dp),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    if (searchQuery.isBlank()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            ContinueReadingCard(
                                entry = recentComic,
                                onContinueClick = { onOpenLibraryEntry(recentComic) }
                            )
                        }
                    }

                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (searchQuery.isBlank()) {
                                        "Tu colección (${state.libraryComics.size})"
                                    } else {
                                        "Resultados (${filteredComics.size})"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = LaTienditaColors.TextPrimary
                                )
                                Text(
                                    text = "CBZ · CBR · CB7 · PDF",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = LaTienditaColors.TextSecondary
                                )
                            }

                            if (state.libraryComics.size >= 4 || searchQuery.isNotEmpty()) {
                                OutlinedTextField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    placeholder = {
                                        Text(
                                            text = "Buscar título o formato...",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = LaTienditaColors.TextSecondary
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Rounded.Search,
                                            contentDescription = null,
                                            tint = LaTienditaColors.TextSecondary
                                        )
                                    },
                                    trailingIcon = if (searchQuery.isNotEmpty()) {
                                        {
                                            IconButton(onClick = { searchQuery = "" }) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Close,
                                                    contentDescription = "Limpiar búsqueda",
                                                    tint = LaTienditaColors.TextSecondary
                                                )
                                            }
                                        }
                                    } else null,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }

                    items(filteredComics, key = { it.id }) { comic ->
                        LibraryComicCard(
                            entry = comic,
                            onClick = { onOpenLibraryEntry(comic) },
                            onDeleteClick = { pendingDelete = comic }
                        )
                    }
                }
            }
        }

        if (state.isOpeningComic) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.72f))
                    .clickable(enabled = false, onClick = {}),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = LaTienditaColors.SurfaceCard,
                    border = BorderStroke(1.dp, LaTienditaColors.BorderSubtle),
                    modifier = Modifier.padding(28.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 28.dp, vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        CircularProgressIndicator(color = LaTienditaColors.AccentGold)
                        Text(
                            text = state.openingStatusText ?: "Abriendo cómic...",
                            style = MaterialTheme.typography.titleMedium,
                            color = LaTienditaColors.TextPrimary
                        )
                        Text(
                            text = "Preparando índice y motor de visión offline",
                            style = MaterialTheme.typography.bodyMedium,
                            color = LaTienditaColors.TextSecondary
                        )
                    }
                }
            }
        }

        state.errorMessage?.let { message ->
            AlertDialog(
                onDismissRequest = onDismissError,
                title = { Text("No se pudo abrir") },
                text = { Text(message) },
                confirmButton = {
                    TextButton(onClick = onDismissError) { Text("Entendido") }
                }
            )
        }

        pendingDelete?.let { target ->
            AlertDialog(
                onDismissRequest = { pendingDelete = null },
                title = { Text("Quitar de la estantería") },
                text = { Text("¿Querés quitar \"${target.title}\" de tu estantería? El archivo original no se borrará.") },
                confirmButton = {
                    Button(
                        onClick = {
                            onRemoveLibraryEntry(target)
                            pendingDelete = null
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = LaTienditaColors.ErrorRed)
                    ) {
                        Text("Quitar")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDelete = null }) { Text("Cancelar") }
                }
            )
        }
    }
}

@Composable
private fun ContinueReadingCard(
    entry: LibraryComicEntry,
    onContinueClick: () -> Unit
) {
    val pct = (entry.progressFraction * 100f).roundToInt()
    Surface(
        onClick = onContinueClick,
        shape = RoundedCornerShape(20.dp),
        color = LaTienditaColors.SurfaceCard,
        border = BorderStroke(1.dp, LaTienditaColors.BorderSubtle),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            LaTienditaColors.SurfaceCard,
                            Color(0xFF1F2330)
                        )
                    )
                )
                .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CoverThumbnail(
                coverPath = entry.coverPath,
                title = entry.title,
                modifier = Modifier
                    .width(86.dp)
                    .aspectRatio(0.68f)
                    .clip(RoundedCornerShape(12.dp))
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FormatBadge(text = "CONTINUAR LEYENDO", accent = LaTienditaColors.AccentGold)
                    FormatBadge(text = entry.direction.name, accent = LaTienditaColors.AccentCyan)
                }

                Text(
                    text = entry.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = LaTienditaColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                Text(
                    text = "Página ${entry.lastPage + 1} de ${entry.totalPages} · $pct%",
                    style = MaterialTheme.typography.labelMedium,
                    color = LaTienditaColors.TextSecondary
                )

                LinearProgressIndicator(
                    progress = { entry.progressFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = LaTienditaColors.AccentGold,
                    trackColor = Color.White.copy(alpha = 0.12f)
                )

                Spacer(modifier = Modifier.height(2.dp))

                Button(
                    onClick = onContinueClick,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.height(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Continuar", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun LibraryComicCard(
    entry: LibraryComicEntry,
    onClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val pct = (entry.progressFraction * 100f).roundToInt()
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = LaTienditaColors.SurfaceCard,
        border = BorderStroke(1.dp, LaTienditaColors.BorderSubtle)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.68f)
            ) {
                CoverThumbnail(
                    coverPath = entry.coverPath,
                    title = entry.title,
                    modifier = Modifier.fillMaxSize()
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.Black.copy(alpha = 0.28f),
                                    Color.Transparent,
                                    Color.Black.copy(alpha = 0.72f)
                                )
                            )
                        )
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FormatBadge(text = entry.formatLabel, accent = LaTienditaColors.AccentGold)
                    Surface(
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.55f)
                    ) {
                        IconButton(
                            onClick = onDeleteClick,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = "Quitar",
                                tint = Color.White.copy(alpha = 0.85f),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "$pct% · ${entry.direction.name}",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.92f)
                    )
                    LinearProgressIndicator(
                        progress = { entry.progressFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = LaTienditaColors.AccentGold,
                        trackColor = Color.White.copy(alpha = 0.25f)
                    )
                }
            }

            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = entry.title,
                    style = MaterialTheme.typography.labelLarge,
                    color = LaTienditaColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Pág. ${entry.lastPage + 1} / ${entry.totalPages}",
                    style = MaterialTheme.typography.labelSmall,
                    color = LaTienditaColors.TextSecondary
                )
            }
        }
    }
}

@Composable
private fun CoverThumbnail(
    coverPath: String?,
    title: String,
    modifier: Modifier = Modifier
) {
    val coverBitmap by produceState<ImageBitmap?>(initialValue = null, coverPath) {
        value = if (coverPath.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    val file = File(coverPath)
                    if (file.exists()) BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap() else null
                }.getOrNull()
            }
        }
    }

    val cover = coverBitmap
    if (cover != null) {
        Image(
            bitmap = cover,
            contentDescription = title,
            contentScale = ContentScale.Crop,
            modifier = modifier
        )
    } else {
        Box(
            modifier = modifier.background(
                Brush.linearGradient(
                    listOf(Color(0xFF232838), Color(0xFF141720))
                )
            ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.MenuBook,
                contentDescription = null,
                tint = LaTienditaColors.AccentGold.copy(alpha = 0.7f),
                modifier = Modifier.size(32.dp)
            )
        }
    }
}

@Composable
private fun FormatBadge(text: String, accent: Color) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = accent.copy(alpha = 0.16f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.38f))
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            color = accent,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun LibraryEmptyState(
    onImportComicClick: () -> Unit,
    onOpenDemoClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = LaTienditaColors.SurfaceCard,
            border = BorderStroke(1.dp, LaTienditaColors.BorderSubtle),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = LaTienditaColors.AccentGold.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, LaTienditaColors.AccentGold.copy(alpha = 0.35f)),
                    modifier = Modifier.size(72.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.MenuBook,
                            contentDescription = null,
                            tint = LaTienditaColors.AccentGold,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }

                Text(
                    text = "Tu estantería está lista",
                    style = MaterialTheme.typography.titleLarge,
                    color = LaTienditaColors.TextPrimary
                )

                Text(
                    text = "Importá cómics o mangas en .CBZ, .CBR (RAR4/RAR5), .CB7 o .PDF para leer 100% offline con detección de viñetas, recorte orgánico de globos y zoom HD.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = LaTienditaColors.TextSecondary
                )

                Spacer(modifier = Modifier.height(4.dp))

                Button(
                    onClick = onImportComicClick,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Importar primer cómic")
                }

                OutlinedButton(
                    onClick = onOpenDemoClick,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, LaTienditaColors.BorderSubtle),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                ) {
                    Icon(Icons.Rounded.AutoStories, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Probar Demo Interactiva")
                }
            }
        }
    }
}
