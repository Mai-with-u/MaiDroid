package org.maiwithu.maidroid.ui.component

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import org.maiwithu.maidroid.ui.theme.IconRoseAlert
import org.maiwithu.maidroid.ui.theme.TextMuted
import org.maiwithu.maidroid.ui.theme.TextSizes

/** 本地终端和 SSH 都能直接改写容器文件，只在用户主动确认后开放。 */
@Composable
internal fun AdvancedAccessDialog(action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    MaiDialog(
        title = "$action？",
        subtitle = "高级功能，请谨慎操作",
        icon = FlatFeatureIcons.ContainerSsh,
        iconBackground = IconRoseAlert,
        onDismissRequest = onDismiss,
        footer = {
            MaiDialogButtonRow {
                MaiDialogButton(
                    text = "取消",
                    style = MaiDialogButtonStyle.Secondary,
                    modifier = Modifier.weight(1f),
                    onClick = onDismiss
                )
                MaiDialogButton(
                    text = "确认$action",
                    style = MaiDialogButtonStyle.Danger,
                    modifier = Modifier.weight(1f),
                    onClick = onConfirm
                )
            }
        }
    ) {
        Text(
            text = "运行不熟悉的命令或用第三方压缩包覆盖容器文件，可能导致数据丢失、与未来更新不兼容、损坏手机，甚至“地球爆炸”。",
            color = TextMuted,
            fontSize = TextSizes.Body,
            lineHeight = 20.sp
        )
        Text(
            text = "除非你明确知道自己在做什么，否则建议先导出诊断包，加入 QQ 群反馈或在 GitHub 提交 Issue。",
            color = TextMuted,
            fontSize = TextSizes.Body,
            lineHeight = 20.sp
        )
    }
}
