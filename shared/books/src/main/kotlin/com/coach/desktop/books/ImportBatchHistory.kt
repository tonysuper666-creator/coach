package com.coach.desktop.books

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.coach.ui.v7.V7TextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

@Composable
internal fun ImportBatchHistory(
    controller: TextbookController,
    chooseBook: suspend () -> Path?,
    releasePickedBook: (Path) -> Unit,
) {
    val batches by controller.batches.collectAsState()
    if (batches.isEmpty()) return
    var open by remember(controller) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        V7TextButton({ open = !open }, modifier = Modifier.testTag("batch-history-toggle"), ringInside = true) {
            Text(if (open) "收起导入结果" else "查看导入结果")
        }
        if (open) Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
            batches.forEachIndexed { index, batch ->
                Text((if (index == 0) "最近一次" else batch.items.first().name) + " · " + batch.summary,
                    style = MaterialTheme.typography.labelLarge)
                batch.failures.forEach { item ->
                    key(item.id) {
                        var working by remember { mutableStateOf(false) }
                        var available by remember { mutableStateOf(false) }
                        LaunchedEffect(item, working) {
                            available = withContext(Dispatchers.IO) {
                                item.source != null && Files.isRegularFile(item.source) && Files.isReadable(item.source)
                            }
                        }
                        Text("${item.name} · ${item.error}", style = MaterialTheme.typography.bodySmall)
                        Row {
                            if (working) Text("正在处理…", style = MaterialTheme.typography.bodySmall)
                            else {
                                if (available) V7TextButton({
                                    working = true
                                    scope.launch {
                                        try { controller.retryBatchItem(batch.id, item.id)?.join() }
                                        finally { working = false }
                                    }
                                }, modifier = Modifier.testTag("batch-retry"), ringInside = true) { Text("重试") }
                                V7TextButton({
                                    working = true
                                    scope.launch {
                                        try {
                                            chooseBook()?.let { path ->
                                                controller.retryBatchItem(batch.id, item.id, path) { releasePickedBook(path) }?.join()
                                            }
                                        } finally { working = false }
                                    }
                                }, modifier = Modifier.testTag("batch-replace"), ringInside = true) { Text("重新选文件") }
                            }
                        }
                    }
                }
            }
        }
    }
}
