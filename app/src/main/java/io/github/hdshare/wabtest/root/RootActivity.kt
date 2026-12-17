package io.github.hdshare.wabtest.root

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.hdshare.wabtest.core.test.ConfigItem
import io.github.hdshare.wabtest.core.test.ConfigType
import io.github.hdshare.wabtest.core.test.ConfigUiType
import io.github.hdshare.wabtest.core.test.TestItem
import io.github.hdshare.wabtest.util.JsonUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RootActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    RootScreen()
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun RootScreen() {
        var status by remember { mutableStateOf("准备中…") }
        val configs = remember { mutableStateListOf<ConfigItem>() }
        val values = remember { mutableStateListOf<String>() }
        val initial = remember { mutableStateListOf<String>() }
        var store by remember { mutableStateOf<RootExptStore?>(null) }
        val scope = rememberCoroutineScope()

        var retry by remember { mutableStateOf(0) }
        LaunchedEffect(retry) {
            withContext(Dispatchers.IO) {
                try {
                    // 先加载配置列表，root 读取失败也不能白屏
                    val items = assets.open("test.json").bufferedReader().use {
                        JsonUtil.fromJson<List<TestItem>>(it.readText())
                    }.flatMap { it.configs }
                    withContext(Dispatchers.Main) {
                        if (configs.isEmpty()) {
                            configs.addAll(items)
                            values.addAll(items.map { "" })
                        }
                        status = "正在通过 root 读取微信 MMKV…（弹窗请允许）"
                    }
                    val s = RootExptStore.open(this@RootActivity)
                    withContext(Dispatchers.Main) {
                        store = s
                        items.forEachIndexed { i, c -> values[i] = s.getValue(c) ?: "" }
                        initial.clear(); initial.addAll(values)
                        status = "已读取微信 MMKV（uin=***${s.uin.takeLast(3)}），共 ${items.size} 项，改动后点保存写回\n目录：${s.targetDir}"
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        status = "root 读取失败：${e.message}\n确认已给本应用 root 权限、微信已登录，点下方重试"
                    }
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxSize()
                .statusBarsPadding().navigationBarsPadding().padding(16.dp)
        ) {
            Text("WABTest Root 直写（不 Hook）", style = MaterialTheme.typography.titleLarge)
            Text(status, modifier = Modifier.padding(vertical = 8.dp))
            Button(
                onClick = {
                    val s = store ?: return@Button
                    scope.launch(Dispatchers.IO) {
                        try {
                            // 只写真正改动的项：全量写会给未下发项造空值伪造条目，
                            // 也可能把读取后被微信更新的值刷回旧的
                            val dirty = configs.indices.filter { values[it] != initial.getOrNull(it) }
                            dirty.forEach { i -> s.putValue(configs[i], values[i]) }
                            val md5 = s.writeBack()
                            withContext(Dispatchers.Main) {
                                initial.clear(); initial.addAll(values)
                                status = "已写回 ${dirty.size} 项并校验落盘（AppId md5=$md5），冷启动微信生效\n" +
                                    "目录：${s.targetDir}\n若冷启动后仍被服务端下发覆盖，重新保存一次"
                            }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) { status = "写回失败：${e.message}" }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (store == null) "保存并写回微信（root 未就绪）" else "保存并写回微信（会强停微信）") }
            if (store == null) {
                Button(onClick = { retry++ }, modifier = Modifier.fillMaxWidth()) {
                    Text("重试 root 读取")
                }
            }

            LazyColumn(modifier = Modifier.weight(1f)) {
                items(configs.indices.toList()) { i ->
                    val c = configs[i]
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(c.name.ifBlank { c.key })
                            Text("${c.key} = ${values.getOrNull(i) ?: ""}",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Button(onClick = {
                            values[i] = nextValue(c, values[i])
                        }) { Text("切换") }
                    }
                }
            }
        }
    }

    private fun nextValue(c: ConfigItem, cur: String): String = when (c.ui.type) {
        ConfigUiType.SWITCH ->
            if (cur == c.ui.values.on) c.ui.values.off else c.ui.values.on
        ConfigUiType.SINGLE_CHOICE -> {
            val opts = c.ui.options.map { it.value }
            if (opts.isEmpty()) cur else opts[(opts.indexOf(cur) + 1).mod(opts.size)]
        }
        ConfigUiType.INPUT -> if (cur == "1") "0" else "1"
    }
}
