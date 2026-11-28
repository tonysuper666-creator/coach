package com.coach.desktop

import androidx.compose.runtime.tooling.ComposeToolingApi
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.coach.desktop.books.*
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * TON-1985 (不打扰): dropping several files on the home window goes through the window's AWT drop target, imports each file
 * as its own book straight away (no 「怎么归类」 question first), and only afterwards offers 合并成课程 / 建成书单 on the toast.
 * Synthetic, self-written files only.
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class, ComposeToolingApi::class)
class HomeMultiDropLiveWindowTest {
    @Test
    fun threeFilesDroppedOnTheWindowBecomeThreeBooksWithoutAQuestionFirst() {
        assumeTrue("Live ComposeWindow verification requires a non-headless desktop display", !GraphicsEnvironment.isHeadless())
        val root = Files.createTempDirectory("coach-ton1985-drop-")
        val library = TextbookLibrary(root.resolve("library"), lazyPdfExtras = false)
        val controller = TextbookController(library)
        val window = edt {
            ComposeWindow().apply {
                title = "LearningCoach · TON-1985 multi drop"
                val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
                setBounds(screen.x + 20, screen.y + 20, minOf(1280, screen.width - 40), minOf(820, screen.height - 80))
                setContent { WindowsTextbookHost(controller) { null } }
                isVisible = true
            }
        }
        try {
            val drop = root.resolve("drop").also(Files::createDirectories)
            val files = listOf(
                "week1-slides" to "Introduction to demand elasticity and how prices move quantities.",
                "week2-notes" to "Adverse selection in insurance markets and why premiums unravel.",
                "week3-reading" to "Moral hazard, deductibles and the cost of covering routine care.",
            ).map { (name, body) ->
                drop.resolve("$name.md").also { Files.writeString(it, "# $name\n\n$body\n\nA second paragraph keeps the page from being a title page.") }
            }
            runBlocking { controller.load() }
            waitFor("empty home") { node(window, "windows-host") != null && controller.state.value.initialized }
            assertEquals(0, library.catalog().size)

            dropFiles(window, files)

            // The question bar is gone for good: at no point after the drop does it show up.
            var barSeen = false
            waitFor("three books imported and the toast shown") {
                if (node(window, "multi-drop-bar") != null) barSeen = true
                controller.state.value.let { !it.busy && it.catalog.size == 3 && it.importNotice != null } &&
                    node(window, "book-import-toast") != null
            }
            assertTrue(!barSeen, "the old 「怎么归类」 question bar must not appear")
            assertNull(node(window, "multi-drop-bar"))
            assertEquals(3, library.catalog().size, "each dropped file is its own book")
            assertEquals(0, controller.state.value.collections.size, "nothing is grouped until the user asks")
            assertNotNull(node(window, "import-toast-course"), "the toast offers 合并成课程")
            assertNotNull(node(window, "import-toast-booklist"), "the toast offers 建成书单")
        } finally {
            edt { window.dispose() }
            root.toFile().deleteRecursively()
        }
    }

    /** Drives the window's real AWT drop target (the one the host's file-drop modifier installs). */
    private fun dropFiles(window: ComposeWindow, files: List<Path>) {
        val transferable = object : Transferable {
            override fun getTransferDataFlavors() = arrayOf(DataFlavor.javaFileListFlavor)
            override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.javaFileListFlavor
            override fun getTransferData(flavor: DataFlavor): Any = files.map { it.toFile() }
        }
        edt {
            fun targets(c: Component): List<Component> =
                listOfNotNull(c.takeIf { it.dropTarget != null }) + ((c as? Container)?.components.orEmpty().flatMap(::targets))
            val target = requireNotNull(targets(window).lastOrNull()) { "window has no drop target" }
            val dropTarget = target.dropTarget
            val at = Point(target.width / 2, target.height / 2)
            val context = dropTarget.dropTargetContext
            val action = DnDConstants.ACTION_COPY
            val drag = object : DropTargetDragEvent(context, at, action, action) {
                override fun getTransferable() = transferable
                override fun getCurrentDataFlavors() = transferable.transferDataFlavors
                override fun getCurrentDataFlavorsAsList() = transferable.transferDataFlavors.toList()
                override fun isDataFlavorSupported(df: DataFlavor) = transferable.isDataFlavorSupported(df)
                override fun acceptDrag(dragOperation: Int) {}
                override fun rejectDrag() {}
            }
            dropTarget.dragEnter(drag)
            dropTarget.dragOver(drag)
            dropTarget.drop(object : DropTargetDropEvent(context, at, action, action) {
                override fun getTransferable() = transferable
                override fun getCurrentDataFlavors() = transferable.transferDataFlavors
                override fun getCurrentDataFlavorsAsList() = transferable.transferDataFlavors.toList()
                override fun isDataFlavorSupported(df: DataFlavor) = transferable.isDataFlavorSupported(df)
                override fun acceptDrop(dropAction: Int) {}
                override fun rejectDrop() {}
                override fun dropComplete(success: Boolean) { check(success) { "drop rejected" } }
            })
        }
    }

    private fun nodes(window: ComposeWindow): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        val owners = window.semanticsOwners + ownedDialogs(window).flatMap { it.semanticsOwners }
        return owners.flatMap { walk(it.unmergedRootSemanticsNode) }
    }

    private fun ownedDialogs(window: java.awt.Window): List<ComposeDialog> = window.ownedWindows
        .filter { it.isVisible }.flatMap { listOfNotNull(it as? ComposeDialog) + ownedDialogs(it) }

    private fun node(window: ComposeWindow, tag: String) =
        edt { nodes(window).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag } }

    private fun waitFor(label: String, timeoutSeconds: Long = 60, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L
        while (!runCatching(condition).getOrDefault(false)) {
            check(System.nanoTime() < deadline) { "Timed out waiting for: $label" }
            Thread.sleep(50)
        }
    }

    private fun <T> edt(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }
}
