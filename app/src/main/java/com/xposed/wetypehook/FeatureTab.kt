package com.xposed.wetypehook

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Badge
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme


internal fun LazyListScope.FeatureTabContent(
    onOpenSubPage: (SettingsSubPage) -> Unit,
    colorosAiWriterEnabled: Boolean,
    onColorosAiWriterEnabledChange: (Boolean) -> Unit,
    disableHotUpdate: Boolean,
    onDisableHotUpdateChange: (Boolean) -> Unit,
    hideBackgroundInCandidateMode: Boolean,
    onHideBackgroundInCandidateModeChange: (Boolean) -> Unit,
    composingCursorEditEnabled: Boolean,
    onComposingCursorEditEnabledChange: (Boolean) -> Unit,
    receiveAlpha: Boolean,
    onReceiveAlphaChange: (Boolean) -> Unit,
    activationStatus: ModuleActivationTracker.ActivationStatus,
    onExportConfig: () -> Unit,
    onRestoreDefaults: () -> Unit
) {
    // 1. 剪贴板增强卡片
    item {
        Card(
            modifier = Modifier.padding(horizontal = 16.dp),
            insideMargin = PaddingValues(0.dp)
        ) {
            ArrowPreference(
                title = "剪贴板增强",
                summary = "条目保留、搜索、图片缩略图与备份恢复",
                onClick = { onOpenSubPage(SettingsSubPage.CLIPBOARD) }
            )
        }
    }

    // 2. Asr2api 卡片
    item {
        Card(
            modifier = Modifier.padding(horizontal = 16.dp),
            insideMargin = PaddingValues(0.dp)
        ) {
            ArrowPreference(
                title = "Asr2api",
                summary = "将微信输入法的语音识别接入系统识别服务",
                onClick = { onOpenSubPage(SettingsSubPage.VOICE) }
            )
        }
    }

    // 3. ColorOS 系统联动卡片
    item {
        SmallTitle(text = "ColorOS 系统联动")
        Card(
            modifier = Modifier.padding(horizontal = 16.dp),
            insideMargin = PaddingValues(0.dp)
        ) {
            Column {
                SwitchPreference(
                    title = "开启 ColorOS AI写",
                    summary = "工具栏与下滑手势的 AI 写作入口（需勾选 aiwriter 作用域）",
                    checked = colorosAiWriterEnabled,
                    onCheckedChange = onColorosAiWriterEnabledChange
                )
            }
        }
    }

    // 4. 背景显示卡片
    item {
        SmallTitle(text = "背景显示")
        Card(
            modifier = Modifier.padding(horizontal = 16.dp),
            insideMargin = PaddingValues(0.dp)
        ) {
            Column {
                SwitchPreference(
                    title = "硬件键盘模式隐藏背景",
                    summary = "软键盘收成悬浮候选栏时隐藏背景，避免盖住整屏",
                    checked = hideBackgroundInCandidateMode,
                    onCheckedChange = onHideBackgroundInCandidateModeChange
                )
            }
        }
    }

    // 4.5. 拼音编辑增强卡片
    item {
        SmallTitle(text = "输入体验")
        Card(
            modifier = Modifier.padding(horizontal = 16.dp),
            insideMargin = PaddingValues(0.dp)
        ) {
            Column {
                SwitchPreference(
                    title = "输入框内拼音光标编辑",
                    summary = "候选上屏时点击输入框或左右滑动键盘移动光标并插入删除",
                    checked = composingCursorEditEnabled,
                    onCheckedChange = onComposingCursorEditEnabledChange
                )
            }
        }
    }

    // 5. 进阶系统防护卡片
    item {
        SmallTitle(text = "进阶系统防护")
        Card(
            modifier = Modifier.padding(horizontal = 16.dp),
            insideMargin = PaddingValues(0.dp)
        ) {
            Column {
                SwitchPreference(
                    title = stringResource(R.string.settings_disable_hot_update_title),
                    summary = stringResource(R.string.settings_disable_hot_update_desc),
                    checked = disableHotUpdate,
                    onCheckedChange = onDisableHotUpdateChange
                )
            }
        }
    }

    // 6. 配置备份卡片
    item {
        SmallTitle(text = "配置备份")
        Card(
            modifier = Modifier.padding(horizontal = 16.dp),
            insideMargin = PaddingValues(0.dp)
        ) {
            Column {
                ArrowPreference(
                    title = "导出配置",
                    summary = "导出全部设置为 JSON，含密钥，请妥善保管",
                    onClick = onExportConfig
                )
            }
        }
    }

    // 7. 关于与重置卡片
    item {
        val context = LocalContext.current
        SmallTitle(text = "关于与重置")
        Card(
            modifier = Modifier.padding(horizontal = 16.dp),
            insideMargin = PaddingValues(0.dp)
        ) {
            Column {
                SwitchPreference(
                    title = stringResource(R.string.settings_receive_alpha_title),
                    summary = stringResource(R.string.settings_receive_alpha_desc),
                    checked = receiveAlpha,
                    onCheckedChange = onReceiveAlphaChange
                )
                BasicComponent(
                    title = "模块版本",
                    summary = "v${BuildConfig.VERSION_NAME} (Code ${BuildConfig.VERSION_CODE})",
                    endActions = {
                        Badge(
                            containerColor = if (activationStatus.isActive) ComposeColor(0xFF4F9A71) else ComposeColor(0xFFC86F67),
                            contentColor = ComposeColor.White
                        ) {
                            Text(text = if (activationStatus.isActive) "已激活" else "未激活")
                        }
                    }
                )
                ArrowPreference(
                    title = stringResource(R.string.settings_visit_github_title),
                    summary = "https://github.com/Costben/WeType-Enhance",
                    titleColor = BasicComponentDefaults.titleColor(
                        color = MiuixTheme.colorScheme.primary
                    ),
                    onClick = {
                        val intent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://github.com/Costben/WeType-Enhance")
                        )
                        context.startActivity(intent)
                    }
                )
                ArrowPreference(
                    title = stringResource(R.string.settings_reset_title),
                    summary = stringResource(R.string.settings_reset_desc),
                    onClick = onRestoreDefaults
                )
            }
        }
    }
}
