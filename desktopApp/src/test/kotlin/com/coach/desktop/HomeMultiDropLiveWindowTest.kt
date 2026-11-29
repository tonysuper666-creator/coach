package com.coach.desktop

import androidx.compose.runtime.tooling.ComposeToolingApi
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.SemanticsActions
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    @Test
    fun brokenFileBetweenGoodBooksCanBeReplacedAfterReopening() {
        assumeTrue(!GraphicsEnvironment.isHeadless())
        val root = Files.createTempDirectory("coach-batch-repair-")
        val directory = root.resolve("library")
        val library = TextbookLibrary(directory, lazyPdfExtras = true)
        val first = TextbookController(library)
        val replacement = root.resolve("four.md").also { Files.writeString(it, "# Four\\n\\nReplacement chapter.") }
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        fun open(controller: TextbookController) = edt {
            ComposeWindow().apply {
                title = "LearningCoach · batch repair"
                setSize(1050, 760)
                setContent { WindowsTextbookHost(controller) { replacement } }
                isVisible = true
            }
        }
        var window = open(first)
        try {
            val good = (1..3).map { n ->
                root.resolve("sample-$n.md").also { Files.writeString(it, "# Unit $n\\n\\nSynthetic reading sample $n.") }
            }
            val bad = root.resolve("partial.pdf").also { Files.writeString(it, "%PDF-1.7\\ntruncated") }
            waitFor("home") { first.state.value.initialized && node(window, "windows-host") != null }
            dropFiles(window, listOf(good[0], bad, good[1], good[2]))
            waitFor("partial receipt") { first.state.value.catalog.size == 3 && node(window, "book-import-toast") != null }
            val partial = first.batches.value.single()
            assertEquals("成功 3 份，失败 1 份", partial.summary)
            assertEquals(bad.fileName.toString(), partial.failures.single().name)
            assertTrue(partial.failures.single().error!!.isNotBlank())
            click(window, "book-import-toast-close")
            click(window, "batch-history-toggle")
            waitFor("retry available") { node(window, "batch-retry") != null }
            click(window, "batch-retry")
            waitFor("failure reported again") { node(window, "book-import-toast") != null }
            val ids = partial.successes
            for (id in ids) {
                library.saveReadSpot(id, 1, 3)
                val quote = library.book(id).pages.first().text.take(1)
                val note = BookNoteRecord("note", "v1", 1, 0, 1, quote, "local note", id, 0)
                assertEquals(BookNoteWriteResult.Saved(1), library.saveNote(id, note, 0, "first"))
            }
            val notes = ids.associateWith(library::allNotes)
            edt { window.dispose() }
            Files.delete(bad)
            val reopened = TextbookLibrary(directory, extractBook = { path, format, title, _, control ->
                entered.countDown()
                check(proceed.await(30, TimeUnit.SECONDS))
                TextbookExtraction.extractForStaging(path, format, title, control)
            })
            val second = TextbookController(reopened)
            window = open(second)
            click(window, "batch-history-toggle")
            waitFor("missing original") { node(window, "batch-replace") != null }
            assertNull(node(window, "batch-retry"))
            click(window, "batch-replace")
            assertTrue(entered.await(20, TimeUnit.SECONDS))
            assertNull(second.retryBatchItem(partial.id, partial.failures.single().id, replacement))
            assertTrue(!second.state.value.busy)
            runBlocking { second.openBook(ids.first()) }
            assertEquals(BookScreen.READER, second.state.value.screen)
            assertTrue(edt { ownedDialogs(window).isEmpty() })
            proceed.countDown()
            waitFor("completed receipt") { second.state.value.catalog.size == 4 && second.batches.value.single().failures.isEmpty() }
            assertEquals(BookScreen.READER, second.state.value.screen)
            assertEquals(ids.first(), second.state.value.book?.id)
            val persisted = TextbookLibrary(directory)
            val finalBatch = ImportBatchStore(persisted).read().single()
            assertEquals(4, finalBatch.successes.distinct().size)
            assertEquals(finalBatch.successes.toSet(), persisted.catalog().map { it.id }.toSet())
            assertEquals(ids, finalBatch.successes.filter { it in ids })
            assertEquals(notes, ids.associateWith(persisted::allNotes))
            ids.forEach { assertEquals(1 to 3, persisted.savedReadSpot(it)) }
        } finally {
            proceed.countDown()
            edt { window.dispose() }
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun interruptedReceiptRecognizesCommittedBookAfterSourceDisappears() {
        val root = Files.createTempDirectory("coach-batch-interruption-")
        try {
            val directory = root.resolve("library")
            val library = TextbookLibrary(directory)
            val source = root.resolve("ready.md").also { Files.writeString(it, "# Ready\\n\\nSample chapter.") }
            val pending = root.resolve("pending.md")
            val store = ImportBatchStore(library)
            store.start(listOf(source, pending))
            val item = store.read().single().items.first()
            val staged = library.stageBookImport(source, onHashed = { store.hashed(item.id, it) })
            // Stop at the boundary between committing the book and writing its receipt.
            Files.delete(source)
            val reopened = TextbookLibrary(directory)
            val restored = ImportBatchStore(reopened).read().single()
            assertEquals(listOf(staged.book.id), restored.successes)
            assertNull(restored.items.first().source)
            assertEquals(pending, restored.failures.single().source)
            assertEquals(1, reopened.catalog().size)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun click(window: ComposeWindow, tag: String) {
        waitFor(tag) { node(window, tag) != null }
        edt { assertTrue(node(window, tag)!!.config[SemanticsActions.OnClick].action!!.invoke()) }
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
