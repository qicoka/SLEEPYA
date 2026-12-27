package org.xmsleep.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.xmsleep.app.gdg.GdgCatalog
import org.xmsleep.app.gdg.GdgPlayer
import org.xmsleep.app.gdg.GdgSourceConfig
import org.xmsleep.app.gdg.GdgStorage
import org.xmsleep.app.ui.components.FrostedGlassSheet
import org.xmsleep.app.ui.components.FrostedPopup

/**
 * 郭德纲相声 MP3 地址设置弹窗。
 * APK 不内置个人仓库地址，由用户填写自己的目录与可选的 GitHub 访问令牌。
 */
@Composable
fun GdgSourceDialog(
    onDismiss: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    var baseUrl by remember { mutableStateOf(GdgSourceConfig.getBaseUrl(context)) }
    var token by remember { mutableStateOf(GdgSourceConfig.getToken(context)) }
    var testing by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var showHelp by remember { mutableStateOf(false) }
    var storageReady by remember { mutableStateOf(GdgStorage.canWrite(context)) }

    fun applyConfig() {
        GdgSourceConfig.save(context, baseUrl, token)
        val player = GdgPlayer.getInstance(context)
        player.onConfigChanged()
        if (baseUrl.isNotBlank()) {
            scope.launch {
                GdgCatalog.refreshFromRemote(context).onSuccess { player.setEpisodes(it, replace = true) }
            }
        }
    }

    FrostedPopup(visible = true) {
        FrostedGlassSheet(
            visible = true,
            onDismissRequest = onDismiss
        ) {
            Text(
                "郭德纲相声 MP3 地址",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "填写你自己存放 catalog.json 和编号 MP3 的目录地址；私有 GitHub 仓库需同时填写访问令牌。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        if (storageReady) "下载目录：手机 Music/SLEEPYA（可写入）"
                        else "下载目录：手机 Music/SLEEPYA（需开启所有文件访问权限）",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (storageReady) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f)
                    )
                    if (!storageReady) {
                        TextButton(
                            onClick = {
                                GdgStorage.managePermissionIntent(context)?.let { intent ->
                                    runCatching { context.startActivity(intent) }
                                }
                                storageReady = GdgStorage.canWrite(context)
                            }
                        ) {
                            Text("开启权限")
                        }
                    }
                }

                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("MP3 文件基础地址") },
                    placeholder = { Text("https://raw.githubusercontent.com/<用户名>/<仓库名>/main/mp3/") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("GitHub 访问令牌（私有仓库必填）") },
                    placeholder = { Text("github_pat_...") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            scope.launch {
                                testing = true
                                status = null
                                applyConfig()
                                val result = GdgCatalog.testConnection(context)
                                status = result.fold(
                                    onSuccess = { "✓ $it" },
                                    onFailure = { "✗ ${it.message ?: "连接失败"}" }
                                )
                                testing = false
                            }
                        },
                        enabled = !testing && baseUrl.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        if (testing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Text("测试连接")
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            baseUrl = GdgSourceConfig.DEFAULT_BASE_URL
                            token = ""
                            status = null
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("恢复默认")
                    }
                }

                status?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (it.startsWith("✓")) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error
                    )
                }

                Button(
                    onClick = {
                        applyConfig()
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("保存设置")
                }

                TextButton(
                    onClick = { showHelp = !showHelp },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (showHelp) "收起配置说明" else "私有仓库配置说明")
                }

                if (showHelp) {
                    Text(
                        "1. 在 GitHub 新建一个 Private 仓库，把 mp3/ 目录（catalog.json 与 001.mp3 等编号文件）推送到 main 分支。\n" +
                        "2. 在 GitHub → Settings → Developer settings → Personal access tokens 创建 fine-grained PAT，只授予该仓库 Contents: Read-only。\n" +
                        "3. 基础地址填 https://raw.githubusercontent.com/<用户名>/<仓库名>/main/mp3/ ，PAT 填到上方「访问令牌」；仅加密保存在本机，不会上传。\n" +
                        "4. 也可使用任意可直接访问的 HTTP 目录（如自建 NAS/图床/CDN），此时令牌留空即可。\n" +
                        "5. 若测试返回 401/404，说明令牌无效、权限不足，或仓库里还没有上传 mp3 文件。\n" +
                        "6. 播放时使用多线程 Range 分块下载到手机公共目录 Music/SLEEPYA/.parts，边下边播，整集完成后成为 Music/SLEEPYA/NNN.mp3；点「下一曲」按「1 次本地完整集 + 3 次云端新集」循环，本地没有完整集时也走云端。Android 11 及以上需开启「所有文件访问权限」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
