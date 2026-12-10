package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import com.example.R
import com.example.data.model.AspirasiItem
import com.example.data.model.InventarisItem
import com.example.data.model.UndanganItem
import com.example.data.model.UserRole
import com.example.ui.components.ActiveRemindersSection
import com.example.ui.components.FullScreenPhotoState
import com.example.ui.components.FullScreenPhotoViewerDialog
import com.example.ui.theme.*
import com.example.ui.viewmodel.WargaViewModel
import com.example.util.IndonesianDateHelper
import com.example.util.PhotoStorageHelper

@Composable
fun BerandaScreen(
    saldoKas: Long,
    totalMasuk: Long,
    totalKeluar: Long,
    latestKasPeriodLabel: String = "",
    upcomingUndangan: List<UndanganItem>,
    recentAspirasi: List<AspirasiItem>,
    inventarisList: List<InventarisItem> = emptyList(),
    syncStatusMessage: String?,
    userRole: UserRole = UserRole.WARGA,
    onNavigateTab: (Int) -> Unit,
    onOpenAspirasiDialog: () -> Unit,
    onOpenReminderMode: (UndanganItem?) -> Unit = {},
    onCancelReminder: (UndanganItem) -> Unit = {},
    onOpenConfigDialog: () -> Unit = {},
    onOpenAddInventaris: () -> Unit = {},
    onOpenEditInventaris: (InventarisItem) -> Unit = {},
    modifier: Modifier = Modifier
) {
    var fullScreenPhotoState by remember { mutableStateOf<FullScreenPhotoState?>(null) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(SlateBackground)
            .testTag("beranda_lazy_column"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Sync Status Pill (Hanya ditampilkan pada mode Admin Induk)
        if (userRole == UserRole.ADMIN_UTAMA) {
            item {
                val resolvedMsg = syncStatusMessage?.takeIf { it.isNotBlank() }
                    ?: "Terkoneksi ke Spreadsheet: Aplikasi_Warga"
                val isErrorMsg = resolvedMsg.startsWith("⚠️") ||
                    resolvedMsg.contains("Gagal", ignoreCase = true) ||
                    resolvedMsg.contains("Error", ignoreCase = true)
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isErrorMsg) Color(0xFFFEF2F2) else SkySoft,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("beranda_sync_status_pill")
                        .then(
                            if (isErrorMsg) {
                                Modifier.clickable { onOpenConfigDialog() }
                            } else {
                                Modifier
                            }
                        )
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Icon(
                            imageVector = if (isErrorMsg) Icons.Filled.Error else Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = if (isErrorMsg) Color(0xFFDC2626) else GreenIncome,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = resolvedMsg,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (isErrorMsg) Color(0xFF991B1B) else NavyPrimary,
                            maxLines = 6
                        )
                    }
                }
            }
        }

        // Hero Banner Matching Screenshot 00.25
        item {
            Card(
                shape = RoundedCornerShape(18.dp),
                elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(210.dp)
                    .testTag("hero_banner_card")
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Image(
                        painter = painterResource(id = R.drawable.rt_banner),
                        contentDescription = "Gerbang RT 005 RW 011 Mulyaharja",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )

                    // Subtle dark gradient overlay
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Black.copy(alpha = 0.25f),
                                        Color.Black.copy(alpha = 0.75f)
                                    )
                                )
                            )
                    )

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Color(0xFFF59E0B)
                            ) {
                                Text(
                                    text = "RT 005 / RW 011 MULYAHARJA",
                                    color = Color.Black,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }

                        Column {
                            Text(
                                text = "Paguyuban Warga RT 005/ RW 011 Mulyaharja",
                                color = Color.White,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Transparansi Kas, Gotong Royong & Karang Taruna Digital",
                                color = Color.White.copy(alpha = 0.9f),
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }
                }
            }
        }

        // Active Event Reminders Banner (Visible to Citizens & Pengurus)
        item {
            ActiveRemindersSection(
                undanganList = upcomingUndangan,
                userRole = userRole,
                onOpenUndanganTab = { onNavigateTab(3) },
                onConfigureReminder = { onOpenReminderMode(it) },
                onCancelReminder = onCancelReminder
            )
        }

        // Pengurus-only Quick Reminder Mode Card
        if (userRole != UserRole.WARGA) {
            item {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFFFBEB)),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AlarmAdd,
                                contentDescription = null,
                                tint = AmberWarning,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "Mode Pengingat Warga",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = NavyPrimary
                                )
                                Text(
                                    text = "Kirim pengingat rapat / gotong royong ke HP warga",
                                    fontSize = 11.sp,
                                    color = TextSecondary
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = { onOpenReminderMode(null) },
                            colors = ButtonDefaults.buttonColors(containerColor = NavyPrimary),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("beranda_reminder_mode_button")
                        ) {
                            Text("Atur", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // Saldo Kas Card Matching Screenshot 00.25
        item {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = SurfaceCard),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("beranda_saldo_card")
                    .clickable { onNavigateTab(1) } // Jump to Kas RT
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFEDE9FE)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Rp",
                                    color = Color(0xFF6D28D9),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = if (latestKasPeriodLabel.isNotBlank()) {
                                        "Saldo Kas RT 005 • s/d $latestKasPeriodLabel"
                                    } else {
                                        "Saldo Kas RT 005 / RW 011"
                                    },
                                    color = TextSecondary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = WargaViewModel.formatRupiah(saldoKas),
                                    color = NavyDark,
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                        }

                        Icon(
                            imageVector = Icons.Filled.ArrowForward,
                            contentDescription = "Lihat Kas RT",
                            tint = TextMuted,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = DividerBorder)
                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        // Masuk
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.TrendingUp,
                                contentDescription = null,
                                tint = GreenIncome,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Column {
                                Text("Masuk", fontSize = 11.sp, color = TextSecondary)
                                Text(
                                    text = WargaViewModel.formatRupiah(totalMasuk),
                                    color = GreenIncome,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }
                        }

                        // Keluar
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.TrendingDown,
                                contentDescription = null,
                                tint = RedExpense,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Column {
                                Text("Keluar", fontSize = 11.sp, color = TextSecondary)
                                Text(
                                    text = WargaViewModel.formatRupiah(totalKeluar),
                                    color = RedExpense,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }
                        }
                    }
                }
            }
        }

        // Kotak Data Inventaris RT.005/011 (Sticky Header + Scrollable 4-Row Table)
        item {
            InventarisSectionCard(
                inventarisList = inventarisList,
                userRole = userRole,
                onOpenAddInventaris = onOpenAddInventaris,
                onOpenEditInventaris = onOpenEditInventaris
            )
        }

        // Section: 1 Kotak Pengumuman Warga (Sesuai Permintaan User - Hanya Pengumuman yang Tampil di Halaman Depan)
        item {
            val latestPengumuman = remember(upcomingUndangan) {
                upcomingUndangan.filter { it.isPengumuman }.lastOrNull()
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Campaign,
                        contentDescription = null,
                        tint = Color(0xFFD97706),
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Pengumuman Warga RT 005",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary
                    )
                }
                TextButton(onClick = { onNavigateTab(3) }) {
                    Text("Lihat Semua", fontSize = 12.sp, color = AccentBlue)
                }
            }

            if (latestPengumuman != null) {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = SurfaceCard),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onNavigateTab(3) }
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = Color(0xFFFEF3C7)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Campaign,
                                        contentDescription = null,
                                        tint = Color(0xFFD97706),
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "Pengumuman Terbaru",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF92400E)
                                    )
                                }
                            }

                            val formattedPengumumanDate = remember(latestPengumuman.tanggal) {
                                IndonesianDateHelper.formatFullDate(latestPengumuman.tanggal)
                            }
                            Text(
                                text = formattedPengumumanDate,
                                fontSize = 11.sp,
                                color = TextMuted
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        Text(
                            text = latestPengumuman.cleanJudul,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary
                        )

                        val pengumumanFotoModel = remember(latestPengumuman.foto) {
                            PhotoStorageHelper.getDisplayModel(latestPengumuman.foto)
                        }
                        if (pengumumanFotoModel != "") {
                            Spacer(modifier = Modifier.height(10.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(190.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFFF1F5F9))
                                    .testTag("beranda_pengumuman_foto")
                                    .clickable {
                                        fullScreenPhotoState = FullScreenPhotoState(
                                            title = latestPengumuman.cleanJudul,
                                            tanggal = IndonesianDateHelper.formatFullDate(latestPengumuman.tanggal),
                                            photos = listOf(latestPengumuman.foto),
                                            initialIndex = 0
                                        )
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                SubcomposeAsyncImage(
                                    model = pengumumanFotoModel,
                                    contentDescription = "Foto Pengumuman ${latestPengumuman.cleanJudul}",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize(),
                                    loading = {
                                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(22.dp),
                                                strokeWidth = 2.dp,
                                                color = NavyPrimary
                                            )
                                        }
                                    },
                                    error = {
                                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                            Text("Gagal memuat foto pengumuman", color = TextSecondary, fontSize = 11.sp)
                                        }
                                    }
                                )
                                Surface(
                                    shape = CircleShape,
                                    color = Color.Black.copy(alpha = 0.55f),
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Fullscreen,
                                        contentDescription = "Perbesar Foto Pengumuman",
                                        tint = Color.White,
                                        modifier = Modifier.padding(5.dp).size(16.dp)
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            text = latestPengumuman.cleanKeterangan,
                            fontSize = 13.sp,
                            color = TextSecondary,
                            lineHeight = 18.sp
                        )
                    }
                }
            } else {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = SurfaceCard),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFFFEF3C7)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Filled.Campaign,
                                contentDescription = null,
                                tint = Color(0xFFD97706),
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Belum Ada Pengumuman Baru",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = TextPrimary
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Setiap pengumuman resmi baru dari pengurus RT akan langsung tampil di kotak ini.",
                                fontSize = 11.sp,
                                color = TextSecondary,
                                lineHeight = 15.sp
                            )
                        }
                    }
                }
            }
        }

        // Section: Kirim Aspirasi Warga Quick Banner
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = NavyPrimary),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Ada Usulan atau Keluhan Warga?",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Kirim masukan atau kritik langsung ke pengurus RT secara transparan.",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 11.sp
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Button(
                        onClick = onOpenAspirasiDialog,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB)),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("Kirim", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
        }
    }

    fullScreenPhotoState?.let { state ->
        FullScreenPhotoViewerDialog(
            state = state,
            onDismiss = { fullScreenPhotoState = null }
        )
    }
}

@Composable
private fun InventarisSectionCard(
    inventarisList: List<InventarisItem>,
    userRole: UserRole,
    onOpenAddInventaris: () -> Unit,
    onOpenEditInventaris: (InventarisItem) -> Unit
) {
    val isAdmin = userRole == UserRole.ADMIN_UTAMA
    val sortedItems = remember(inventarisList) { inventarisList.sortedBy { it.no } }
    val displaySlotCount = maxOf(4, sortedItems.size)
    val rowHeight = 36.dp
    val borderColor = Color(0xFF1E293B)
    val headerBgColor = Color(0xFFB7E1EC)

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = Color.White,
        border = BorderStroke(2.dp, Color(0xFF0F172A)),
        shadowElevation = 2.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("beranda_inventaris_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            // Judul di tengah + tombol (+) khusus Admin Induk di kanan atas
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = if (isAdmin) 48.dp else 28.dp)
                    .padding(bottom = 6.dp)
            ) {
                Text(
                    text = "DATA INVENTARIS RT.005/011",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color(0xFF0F172A),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = if (isAdmin) 48.dp else 8.dp)
                        .testTag("inventaris_card_title")
                )

                if (isAdmin) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable { onOpenAddInventaris() }
                            .testTag("inventaris_add_button")
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(Color.White)
                                .border(1.5.dp, NavyPrimary, CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Add,
                                contentDescription = "Tambah Data Inventaris",
                                tint = RedExpense,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            // Tabel dengan Header Tetap (Sticky) & Isi Data Maks. 4 Baris Scrollable
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, borderColor)
                    .background(Color.White)
            ) {
                // Header Kolom Tetap
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(32.dp)
                        .background(headerBgColor)
                        .testTag("inventaris_table_header")
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .width(38.dp)
                            .fillMaxHeight()
                    ) {
                        Text(
                            text = "NO",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF0F172A),
                            textAlign = TextAlign.Center
                        )
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(borderColor)
                    )
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(horizontal = 8.dp)
                    ) {
                        Text(
                            text = "KETERANGAN",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF0F172A),
                            textAlign = TextAlign.Center
                        )
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(borderColor)
                    )
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .width(88.dp)
                            .fillMaxHeight()
                            .padding(horizontal = 6.dp)
                    ) {
                        Text(
                            text = "JUMLAH",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF0F172A),
                            textAlign = TextAlign.Center
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = borderColor)

                // Area Isi Data (Hanya menampilkan 4 baris; selebihnya scroll vertikal di dalam kotak)
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(rowHeight * 4)
                        .testTag("inventaris_scroll_list")
                ) {
                    items(displaySlotCount) { index ->
                        val item = sortedItems.getOrNull(index)
                        val rowClickable = isAdmin && item != null
                        val rowModifier = Modifier
                            .fillMaxWidth()
                            .height(rowHeight)
                            .then(
                                if (item != null) Modifier.testTag("inventaris_row_${item.no}")
                                else Modifier
                            )
                            .then(
                                if (rowClickable) Modifier.clickable { onOpenEditInventaris(item!!) }
                                else Modifier
                            )

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = rowModifier
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .width(38.dp)
                                    .fillMaxHeight()
                            ) {
                                if (item != null) {
                                    Text(
                                        text = item.no.toString(),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF0F172A),
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .width(1.dp)
                                    .fillMaxHeight()
                                    .background(borderColor)
                            )
                            Box(
                                contentAlignment = Alignment.CenterStart,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .padding(horizontal = 8.dp)
                            ) {
                                if (item != null) {
                                    Text(
                                        text = item.keterangan,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF0F172A),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .width(1.dp)
                                    .fillMaxHeight()
                                    .background(borderColor)
                            )
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .width(88.dp)
                                    .fillMaxHeight()
                                    .padding(horizontal = 6.dp)
                            ) {
                                if (item != null) {
                                    Text(
                                        text = item.jumlah,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF0F172A),
                                        textAlign = TextAlign.Center,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        if (index < displaySlotCount - 1) {
                            HorizontalDivider(thickness = 1.dp, color = borderColor)
                        }
                    }
                }
            }
        }
    }
}
