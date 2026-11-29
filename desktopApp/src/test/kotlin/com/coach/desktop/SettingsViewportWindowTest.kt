package com.coach.desktop

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.tooling.ComposeToolingApi
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.*
import com.coach.desktop.books.ReadingSettings
import com.coach.ui.CoachTheme
import org.junit.Assume.assumeTrue
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Robot
import java.awt.event.InputEvent
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.FutureTask
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, ComposeToolingApi::class)
class SettingsViewportWindowTest {
    @Test fun dataRowsFitTogetherAndReceiveMouseClicksAtBothWindowSizes() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows") && !GraphicsEnvironment.isHeadless())
        val directory = Files.createTempDirectory("settings-viewport")
        val output = Files.createDirectories(Path.of("build/screens/settings-viewport"))
        val preferences = ReadingSettings(directory)
        val profile = LearningProfile(directory, null)
        val sync = SyncDisplay(directory)
        try {
            for (maximized in listOf(false, true)) {
                val window = edt {
                    ComposeWindow().apply {
                        title = "LearningCoach · 设置窗口回归"
                        val scale = graphicsConfiguration.defaultTransform
                        setSize((1360 / scale.scaleX).roundToInt(), (840 / scale.scaleY).roundToInt())
                        setLocationRelativeTo(null)
                        if (maximized) extendedState = Frame.MAXIMIZED_BOTH
                        setContent {
                            CoachTheme(dark = maximized) {
                                var result by remember { mutableStateOf("") }
                                CompositionLocalProvider(
                                    LocalAccountSettings provides { Text("已配对的设备") },
                                    LocalDataSettings provides {
                                        DataSection(profile, sync, result, { result = "已经是最新版本" }, true, {},
                                            openDirectory = { result = "已打开 ${it.fileName}" })
                                    },
                                ) {
                                    HostSettings(directory, onPersonalCourse = {}, preferences = preferences,
                                        onRollback = {}, onClose = {})
                                }
                            }
                        }
                        isVisible = true
                    }
                }
                try {
                    val mode = if (maximized) "maximized-dark" else "1360x840-light"
                    fun click(label: String) = NativeWindowForeground.action {
                        NativeWindowForeground.activate(window)
                        val (x, y) = edt {
                            val target = requireNotNull(find(window, label))
                            val center = target.boundsInWindow.center
                            val scale = window.graphicsConfiguration.defaultTransform
                            val origin = window.contentPane.locationOnScreen
                            origin.x + (center.x / scale.scaleX).roundToInt() to
                                origin.y + (center.y / scale.scaleY).roundToInt()
                        }
                        Robot().apply {
                            mouseMove(x, y)
                            mousePress(InputEvent.BUTTON1_DOWN_MASK)
                            mouseRelease(InputEvent.BUTTON1_DOWN_MASK)
                            waitForIdle()
                        }
                    }
                    await("打开账号与设置") { find(window, "查看数据与关于") != null }
                    edt {
                        val scale = window.graphicsConfiguration.defaultTransform
                        if (maximized) {
                            assertEquals(Frame.MAXIMIZED_BOTH, window.extendedState and Frame.MAXIMIZED_BOTH)
                        } else {
                            assertTrue(abs(window.width * scale.scaleX - 1360) <= 1)
                            assertTrue(abs(window.height * scale.scaleY - 840) <= 1)
                        }
                    }
                    click("查看数据与关于")
                    val labels = listOf("检查更新", "上次同步", "本机数据占用", "打开文件夹")
                    fun visibleTogether(): Boolean {
                        val viewport = find(window, "settings-page")?.boundsInWindow ?: return false
                        return labels.all { label ->
                            val text = find(window, label) ?: return@all false
                            val node = if (label == "检查更新" || label == "打开文件夹") {
                                generateSequence(text) { it.parent }.first { SemanticsActions.OnClick in it.config }
                            } else text
                            val bounds = node.boundsInWindow
                            bounds.width > 0 && bounds.height > 0 &&
                                abs(bounds.width - node.size.width) <= 1 && abs(bounds.height - node.size.height) <= 1 &&
                                bounds.left >= viewport.left && bounds.right <= viewport.right &&
                                bounds.top >= viewport.top && bounds.bottom <= viewport.bottom
                        }
                    }
                    await("$mode 四行同时完整可见", ::visibleTogether)
                    click("检查更新")
                    await("更新结果和四行仍可见") { find(window, "已经是最新版本") != null && visibleTogether() }
                    edt {
                        window.renderImmediately()
                        VerifyHooks.capture(window, output.resolve("$mode.png").toFile())
                        println("SETTINGS_VIEWPORT $mode bounds=${window.bounds} scale=${window.graphicsConfiguration.defaultTransform.scaleX}")
                    }
                    click("打开文件夹")
                    await("打开当前书库目录") { find(window, "已打开 ${directory.fileName}") != null }
                } finally {
                    edt { window.dispose() }
                }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun find(window: ComposeWindow, label: String): SemanticsNode? {
        fun visit(node: SemanticsNode): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.TestTag) == label ||
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith(label) }) return node
            return node.children.firstNotNullOfOrNull(::visit)
        }
        return window.semanticsOwners.firstNotNullOfOrNull { visit(it.unmergedRootSemanticsNode) }
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!edt(condition)) {
            check(System.nanoTime() < deadline) { "等待超时：$label" }
            Thread.sleep(50)
        }
    }

    private fun <T> edt(action: () -> T): T = FutureTask(action).also(SwingUtilities::invokeAndWait).get()
}
