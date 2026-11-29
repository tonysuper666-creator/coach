package com.coach.desktop

import com.coach.client.PairedCredentials
import com.coach.desktop.books.*

/** The synthetic book and its companion both live in this test process. */
internal class NativePassageExplainer(library: TextbookLibrary) : BookExplainer(library = library) {
    @Volatile var requested: SourceBlock? = null

    override fun unifiedUploadClient(): UnifiedBookRemoteClient? = null

    override suspend fun load() {
        identity = DesktopIdentity("http://127.0.0.1:1", PairedCredentials("desktop", "tok", "owner"))
        loaded = true
    }

    override suspend fun explainSelectionWithStance(
        kind: String, chosen: SourceBlock, context: ExplainSectionContext?, question: String?,
        history: List<FollowUpTurn>, stanceRequest: ExplainStanceRequest?, requestId: String,
    ): ExplainResult {
        requested = chosen
        return ExplainResult.Done(Explanation("隔离验收回复，用于检查出处。【S1】", listOf(Citation("S1", chosen.id, chosen.page)), 10L))
    }
}
