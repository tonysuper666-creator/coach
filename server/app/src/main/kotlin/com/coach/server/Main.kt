package com.coach.server

import io.ktor.server.application.*
import io.ktor.server.netty.*
import io.ktor.server.engine.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import java.util.Properties
import java.io.File
import com.coach.store.LedgerStore
import com.coach.store.EssayBank
import com.coach.core.LedgerActor
import java.nio.file.Path
import java.nio.file.Files
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.Base64


internal fun isProductionCoachServer(
    env: Map<String, String>,
    managed: Boolean,
    data: Path,
    port: Int,
): Boolean {
    val productionData = Path.of(System.getProperty("user.home"), "Coach/data").toAbsolutePath().normalize()
    val traffic = env["COACH_TRAFFIC"] ?: if (managed) "user" else "test"
    return managed && traffic == "user" && port == 18791 && data.toAbsolutePath().normalize() == productionData
}

fun main(args: Array<String>): Unit = runBlocking {
    val managed = System.getenv("COACH_MANAGE_SERVICES") == "1"
    val data = Path.of(System.getenv("COACH_DATA_DIR") ?: File(System.getProperty("user.home"),"Coach/data").path)
    if (args.firstOrNull() == "version-rates") {
        println(ReliabilityCounts(data.resolve("reliability")).render())
        return@runBlocking
    }
    if (args.firstOrNull() in setOf("pair-code", "devices", "revoke", "revoke-friend", "sable-users", "disable-sable", "books-inventory", "books-migrate", "books-verify")) {
        pairingCommand(args, data)
        return@runBlocking
    }
    configureBridgeTraffic(System.getenv(), managed)
    // Management commands print their result to the invoking terminal, never service logs.
    if (managed) ServiceLog.install(Path.of(System.getenv("COACH_LOG_DIR")))
    privateFiles.directory(data)
    val fileLock = FileChannel.open(data.resolve("server.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE)
    val lock = fileLock.tryLock() ?: error("Another Coach server owns this data directory")
    val store = if(args.firstOrNull() == "restore") {
        require(args.size == 2) { "usage: app restore BACKUP_DIRECTORY" }
        LedgerStore.restore(data,Path.of(args[1]))
    } else LedgerStore(data)
    // Generated papers and packs are built from past papers: private directory, never the repo.
    store.essays = EssayBank(Path.of(System.getenv("COACH_GENERATED_DIR") ?: File(System.getProperty("user.home"),"Coach/materials/generated").path))
    if(args.firstOrNull() == "restore") {
        println("COACH restored epoch=${store.hello().epoch} lastSeqBefore=${store.hello().lastSeqBefore}")
        store.close();lock.release();fileLock.close();return@runBlocking
    }
    val tokenPath = Path.of(System.getenv("COACH_TOKEN_FILE") ?: data.resolve("device-token").toString())
    val device = System.getenv("COACH_DEVICE_ID") ?: "desktop"
    val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
    privateFiles.writeNew(tokenPath, Base64.getUrlEncoder().withoutPadding().encode(bytes))
    secureTokenFile(tokenPath)
    val token = Files.readString(tokenPath).trim()
    store.enroll(device,token)
    val actor = LedgerActor(this,store)
    val children = if (managed) ChildServices(this) else null
    val pushes = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity=64)
    val tokenLedger = BookTokenLedger(data.resolve("companion"))
    // 导师流式链路：Ktor ↔ 桥副本 8791 ↔ WS（M1-01）
    val chat = ChatService(actor, this, ledgerChanged={ pushes.emit(it) }, allowSourceLookup = System.getenv("COACH_SOURCE_LOOKUP") == "true", tokenLedger = tokenLedger)
    val counts = ReliabilityCounts(data.resolve("reliability"))
    chat.reliability = counts
    actor.execute { recoverSuspension() }
    chat.tutor.recoverInterruptedReplies()
    val supplyWorker = chat.startSupplyWorker()
    // A failed backup (disk full, unreadable blob) must not take learning down with it;
    // the watermark stays put, so the backup is still due when the retry comes round.
    var backupRetryAt = 0L
    suspend fun backupSafely() {
        if (System.currentTimeMillis() < backupRetryAt) return
        try { actor.execute { backupIfDue() } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            backupRetryAt = System.currentTimeMillis() + 30 * 60_000
            println("COACH backup failed=${e.javaClass.simpleName}: ${e.message}; retry in 30 min")
        }
    }
    backupSafely()
    val maintenance = launch {
        val detector = SuspensionDetector()
        while(isActive) {
            delay(5000)
            if(detector.sample(System.currentTimeMillis(),System.nanoTime())) {
                // 进行中的消息按 truncated(reason=suspended) 收尾（§4.7），先断开再落库
                chat.abortAll("suspended")
                actor.execute { recoverSuspension() }
                backupSafely()
                pushes.emit("wake")
                println("COACH wake detected; messages truncated; running jobs requeued")
            } else backupSafely()
        }
    }
    val observation = UsageObservation(
        Path.of(System.getenv("COACH_LOG_DIR") ?: (if (managed) data.parent else data).resolve("logs").toString()),
        Path.of(System.getenv("COACH_STATE_DIR") ?: (if (managed) data.parent else data).resolve("state").toString()))
    observation.coverage.workQuiet = chat::activityQuiet
    val defaultControl = Path.of(System.getenv("COACH_STATE_DIR") ?:
        (if (managed) data.parent else data).resolve("state").toString()).resolve("activity-${observation.coverage.lifetime}.sock")
    val control = System.getenv("COACH_ACTIVITY_SOCKET")?.let(Path::of) ?: defaultControl
    // Permission failure is fatal; an unsupported/occupied control socket remains optional.
    privateFiles.directory(control.toAbsolutePath().parent)
    runCatching { observation.coverage.startControl(control) }.onFailure {
        if (it is PrivateFilePermissionException) throw it
        // Diagnostic/control failure must refuse release evidence, while keeping learning available.
        observation.coverage.writeFailed()
        println("COACH activity control unavailable=${it.javaClass.simpleName}")
    }
    val usageSummary = launch(Dispatchers.IO) {
        while (isActive) {
            runCatching { observation.summarize() }.onFailure {
                if (it is PrivateFilePermissionException || it is UnsupportedOperationException) throw it
                println("COACH usage summary unavailable=${it.javaClass.simpleName}")
            }
            delay(3_600_000)
        }
    }
    val math = MathProcess.locate()
    val library=MockLibrary.configured()
    val mocks=MockEngine(library)
    val mainline=Mainline(library)
    val reader = ReaderLibrary.configured()
    val imports = ImportedBookSources(data.resolve("personal-imports"))
    val companionCache = ChapterCompanionCache(data.resolve("companion"))
    val apiOnly = System.getenv("COACH_API_ONLY") == "1" || System.getenv("COACH_FRIEND_API_ONLY") == "1"
    val deepSeekFallback = if (apiOnly) null else CodeBuddyDeepSeekTransport()
    val companionBridge = HaikuRealtimeBridgeTransport(chat.bridge)
    val companionTransport = RoutedBatchAiTransport(
        primary = companionBridge,
        overflow = deepSeekFallback,
        friendTransport = companionBridge,
    )
    val companionPipeline = SectionConcurrentCompanionPipeline(companionTransport, tokenLedger, companionCache)
    val courseAlignPipeline = CourseAlignmentPipeline(SonnetBridgeAlignTransport(chat.bridge), tokenLedger)
    val literatureGuide = LiteratureGuideService(chat.bridge)
    val conceptSayings = ConceptSayingService(chat.bridge)
    val literatureComparison = LiteratureComparisonService(chat.bridge)
    val literatureQuiz = LiteratureQuizService(chat.bridge)
    val courseTopicCache = CourseTopicPackCache(data.resolve("course-packs"))
    val courseTopicPipeline = CourseTopicSynthesisPipeline(companionTransport, tokenLedger, courseTopicCache)
    val courseVisionService = CourseVisionService(
        directory = data.resolve("course-vision"),
        transport = BridgeCourseVisionTransport(chat.bridge),
        tokenLedger = tokenLedger,
    )
    val booklistAligner = BooklistSemanticAligner(companionTransport, tokenLedger)
    val practiceBridge = HaikuPinnedBridgeTransport(
        bridge = chat.bridge,
        defaultMaxTokens = PracticeGradeLimits.BATCH_MAX_TOKENS,
        backgroundBatch = System.getenv("COACH_PRACTICE_BATCH") == "1",
        model = PracticeGradeLimits.PINNED_GRADE_MODEL,
    )
    val practiceTransport = RoutedBatchAiTransport(
        primary = practiceBridge,
        overflow = deepSeekFallback,
        friendTransport = practiceBridge,
    )
    val practiceGradeService = PracticeGradeAndDiagnoseService(practiceTransport, tokenLedger)
    val collectionQaService = CollectionQaService(HaikuStreamingCollectionQaTransport(chat.bridge), tokenLedger)
    val courseMockBridge = HaikuPinnedBridgeTransport(
        bridge = chat.bridge,
        defaultMaxTokens = CourseMockLimits.ITEM_MAX_TOKENS,
        backgroundBatch = System.getenv("COACH_MOCK_BATCH") == "1" || System.getenv("COACH_PRACTICE_BATCH") == "1",
        model = CourseMockLimits.PINNED_ITEM_MODEL,
    )
    val courseMockTransport = RoutedBatchAiTransport(
        primary = courseMockBridge,
        overflow = deepSeekFallback,
        friendTransport = courseMockBridge,
    )
    val examPointDrillPipeline = ExamPointDrillPipeline(
        generator = HaikuPinnedBridgeTransport(
            bridge = chat.bridge,
            defaultMaxTokens = ExamPointDrillLimits.MAX_TOKENS,
            backgroundBatch = true,
            model = ExamPointDrillLimits.GENERATOR_MODEL,
        ),
        checker = HaikuPinnedBridgeTransport(
            bridge = chat.bridge,
            defaultMaxTokens = 4_000,
            backgroundBatch = false,
            model = ExamPointDrillLimits.CHECKER_MODEL,
        ),
    )
    val courseMockService = CourseMockService(
        plannerTransport = SonnetBridgeMockPlannerTransport(chat.bridge),
        itemTransport = courseMockTransport,
        ledger = tokenLedger,
    )
    val studyModeService = StudyModePackService(
        streamTransport = HaikuStudyModeStreamTransport(chat.bridge),
        batchTransport = HaikuStudyModeBatchTransport(chat.bridge),
        ledger = tokenLedger,
        cache = StudyModePackCache(data.resolve("study-mode-cache")),
    )
    val port = System.getenv("COACH_PORT")?.toInt() ?: 18791
    val publicPort = System.getenv("COACH_PUBLIC_PORT")?.toInt()?.also {
        require(it in 1..65535 && it != 18791 && it != port) { "COACH_PUBLIC_PORT must be a distinct non-production port" }
    }
    val allowOwnerLearningSync = !isProductionCoachServer(System.getenv(), managed, data, port)
    val sable = publicPort?.let { SableSessions(actor, data.resolveSibling("${data.fileName}-sable-credentials")) }
    val friends = FriendAccess(data.resolve("friends"), sableSessions = sable)
    friends.eraseOnAccountDeletion(courseVisionService::eraseAccount)
    val unifiedBooks = UnifiedBookPipeline(data.resolve("unified-books"), UnifiedBookConfig.fromEnv())
    // Installed before the startup recovery so it finishes interrupted account deletions the same way the route does.
    unifiedBooks.installAccountDataFinalizer(actor, friends)
    if (unifiedBooks.enabled) {
        runCatching { unifiedBooks.reconcilePendingDeletes() }
    }
    val unifiedBooksMaintenance = if (unifiedBooks.enabled) {
        launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { unifiedBooks.reconcilePendingDeletes() }
                runCatching { unifiedBooks.purgeExpiredTrash() }
                delay(3_600_000L)
            }
        }
    } else null
    val unifiedBookMigration = UnifiedBookMigration(data, reader.rootPath, unifiedBooks, adminDevice = device) {
        actor.execute { pairedDevices() }
    }
    val incidentDir = data.resolve("incident-reports")
    val module: Application.() -> Unit = { attributes.put(reliabilityCounts, counts); ledgerRoutes(actor,pushes,chat,device,observation,friends,unifiedBooks=unifiedBooks); incidentReportRoutes(incidentDir); mathRoutes(math); examFocusRoutes(); mockRoutes(actor,pushes,mocks); mainlineRoutes(actor,pushes,mainline,chat.reader); libraryExplainRoutes(actor,chat.reader,reader,imports,friends,companionPipeline,tokenLedger,courseAlignPipeline,courseTopicPipeline,courseVisionService,unifiedBooks,literatureGuide,literatureComparison,examPointDrillPipeline,literatureQuiz); unifiedBookRoutes(actor,unifiedBooks,friends,allowOwnerLearningSync=allowOwnerLearningSync); unifiedBookMigrationRoutes(unifiedBookMigration,unifiedBooks,adminDevice=device); booklistAlignmentRoutes(actor,friends,booklistAligner,conceptSayings); practiceGradeRoutes(actor,friends,practiceGradeService); collectionQaRoutes(actor,friends,collectionQaService); courseMockRoutes(actor,friends,courseMockService); studyModeRoutes(actor,reader,friends,studyModeService,unifiedBooks); readerRoutes(actor,pushes,reader,mainline) }

    // This process supervises two engines, so one hook owns shutdown ordering.
    System.setProperty("io.ktor.server.engine.ShutdownHook", "false")
    val localConfig = Properties().apply {
        val file = File(System.getProperty("user.home"), "Coach/config/local.properties")
        if (file.exists()) file.inputStream().use { load(it) }
    }
    val tailHost = System.getenv("COACH_TAIL_HOST") ?: localConfig.getProperty("coach.tailHost")
    val local = embeddedServer(Netty, host = "127.0.0.1", port = port, module = module)
    local.engineConfig.apply { connectionGroupSize = 1; workerGroupSize = 1; callGroupSize = 2 }
    val verification = sable?.let { sessions ->
        launch {
            while (isActive) {
                try { sessions.refresh() } catch (e: CancellationException) { throw e }
                catch (_: Exception) { println("COACH Sable verification unavailable") }
                delay(30_000)
            }
        }
    }
    val public = publicPort?.let { p -> embeddedServer(Netty, host = "127.0.0.1", port = p) {
        attributes.put(reliabilityCounts, counts)
        ledgerRoutes(actor,pushes,adminDevice=device,friends=friends,publicOnly=true,unifiedBooks=unifiedBooks)
        incidentReportRoutes(incidentDir)
        libraryExplainRoutes(actor,chat.reader,friends=friends,companionPipeline=companionPipeline,tokenLedger=tokenLedger,courseAlignPipeline=courseAlignPipeline,courseTopicPipeline=courseTopicPipeline,courseVisionService=courseVisionService,unifiedBooks=unifiedBooks,literatureGuide=literatureGuide,literatureComparison=literatureComparison,examPointDrills=examPointDrillPipeline,literatureQuiz=literatureQuiz)
        unifiedBookRoutes(actor,unifiedBooks,friends)
        booklistAlignmentRoutes(actor,friends=friends,aligner=booklistAligner,sayings=conceptSayings)
        practiceGradeRoutes(actor,friends=friends,service=practiceGradeService)
        collectionQaRoutes(actor,friends=friends,service=collectionQaService)
        courseMockRoutes(actor,friends=friends,service=courseMockService)
        observePublicReaderCounts { route, status, elapsed -> observation.access(null, route, "POST", status, elapsed, null) }
        studyModeRoutes(actor,friends=friends,service=studyModeService,unifiedBooks=unifiedBooks)
    }.apply { engineConfig.apply { connectionGroupSize=1; workerGroupSize=1; callGroupSize=2 }; start(false) } }
    local.start(wait = false)
    println("COACH loopback ready http://127.0.0.1:$port/v1/hello")
    val supervisor = launch {
        var backoff = 1000L
        while (isActive) {
            if (tailHost.isNullOrBlank()) {
                println("COACH tailnet not configured; loopback remains available")
                delay(60_000)
                continue
            }
            require(!java.net.InetAddress.getByName(tailHost).isAnyLocalAddress) { "Wildcard listen addresses are forbidden" }
            // Each engine has its own supervised lifetime: a bind failure must not
            // cancel the loopback listener or the retry loop.
            val engineJob = SupervisorJob(coroutineContext[Job])
            val engineErrors = CoroutineExceptionHandler { _, error ->
                println("COACH tailnet engine: ${error.javaClass.simpleName}: ${error.message}")
            }
            val tail = embeddedServer(Netty, host = tailHost, port = port,
                parentCoroutineContext = engineJob + engineErrors, module = module)
            tail.engineConfig.apply { connectionGroupSize = 1; workerGroupSize = 1; callGroupSize = 2 }
            try {
                tail.startSuspend(wait = false)
                println("COACH tailnet ready http://$tailHost:$port/v1/hello")
                backoff = 1000L
                // A disconnected/replaced interface is detected and re-bound on its return.
                while (isActive && java.net.NetworkInterface.getNetworkInterfaces().toList()
                        .any { it.inetAddresses.toList().any { address -> address.hostAddress == tailHost } }) {
                    delay(2000)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("COACH tailnet unavailable host=$tailHost retryMs=$backoff ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                withContext(NonCancellable) {
                    engineJob.cancelAndJoin()
                    tail.stopSuspend(100, 500)
                }
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(60_000)
        }
    }
    val shutdown = Thread {
        runBlocking {
            children?.stop();supervisor.cancelAndJoin();public?.stopSuspend(100,1000);local.stopSuspend(100,1000)
            verification?.cancelAndJoin();unifiedBooksMaintenance?.cancelAndJoin();maintenance.cancelAndJoin();supplyWorker.cancelAndJoin();usageSummary.cancelAndJoin();observation.close();actor.close()
        }
    }
    Runtime.getRuntime().addShutdownHook(shutdown)
    children?.start()
    supplyWorker.start()
    try { awaitCancellation() } finally {
        withContext(NonCancellable) { children?.stop() }
        supervisor.cancelAndJoin()
        public?.stop(100, 1000)
        local.stop(100, 1000)
        verification?.cancelAndJoin();unifiedBooksMaintenance?.cancelAndJoin();maintenance.cancelAndJoin();supplyWorker.cancelAndJoin();usageSummary.cancelAndJoin();observation.close();actor.close();lock.release();fileLock.close()
    }
}
