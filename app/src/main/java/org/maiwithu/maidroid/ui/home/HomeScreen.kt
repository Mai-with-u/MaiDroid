package org.maiwithu.maidroid.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import kotlinx.coroutines.delay
import org.maiwithu.maidroid.maibot.MaiBotProcessStatus
import org.maiwithu.maidroid.maibot.update.MaiBotUpdateState
import org.maiwithu.maidroid.permission.PermissionActions
import org.maiwithu.maidroid.permission.PermissionState
import org.maiwithu.maidroid.ui.component.LocalBottomNavigationClearance
import org.maiwithu.maidroid.ui.component.appPageBackground
import org.maiwithu.maidroid.ui.component.horizontalSlideTransition
import org.maiwithu.maidroid.ui.component.rememberSurfaceBackdrop
import org.maiwithu.maidroid.ui.component.rememberThemedLayerBackdrop
import org.maiwithu.maidroid.ui.extension.ExtensionsPage
import org.maiwithu.maidroid.ui.platform.MessagePlatformsPage
import org.maiwithu.maidroid.ui.settings.SettingsPage
import org.maiwithu.maidroid.ui.terminal.TerminalOutputScreen
import org.maiwithu.maidroid.ui.theme.CardSurface
import org.maiwithu.maidroid.ui.theme.PageBackground

// 唤醒页还在时（WebUI 离线），每隔这么久自动唤醒一次 MaiBot。
internal const val WakeRetryIntervalMillis = 30_000L

/**
 * OOBE 完成后的主页。WebUI 第一次上线前盖着唤醒页（开机自检画面，每 30 秒自动唤醒一次 MaiBot），
 * 自检走完或点 SKIP 后切到四栏外壳（WebUI、消息平台、扩展组件、设置）：竖屏在 WebUI 页签展现为侧边可拖拽与重力换边的灵动胶囊，
 * 切到其余页签时平滑形变为底栏 + 右下角终端按钮；横屏导航固定在左侧，悬浮导航采用液态玻璃实时采样页面。
 */
@Composable
internal fun HomeScreen(
    webUiOnline: Boolean,
    versionName: String,
    onWakeMai: (showToast: Boolean) -> Unit,
    onPetSettingsOpened: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    maiBotStatus: MaiBotProcessStatus = MaiBotProcessStatus(),
    // 只在这次启动要自动升级 MaiBot（MaiDroid 刚更新过）时传入，唤醒页据此多显示一行升级进度
    maiBotUpdate: MaiBotUpdateState? = null,
    terminalLogs: List<String> = emptyList(),
    permissionState: PermissionState = PermissionState(),
    permissionActions: PermissionActions = PermissionActions()
) {
    // 唤醒页盖在四栏外壳上面。tabsVisible：自检走完或点了 SKIP，唤醒页开始收尾、自动唤醒停止；
    // 等唤醒页的快门完全拉开，wakePageVisible 变 false，把这一层移除。
    var tabsVisible by rememberSaveable { mutableStateOf(false) }
    var wakePageVisible by rememberSaveable { mutableStateOf(true) }
    // WebUI 一上线就先把外壳组合在唤醒页底下：WebView 趁自检收尾的一两秒把网页加载好，快门拉开时直接是加载完的页面。
    // 组合后不再撤掉，WebUI 短暂掉线也不会让 WebView 重新加载。
    var shellComposed by rememberSaveable { mutableStateOf(false) }
    var selectedTab by rememberSaveable { mutableStateOf(HomeTab.WebUi) }
    var showTerminalOutput by rememberSaveable { mutableStateOf(false) }

    // 助理发起的设置请求留到桌宠详情实际打开后消费，冷启动和返回已有任务共用此路径。
    LaunchedEffect(onPetSettingsOpened != null) {
        if (onPetSettingsOpened != null) {
            selectedTab = HomeTab.Extensions
            tabsVisible = true
            showTerminalOutput = false
        }
    }

    LaunchedEffect(webUiOnline) {
        if (webUiOnline) shellComposed = true
    }

    LaunchedEffect(tabsVisible, webUiOnline) {
        if (tabsVisible || webUiOnline) return@LaunchedEffect

        while (true) {
            onWakeMai(false)
            delay(WakeRetryIntervalMillis)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .appPageBackground(PageBackground)
    ) {
        if (shellComposed || tabsVisible) {
            HomeTabsShell(
                onPetSettingsOpened = onPetSettingsOpened,
                selectedTab = selectedTab,
                webUiOnline = webUiOnline,
                versionName = versionName,
                terminalLogs = terminalLogs,
                permissionState = permissionState,
                permissionActions = permissionActions,
                onTabSelected = { selectedTab = it },
                onWakeMai = onWakeMai,
                lowBatteryPaused = maiBotStatus.lowBatteryPaused,
                onTerminalDismiss = { showTerminalOutput = false },
                showTerminalOutput = showTerminalOutput,
                onTerminalClick = { showTerminalOutput = true },
                modifier = Modifier.fillMaxSize()
            )
        }

        if (wakePageVisible) {
            WakeMaiPage(
                webUiOnline = webUiOnline,
                maiBotStatus = maiBotStatus,
                versionName = versionName,
                maiBotUpdate = maiBotUpdate,
                leaving = tabsVisible,
                // 自检走完（WebUI 已上线）或点了 SKIP：外壳先在底下就位并停在 WebUI 页签，唤醒页开始收尾。
                // 点 SKIP 进来时 WebUI 可能还没上线，WebUI 页签会显示离线状态，自动唤醒也随之停止，改由那里的按钮手动唤醒。
                onFinished = {
                    if (!tabsVisible) {
                        selectedTab = HomeTab.WebUi
                        tabsVisible = true
                    }
                },
                onLeft = { wakePageVisible = false },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

/**
 * 四栏外壳：页面内容通过 AndroidLiquidGlass 的 layerBackdrop 录制进实时背景层，
 * 悬浮在上面的导航据此做折射液态玻璃/高斯模糊；WebView 跨标签保留，切回来不重新加载。
 * 窗口宽大于高时导航改为左侧悬浮竖栏（见 homeUsesNavigationRail）：页面仍铺满整宽，内容让出侧栏宽度，
 * 静止时不被侧栏盖住，切换标签时整页滑过侧栏的玻璃底下。
 * 横屏摄像头挖孔转到屏幕左右两侧，整个外壳左右让开安全区：导航栏和页面都不会画进挖孔。
 */
@Composable
private fun HomeTabsShell(
    onPetSettingsOpened: (() -> Unit)?,
    selectedTab: HomeTab,
    webUiOnline: Boolean,
    versionName: String,
    terminalLogs: List<String>,
    permissionState: PermissionState,
    permissionActions: PermissionActions,
    showTerminalOutput: Boolean,
    onTabSelected: (HomeTab) -> Unit,
    onWakeMai: (showToast: Boolean) -> Unit,
    onTerminalClick: () -> Unit,
    onTerminalDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    lowBatteryPaused: Boolean = false
) {
    val homeBackdrop = rememberThemedLayerBackdrop(PageBackground)
    val webUiTabState = rememberWebUiTabState(isWebUiTabSelected = selectedTab == HomeTab.WebUi)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .appPageBackground(PageBackground)
    ) {
        val useRail = homeUsesNavigationRail(maxWidth.value, maxHeight.value)

        val density = LocalDensity.current
        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val layoutDirection = LocalLayoutDirection.current
        val safeLeft = with(density) { WindowInsets.safeDrawing.getLeft(this, layoutDirection).toDp() }
        val safeRight = with(density) { WindowInsets.safeDrawing.getRight(this, layoutDirection).toDp() }

        // 切换页签或打开全屏终端前先清焦点并收起软键盘，避免退场的 GeckoView/输入框带着焦点卸载或残留软键盘。
        val selectTab = remember(onTabSelected, focusManager, keyboard) {
            { target: HomeTab ->
                focusManager.clearFocus(force = true)
                keyboard?.hide()
                onTabSelected(target)
            }
        }
        val openTerminal = remember(onTerminalClick, focusManager, keyboard) {
            {
                focusManager.clearFocus(force = true)
                keyboard?.hide()
                onTerminalClick()
            }
        }
        // WebUI 页签使用独立关闭的整屏录制，改用网页底色（冷启动尚未上报时兜底柔暗 CardSurface）给悬浮导航做零拷贝采样。
        val recordHomeBackdrop = selectedTab != HomeTab.WebUi
        val webUiNavBackdrop = rememberSurfaceBackdrop(webUiTabState.pageBackground ?: CardSurface)
        val navBackdrop: Backdrop = if (recordHomeBackdrop) homeBackdrop else webUiNavBackdrop

        // 横屏时页面内容左边让出侧栏的宽度；让出的那一条留在页面里，跟着页面一起滑动。
        val pageStartClearance = if (useRail) HomeNavigationRailWidth else 0.dp
        // 横屏侧栏不盖住页面底部，列表末尾只留一点呼吸空间；竖屏按悬浮底栏的高度留白。
        val bottomClearance = if (useRail) RailBottomClearance else LocalBottomNavigationClearance.current

        Box(
            modifier = Modifier
                .fillMaxSize()
                .absolutePadding(left = safeLeft, right = safeRight)
        ) {
            // 四个页面铺满整块，横竖屏共用同一处组合（转向不重建 WebView）；非 WebUI 页签才实时录制底层像素供导航折射。
            CompositionLocalProvider(LocalBottomNavigationClearance provides bottomClearance) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .appPageBackground(PageBackground)
                        .then(if (recordHomeBackdrop) Modifier.layerBackdrop(homeBackdrop) else Modifier)
                ) {
                    AnimatedContent(
                        targetState = selectedTab,
                        modifier = Modifier
                            .fillMaxSize()
                            .appPageBackground(PageBackground),
                        transitionSpec = { horizontalSlideTransition(forward = targetState >= initialState, dampingRatio = 0.82f) },
                        label = "HomeTabTransition"
                    ) { tab ->
                        when (tab) {
                            HomeTab.WebUi -> WebUiTabPage(
                                webUiOnline = webUiOnline,
                                onWakeMai = { onWakeMai(true) },
                                state = webUiTabState,
                                lowBatteryPaused = lowBatteryPaused,
                                terminalLogs = terminalLogs,
                                startClearance = pageStartClearance,
                                modifier = Modifier.fillMaxSize()
                            )

                            HomeTab.Platforms -> MessagePlatformsPage(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(start = pageStartClearance)
                            )

                            HomeTab.Extensions -> ExtensionsPage(
                                onPetSettingsOpened = onPetSettingsOpened,
                                webUiOnline = webUiOnline,
                                permissionState = permissionState,
                                permissionActions = permissionActions,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(start = pageStartClearance)
                            )

                            HomeTab.Settings -> SettingsPage(
                                webUiOnline = webUiOnline,
                                versionName = versionName,
                                permissionState = permissionState,
                                permissionActions = permissionActions,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(start = pageStartClearance)
                            )
                        }
                    }
                }
            }

            if (useRail) {
                // 横屏：侧栏悬浮在页面左侧 -> 切换标签时页面整页滑动，从侧栏的液态玻璃底下滑过。
                HomeNavigationRail(
                    selectedTab = selectedTab,
                    backdrop = navBackdrop,
                    onTabSelected = selectTab,
                    onTerminalClick = openTerminal,
                    onRefreshWebUi = if (selectedTab == HomeTab.WebUi) webUiTabState::reload else null,
                    modifier = Modifier.align(Alignment.CenterStart)
                )
            } else {
                // 竖屏一体化导航：在 WebUI 页签展示侧边可拖拽/传感器换边的灵动胶囊，切向其他页签时直接形变飞入底部四栏（终端按钮同步分离就位），切回时原路飞回离开前所在侧。
                HomePortraitNavigation(
                    selectedTab = selectedTab,
                    backdrop = navBackdrop,
                    onRefreshWebUi = webUiTabState::reload,
                    onTabSelected = selectTab,
                    onTerminalClick = openTerminal,
                    modifier = Modifier.matchParentSize()
                )
            }
        }

        // 终端输出页盖在整个外壳最上层（含导航），内部仅在可见时按需订阅日志流。
        TerminalOutputScreen(
            visible = showTerminalOutput,
            logs = null,
            onDismiss = onTerminalDismiss
        )
    }
}

/** 横屏侧栏模式下列表末尾的留白：导航不盖住页面，只留一点让最后一项不贴底。 */
private val RailBottomClearance = 16.dp
