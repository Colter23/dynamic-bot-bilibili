package top.colter.dynamic.bilibili

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import top.colter.bilibili.data.dynamic.BiliDynamic
import top.colter.bilibili.data.dynamic.type.MajorType
import top.colter.bilibili.data.dynamic.type.OriginDynamicType
import top.colter.dynamic.core.config.ConfigApplyResult
import top.colter.dynamic.core.config.ConfigurablePlugin
import top.colter.dynamic.core.config.loadOrCreate
import top.colter.dynamic.core.data.EntityState
import top.colter.dynamic.core.data.LivePayload
import top.colter.dynamic.core.data.LiveStatus
import top.colter.dynamic.core.data.MediaKind
import top.colter.dynamic.core.data.MediaRef
import top.colter.dynamic.core.data.PlatformId
import top.colter.dynamic.core.data.PlatformCapability
import top.colter.dynamic.core.data.PlatformDescriptor
import top.colter.dynamic.core.data.Publisher
import top.colter.dynamic.core.data.PublisherKey
import top.colter.dynamic.core.data.PublisherLiveStatus
import top.colter.dynamic.core.data.PublisherInfo
import top.colter.dynamic.core.data.PublisherKind
import top.colter.dynamic.core.data.PublisherSubscribers
import top.colter.dynamic.core.data.SourceCursor
import top.colter.dynamic.core.data.SourceEventType
import top.colter.dynamic.core.data.SourceUpdate
import top.colter.dynamic.core.data.SubscriptionEventKind
import top.colter.dynamic.core.data.UpdateKey
import top.colter.dynamic.core.data.hasSeen
import top.colter.dynamic.core.data.replayLowerBoundAtEpochSeconds
import top.colter.dynamic.core.event.SourceUpdatePublishRequest
import top.colter.dynamic.core.event.SourceUpdatePublisher
import top.colter.dynamic.core.event.NoopSystemNotificationPublisher
import top.colter.dynamic.core.event.SystemNotificationPublishRequest
import top.colter.dynamic.core.event.SystemNotificationPublisher
import top.colter.dynamic.core.event.SystemNotificationSeverity
import top.colter.dynamic.core.event.SubscriptionChangedEvent
import top.colter.dynamic.core.event.SubscriptionChangeType
import top.colter.dynamic.core.link.LinkResolution
import top.colter.dynamic.core.link.LinkResolver
import top.colter.dynamic.core.link.LinkVideoDownloadRequest
import top.colter.dynamic.core.link.LinkVideoDownloadResult
import top.colter.dynamic.core.link.LinkVideoDownloader
import top.colter.dynamic.core.link.ParsedLink
import top.colter.dynamic.core.plugin.FollowActionResult
import top.colter.dynamic.core.plugin.FollowActionStatus
import top.colter.dynamic.core.plugin.FollowState
import top.colter.dynamic.core.plugin.PluginContext
import top.colter.dynamic.core.plugin.PublisherBatchLookupPlugin
import top.colter.dynamic.core.plugin.PublisherFollowPlugin
import top.colter.dynamic.core.plugin.PublisherLoginMethod
import top.colter.dynamic.core.plugin.PublisherLoginProvider
import top.colter.dynamic.core.plugin.PublisherLoginResult
import top.colter.dynamic.core.plugin.PublisherLoginStatus
import top.colter.dynamic.core.plugin.PublisherQrLoginChallenge
import top.colter.dynamic.core.plugin.PublisherLatestUpdateRequest
import top.colter.dynamic.core.plugin.PublisherLatestUpdateResult
import top.colter.dynamic.core.plugin.PublisherLookupPlugin
import top.colter.dynamic.core.plugin.PublisherSourcePlugin
import top.colter.dynamic.core.plugin.SubscriptionQueryService
import top.colter.dynamic.core.task.TaskDefinition
import top.colter.dynamic.core.task.TaskSchedule
import top.colter.dynamic.core.task.TaskScheduler
import top.colter.dynamic.core.tools.loggerFor
import java.time.ZoneId
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.seconds

private val logger = loggerFor<BilibiliPublisherRuntime>()

internal class BilibiliPublisherRuntime() :
    PublisherSourcePlugin,
    PublisherLookupPlugin,
    PublisherBatchLookupPlugin,
    PublisherFollowPlugin,
    PublisherLoginProvider,
    LinkResolver,
    LinkVideoDownloader,
    ConfigurablePlugin<BilibiliPublisherConfig> {
    private var pluginId: String = "bilibili-publisher"
    private val detectTaskId: String = "bilibili-detect"
    private val maintenanceTaskId: String = "bilibili-maintenance"

    override val platformId: PlatformId = PlatformId.of("bilibili")
    override val platformDescriptor: PlatformDescriptor = BILIBILI_PLATFORM

    override val configId: String
        get() = pluginId
    override val configName: String = "Bilibili 动态源"
    override val configDescription: String = "Bilibili 轮询与登录配置。"
    override val configClass = BilibiliPublisherConfig::class
    override val configFormSpec = BilibiliPublisherConfigForm.spec

    private var loadConfig: (String) -> BilibiliPublisherConfig = { pluginId ->
        error("插件配置服务尚未初始化：$pluginId")
    }
    private var useContextConfigService: Boolean = true
    private var serviceFactory: (Long) -> BilibiliPlatformGateway = { requestIntervalMs ->
        BilibiliPollService(requestIntervalMs)
    }
    private var cursorStoreFactory: () -> BilibiliCursorStore = {
        error("Bilibili 游标存储尚未初始化")
    }
    private var liveStatusStoreFactory: () -> BilibiliLiveStatusStore = {
        error("Bilibili 直播状态存储尚未初始化")
    }
    private var saveConfig: (String, BilibiliPublisherConfig) -> Unit = { _, _ -> }
    private lateinit var taskScheduler: TaskScheduler
    private lateinit var sourceUpdatePublisher: SourceUpdatePublisher
    private var notificationPublisher: SystemNotificationPublisher = NoopSystemNotificationPublisher
    private lateinit var subscriptionQueryService: SubscriptionQueryService
    private var useContextTaskScheduler: Boolean = true
    private var useContextStateStores: Boolean = true

    private val detectMutex: Mutex = Mutex()
    private val publisherLock: Any = Any()
    private val startupBootstrapLock: Any = Any()
    private val configLock = Any()
    private val loginCheckMutex = Mutex()
    private val loginApplyMutex = Mutex()
    private lateinit var pluginScope: CoroutineScope
    private var loginCheck: Deferred<PublisherLoginResult>? = null
    private var runtimeStarted = false
    private var loginCheckWaitMillis: Long = 4_000
    private var savedCookiesJson = ""
    private var savedSession = BilibiliStoredSession()
    private var saveFailureReported = false

    private lateinit var config: BilibiliPublisherConfig
    private lateinit var pollService: BilibiliPlatformGateway
    private lateinit var mapper: BilibiliDynamicMapper
    private lateinit var linkResolver: BilibiliLinkResolver
    private lateinit var followService: BilibiliFollowService
    private lateinit var requestFailureHandler: BilibiliRequestFailureHandler
    private lateinit var cursorStore: BilibiliCursorStore
    private lateinit var liveStatusStore: BilibiliLiveStatusStore
    private lateinit var detectTask: TaskDefinition
    private lateinit var maintenanceTask: TaskDefinition

    @Volatile
    private var pollServiceClosed: Boolean = false

    @Volatile
    private var dynamicPublishers: Map<Int, Publisher> = emptyMap()

    @Volatile
    private var livePublishers: Map<Int, Publisher> = emptyMap()

    @Volatile
    private var pendingDetection: Boolean = false

    @Volatile
    private var pendingDetectionSkipLive: Boolean = false

    /**
     * 当前检测轮次开始时间。0 表示没有轮次在执行。
     * 用于识别“检测长时间未结束”的卡死状态，避免只靠 DEBUG 日志静默跳过。
     */
    @Volatile
    private var detectRoundStartedAtMillis: Long = 0L

    @Volatile
    private var lastDetectStallWarnAtMillis: Long = 0L

    @Volatile
    private var detectStallNotified: Boolean = false

    private var startupFollowGroupPending: Boolean = false
    private var startupReplayPending: Boolean = false
    private var startupCursorWarmupPending: Boolean = false
    private var startupLiveWarmupPending: Boolean = false

    /** 启动补发连续超时次数，用于避免每轮都把时间耗在注定跑不完的补发上。 */
    private var startupBootstrapTimeouts: Int = 0
    private var startupBootstrapTimeoutMillis: Long = DETECT_BOOTSTRAP_TIMEOUT_MILLIS

    internal constructor(
        loadConfig: (String) -> BilibiliPublisherConfig,
        serviceFactory: (Long) -> BilibiliPlatformGateway,
        cursorStoreFactory: () -> BilibiliCursorStore,
        liveStatusStoreFactory: () -> BilibiliLiveStatusStore,
        saveConfig: (String, BilibiliPublisherConfig) -> Unit = { _, _ -> },
        taskScheduler: TaskScheduler,
        startupBootstrapTimeoutMillis: Long = DETECT_BOOTSTRAP_TIMEOUT_MILLIS,
        loginCheckWaitMillis: Long = 4_000,
    ) : this() {
        this.loadConfig = loadConfig
        this.useContextConfigService = false
        this.serviceFactory = serviceFactory
        this.cursorStoreFactory = cursorStoreFactory
        this.liveStatusStoreFactory = liveStatusStoreFactory
        this.saveConfig = saveConfig
        this.taskScheduler = taskScheduler
        this.useContextTaskScheduler = false
        this.useContextStateStores = false
        this.startupBootstrapTimeoutMillis = startupBootstrapTimeoutMillis
        this.loginCheckWaitMillis = loginCheckWaitMillis
    }

    override val supportedLoginMethods: Set<PublisherLoginMethod> = setOf(
        PublisherLoginMethod.COOKIE,
        PublisherLoginMethod.QR_CODE,
    )
    override val supportsCookieExport: Boolean = true

    override suspend fun onLoad(context: PluginContext) {
        pluginId = context.pluginId
        pluginScope = context.scope
        sourceUpdatePublisher = context.sourceUpdatePublisher
        notificationPublisher = context.notificationPublisher
        subscriptionQueryService = context.subscriptionQueryService
        if (useContextTaskScheduler) {
            taskScheduler = context.taskScheduler
        }
        if (useContextStateStores) {
            cursorStoreFactory = { SourceStateBilibiliCursorStore(context.sourceStateStore) }
            liveStatusStoreFactory = { SourceStateBilibiliLiveStatusStore(context.sourceStateStore) }
        }
        if (useContextConfigService) {
            loadConfig = { id -> context.configService.loadOrCreate(id) { BilibiliPublisherConfig() } }
            saveConfig = { id, next -> context.configService.save(id, next) }
        }
        config = loadConfig(pluginId)
        savedCookiesJson = compactJson(config.cookiesJson)
        savedSession = config.session
        rebuildPollService()
        mapper = BilibiliDynamicMapper { config.drawImageMode }
        requestFailureHandler = BilibiliRequestFailureHandler(
            configProvider = { config },
            notificationPublisher = notificationPublisher,
        )
        pollService.configureRequestFailureHandler(requestFailureHandler)
        linkResolver = BilibiliLinkResolver(
            platformId = platformId,
            configProvider = { config },
            gatewayProvider = { pollService },
            mapper = mapper,
            publisherInfoResolver = ::fetchPublisherInfo,
            requestFailureHandler = requestFailureHandler,
        )
        followService = BilibiliFollowService(
            configProvider = { config },
            gatewayProvider = { pollService },
            requestFailureHandler = requestFailureHandler,
        )
        cursorStore = cursorStoreFactory()
        liveStatusStore = liveStatusStoreFactory()
        detectTask = TaskDefinition(
            id = detectTaskId,
            name = "Bilibili 动态检测",
            description = "按配置间隔检测已订阅发布者的新动态、开播和下播事件，并发布到主项目。",
            schedule = TaskSchedule.FixedDelay(config.pollingIntervalSeconds.seconds, runImmediately = true),
            action = {
                detectAndPublish()
            },
        )
        maintenanceTask = TaskDefinition(
            id = maintenanceTaskId,
            name = "Bilibili 账号维护",
            description = "每天检查 Bilibili 登录凭据是否需要续期，并检查已订阅 UP 主的关注状态。",
            schedule = TaskSchedule.Cron(DAILY_MAINTENANCE_CRON, ZoneId.systemDefault()),
            action = {
                runDailyMaintenance()
            },
        )

        importStoredCookies()
        loadActivePublishers()
        logger.info {
            "Bilibili 配置已加载：pluginId=$pluginId，直播检测=${if (config.liveDetectionEnabled) "启用" else "关闭"}"
        }
    }

    override suspend fun onStart() {
        ensurePollServiceReady()
        cancelLoginCheck()
        loginApplyMutex.withLock {
            synchronized(startupBootstrapLock) {
                startupReplayPending = config.replayWindowMinutes > 0
            }
            runtimeStarted = true
        }
        if (config.cookiesJson.isNotBlank()) startMaintenanceTask()
        val result = awaitLoginCheck(getOrStartLoginCheck(startup = true))
        if (result.status == PublisherLoginStatus.PENDING) {
            logger.info { "Bilibili 登录仍在检查或恢复，完成后自动启动轮询" }
        }
    }

    override suspend fun onStop() {
        loginApplyMutex.withLock { runtimeStarted = false }
        cancelLoginCheck()
        taskScheduler.stop(detectTaskId)
        taskScheduler.stop(maintenanceTaskId)
        closePollService("stop")
        logger.info { "Bilibili 轮询已停止" }
    }

    override suspend fun onUnload() {
        loginApplyMutex.withLock { runtimeStarted = false }
        cancelLoginCheck()
        closePollService("unload")
    }

    override fun currentConfig(): BilibiliPublisherConfig {
        return if (::config.isInitialized) config else loadConfig(pluginId)
    }

    override fun applyConfig(next: BilibiliPublisherConfig): ConfigApplyResult {
        BilibiliPublisherConfigForm.validate(next)
        val previous = currentConfig()
        val changed = previous != next
        if (!changed) {
            return ConfigApplyResult(changed = false, message = "Bilibili 配置未变化")
        }

        synchronized(configLock) {
            config = next
            savedCookiesJson = compactJson(next.cookiesJson)
            savedSession = next.session
        }
        if (previous.followGroupName != next.followGroupName) {
            if (::followService.isInitialized) {
                followService.resetFollowGroupCache()
            }
        }
        if (previous.requestIntervalSeconds != next.requestIntervalSeconds &&
            ::pollService.isInitialized && !pollServiceClosed
        ) {
            pollService.updateRequestInterval(secondsToMillis(next.requestIntervalSeconds, minimumMillis = 0))
        }

        val restartTargets = if (
            previous.pollingIntervalSeconds != next.pollingIntervalSeconds ||
            previous.cookiesJson != next.cookiesJson
        ) {
            listOf("Bilibili 插件")
        } else {
            emptyList()
        }
        return ConfigApplyResult(
            changed = true,
            restartRequired = restartTargets.isNotEmpty(),
            restartTargets = restartTargets,
            message = when {
                restartTargets.isEmpty() ->
                    "Bilibili 配置已保存并生效"
                "Bilibili 插件" in restartTargets ->
                    "Bilibili 配置已保存；需要重启 Bilibili 插件以重建轮询服务"
                else ->
                    "Bilibili 配置已保存；需要重启 Bilibili 插件以应用配置"
            },
        )
    }

    override suspend fun fetchPublisherInfo(userId: String): PublisherInfo? {
        ensurePollServiceReady()
        val snapshot = runBilibiliRequest("发布者资料查询 uid=$userId") {
            pollService.fetchPublisherSnapshot(userId)
        }.getOrNull() ?: return null
        return snapshot.toPublisherInfo()
    }

    override fun preparePublisherForDrawing(publisher: PublisherInfo): PublisherInfo {
        return publisher.withDrawImages(currentConfig().drawImageMode)
    }

    override suspend fun fetchPublisherInfos(userIds: Collection<String>): Map<String, PublisherInfo> {
        ensurePollServiceReady()
        val ids = userIds
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        if (ids.isEmpty()) return emptyMap()
        val snapshots = runBilibiliRequest("批量发布者资料查询 count=${ids.size}") {
            pollService.fetchPublisherSnapshots(ids)
        }.getOrNull().orEmpty()
        return snapshots.mapValues { (_, snapshot) -> snapshot.toPublisherInfo() }
    }

    override suspend fun searchPublisherInfo(query: String, limit: Int): List<PublisherInfo> {
        ensurePollServiceReady()
        val searchText = query.trim()
        if (searchText.isBlank()) return emptyList()
        val snapshots = runBilibiliRequest("发布者搜索 keyword=$searchText") {
            pollService.searchPublisherSnapshots(searchText, limit)
        }.getOrNull().orEmpty()
        return snapshots
            .distinctBy { it.userId }
            .take(limit.coerceAtLeast(1))
            .map { it.toPublisherInfo() }
    }

    private fun BilibiliPublisherSnapshot.toPublisherInfo(): PublisherInfo {
        return PublisherInfo(
            key = PublisherKey.of(platformId.value, PublisherKind.USER, userId),
            name = name,
            avatarBadgeKey = avatarBadgeKey,
            state = EntityState.ACTIVE,
            avatar = MediaRef(faceUrl, MediaKind.AVATAR),
            banner = headerUrl?.let { MediaRef(it, MediaKind.COVER) },
            pendant = pendantUrl?.let { MediaRef(it, MediaKind.AVATAR) },
        )
    }

    override suspend fun queryFollowState(userId: String): FollowState {
        ensurePollServiceReady()
        return followService.queryFollowState(userId)
    }

    override suspend fun queryFollowStates(userIds: Collection<String>): Map<String, FollowState> {
        ensurePollServiceReady()
        return followService.queryFollowStates(userIds)
    }

    override suspend fun followPublisher(userId: String): FollowActionResult {
        ensurePollServiceReady()
        return followService.followPublisher(userId)
    }

    override suspend fun followPublishers(userIds: Collection<String>): Map<String, FollowActionResult> {
        ensurePollServiceReady()
        return followService.followPublishers(userIds)
    }

    override suspend fun unfollowPublisher(userId: String): FollowActionResult {
        ensurePollServiceReady()
        return followService.unfollowPublisher(userId)
    }

    override suspend fun checkLoginState(): PublisherLoginResult {
        ensurePollServiceReady()
        return awaitLoginCheck(getOrStartLoginCheck())
    }

    private suspend fun getOrStartLoginCheck(startup: Boolean = false): Deferred<PublisherLoginResult> =
        loginCheckMutex.withLock {
            loginCheck ?: pluginScope.async {
                val result = pollService.checkLoginState()
                persistSessionAndConfirm()
                loginApplyMutex.withLock {
                    if (runtimeStarted) {
                        if (result.status == PublisherLoginStatus.SUCCESS) {
                            requestFailureHandler.recordSuccess("登录状态检查", preserveRequestBlockCooldown = true)
                            if (!taskScheduler.isRunning(detectTaskId)) bootstrapLoggedInState(allowReplay = false)
                            if (startup) logger.info { "Bilibili 登录校验完成，轮询已就绪" }
                        } else if (startup && config.cookiesJson.isNotBlank()) {
                            logger.warn { "Bilibili 轮询未启动：原因=${result.message}" }
                            publishNotification(SystemNotificationPublishRequest(
                                type = "bilibili.start_login_failed",
                                severity = SystemNotificationSeverity.WARN,
                                title = "Bilibili 登录检查失败",
                                content = "Bilibili 登录检查暂未通过，轮询未启动。维护任务会继续尝试恢复，也可重新登录或更新 Cookie。",
                                dedupeKey = "bilibili.start_login_failed:$pluginId",
                                details = mapOf("status" to result.status.name, "message" to result.message),
                            ))
                        }
                    }
                }
                result.withRenewalWarning(pollService.exportSession())
            }.also { loginCheck = it }
        }

    private suspend fun awaitLoginCheck(pending: Deferred<PublisherLoginResult>): PublisherLoginResult {
        return try {
            withTimeoutOrNull(loginCheckWaitMillis) { pending.await() }?.also {
                loginCheckMutex.withLock { if (loginCheck === pending) loginCheck = null }
            } ?: PublisherLoginResult(PublisherLoginStatus.PENDING, "正在检查或恢复 Bilibili 登录，请稍后刷新")
        } catch (e: Exception) {
            if (pending.isCompleted) loginCheckMutex.withLock { if (loginCheck === pending) loginCheck = null }
            throw e
        }
    }

    private suspend fun cancelLoginCheck() {
        val pending = loginCheckMutex.withLock { loginCheck.also { loginCheck = null } }
        pending?.cancelAndJoin()
    }

    override suspend fun exportCookie(): String? {
        val cookiesJson = if (::pollService.isInitialized && !pollServiceClosed) {
            pollService.exportCookiesJson()
        } else {
            currentConfig().cookiesJson
        }
        return compactJson(cookiesJson).takeIf { it.isNotBlank() && it != "[]" }
    }

    override suspend fun onSubscriptionChanged(event: SubscriptionChangedEvent) {
        if (event.publisher.platformId != platformId) return

        when (event.changeType) {
            SubscriptionChangeType.SUBSCRIBED -> handleSubscribed(event)
            SubscriptionChangeType.UPDATED -> handleSubscribed(event)
            SubscriptionChangeType.UNSUBSCRIBED -> handleUnsubscribed(event)
        }
    }

    override fun matchesLink(inputUrl: String): Boolean {
        return linkResolver.matchesLink(inputUrl)
    }

    override suspend fun parseLink(inputUrl: String): ParsedLink? {
        ensurePollServiceReady()
        return linkResolver.parseLink(inputUrl)
    }

    override suspend fun resolveLink(parsedLink: ParsedLink): LinkResolution {
        ensurePollServiceReady()
        return try { linkResolver.resolveLink(parsedLink) } finally { persistSessionAndConfirm() }
    }

    override suspend fun downloadVideoLink(request: LinkVideoDownloadRequest): LinkVideoDownloadResult {
        ensurePollServiceReady()
        return requestFailureHandler.run("视频下载 id=${request.parsedLink.targetId}") {
            pollService.downloadVideoLink(request)
        }.getOrThrow()
    }

    internal suspend fun fetchLatestPublisherUpdate(
        request: PublisherLatestUpdateRequest,
    ): PublisherLatestUpdateResult {
        val userId = parseLatestPublisherUserId(request.publisherInput)
            ?: return PublisherLatestUpdateResult.Failed("请输入有效的 Bilibili UID 或空间链接")
        ensurePollServiceReady()
        val dynamics = runBilibiliRequest("手动查询最新动态 uid=$userId") {
            pollService.fetchUserNewDynamic(userId)
        }.also { persistSessionAndConfirm() }.getOrElse { error ->
            return PublisherLatestUpdateResult.Failed(error.message ?: "请求 Bilibili 动态接口失败")
        }
        val latest = dynamics.items.firstOrNull { dynamic ->
            dynamic.mid == userId && !dynamic.isLiveDynamicFromDynamicFeed()
        } ?: return PublisherLatestUpdateResult.Empty("未找到该 UP 主可展示的最新动态")
        val update = mapper.map(latest, manualQueryFallbackPublisher(userId))
            ?: return PublisherLatestUpdateResult.Failed("无法读取最新动态内容")
        return PublisherLatestUpdateResult.Found(update)
    }

    private fun parseLatestPublisherUserId(input: String): Long? {
        val value = input.trim()
        val userId = value.toLongOrNull() ?: BILIBILI_SPACE_URL_PATTERN.matchEntire(value)?.groupValues?.get(1)?.toLongOrNull()
        return userId?.takeIf { it > 0 }
    }

    private fun manualQueryFallbackPublisher(userId: Long): Publisher {
        val externalId = userId.toString()
        return dynamicPublishers.values.firstOrNull { it.externalId == externalId }
            ?: Publisher(
                id = 0,
                key = PublisherKey.of(platformId.value, PublisherKind.USER, externalId),
                name = "UP 主 $externalId",
                avatar = MediaRef("https://i0.hdslb.com/bfs/face/member/noface.jpg", MediaKind.AVATAR),
                createTime = 0,
                createUser = 0,
            )
    }

    override suspend fun loginByCookie(cookie: String): PublisherLoginResult {
        ensurePollServiceReady()
        cancelLoginCheck()
        val result = pollService.loginByCookie(cookie)
        val saved = result.status != PublisherLoginStatus.SUCCESS || persistSessionAndConfirm()
        if (result.status == PublisherLoginStatus.SUCCESS) {
            requestFailureHandler.recordSuccess("Cookie 登录", clearRequestBlockCooldown = false)
            bootstrapLoggedInState(allowReplay = !taskScheduler.isRunning(detectTaskId))
        }
        return if (saved) result else result.copy(message = "登录成功，但凭据暂未保存，将自动重试；请勿立即重启")
    }

    override suspend fun loginByQrCode(
        onQrCode: suspend (PublisherQrLoginChallenge) -> Unit,
        onStatusChanged: suspend (PublisherLoginResult) -> Unit,
    ): PublisherLoginResult {
        ensurePollServiceReady()
        cancelLoginCheck()
        val result = pollService.loginByQrCode(onQrCode, onStatusChanged)
        val saved = result.status != PublisherLoginStatus.SUCCESS || persistSessionAndConfirm()
        if (result.status == PublisherLoginStatus.SUCCESS) {
            requestFailureHandler.recordSuccess("二维码登录", clearRequestBlockCooldown = false)
            bootstrapLoggedInState(allowReplay = !taskScheduler.isRunning(detectTaskId))
        }
        return if (saved) result else result.copy(message = "登录成功，但凭据暂未保存，将自动重试；请勿立即重启")
    }

    private suspend fun detectAndPublish(skipLiveDetection: Boolean = false) {
        if (::requestFailureHandler.isInitialized && requestFailureHandler.isPollingPaused()) {
            logger.debug { "Bilibili 检测跳过：轮询请求已暂停" }
            return
        }
        if (!detectMutex.tryLock()) {
            pendingDetection = true
            if (skipLiveDetection) {
                pendingDetectionSkipLive = true
            }
            reportDetectRoundStillRunning()
            return
        }

        detectRoundStartedAtMillis = System.currentTimeMillis()
        try {
            // 启动引导（补发/预热）单独计时：它可能很长但必须能跑完，
            // 用轮询超时去卡它会把补发截断，而且计划已被取走、无法重试。
            val startupLiveWarmupAttempted = runStartupBootstrapPhase() ?: return

            // 单轮超时是兜底：正常检测应在数十秒内结束。一旦某个请求或绘图挂住，
            // 必须让锁释放并留下 ERROR 日志，而不是让后续每轮都只打 DEBUG 静默跳过。
            val completed = withTimeoutOrNull(DETECT_ROUND_TIMEOUT_MILLIS) {
                var skipLiveForCurrentRun = skipLiveDetection
                do {
                    val skipLiveForRun = skipLiveForCurrentRun || pendingDetectionSkipLive
                    pendingDetection = false
                    pendingDetectionSkipLive = false
                    skipLiveForCurrentRun = false
                    detectAndPublishLocked(skipLiveForRun, startupLiveWarmupAttempted)
                } while (pendingDetection)
                persistSessionAndConfirm()
                true
            }
            if (completed == null) {
                logger.error {
                    "Bilibili 检测单轮超时，已放弃本轮并释放检测锁：timeoutMs=$DETECT_ROUND_TIMEOUT_MILLIS"
                }
                publishNotification(
                    SystemNotificationPublishRequest(
                        type = "bilibili.detect_round_timeout",
                        severity = SystemNotificationSeverity.ERROR,
                        title = "Bilibili 检测超时",
                        content = "Bilibili 单轮检测超过 ${DETECT_ROUND_TIMEOUT_MILLIS / 60_000} 分钟仍未结束，已放弃本轮。",
                        dedupeKey = "bilibili.detect_round_timeout:$pluginId",
                    ),
                )
            }
        } finally {
            detectRoundStartedAtMillis = 0L
            detectStallNotified = false
            detectMutex.unlock()
        }
    }

    /**
     * 启动阶段（关注分组初始化、历史补发、游标/直播预热）单独计时。
     * 补发量大时单轮可能远超轮询超时，所以给它更宽的预算；万一真的卡住，
     * 重新排队让下一轮继续，而不是把剩余补发直接丢掉。
     */
    private suspend fun runStartupBootstrapPhase(): Boolean? {
        val completed = withTimeoutOrNull(startupBootstrapTimeoutMillis) {
            runStartupBootstrapIfPending()
        }
        if (completed != null) {
            startupBootstrapTimeouts = 0
            return completed
        }

        startupBootstrapTimeouts += 1
        val canRetry = startupBootstrapTimeouts <= MAX_STARTUP_BOOTSTRAP_TIMEOUTS
        if (canRetry) {
            requeueReplayAfterBootstrapTimeout()
            logger.warn {
                "Bilibili 启动补发/预热超过 ${startupBootstrapTimeoutMillis / 60_000} 分钟未完成，本轮中止；" +
                    "已重新排队，下一轮继续（连续超时=${startupBootstrapTimeouts}/$MAX_STARTUP_BOOTSTRAP_TIMEOUTS）。"
            }
        } else {
            logger.error {
                "Bilibili 启动补发/预热连续 ${startupBootstrapTimeouts} 次超时，已放弃本次补发；" +
                    "正常轮询继续执行。"
            }
            publishNotification(
                SystemNotificationPublishRequest(
                    type = "bilibili.bootstrap_abandoned",
                    severity = SystemNotificationSeverity.ERROR,
                    title = "Bilibili 启动补发已放弃",
                    content = "Bilibili 启动补发连续 ${startupBootstrapTimeouts} 次超时，已放弃；历史动态可能未补全。",
                    dedupeKey = "bilibili.bootstrap_abandoned:$pluginId",
                ),
            )
        }
        // 待重试时不能执行常规轮询，否则首页会把游标推进到尚未补完的历史之后。
        return if (canRetry) null else false
    }

    private fun requeueReplayAfterBootstrapTimeout() {
        if (config.replayWindowMinutes <= 0) return
        synchronized(startupBootstrapLock) {
            startupReplayPending = true
            startupCursorWarmupPending = false
        }
    }

    /**
     * 检测锁被占用时调用。上一轮尚未结束属于正常的补跑，但持续过久说明上一轮已经卡住，
     * 必须让它在 WARN 日志和系统通知里可见，否则整个插件会静默停止推送。
     */
    private suspend fun reportDetectRoundStillRunning() {
        val startedAt = detectRoundStartedAtMillis
        val now = System.currentTimeMillis()
        val elapsedMillis = if (startedAt > 0L) now - startedAt else 0L
        if (elapsedMillis < DETECT_STALL_VISIBLE_MILLIS) {
            logger.debug { "Bilibili 检测仍在执行，本轮已标记为补跑：已运行=${elapsedMillis}ms" }
            return
        }
        if (now - lastDetectStallWarnAtMillis < DETECT_STALL_WARN_INTERVAL_MILLIS) return
        lastDetectStallWarnAtMillis = now
        logger.warn {
            "Bilibili 检测已连续运行 ${elapsedMillis / 1000} 秒仍未结束，本轮跳过；" +
                "若持续过久，动态将停止推送。"
        }
        if (detectStallNotified) return
        detectStallNotified = true
        publishNotification(
            SystemNotificationPublishRequest(
                type = "bilibili.detect_stalled",
                severity = SystemNotificationSeverity.ERROR,
                title = "Bilibili 检测疑似卡住",
                content = "Bilibili 检测已连续运行超过 ${DETECT_STALL_VISIBLE_MILLIS / 60_000} 分钟仍未结束，动态推送可能已停止。",
                dedupeKey = "bilibili.detect_stalled:$pluginId",
                details = mapOf("elapsedMillis" to elapsedMillis.toString()),
            ),
        )
    }

    private suspend fun <T> runBilibiliRequest(
        operation: String,
        confirmsLogin: Boolean = false,
        block: suspend () -> T,
    ): Result<T> {
        return requestFailureHandler.run(operation, confirmsLogin, block)
    }

    private suspend fun detectAndPublishLocked(
        skipLiveDetection: Boolean,
        startupLiveWarmupAttempted: Boolean,
    ) {
        loadActivePublishers(logSummary = false)
        val dynamicPublisherSnapshot = dynamicPublishers
        val livePublisherSnapshot = livePublishers
        if (dynamicPublisherSnapshot.isEmpty() && livePublisherSnapshot.isEmpty()) {
            logger.debug { "Bilibili 检测跳过：没有活跃订阅发布者" }
            return
        }

        if (dynamicPublisherSnapshot.isNotEmpty()) {
            val start = System.currentTimeMillis()
            val followedDynamics = collectPolledDynamics()
            val latency = System.currentTimeMillis() - start
            val dynamicsByPublisher = followedDynamics
                .groupBy { it.mid }
                .mapValues { (_, dynamics) ->
                    dynamics.sortedWith(compareByDescending<BiliDynamic> { it.time }.thenByDescending { it.id })
                }

            dynamicPublisherSnapshot.values.forEach publisherLoop@{ publisher ->
                val publisherId = publisher.id
                val uid = publisher.externalId.toLongOrNull() ?: return@publisherLoop
                val publisherDynamics = dynamicsByPublisher[uid].orEmpty()
                if (publisherDynamics.isEmpty()) return@publisherLoop

                val initialCursor = cursorStore.get(publisherId)
                if (initialCursor == null) {
                    val latestDynamic = publisherDynamics.first()
                    cursorStore.markSeen(publisherId, latestDynamic.id.toString(), latestDynamic.time)
                    logger.debug {
                        "Bilibili 动态游标已初始化：publisherId=$publisherId，latencyMs=$latency"
                    }
                    return@publisherLoop
                }

                var cursor: SourceCursor = initialCursor
                for (raw in publisherDynamics.asReversed()) {
                    val dynamicId = raw.id.toString()
                    if (raw.time < cursor.lastSeenAtEpochSeconds || cursor.hasSeen(dynamicId)) {
                        continue
                    }

                    if (raw.isLiveDynamicFromDynamicFeed()) {
                        logger.debug {
                            "Bilibili 动态轮询跳过直播动态：publisher=${publisher.displayLabel()}，uid=$uid，dynamicId=$dynamicId"
                        }
                        cursor = cursorStore.markSeen(publisherId, dynamicId, raw.time)
                        continue
                    }

                    val dynamic = mapper.map(raw, publisher) ?: continue
                    logger.info {
                        "Bilibili 检测到新动态：publisher=${publisher.displayLabel()}，uid=$uid，dynamicId=$dynamicId，time=${raw.time}"
                    }
                    if (publishSourceUpdate(dynamic)) {
                        cursor = cursorStore.markSeen(publisherId, dynamicId, raw.time)
                    } else {
                        logger.warn {
                            "Bilibili 动态发布失败，已停止该发布者本轮后续处理，游标暂不越过失败动态：dynamicId=$dynamicId"
                        }
                        return@publisherLoop
                    }
                }
            }
        }
        if (requestFailureHandler.isPollingPaused() || startupLiveWarmupAttempted || skipLiveDetection) return
        detectLiveStatusChanges(livePublisherSnapshot)
    }

    // 常规轮询只取关注动态流首页，避免长期未更新的订阅游标把每轮检测拖入深分页。
    // 需要补发历史动态时，使用 replayWindowMinutes 触发启动补发流程。
    private suspend fun collectPolledDynamics(): List<BiliDynamic> {
        val pageResult = runBilibiliRequest("动态轮询 page=1", confirmsLogin = true) {
            pollService.fetchNewDynamicPage(1)
        }.getOrElse {
            return emptyList()
        }
        return pageResult.items
    }

    private suspend fun bootstrapLoggedInState(allowReplay: Boolean): Boolean {
        loadActivePublishers()
        scheduleStartupBootstrap(allowReplay)
        startMaintenanceTask()
        return startDetectionTask()
    }

    private fun scheduleStartupBootstrap(allowReplay: Boolean) {
        synchronized(startupBootstrapLock) {
            startupFollowGroupPending = true
            startupReplayPending = config.replayWindowMinutes > 0 && (startupReplayPending || allowReplay)
            if (startupReplayPending) {
                startupCursorWarmupPending = false
            } else if (!taskScheduler.isRunning(detectTaskId)) {
                startupCursorWarmupPending = true
            }
            startupLiveWarmupPending = true
        }
    }

    private fun takeStartupBootstrapPlan(): StartupBootstrapPlan {
        return synchronized(startupBootstrapLock) {
            StartupBootstrapPlan(
                initializeFollowGroup = startupFollowGroupPending,
                replayMissingDynamics = startupReplayPending,
                warmUpExistingCursors = startupCursorWarmupPending,
                warmUpLiveStatuses = startupLiveWarmupPending,
            ).also {
                startupFollowGroupPending = false
                startupReplayPending = false
                startupCursorWarmupPending = false
                startupLiveWarmupPending = false
            }
        }
    }

    private suspend fun runStartupBootstrapIfPending(): Boolean {
        val plan = takeStartupBootstrapPlan()
        if (!plan.hasWork) return false

        if (plan.initializeFollowGroup) {
            runCatching { followService.ensureFollowGroupInitialized() }
                .onFailure {
                    if (it is CancellationException) throw it
                    logger.warn(it) {
                        "Bilibili 关注分组初始化失败"
                    }
                }
        }
        if (plan.replayMissingDynamics) {
            runCatching { replayMissingDynamics() }
                .onFailure {
                    if (it is CancellationException) throw it
                    logger.warn {
                        "Bilibili 历史动态补发未完成：${it.message ?: "未知错误"}"
                    }
                    logger.debug(it) {
                        "Bilibili 历史动态补发异常详情"
                    }
                }
        } else if (plan.warmUpExistingCursors) {
            runCatching { warmUpExistingCursors() }
                .onFailure {
                    if (it is CancellationException) throw it
                    logger.warn(it) {
                        "Bilibili 动态游标预热失败"
                    }
                }
        }
        if (plan.warmUpLiveStatuses) {
            runCatching { warmUpLiveStatuses() }
                .onFailure {
                    if (it is CancellationException) throw it
                    logger.warn(it) {
                        "Bilibili 直播状态预热失败"
                    }
                }
        }
        return plan.warmUpLiveStatuses
    }

    private suspend fun runDailyMaintenance() {
        ensurePollServiceReady()
        if (config.cookiesJson.isBlank()) return
        if (requestFailureHandler.isRequestBlockCooldownActive()) return
        val wasPaused = requestFailureHandler.isPollingPaused()
        runBilibiliRequest("每日检查 Bilibili 登录凭据续期") {
            pollService.refreshCookieSession()
        }.onFailure {
            logger.warn { "Bilibili 登录凭据续期未完成：${it.message ?: "请求失败"}" }
        }
        persistSessionAndConfirm()
        if (wasPaused || !taskScheduler.isRunning(detectTaskId)) {
            val login = pollService.checkLoginState()
            persistSessionAndConfirm()
            if (login.status != PublisherLoginStatus.SUCCESS) return
            loginApplyMutex.withLock {
                if (!runtimeStarted) return
                requestFailureHandler.recordSuccess("账号维护登录校验")
                if (!taskScheduler.isRunning(detectTaskId)) bootstrapLoggedInState(allowReplay = false)
            }
        }
        if (requestFailureHandler.isPollingPaused()) {
            persistRuntimeCookiesIfChanged()
            return
        }

        loadActivePublishers(logSummary = false)
        val ids = (dynamicPublishers.values.asSequence() + livePublishers.values.asSequence())
            .map { it.externalId }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()
        if (ids.isEmpty()) {
            persistRuntimeCookiesIfChanged()
            return
        }

        val results = followService.followPublishers(ids)
        val done = results.count { (_, result) -> result.status == FollowActionStatus.DONE }
        val failed = results.count { (_, result) -> result.status == FollowActionStatus.FAILED }
        val unsupported = results.count { (_, result) -> result.status == FollowActionStatus.UNSUPPORTED }
        val noops = results.count { (_, result) -> result.status == FollowActionStatus.NOOP }
        if (done > 0 || failed > 0 || unsupported > 0) {
            logger.info {
                "Bilibili 每日关注巡检完成：订阅UP=${ids.size}，补关注=$done，已关注=$noops，失败=$failed，不支持=$unsupported"
            }
        } else {
            logger.debug {
                "Bilibili 每日关注巡检完成：订阅UP=${ids.size}，均已关注"
            }
        }
        persistRuntimeCookiesIfChanged()
    }

    private suspend fun warmUpExistingCursors() {
        val publisherSnapshot = dynamicPublishers
        if (publisherSnapshot.isEmpty()) return

        val followedDynamics = runBilibiliRequest("动态游标预热", confirmsLogin = true) {
            pollService.fetchNewDynamicPage(1).items
        }
            .getOrElse { emptyList() }
        if (followedDynamics.isEmpty()) return

        val dynamicsByPublisher = followedDynamics
            .groupBy { it.mid }
            .mapValues { (_, dynamics) ->
                dynamics.sortedWith(compareByDescending<BiliDynamic> { it.time }.thenByDescending { it.id })
            }

        publisherSnapshot.values.forEach publisherLoop@{ publisher ->
            val publisherId = publisher.id
            val uid = publisher.externalId.toLongOrNull() ?: return@publisherLoop
            if (cursorStore.get(publisherId) == null) return@publisherLoop

            val publisherDynamics = dynamicsByPublisher[uid].orEmpty()
            if (publisherDynamics.isEmpty()) return@publisherLoop

            var cursor = cursorStore.get(publisherId) ?: return@publisherLoop
            publisherDynamics
                .asReversed()
                .forEach dynamicLoop@{ raw ->
                    val dynamicId = raw.id.toString()
                    if (raw.time < cursor.lastSeenAtEpochSeconds || cursor.hasSeen(dynamicId)) {
                        return@dynamicLoop
                    }
                    if (raw.isLiveDynamicFromDynamicFeed()) {
                        cursor = cursorStore.markSeen(publisherId, dynamicId, raw.time)
                        return@dynamicLoop
                    }
                    cursor = cursorStore.markSeen(publisherId, dynamicId, raw.time)
                }
        }
    }

    private suspend fun warmUpLiveStatuses() {
        if (!config.liveDetectionEnabled) return
        val publisherSnapshot = livePublishers
        if (publisherSnapshot.isEmpty()) return

        val now = System.currentTimeMillis() / 1000
        val liveFetch = fetchLiveSnapshotsByUid(publisherSnapshot.values)
        publisherSnapshot.values.forEach { publisher ->
            val uid = publisher.externalId.toLongOrNull() ?: return@forEach
            if (uid in liveFetch.unavailableUids) return@forEach
            val snapshot = liveFetch.snapshotsByUid[uid] ?: return@forEach
            val previous = liveStatusStore.get(publisher.id)
            val current = buildLiveState(
                publisher = publisher,
                snapshot = snapshot,
                previous = previous,
                observedAt = now,
            )
            liveStatusStore.save(current)
        }
    }

    private suspend fun detectLiveStatusChanges(publisherSnapshot: Map<Int, Publisher>) {
        if (!config.liveDetectionEnabled || publisherSnapshot.isEmpty()) return

        val now = System.currentTimeMillis() / 1000
        val liveFetch = fetchLiveSnapshotsByUid(publisherSnapshot.values)
        publisherSnapshot.values.forEach { publisher ->
            val uid = publisher.externalId.toLongOrNull() ?: return@forEach
            if (uid in liveFetch.unavailableUids) return@forEach
            val snapshot = liveFetch.snapshotsByUid[uid] ?: return@forEach
            val previous = liveStatusStore.get(publisher.id)
            val current = buildLiveState(
                publisher = publisher,
                snapshot = snapshot,
                previous = previous,
                observedAt = now,
            )
            val update = buildLiveUpdate(publisher, previous, current, now)
            if (update != null) {
                logger.info {
                    "Bilibili 检测到直播状态变化：publisher=${publisher.displayLabel()}，event=${update.eventType.value}，roomId=${current.roomId}"
                }
            }
            if (update == null || publishSourceUpdate(update)) {
                liveStatusStore.save(current)
            }
        }
    }

    private suspend fun fetchLiveSnapshotsByUid(publishers: Collection<Publisher>): LiveSnapshotFetchResult {
        val uids = publishers
            .mapNotNull { it.externalId.toLongOrNull() }
            .distinct()
        if (uids.isEmpty()) return LiveSnapshotFetchResult()

        val batchSize = config.liveStatusBatchSize.coerceAtLeast(1)
        val result = linkedMapOf<Long, BilibiliLiveSnapshot>()
        val unavailable = linkedSetOf<Long>()
        uids.chunked(batchSize).forEach { batch ->
            if (requestFailureHandler.isPollingPaused()) {
                unavailable.addAll(batch)
                return@forEach
            }
            val snapshots = runBilibiliRequest("直播状态拉取 uids=$batch") {
                pollService.fetchLiveStatusBatch(batch)
            }.onFailure {
                unavailable.addAll(batch)
            }.getOrNull() ?: return@forEach
            val returnedUids = linkedSetOf<Long>()
            val requestedUids = batch.toSet()
            snapshots.forEach { snapshot ->
                val uid = snapshot.userId.toLongOrNull() ?: return@forEach
                if (uid !in requestedUids) return@forEach
                result[uid] = snapshot
                returnedUids.add(uid)
            }
            val missingUids = batch.filterNot { it in returnedUids }
            if (missingUids.isNotEmpty()) {
                unavailable.addAll(missingUids)
                logger.debug {
                    "Bilibili 直播状态返回缺失，已保留旧状态：uids=$missingUids"
                }
            }
        }
        return LiveSnapshotFetchResult(
            snapshotsByUid = result,
            unavailableUids = unavailable,
        )
    }

    private fun buildLiveState(
        publisher: Publisher,
        snapshot: BilibiliLiveSnapshot?,
        previous: PublisherLiveStatus?,
        observedAt: Long,
    ): PublisherLiveStatus {
        val rawStatus = snapshot?.status ?: LiveStatus.CLOSE
        // ROUND（轮播）不是实时直播：冷启动/已下播时不触发开播，直播中转入 ROUND 时按下播处理。
        // 存储层仍只保存 OPEN/CLOSE，避免后续 CLOSE/ROUND 抖动反复产生事件。
        val status = when (rawStatus) {
            LiveStatus.OPEN -> LiveStatus.OPEN
            LiveStatus.CLOSE -> LiveStatus.CLOSE
            LiveStatus.ROUND -> LiveStatus.CLOSE
        }
        val roomId = snapshot?.roomId?.takeIf { it.isNotBlank() }
            ?: previous?.roomId
            ?: ""
        val title = snapshot?.title?.takeIf { it.isNotBlank() }
            ?: previous?.title
            ?: publisher.name
        val cover = snapshot?.coverUrl?.let { MediaRef(it, MediaKind.COVER) } ?: previous?.cover
        val area = snapshot?.area?.takeIf { it.isNotBlank() } ?: previous?.area
        val startedAt = if (status == LiveStatus.OPEN) {
            snapshot?.startedAtEpochSeconds
                ?: previous?.takeIf { it.status == LiveStatus.OPEN }?.startedAtEpochSeconds
                ?: observedAt
        } else {
            previous?.startedAtEpochSeconds ?: snapshot?.startedAtEpochSeconds
        }

        return PublisherLiveStatus(
            publisherId = publisher.id,
            roomId = roomId,
            status = status,
            title = title,
            cover = cover,
            area = area,
            startedAtEpochSeconds = startedAt,
            lastObservedAtEpochSeconds = observedAt,
        )
    }

    private fun buildLiveUpdate(
        publisher: Publisher,
        previous: PublisherLiveStatus?,
        current: PublisherLiveStatus,
        observedAt: Long,
    ): SourceUpdate? {
        if (previous == null) return null

        val previousOpen = previous.status == LiveStatus.OPEN
        val currentOpen = current.status == LiveStatus.OPEN
        if (previousOpen == currentOpen) return null

        val eventType = if (currentOpen) SourceEventType.LIVE_STARTED else SourceEventType.LIVE_ENDED
        val startedAt = if (eventType == SourceEventType.LIVE_STARTED) {
            current.startedAtEpochSeconds ?: observedAt
        } else {
            previous.startedAtEpochSeconds ?: current.startedAtEpochSeconds
        }
        val endedAt = if (eventType == SourceEventType.LIVE_ENDED) observedAt else null
        val eventTime = when (eventType) {
            SourceEventType.LIVE_STARTED -> startedAt ?: observedAt
            SourceEventType.LIVE_ENDED -> endedAt ?: observedAt
            else -> observedAt
        }
        val roomId = current.roomId.ifBlank { previous.roomId }
        val title = current.title.ifBlank { previous.title }

        return SourceUpdate(
            key = UpdateKey(
                publisherKey = publisher.key,
                eventType = eventType,
                externalId = "$roomId:$eventTime",
            ),
            publisher = publisher.toInfo().withDrawImages(config.drawImageMode),
            occurredAtEpochSeconds = eventTime,
            observedAtEpochSeconds = observedAt,
            link = liveLink(roomId),
            payload = LivePayload(
                roomId = roomId,
                title = title,
                area = current.area ?: previous.area,
                cover = (current.cover ?: previous.cover)?.withDrawImage(config.drawImageMode),
                status = current.status,
                previousStatus = previous.status,
                startedAtEpochSeconds = startedAt,
                endedAtEpochSeconds = endedAt,
            ),
        )
    }

    private suspend fun replayMissingDynamics() {
        if (config.replayWindowMinutes <= 0) return
        val publisherSnapshot = dynamicPublishers
        if (publisherSnapshot.isEmpty()) return

        val nowEpochSeconds = System.currentTimeMillis() / 1000
        val targets = publisherSnapshot.values.mapNotNull { publisher ->
            val userId = publisher.externalId.toLongOrNull() ?: return@mapNotNull null
            val cursor = cursorStore.get(publisher.id) ?: return@mapNotNull null
            val lowerBound = cursor.replayLowerBoundAtEpochSeconds(config.replayWindowMinutes, nowEpochSeconds) ?: return@mapNotNull null
            ReplayTarget(
                publisher = publisher,
                userId = userId,
                cursor = cursor,
                lowerBound = lowerBound,
            )
        }
        if (targets.isEmpty()) return

        val globalLowerBound = targets.minOf { it.lowerBound }
        val collectedDynamics = mutableListOf<BiliDynamic>()

        var page = 1
        while (true) {
            val pageFetch = runBilibiliRequest("历史动态补发 page=$page", confirmsLogin = true) {
                pollService.fetchNewDynamicPage(page)
            }
            if (pageFetch.isFailure) {
                val error = pageFetch.exceptionOrNull()
                if (collectedDynamics.isEmpty()) {
                    throw error ?: IllegalStateException("Bilibili 历史动态分页拉取失败")
                }
                logger.warn {
                    "Bilibili 历史动态分页提前停止：page=$page，已收集=${collectedDynamics.size} 条，将继续补发已收集动态；原因=${error?.message ?: "未知错误"}"
                }
                break
            }

            val pageResult = pageFetch.getOrThrow()
            val items = pageResult.items
            if (items.isEmpty()) break

            collectedDynamics.addAll(items.filter { it.time >= globalLowerBound })

            val oldestTime = items.minOf { it.time }
            if (!pageResult.hasMore || oldestTime < globalLowerBound) {
                break
            }
            page += 1
        }

        if (collectedDynamics.isEmpty()) return

        val dynamicsByPublisher = collectedDynamics
            .groupBy { it.mid }
            .mapValues { (_, dynamics) ->
                dynamics.sortedWith(compareBy<BiliDynamic> { it.time }.thenBy { it.id })
            }

        var replayedCount = 0
        targets.forEach targetLoop@{ target ->
            var cursor = target.cursor
            dynamicsByPublisher[target.userId].orEmpty().forEach dynamicLoop@{ raw ->
                if (raw.time < target.lowerBound) return@dynamicLoop
                val dynamicId = raw.id.toString()
                if (raw.time < cursor.lastSeenAtEpochSeconds || cursor.hasSeen(dynamicId)) return@dynamicLoop

                if (raw.isLiveDynamicFromDynamicFeed()) {
                    logger.debug {
                        "Bilibili 历史补发跳过直播动态：publisher=${target.publisher.displayLabel()}，uid=${target.userId}，dynamicId=$dynamicId"
                    }
                    cursor = cursorStore.markSeen(target.publisher.id, dynamicId, raw.time)
                    return@dynamicLoop
                }

                val dynamic = mapper.map(raw, target.publisher) ?: return@dynamicLoop
                logger.debug {
                    "Bilibili 补发历史动态：publisher=${target.publisher.displayLabel()}，uid=${target.userId}，dynamicId=$dynamicId，time=${raw.time}"
                }
                if (publishSourceUpdate(dynamic)) {
                    cursor = cursorStore.markSeen(target.publisher.id, dynamicId, raw.time)
                    replayedCount += 1
                } else {
                    logger.warn {
                        "Bilibili 历史动态补发失败，已停止该发布者本轮补发，游标暂不越过失败动态：dynamicId=$dynamicId"
                    }
                    return@targetLoop
                }
            }
        }
        if (replayedCount > 0) {
            logger.info {
                "Bilibili 历史动态补发完成：发布者=${targets.size}，动态=$replayedCount"
            }
        }
    }

    private suspend fun publishSourceUpdate(update: SourceUpdate): Boolean {
        logger.debug {
            "Bilibili 提交来源更新到主项目：event=${update.eventType.value}，update=${update.key.stableValue()}，publisher=${update.publisher.displayLabel()}"
        }
        val result = sourceUpdatePublisher.publish(
            SourceUpdatePublishRequest(
                sourcePlugin = pluginId,
                update = update,
            ),
        )
        if (result.accepted) {
            logger.debug {
                "Bilibili 来源更新已进入主项目：update=${update.key.stableValue()}，结果=${result.message}"
            }
        } else {
            logger.warn {
                "Bilibili 来源更新发布失败，游标暂不推进：update=${update.key.stableValue()}，原因=${result.message}"
            }
        }
        return result.accepted
    }

    private suspend fun publishNotification(request: SystemNotificationPublishRequest) {
        runCatching { notificationPublisher.publish(request) }
            .onFailure {
                logger.warn(it) { "Bilibili 系统通知发布失败：type=${request.type}" }
            }
    }

    private suspend fun ensureLiveBaseline(publisher: Publisher): Boolean {
        if (!config.liveDetectionEnabled || liveStatusStore.get(publisher.id) != null) return false
        val uid = publisher.externalId.toLongOrNull() ?: return false
        val now = System.currentTimeMillis() / 1000
        val liveFetch = fetchLiveSnapshotsByUid(listOf(publisher))
        if (uid !in liveFetch.unavailableUids) {
            liveFetch.snapshotsByUid[uid]?.let { snapshot ->
                liveStatusStore.save(
                    buildLiveState(
                        publisher = publisher,
                        snapshot = snapshot,
                        previous = null,
                        observedAt = now,
                    )
                )
            }
        }
        return true
    }

    private suspend fun runDetectionAfterSubscriptionChange(
        interests: PublisherInterests,
        liveBaselineRequested: Boolean,
    ) {
        if (!taskScheduler.isRunning(detectTaskId) || !interests.hasAnyInterest) return
        if (interests.hasDynamic || !liveBaselineRequested) {
            detectAndPublish(skipLiveDetection = liveBaselineRequested)
        } else {
            logger.debug {
                "Bilibili 订阅变更已完成直播状态基线，跳过本次即时直播检测以减少平台请求"
            }
        }
    }

    private suspend fun handleSubscribed(event: SubscriptionChangedEvent) {
        val publisherId = event.publisher.id
        val snapshot = subscriptionQueryService.findActivePublisherWithSubscribersById(publisherId)
        if (snapshot == null || snapshot.publisher.platformId != platformId) {
            removePublisherFromSnapshots(publisherId)
            return
        }

        val interests = applyPublisherSnapshot(snapshot)
        if (interests.becameDynamicPresent && cursorStore.get(publisherId) == null) {
            cursorStore.ensureBaseline(publisherId, event.subscription.createdAtEpochSeconds)
        }

        if (taskScheduler.isRunning(detectTaskId) && interests.hasAnyInterest) {
            val liveBaselineRequested = interests.becameLivePresent && ensureLiveBaseline(snapshot.publisher)
            runDetectionAfterSubscriptionChange(interests, liveBaselineRequested)
        }
    }

    private fun handleUnsubscribed(event: SubscriptionChangedEvent) {
        val publisherId = event.publisher.id
        val snapshot = subscriptionQueryService.findActivePublisherWithSubscribersById(publisherId)
        if (snapshot == null || snapshot.publisher.platformId != platformId) {
            removePublisherFromSnapshots(publisherId)
            cursorStore.evict(publisherId)
            liveStatusStore.evict(publisherId)
        } else {
            applyPublisherSnapshot(snapshot)
        }
    }

    private fun applyPublisherSnapshot(snapshot: PublisherSubscribers): PublisherInterests {
        val publisherId = snapshot.publisher.id
        val hasDynamic = snapshot.hasEnabledEvent(SubscriptionEventKind.DYNAMIC)
        val hasLive = snapshot.hasLiveEventSubscription()
        val interests = synchronized(publisherLock) {
            val wasDynamicPresent = dynamicPublishers.containsKey(publisherId)
            val wasLivePresent = livePublishers.containsKey(publisherId)
            dynamicPublishers = if (hasDynamic) {
                dynamicPublishers + (publisherId to snapshot.publisher)
            } else {
                dynamicPublishers - publisherId
            }
            livePublishers = if (hasLive) {
                livePublishers + (publisherId to snapshot.publisher)
            } else {
                livePublishers - publisherId
            }
            PublisherInterests(
                hasDynamic = hasDynamic,
                hasLive = hasLive,
                becameDynamicPresent = hasDynamic && !wasDynamicPresent,
                becameLivePresent = hasLive && !wasLivePresent,
            )
        }
        if (!interests.hasDynamic) cursorStore.evict(publisherId)
        if (!interests.hasLive) liveStatusStore.evict(publisherId)
        return interests
    }

    private fun removePublisherFromSnapshots(publisherId: Int) {
        synchronized(publisherLock) {
            dynamicPublishers = dynamicPublishers - publisherId
            livePublishers = livePublishers - publisherId
        }
    }

    private fun loadActivePublishers(logSummary: Boolean = true) {
        val snapshots = subscriptionQueryService.findActivePublishersWithSubscribersBySourcePlatform(platformId.value)
        val loadedDynamic = snapshots
            .filter { it.hasEnabledEvent(SubscriptionEventKind.DYNAMIC) }
            .map { it.publisher }
            .associateBy { it.id }
        val loadedLive = snapshots
            .filter { it.hasLiveEventSubscription() }
            .map { it.publisher }
            .associateBy { it.id }
        synchronized(publisherLock) {
            dynamicPublishers = loadedDynamic
            livePublishers = loadedLive
        }
        if (logSummary) {
            logger.info {
                "Bilibili 订阅发布者已加载：动态=${loadedDynamic.size}，直播=${loadedLive.size}"
            }
        }
    }

    private suspend fun ensurePollServiceReady() {
        if (::pollService.isInitialized && !pollServiceClosed) return
        rebuildPollService()
        importStoredCookies()
    }

    private fun rebuildPollService() {
        pollService = serviceFactory(secondsToMillis(config.requestIntervalSeconds, minimumMillis = 0))
        if (::requestFailureHandler.isInitialized) {
            pollService.configureRequestFailureHandler(requestFailureHandler)
        }
        pollServiceClosed = false
    }

    private fun closePollService(reason: String) {
        if (!::pollService.isInitialized || pollServiceClosed) return
        runCatching { pollService.close() }
            .onFailure {
                logger.warn(it) { "关闭 Bilibili 客户端失败：reason=$reason" }
            }
        runCatching { persistRuntimeCookiesIfChanged() }
            .onFailure {
                logger.warn(it) { "关闭 Bilibili 客户端后回存 Cookie 失败：reason=$reason" }
            }
        pollServiceClosed = true
        logger.debug { "Bilibili 客户端已关闭：reason=$reason" }
    }

    private suspend fun persistSessionAndConfirm(): Boolean = pollService.persistSession(::persistSnapshot)

    private suspend fun importStoredCookies() {
        if (config.cookiesJson.isBlank()) return
        runCatching {
            pollService.importCookiesJson(config.cookiesJson)
            pollService.importSession(config.session)
        }.onFailure {
            logger.warn(it) { "导入 Bilibili 登录信息失败" }
        }
    }

    // BiliClient 在轮询期间可能刷新内存 Cookie（wbi/bili_ticket/风控轮换）。
    // 若不回存，重启后会用过期 Cookie 重新登录。仅在导出值发生变化时写回，避免无谓落盘。
    private fun persistRuntimeCookiesIfChanged(): Boolean {
        if (!::pollService.isInitialized) return true
        return persistSnapshot(pollService.exportSessionSnapshot())
    }

    private fun persistSnapshot(snapshot: BilibiliSessionSnapshot): Boolean = synchronized(configLock) {
        val latest = compactJson(snapshot.cookiesJson)
        if (latest.isBlank() || latest == "[]") return@synchronized true
        val latestSession = snapshot.state
        config = config.copy(cookiesJson = latest, session = latestSession)
        if (latest == savedCookiesJson && latestSession == savedSession) return@synchronized true
        try {
            saveConfig(pluginId, config)
            savedCookiesJson = latest
            savedSession = latestSession
            saveFailureReported = false
            logger.debug { "Bilibili 登录会话已保存" }
            true
        } catch (_: Exception) {
            if (!saveFailureReported) logger.warn { "保存 Bilibili 登录会话失败，将在后续检查、轮询或停止时重试" }
            saveFailureReported = true
            false
        }
    }

    private fun compactJson(json: String): String {
        val trimmed = json.trim()
        if (trimmed.isEmpty()) return ""

        val compact = StringBuilder(trimmed.length)
        var inString = false
        var escaping = false

        trimmed.forEach { char ->
            if (inString) {
                compact.append(char)
                when {
                    escaping -> escaping = false
                    char == '\\' -> escaping = true
                    char == '"' -> inString = false
                }
            } else {
                when {
                    char == '"' -> {
                        inString = true
                        compact.append(char)
                    }
                    !char.isWhitespace() -> compact.append(char)
                }
            }
        }

        return compact.toString()
    }

    private fun startDetectionTask(): Boolean {
        val started = taskScheduler.start(detectTask)
        if (started) {
            logger.info { "Bilibili 检测任务已启动：taskId=$detectTaskId" }
        } else {
            logger.debug { "Bilibili 检测任务已在运行：taskId=$detectTaskId" }
        }
        return started
    }

    private fun startMaintenanceTask(): Boolean {
        val started = taskScheduler.start(maintenanceTask)
        if (started) {
            logger.info { "Bilibili 账号维护任务已启动：taskId=$maintenanceTaskId" }
        } else {
            logger.debug { "Bilibili 账号维护任务已在运行：taskId=$maintenanceTaskId" }
        }
        return started
    }

    private fun Publisher.displayLabel(): String {
        return name.takeIf { it.isNotBlank() } ?: externalId
    }

    private fun top.colter.dynamic.core.data.PublisherInfo.displayLabel(): String {
        return name.takeIf { it.isNotBlank() } ?: externalId
    }

    private fun secondsToMillis(seconds: Double, minimumMillis: Long): Long {
        if (seconds <= 0.0 && minimumMillis <= 0) return 0
        return (seconds * 1_000.0).roundToLong().coerceAtLeast(minimumMillis)
    }

    private fun liveLink(roomId: String): String {
        return if (roomId.isBlank()) BILIBILI_LIVE_HOME else "$BILIBILI_LIVE_HOME/$roomId"
    }

    private fun PublisherSubscribers.hasLiveEventSubscription(): Boolean {
        return hasEnabledEvent(SubscriptionEventKind.LIVE_STARTED) ||
            hasEnabledEvent(SubscriptionEventKind.LIVE_ENDED)
    }

    private fun PublisherSubscribers.hasEnabledEvent(kind: SubscriptionEventKind): Boolean {
        return subscriptions.any { item ->
            item.subscription.state == EntityState.ACTIVE &&
                item.subscriber.state.allowsActiveDelivery &&
                kind in item.subscription.policy.enabledEvents
        }
    }

    private fun BiliDynamic.isLiveDynamicFromDynamicFeed(): Boolean {
        val major = modules.dynamic.major
        return originType == OriginDynamicType.LIVE ||
            originType == OriginDynamicType.LIVE_RCMD ||
            major?.type == MajorType.LIVE ||
            major?.type == MajorType.LIVE_RCMD ||
            major?.live != null ||
            major?.liveRcmd != null
    }

    private data class PublisherInterests(
        val hasDynamic: Boolean,
        val hasLive: Boolean,
        val becameDynamicPresent: Boolean,
        val becameLivePresent: Boolean,
    ) {
        val hasAnyInterest: Boolean
            get() = hasDynamic || hasLive
    }

    private data class ReplayTarget(
        val publisher: Publisher,
        val userId: Long,
        val cursor: SourceCursor,
        val lowerBound: Long,
    )

    private data class LiveSnapshotFetchResult(
        val snapshotsByUid: Map<Long, BilibiliLiveSnapshot> = emptyMap(),
        val unavailableUids: Set<Long> = emptySet(),
    )

    private data class StartupBootstrapPlan(
        val initializeFollowGroup: Boolean,
        val replayMissingDynamics: Boolean,
        val warmUpExistingCursors: Boolean,
        val warmUpLiveStatuses: Boolean,
    ) {
        val hasWork: Boolean
            get() = initializeFollowGroup || replayMissingDynamics || warmUpExistingCursors || warmUpLiveStatuses
    }

    private companion object {
        private const val BILIBILI_HOME: String = "https://www.bilibili.com"
        private const val BILIBILI_LIVE_HOME: String = "https://live.bilibili.com"
        private const val DAILY_MAINTENANCE_CRON: String = "20 4 * * *"

        /** 单轮检测的兜底上限。正常一轮只需数十秒，超过说明有请求或绘图挂住了。 */
        private const val DETECT_ROUND_TIMEOUT_MILLIS: Long = 10 * 60 * 1000L

        /** 启动补发/预热的独立预算：补发量大时允许更久，但必须有上限。 */
        private const val DETECT_BOOTSTRAP_TIMEOUT_MILLIS: Long = 30 * 60 * 1000L

        /** 启动补发连续超时次数上限，超过后放弃本次补发，避免每轮都耗在补发上。 */
        private const val MAX_STARTUP_BOOTSTRAP_TIMEOUTS: Int = 3

        /** 上一轮运行超过该时长仍未结束，就不再只打 DEBUG，改为 WARN 可见。 */
        private const val DETECT_STALL_VISIBLE_MILLIS: Long = 5 * 60 * 1000L

        /** 卡住告警的重复抑制间隔，避免每个轮询周期刷一条日志。 */
        private const val DETECT_STALL_WARN_INTERVAL_MILLIS: Long = 5 * 60 * 1000L
        private val BILIBILI_SPACE_URL_PATTERN: Regex = Regex(
            """(?:https?://)?space\.bilibili\.com/(\d+)(?:[/?#].*)?""",
            RegexOption.IGNORE_CASE,
        )
        private val BILIBILI_PLATFORM: PlatformDescriptor = PlatformDescriptor.of(
            id = "bilibili",
            displayName = "Bilibili",
            homepageUri = BILIBILI_HOME,
            iconUri = "$BILIBILI_HOME/favicon.ico",
            capabilities = setOf(
                PlatformCapability.PUBLISHER_SOURCE,
                PlatformCapability.LIVE_SOURCE,
                PlatformCapability.LINK_RESOLVER,
            ),
        )
    }
}
