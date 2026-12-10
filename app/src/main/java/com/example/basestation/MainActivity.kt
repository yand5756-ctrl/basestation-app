package com.example.basestation

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.basestation.model.CellTower
import com.example.basestation.model.CurrentCell
import com.example.basestation.ui.MainViewModel
import com.example.basestation.util.CellUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                val state by vm.state.collectAsState()
                val context = LocalContext.current
                // Key 区默认折叠: 之前 3 个 Key 输入框 + 按钮常驻屏幕, 把基站列表顶出屏幕外,
                // 根布局又是不可滚动的 Column, 列表和当前基站根本滑不出来。
                var keysExpanded by remember { mutableStateOf(false) }

                // 权限: 这里不再有任何手动申请权限的按钮。
                // 用户确认过: 加"一键获取"之前当前基站是可以读到的, 一键获取
                // 加进来之后才坏的。查 v1.6 的 APK 也证实了: v1.6 的 DEX 里完全没有
                // 一键获取 / perms_requested / 去设置这些东西, 底下那行就是纯文字,
                // MainActivity 里也没有任何申请权限的调用, 权限是之前就有的, App 只
                // 管读。v1.7 的一键获取按钮 (滑出屏幕、永久拒绝判断只存在内存、授权
                // 后不重新读) 把这条路弄坏了。v1.9 把一键获取整个删掉, 恢复成最简单
                // 的标准流程: 启动时检查, 缺就弹一次系统对话框, 授权后立刻重读,
                // 回到前台也重读; 永久拒绝时不再弹系统直接吞掉的空框, 底下只显示
                // 去系统设置的那句纯文字。
                // 首次启动自动一次申请 App 需要的全部运行时权限
                // (ACCESS_FINE_LOCATION / ACCESS_COARSE_LOCATION / READ_PHONE_STATE,
                // INTERNET 是普通权限, 安装即得, 不用运行时申请, 清单里也没有别的运行时权限)。
                val requiredPermissions = remember {
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                        Manifest.permission.READ_PHONE_STATE
                    )
                }
                val permPrefs = remember {
                    context.getSharedPreferences("basestation_prefs", android.content.Context.MODE_PRIVATE)
                }
                var permRefresh by remember { mutableStateOf(0) }
                // 缺哪些权限每次现查, 不用 remember 的旧值
                fun missingPermissionsNow(): List<String> = requiredPermissions.filter {
                    ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                }
                val missingPermissions = remember(permRefresh) { missingPermissionsNow() }
                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { permRefresh++ }
                var autoRequestedThisLaunch by remember { mutableStateOf(false) }
                fun hasRequestedBefore(): Boolean = permPrefs.getBoolean(
                    "perms_auto_requested",
                    permPrefs.getBoolean("perms_requested_before", false)
                )
                // 永久拒绝: 申请过 + 所有缺的权限系统都不再弹 rationale。
                // 必须用"申请过"区分"从来没申请过" (rationale 同样返回 false)。
                fun isPermanentlyDeniedNow(): Boolean {
                    if (!hasRequestedBefore()) return false
                    val missing = missingPermissionsNow()
                    if (missing.isEmpty()) return false
                    val activity = context as? android.app.Activity ?: return false
                    return missing.all { !activity.shouldShowRequestPermissionRationale(it) }
                }
                // 启动时检查, 缺权限且不是永久拒绝就弹一次系统对话框 (每启动一次最多弹一次);
                // 永久拒绝时不弹空框, 底下那行会提示去系统设置。
                fun maybeAutoRequest() {
                    if (autoRequestedThisLaunch) return
                    if (missingPermissionsNow().isEmpty()) return
                    if (isPermanentlyDeniedNow()) return
                    autoRequestedThisLaunch = true
                    permPrefs.edit().putBoolean("perms_auto_requested", true).apply()
                    permissionLauncher.launch(requiredPermissions)
                }
                LaunchedEffect(Unit) { maybeAutoRequest() }
                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) permRefresh++
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }
                // 当前基站改在 IO 线程读, 不在组合期间 (主线程) 调 TelephonyManager
                // (Binder 调用会卡 UI); 权限变化/回到前台时 LaunchedEffect 重新读一次,
                // 授权后底下那行立刻更新, 不用重启 App。
                // CellUtils.getCurrentCell 内部带兜底 + 重试 (见 CellUtils 注释)。
                val scope = rememberCoroutineScope()
                var current by remember { mutableStateOf<CurrentCell?>(null) }
                var currentReadDone by remember { mutableStateOf(false) }
                fun readCurrentCell() {
                    scope.launch(Dispatchers.IO) {
                        val cell = CellUtils.getCurrentCell(context.applicationContext)
                        withContext(Dispatchers.Main) {
                            current = cell
                            currentReadDone = true
                        }
                    }
                }
                LaunchedEffect(permRefresh) { readCurrentCell() }

                // 整屏一个 LazyColumn, 全部内容都可滚动, 再也不会出现"最下面看不见"
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                    contentPadding = PaddingValues(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item { Text("基站助手", style = MaterialTheme.typography.headlineMedium) }

                    // 搜索框
                    item {
                        OutlinedTextField(
                            value = state.query,
                            onValueChange = vm::onQueryChange,
                            label = { Text("输入位置") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                    }

                    item {
                        Button(
                            onClick = vm::searchAddress,
                            enabled = !state.isLoading,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (state.isLoading) "搜索中..." else "搜索地址") }
                    }

                    // 报错 / 提示紧跟搜索按钮, 不用滑到底才看见
                    state.error?.let {
                        item { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                    state.bboxNote?.let {
                        item { Text(it, color = MaterialTheme.colorScheme.primary) }
                    }

                    // Key 设置: 默认折叠, 只显示一行状态; 点开才出现输入框
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { keysExpanded = !keysExpanded },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "设置 Key ${if (keysExpanded) "▲ 收起" else "▼ 展开"}",
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        listOf(
                                            if (state.tencentKeySaved) "腾讯已保存" else "腾讯未填",
                                            if (state.amapKeySaved) "高德已保存" else "高德未填",
                                            if (state.apiKeySaved) "OpenCellID 已保存" else "OpenCellID 未填"
                                        ).joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                if (keysExpanded) {
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        "国内搜地址先填腾讯或高德 Key (免费申请), 否则 Nominatim 在国内经常连不上; 也可以直接输入经纬度, 如 39.08,117.20。注意: 高德 Key 必须是 Web 服务类型, JS / Android 的 Key 会报 INVALID_USER_KEY。",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    OutlinedTextField(
                                        value = state.tencentKey,
                                        onValueChange = vm::onTencentKeyChange,
                                        label = { Text("腾讯地图 Key (apis.map.qq.com 申请)") },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true
                                    )
                                    OutlinedTextField(
                                        value = state.amapKey,
                                        onValueChange = vm::onAmapKeyChange,
                                        label = { Text("高德 Key (lbs.amap.com 申请, 选 Web 服务)") },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Button(
                                            onClick = vm::saveGeoKeys,
                                            modifier = Modifier.weight(1f)
                                        ) { Text("保存地图 Key") }
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            if (state.tencentKeySaved || state.amapKeySaved) "已保存地图 Key" else "未填地图 Key, 用 Nominatim",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    OutlinedTextField(
                                        value = state.apiKey,
                                        onValueChange = vm::onApiKeyChange,
                                        label = { Text("OpenCellID Key") },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Button(
                                            onClick = vm::saveApiKey,
                                            modifier = Modifier.weight(1f)
                                        ) { Text("保存 Key") }
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            if (state.apiKeySaved) "已保存 Key" else "未填 Key",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 地址候选
                    if (state.addresses.isNotEmpty()) {
                        item { Text("选一个地址:", style = MaterialTheme.typography.titleMedium) }
                        items(state.addresses, key = { "${it.lat},${it.lon},${it.displayName}" }, contentType = { "address" }) { addr ->
                            Column {
                                Text(
                                    addr.displayName,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { vm.selectAddress(addr) }
                                        .padding(12.dp)
                                )
                                HorizontalDivider()
                            }
                        }
                    }

                    // 已选地址 + 半径
                    state.selectedAddress?.let { addr ->
                        item {
                            Column {
                                Text("已选: ${addr.displayName}")
                                Text("经纬度: ${addr.lat}, ${addr.lon}")
                                Spacer(Modifier.height(8.dp))
                                Text("搜索半径:")
                                Row {
                                    listOf(500, 1000, 2000, 5000).forEach { r ->
                                        FilterChip(
                                            selected = state.radiusMeters == r,
                                            onClick = { vm.setRadius(r) },
                                            label = { Text(if (r < 1000) "${r}m" else "${r / 1000}km") },
                                            modifier = Modifier.padding(end = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 附近基站计数: 显示 X / 共 Y 个 (Y = 去重后、制式筛选前的条数)
                    item {
                        Text(
                            when {
                                state.totalTowerCount > 0 && state.genFilter != "全部" ->
                                    "附近基站 (显示 ${state.towers.size} / 共 ${state.filteredBaseCount} 个 · ${state.genFilter})"
                                state.totalTowerCount > 0 ->
                                    "附近基站 (显示 ${state.towers.size} / 共 ${state.filteredBaseCount} 个)"
                                else -> "附近基站 (${state.towers.size} 个)"
                            },
                            style = MaterialTheme.typography.titleMedium
                        )
                    }

                    // 按制式筛选: 5G / 4G / 3G / 2G / 全部, 默认 4G, 在去重之后再筛
                    item {
                        Row {
                            listOf("5G", "4G", "3G", "2G", "全部").forEach { g ->
                                FilterChip(
                                    selected = state.genFilter == g,
                                    onClick = { vm.setGenFilter(g) },
                                    label = { Text(g) },
                                    modifier = Modifier.padding(end = 4.dp)
                                )
                            }
                        }
                    }

                    // 筛完没有基站: 别留空白列表, 给一句提示
                    if (state.towers.isEmpty() && state.totalTowerCount > 0 && !state.isLoading) {
                        item {
                            Text(
                                if (state.genFilter != "全部") "该制式下没有基站，试试选全部"
                                else "附近没有基站"
                            )
                        }
                    }

                    // 基站列表
                    // 流畅度: 稳定 key + contentType, 列表滚动/筛选时 Compose 只重组变化的卡片,
                    // 不再 50 张卡全量重组; 卡片抽成独立 TowerCard, 输入框打字等无关状态变化时跳过。
                    items(
                        state.towers,
                        key = { "${it.radio}-${it.mcc}-${it.mnc}-${it.lac}-${it.cid}" },
                        contentType = { "tower" }
                    ) { tower ->
                        TowerCard(tower) {
                            // 点一下在地图 App 里看基站位置
                            val uri = Uri.parse("geo:${tower.lat},${tower.lon}?q=${tower.lat},${tower.lon}(${tower.radioName})")
                            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                        }
                    }

                    // 当前基站 (本机), 放在列表最下面, 随整屏一起滚动。
                    // v1.9 起这里是纯文字, 没有任何按钮: 缺权限时显示下面这句,
                    // 有权限但读不到时显示"本机暂时读不到", 读到了显示真实基站。
                    // 权限在首次启动时已自动申请过一次, 不用再点。
                    item {
                        when {
                            missingPermissions.isNotEmpty() -> {
                                Text(
                                    "当前基站：未获得定位+电话权限，请在系统设置里开启",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 8.dp)
                                )
                            }
                            current == null -> {
                                Text(
                                    if (currentReadDone) "当前基站：本机暂时读不到"
                                    else "当前基站：正在读取…",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 8.dp)
                                )
                            }
                            else -> {
                                val c = current
                                if (c != null) {
                                    Text(
                                        "当前基站: ${c.radio} MCC ${c.mcc} MNC ${c.mnc} CID ${c.cid} 信号 ${c.signalDbm} dBm",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 单张基站卡片抽出来: 参数稳定时 Compose 可跳过重组, 50 张卡滚动/筛选更流畅 */
@Composable
private fun TowerCard(tower: CellTower, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable { onClick() }
    ) {
        Column(Modifier.padding(12.dp)) {
            Text("${tower.radioName}  ·  ${tower.operator}", style = MaterialTheme.typography.titleMedium)
            Text("MCC ${tower.mcc}  MNC ${tower.mnc}  LAC ${tower.lac}  CID ${tower.cid}")
            Text("距离 ${CellUtils.formatDistance(tower.distanceMeters)}  ·  覆盖约 ${tower.range}m  ·  采样 ${tower.samples} 次")
            Text("位置: ${tower.lat}, ${tower.lon}")
        }
    }
}
