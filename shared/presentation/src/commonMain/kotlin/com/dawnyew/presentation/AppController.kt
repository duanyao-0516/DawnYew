package com.dawnyew.presentation

import com.dawnyew.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class AppUiState(val dataset:LedgerState?=null,val busy:Boolean=false,val message:String?=null,val savingPreference:Boolean=false)
/** The occurrence keeps the recognized portion, from an empty value through a date, minutes or full seconds. */
data class CaptureDraftUi(val amount:String="",val occurrence:String="",val note:String="",val warnings:List<String> = emptyList(),val supported:Boolean=true,val engineVersion:String?=null,val fingerprint:String?=null,val duplicateWarning:Boolean=false,val direction:Direction?=null,val autoBookEligible:Boolean=false,val timeCandidates:List<CaptureTimeCandidate> = emptyList(),val categoryHint:CaptureCategoryHint?=null,val timeWarnings:List<String> = emptyList(),
    val merchant: String? = null, val preferredTime: CaptureTimeCandidate? = null, val needsTimeChoice: Boolean = false,
    val isRefund: Boolean = false)
data class TemplateUi(val name:String,val reason:String)
val billTemplates = com.dawnyew.protocol.TemplateRegistry.templates.map { TemplateUi(it.name,it.reason) }
interface PlatformActions {
    val capturePlatform: CapturePlatform
    fun exportBackup(encrypted:Boolean,password:CharArray)
    fun restoreBackup(password:CharArray)
    fun chooseScreenshot()
    fun setAppLock(enabled:Boolean)
    fun clearAllData()
    fun restoreProtectionBackup()
    fun importCsv(ledgerId:String)
    fun exportCsv(scope:QueryScope)
    fun requestWidget()
    fun clearProtectionBackup()
}

/** A lifecycle-owned coordinator. UI never obtains a DAO or Android type. */
class AppController(val repository:LedgerRepository,val environment:DomainEnvironment,private val scope:CoroutineScope,
    currentPersonalityDataScope:()->PersonalityDataScope? = {null}) {
    val mbti = MbtiController(currentPersonalityDataScope)
    val sbti = SbtiController(currentPersonalityDataScope)
    val personalityTests = PersonalityTestsAccess(listOf(mbti, sbti))
    val finance = FinanceController(this, scope)
    val deferred = DeferredController(this)
    fun openDeferredCapture(draft: DeferredCaptureDraft) = deferred.open(draft)
    val dashboard = DashboardController(repository, scope)
    val recurring:RecurringCoordinator by lazy {RecurringCoordinator(this,scope)}
    private val mutableFinancialEditorOpen=MutableStateFlow(false)
    val financialEditorOpen:StateFlow<Boolean> = mutableFinancialEditorOpen.asStateFlow()
    fun setFinancialEditorOpen(value:Boolean) {mutableFinancialEditorOpen.value=value}
    private val mutableTransientGeneration = MutableStateFlow(0L)
    val transientGeneration: StateFlow<Long> = mutableTransientGeneration.asStateFlow()
    private val mutable=MutableStateFlow(AppUiState())
    val ui:StateFlow<AppUiState> = mutable.asStateFlow()
    private val mutablePendingOperation=MutableStateFlow(repository.pendingOperation.value)
    val pendingOperation:StateFlow<PendingOperationRecovery?> = mutablePendingOperation.asStateFlow()
    private val paging = EntryPagingCoordinator(repository, scope)
    val entries: StateFlow<EntryPageUi> = paging.state
    private val statisticsCoordinator=StatisticsCoordinator(repository,scope)
    val statistics:StateFlow<StatisticsPageUi> = statisticsCoordinator.state
    private val homeStatisticsCoordinator=StatisticsCoordinator(repository,scope)
    val homeStatistics:StateFlow<StatisticsPageUi> = homeStatisticsCoordinator.state
    private val todayStatisticsCoordinator=StatisticsCoordinator(repository,scope)
    val todayStatistics:StateFlow<StatisticsPageUi> = todayStatisticsCoordinator.state
    private val yearStatisticsCoordinator=StatisticsCoordinator(repository,scope)
    val yearStatistics:StateFlow<StatisticsPageUi> = yearStatisticsCoordinator.state
    private val budgetStatisticsCoordinator=StatisticsCoordinator(repository,scope)
    val budgetStatistics:StateFlow<StatisticsPageUi> = budgetStatisticsCoordinator.state
    fun loadYearStatistics(query:QueryScope,force:Boolean=false)=yearStatisticsCoordinator.load(yearlyStatisticsScope(query),force)
    fun loadBudgetStatistics(query:QueryScope,force:Boolean=false)=budgetStatisticsCoordinator.load(homeStatisticsScope(query),force)
    fun loadStatistics(query:QueryScope,force:Boolean=false)=statisticsCoordinator.load(query,force)
    fun loadHome(query:QueryScope,today:String,force:Boolean=false) {
        homeStatisticsCoordinator.load(homeStatisticsScope(query),force)
        todayStatisticsCoordinator.load(todayStatisticsScope(query,today),force)
    }
    fun loadEntries(query: QueryScope, append: Boolean = false, force: Boolean = false) = paging.load(query, append, force)
    /** Called after external-result authorization is restored; supersede reads holding the old authorization. */
    fun resumeVisibleQueries() {
        finance.refreshLoaded(force = true)
        dashboard.refreshLoaded(force = true)
        val navigation=mutableNavigation.value
        when(navigation.page) {
            "首页" -> {
                homeStatisticsCoordinator.load(homeStatisticsScope(navigation.homeScope),force=homeStatistics.value.loading || homeStatistics.value.error!=null)
                todayStatisticsCoordinator.load(todayStatisticsScope(navigation.homeScope,environment.localNow().take(10)),force=todayStatistics.value.loading || todayStatistics.value.error!=null)
                resumeBudgetQuery(homeMonthlyScope(navigation.homeScope))
            }
            "更多" -> resumeBudgetQuery(homeMonthlyScope(navigation.homeScope))
            "明细" -> paging.load(navigation.scope,force=entries.value.loading || entries.value.error!=null)
            "统计" -> statisticsCoordinator.load(navigation.scope,force=statistics.value.loading || statistics.value.error!=null)
        }
    }
    /** Resume an existing monthly slot; never invent a new read or invalidate a successful cache. */
    private fun resumeBudgetQuery(query:QueryScope) {
        val current=budgetStatistics.value
        if(current.scope!=null) budgetStatisticsCoordinator.load(query,force=current.loading || current.error!=null)
    }
    suspend fun queryStatistics(query: QueryScope): StatisticsView = try {
        val snapshot = repository.statistics(query)
        snapshot.netExpense; snapshot.netIncome
        StatisticsView.Content(snapshot)
    } catch(cancelled: CancellationException) {throw cancelled}
      catch(error: DomainException) {StatisticsView.Error(error.message)}
      catch(_: Exception) {StatisticsView.Error("统计读取失败，请重试")}
    private var duplicateJob:Job?=null
    private val mutableEditor = MutableStateFlow<EditorDraft?>(null)
    val editor: StateFlow<EditorDraft?> = mutableEditor.asStateFlow()
    private val initialRange = monthRange(environment.localNow().take(7))
    private val initialScope = QueryScope(startDate = initialRange.first, endDate = initialRange.second)
    private val mutableNavigation = MutableStateFlow(UiNavigation(detailsScope = initialScope, statisticsScope = initialScope, homeScope = initialScope))
    val navigation: StateFlow<UiNavigation> = mutableNavigation.asStateFlow()
    private var navigationDatasetId:String?=null
    private val queuedPreferences=linkedMapOf<String,String>()
    private var preferenceJob:Job?=null
    private var preferenceGeneration=0L
    private fun restoreNavigationPreferences(data:LedgerState) {
        navigationDatasetId=data.datasetId
        val preferred=data.preferences.firstOrNull {it.key=="lastLedgerId"}?.value
        val active=data.ledgers.filterNot {it.archived}.sortedWith(compareBy<Ledger> {it.sortOrder}.thenBy {it.id})
        val ledger=active.firstOrNull {it.id==preferred} ?: active.firstOrNull()
        val period=data.preferences.firstOrNull {it.key=="lastPeriod"}?.value
        val range=period?.let {runCatching {monthRange(it)}.getOrNull()} ?: monthRange(environment.localNow().take(7))
        val query=QueryScope(ledgerIds=ledger?.let {setOf(it.id)} ?: emptySet(),startDate=range.first,endDate=range.second)
        val homeRange=data.preferences.firstOrNull {it.key=="lastHomeRange"}?.value
            ?.let {runCatching {decodeDateRangePreference(it)}.getOrNull()}
        val home=homeRange?.let {query.copy(startDate=it.startDate,endDate=it.endDate)} ?: query
        mutableNavigation.value=UiNavigation(detailsScope=query,statisticsScope=query,homeScope=home)
    }
    /** Only explicit selector actions persist preferences; statistics drills and queries do not. */
    fun selectScope(value:QueryScope) {
        val old=mutableNavigation.value.scope
        mutableNavigation.update {it.withScope(value)}
        val data=mutable.value.dataset ?: return
        if(old.ledgerIds!=value.ledgerIds) value.ledgerIds.singleOrNull()?.takeIf {id->data.ledgers.any {it.id==id && !it.archived}}?.let {queuedPreferences["lastLedgerId"]=it}
        if(old.startDate!=value.startDate || old.endDate!=value.endDate) {
            if(mutableNavigation.value.page=="首页") {
                queuedPreferences["lastHomeRange"]=encodeDateRangePreference(DateRange(value.startDate,value.endDate))
            } else {
                val period=value.startDate.take(7)
                if(runCatching {monthRange(period)}.isSuccess) queuedPreferences["lastPeriod"]=period
            }
        }
        flushPreferences()
    }
    private fun flushPreferences() {
        if(preferenceJob?.isActive==true || queuedPreferences.isEmpty()) return
        val generation=preferenceGeneration
        preferenceJob=scope.launch {
            while(queuedPreferences.isNotEmpty() && generation==preferenceGeneration) {
                combine(ui,pendingOperation) {state,pending->!state.busy && pending==null}.first {it}
                if(generation!=preferenceGeneration) return@launch
                val (key,value)=queuedPreferences.entries.firstOrNull()?.let {it.key to it.value} ?: return@launch
                if(mutable.value.dataset?.preferences?.any {it.key==key && it.value==value}==true) {
                    queuedPreferences.remove(key);continue
                }
                var committed=false
                val job=performOperation(Command.SetPreference(key,value),environment.id(),savingPreference=true) {
                    committed=true
                    if(generation==preferenceGeneration && queuedPreferences[key]==value) queuedPreferences.remove(key)
                }
                job?.join()
                // A failed write retains the queued choice for the next explicit selection; never spin/retry forever.
                if(!committed) return@launch
            }
        }
    }
    private fun clearQueuedPreferences() {
        preferenceGeneration++
        preferenceJob?.cancel();preferenceJob=null
        queuedPreferences.clear()
    }
    fun navigate(transform: (UiNavigation) -> UiNavigation) { mutableNavigation.update(transform) }
    fun beginEditor(defaultLedgerId: String?, editId: String? = null, refundParentId: String? = null, capture: CaptureDraftUi? = null) {
        val data = mutable.value.dataset ?: return
        val draft=try {EditorDraft.create(data, environment.id(), environment.localNow(), defaultLedgerId, editId, refundParentId, capture)}
            catch(error:DomainException) {notify(error.message);return}
        duplicateJob?.cancel()
        mutableEditor.value = draft.copy(duplicateCheckPending=capture!=null)
        mutableNavigation.update {it.copy(editorReturnPage=if(it.page=="记一笔") it.editorReturnPage else it.page,page="记一笔")}
        if(capture!=null) checkCaptureDuplicates(draft.operationId)
    }
    fun changeEditor(operationId: String, change: EditorChange) {
        if(mutable.value.busy) return
        val data=mutable.value.dataset ?: return
        var checkId:String?=null
        mutableEditor.update {current->
            if(current==null || current.operationId!=operationId) return@update current
            fun categoryFor(ledgerId:String?,kind:EntryKind?):String? {
                val direction=kind.categoryDirection ?: return null
                current.capture?.let { return selectCaptureCategory(data.categories, ledgerId, direction, it.categoryHint, current.categoryId)?.id }
                val available=data.categories.filter {it.ledgerId==ledgerId && it.direction==direction && it.enabled}
                return current.categoryId?.takeIf {id->available.any {it.id==id}} ?: available.minWithOrNull(compareBy<Category> {it.sortOrder}.thenBy {it.id})?.id
            }
            val accountTime = current.occurrence.takeIf { current.capture?.isRefund == true }
            val changed=when(change) {
                is EditorChange.Amount -> current.copy(amount=change.value)
                is EditorChange.Note -> current.copy(note=change.value)
                is EditorChange.Date -> current.copy(date=change.value)
                is EditorChange.Time -> current.copy(time=change.value)
                is EditorChange.CaptureTime -> {
                    val capture = current.capture
                    if (capture == null || change.value !in current.captureTimeChoices) current
                    else {
                        val item = if (change.value.source == CaptureTimeSource.CURRENT)
                            currentTimeChoice(environment.localNow()) else change.value
                        val suggested = current.timeCompletion(item)?.occurrence
                        current.copy(date = suggested?.substringBefore('T') ?: item.date.orEmpty(),
                            time = suggested?.substringAfter('T') ?: item.time.orEmpty(), selectedCaptureTime = item,
                            capture = capture.copy(autoBookEligible = false))
                    }
                }
                is EditorChange.Kind -> if(current.kind==EntryKind.REFUND || change.value==EntryKind.REFUND || current.capture?.isRefund == true) current else current.copy(kind=change.value,categoryId=categoryFor(current.ledgerId,change.value))
                is EditorChange.Ledger -> if(current.kind==EntryKind.REFUND) current else current.copy(
                    ledgerId=change.value,categoryId=categoryFor(change.value,current.kind),
                    accountId=data.captureAccount(change.value,accountTime,current.accountId),
                    projectId=current.projectId?.takeIf { data.writableDimension(it,change.value,DimensionKind.PROJECT) },
                    merchantId=current.merchantId?.takeIf { data.writableDimension(it,change.value,DimensionKind.MERCHANT) },
                    tagIds=current.tagIds.filter { data.writableDimension(it,change.value,DimensionKind.TAG) }.toSet())
                is EditorChange.Category -> if(current.kind==null || current.kind==EntryKind.REFUND) current else current.copy(categoryId=change.value)
                is EditorChange.Confirmed -> if(current.kind==null || !current.canConfirmOccurrence || current.duplicateCheckPending || current.duplicateCheckError!=null) current else current.copy(confirmed=change.value)
                is EditorChange.DuplicateAcknowledged -> if(current.duplicateCheckPending || current.duplicateCheckError!=null) current else current.copy(duplicateAcknowledged=change.value)
                is EditorChange.Account -> if(change.value==null || data.captureAccount(current.ledgerId,accountTime,change.value)==change.value) current.copy(accountId=change.value) else current
                is EditorChange.Recorded -> current.copy(recorded=change.value)
                is EditorChange.ExcludedFromBudget -> if(current.kind==EntryKind.REFUND) current else current.copy(excludedFromBudget=change.value)
                is EditorChange.Reconciled -> current.copy(reconciled=change.value)
                is EditorChange.Project -> if(change.value==null || data.writableDimension(change.value,current.ledgerId,DimensionKind.PROJECT)) current.copy(projectId=change.value) else current
                is EditorChange.Merchant -> if(change.value==null || data.writableDimension(change.value,current.ledgerId,DimensionKind.MERCHANT)) current.copy(merchantId=change.value) else current
                is EditorChange.Tags -> current.copy(tagIds=change.value.filter { data.writableDimension(it,current.ledgerId,DimensionKind.TAG) }.toSet())
                is EditorChange.DeferredOrder -> {
                    if (current.kind != EntryKind.EXPENSE || current.editId != null || !current.recorded) return@update current
                    if (change.orderId != null && current.deferredMatches(data).none { it.id == change.orderId }) return@update current
                    current.copy(deferredOrderId = change.orderId, deferredFinish = change.orderId != null && change.finish,
                        deferredOrderReviewed = true, deferredDatasetId = data.datasetId, deferredReviewVersion = data.contentVersion)
                }
            }
            val next = if (changed.capture?.isRefund == true && changed.occurrence != current.occurrence &&
                changed.accountId != null && changed.hasValidOccurrence) {
                changed.copy(accountId = data.captureAccount(changed.ledgerId, changed.occurrence, changed.accountId))
            } else changed
            if(next==current) return@update current
            val reviewed = if (next.deferredOrderReviewed && (next.amount != current.amount || next.date != current.date ||
                next.ledgerId != current.ledgerId || next.kind != current.kind || next.recorded != current.recorded ||
                next.merchantId != current.merchantId)) next.withoutDeferredChoice() else next
            val fieldChanged=change !is EditorChange.Confirmed && change !is EditorChange.DuplicateAcknowledged
            if(next.capture!=null && (next.amount!=current.amount || next.date!=current.date)) {
                checkId=operationId
                reviewed.copy(dirty=true,confirmed=false,duplicateAcknowledged=false,duplicateReviewVersion=null,duplicateCheckPending=true,duplicateCheckError=null)
            } else reviewed.copy(dirty=true,confirmed=if(fieldChanged && next.capture!=null) false else next.confirmed)
        }
        checkId?.let {checkCaptureDuplicates(it,150)}
    }
    /** Associate only the exact surviving draft after this dimension has committed through the write gate. */
    fun createEditorDimension(draftOperationId:String,value:Dimension,operationId:String,onSuccess:()->Unit={}):Job? {
        val draft=mutableEditor.value?.takeIf {it.operationId==draftOperationId && it.ledgerId==value.ledgerId} ?: return null
        if(value.archived || repository.state.value?.dimensions?.any {it.id==value.id}==true) return null
        val generation=mutableTransientGeneration.value
        return perform(Command.Finance(FinanceAction.SaveDimension(value)),operationId) {
            val data=repository.state.value
            if(generation==mutableTransientGeneration.value && data?.datasetId==mutable.value.dataset?.datasetId && data?.writableDimension(value.id,draft.ledgerId,value.kind)==true) {
                mutableEditor.update {current->
                    if(current?.operationId!=draftOperationId || current.ledgerId!=value.ledgerId) current
                    else when(value.kind) {
                        DimensionKind.PROJECT->current.copy(projectId=value.id)
                        DimensionKind.MERCHANT->current.copy(merchantId=value.id)
                        DimensionKind.TAG->current.copy(tagIds=current.tagIds+value.id)
                    }.copy(dirty=true,confirmed=if(current.capture!=null) false else current.confirmed)
                }
                onSuccess()
            }
        }
    }
    fun retryCaptureDuplicateCheck() {
        val draft=mutableEditor.value ?: return
        if(draft.capture==null || draft.duplicateCheckPending) return
        mutableEditor.value=draft.copy(duplicateCheckPending=true,duplicateCheckError=null)
        checkCaptureDuplicates(draft.operationId)
    }
    private fun checkCaptureDuplicates(operationId:String,debounceMillis:Long=0) {
        duplicateJob?.cancel()
        duplicateJob=scope.launch {
            if(debounceMillis>0) delay(debounceMillis)
            val draft=mutableEditor.value?.takeIf {it.operationId==operationId} ?: return@launch
            val capture=draft.capture ?: return@launch
            try {
                val amount=runCatching {Money.parse(draft.amount)}.getOrNull()
                val date=draft.date.takeIf {runCatching {validateOccurrence(it+"T00:00:00")}.isSuccess}
                val duplicates=repository.findCaptureDuplicates(capture.fingerprint,amount,date,draft.refundParentId)
                ensureActive()
                val messages=buildList {
                    if(duplicates.hasSameImage) add("本机已有相同图片摘要的记录，请核对是否重复记账。")
                    if(duplicates.hasSameDayAmount) add("本机有同日同额的账目或待核通知，请核对是否另一笔交易。")
                    if(duplicates.hasDeletedMatch) add("匹配记录包含回收站内容，请先核对原记录。")
                }
                mutableEditor.update {current->
                    if(current?.operationId!=operationId) current else current.copy(
                        capture=current.capture?.copy(duplicateWarning=messages.isNotEmpty()),duplicateMessages=messages,
                        duplicateCheckPending=false,duplicateCheckError=null,duplicateAcknowledged=false,duplicateReviewVersion=duplicates.contentVersion,
                        confirmed=if(messages.isNotEmpty()) false else current.confirmed)
                }
            } catch(cancelled:CancellationException) {throw cancelled}
            catch(_:Exception) {mutableEditor.update {current->if(current?.operationId!=operationId) current else current.copy(duplicateCheckPending=false,duplicateCheckError="疑似重复检查未完成，请重试后保存")}}
        }
    }
    fun clearEditor() {duplicateJob?.cancel();mutableEditor.value=null}
    private fun clearQueries() {
        paging.clear()
        statisticsCoordinator.clear()
        homeStatisticsCoordinator.clear()
        todayStatisticsCoordinator.clear()
        yearStatisticsCoordinator.clear()
        budgetStatisticsCoordinator.clear()
    }
    fun resetTransientState() {
        personalityTests.suspendAccess()
        mutableTransientGeneration.update { it + 1 }
        finance.reset()
        deferred.clearCapture()
        dashboard.reset()
        mutableFinancialEditorOpen.value=false
        clearEditor()
        clearQueries()
        clearQueuedPreferences()
        navigationDatasetId=null
        val data=repository.state.value
        if(data!=null) restoreNavigationPreferences(data)
        else mutableNavigation.value = UiNavigation(detailsScope = initialScope, statisticsScope = initialScope, homeScope = initialScope)
    }
    fun saveEditor(keep: Boolean, onSuccess: () -> Unit) {
        val current = mutableEditor.value ?: return
        val data = mutable.value.dataset ?: return
        if (!current.deferredOrderReviewed && current.deferredMatches(data).isNotEmpty()) {
            notify("请选择对应的待扣订单，或确认这是另一笔消费")
            return
        }
        if (current.deferredOrderReviewed && (current.deferredDatasetId != data.datasetId || current.deferredReviewVersion != data.contentVersion)) {
            mutableEditor.value = current.withoutDeferredChoice()
            notify("账本已更新，请重新核对待扣订单")
            return
        }
        val command = try { current.command() } catch (e: DomainException) { notify(e.message); return }
        performOperation(command, current.operationId, savingPreference = false, expectedVersion = current.deferredReviewVersion) {
            if (mutableEditor.value?.operationId == current.operationId) {
                mutableEditor.value = if (keep) mutable.value.dataset?.let { data ->
                    current.continuation(data, environment.id(), environment.localNow())
                } else null
                onSuccess()
            }
        }
    }
    init {
        scope.launch { repository.state.collect { data ->
            if(data==null || mutable.value.dataset?.datasetId?.let {it!=data.datasetId}==true) {
                personalityTests.synchronizeDataScope()
                deferred.clearCapture()
                clearQueries(); finance.reset(); dashboard.reset(); mutableTransientGeneration.update { it + 1 }
            }
            if(data!=null && navigationDatasetId!=data.datasetId) {clearQueuedPreferences();restoreNavigationPreferences(data)}
            // Immediate observers can consume an external navigation request as soon as the dataset is ready.
            mutable.update { it.copy(dataset=data) }
            if(data!=null) {finance.refreshLoaded(); dashboard.refreshLoaded()}
        } }
        scope.launch { repository.pendingOperation.collect { mutablePendingOperation.value=it } }
    }
    /** Called only by the recovery dialog's explicit acknowledgement button. */
    fun acknowledgePendingOperation(operationId:String) {
        val recovery=mutablePendingOperation.value?.takeIf {it.operationId==operationId} ?: return
        if(mutable.value.busy) return
        mutable.update {it.copy(busy=true)}
        scope.launch {
            try {
                repository.acknowledgeOperation(operationId)
                mutablePendingOperation.update {if(it?.operationId==operationId) null else it}
                if(recovery.outcome!=null && mutableEditor.value?.operationId==operationId) {
                    clearEditor()
                    mutableNavigation.update {it.copy(page="首页",tab="首页")}
                }
            } catch(cancelled:CancellationException) {throw cancelled}
            catch(_:Exception) {notify("确认结果未能保存，请重试；上次操作状态仍保留")}
            finally {mutable.update {it.copy(busy=false)}}
        }
    }
    fun perform(command:Command,operationId:String=environment.id(),onSuccess:(List<String>)->Unit={}):Job? =
        performOperation(command,operationId,savingPreference=false,onSuccess=onSuccess)
    fun reviewNotification(datasetId: String, version: Long, action: NotificationAction, onSuccess: (List<String>) -> Unit): Job? {
        val state = mutable.value.dataset ?: return null
        val candidateId = when (action) {
            is NotificationAction.Book -> action.candidateId
            is NotificationAction.Link -> action.candidateId
            else -> null
        }
        val candidate = state.notificationCandidates.find { it.id == candidateId }
        val existing = (action as? NotificationAction.Link)?.let { link -> state.entries.find { it.id == link.targetId } }
        val book = action as? NotificationAction.Book
        if (candidate != null && state.deferredLinks.none { it.entryId == existing?.id } &&
            state.deferredNotificationMatches(candidate, book?.ledgerId ?: existing?.ledgerId, book?.amountMinor ?: existing?.amountMinor,
                book?.occurrence ?: existing?.occurrence).isNotEmpty()) {
            notify("请选择对应的待扣订单，或确认这是另一笔消费")
            return null
        }
        return performVersioned(Command.Notification(datasetId, action), datasetId, version, onSuccess)
    }

    fun reviewNotificationWithOrder(datasetId: String, version: Long, action: NotificationAction, orderId: String?,
                                    finish: Boolean = false, onSuccess: (List<String>) -> Unit): Job? {
        val notice = Command.Notification(datasetId, action)
        val command = if (orderId == null) notice else Command.WithDeferredSettlement(datasetId, orderId, notice, finish)
        return performVersioned(command, datasetId, version, onSuccess)
    }

    internal fun performVersioned(command: Command, datasetId: String, version: Long, onSuccess: (List<String>) -> Unit): Job? {
        if (mutable.value.dataset?.datasetId != datasetId) { notify("账本已切换，请重新核对"); return null }
        val generation = mutableTransientGeneration.value
        return performOperation(command, environment.id(), savingPreference = false, expectedVersion = version) { ids ->
            if (mutableTransientGeneration.value == generation && repository.state.value?.datasetId == datasetId) onSuccess(ids)
        }
    }

    internal fun performAutomatic(command:Command,operationId:String,onSuccess:(List<String>)->Unit):Job? =
        performOperation(command,operationId,savingPreference=true,verifyReceipt=true,onSuccess=onSuccess)
    private fun performOperation(command:Command,operationId:String,savingPreference:Boolean,verifyReceipt:Boolean=false,expectedVersion:Long?=null,onSuccess:(List<String>)->Unit):Job? {
        if(mutable.value.busy) return null
        val pending=mutablePendingOperation.value
        if(pending!=null && pending.operationId!=operationId) {notify("请先确认上次操作的保存结果");return null}
        mutable.update { it.copy(busy=true,savingPreference=savingPreference) }
        return scope.launch {
            try {
                val ids=try {repository.execute(command,operationId,expectedVersion)}
                catch(cancelled:CancellationException) {throw cancelled}
                catch(error:Exception) {
                    repository.pendingOperation.value?.let {mutablePendingOperation.value=it}
                    val entry = (if (command is Command.WithDeferredSettlement) command.booking else command) as? Command.SaveEntry
                    if (error is DomainException && error.code == ErrorCode.CONFLICT && mutableEditor.value?.operationId == operationId) {
                        mutableEditor.update { it?.withoutDeferredChoice() }
                        if (entry?.originKind == OriginKind.OCR || command is Command.AddRefund && command.capture != null)
                            retryCaptureDuplicateCheck()
                    }
                    notify(if(error is DomainException) error.message else "操作未完成，请重试")
                    return@launch
                }
                val committed=PendingOperationRecovery(operationId,OperationOutcome(operationId,stableCommandType(command),ids))
                if(verifyReceipt) {
                    val outcome=try {repository.lookupOperation(operationId)} catch(cancelled:CancellationException) {throw cancelled} catch(_:Exception) {null}
                    if(outcome!=committed.outcome) {
                        mutablePendingOperation.value=PendingOperationRecovery(operationId,outcome)
                        notify("周期交易保存结果需要确认，请先核对上次操作")
                        return@launch
                    }
                }
                if(!savingPreference) notify("已保存")
                try {onSuccess(ids)}
                catch(cancelled:CancellationException) {throw cancelled}
                catch(_:Exception) {
                    mutablePendingOperation.value=committed
                    notify("数据已保存，界面刷新未完成，请确认结果后到明细核对")
                    return@launch
                }
                try {
                    repository.acknowledgeOperation(operationId)
                    mutablePendingOperation.update {if(it?.operationId==operationId) null else it}
                } catch(cancelled:CancellationException) {throw cancelled}
                catch(_:Exception) {
                    mutablePendingOperation.value=committed
                    notify("数据已保存，结果确认未完成，请确认后继续")
                }
            } finally {mutable.update {it.copy(busy=false,savingPreference=false)}}
        }
    }
    fun notify(message:String) { mutable.update { it.copy(message=message) } }
    fun clearMessage() { mutable.update { it.copy(message=null) } }
    fun setBusy(busy:Boolean) { mutable.update { it.copy(busy=busy) } }
}
