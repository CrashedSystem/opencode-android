package ai.opencode.app

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.feature.session.SessionFeature
import ai.opencode.feature.system.notifications.LocalSessionNotifications

/**
 * Posts the alert the relay cannot carry: a subagent finishing while the app is away.
 *
 * The notify plugin sends for the session a prompt came from, and a subagent is a session with a
 * `parentID` the plugin skips, so it never reached the phone. It is read from the transcript the app
 * already holds, so it needs no server change.
 *
 * A background shell is deliberately not covered: its rows are frequent and mostly short, and an
 * alert for each one is noise rather than news.
 */
class LocalSessionAlertsClient(
    private val subagentsFinished: suspend (titles: List<String>, count: Int) -> Unit,
) {
    /** Subagents of [detail]'s session that were running and are not any more. */
    suspend fun subagentsFinished(detail: SessionFeature.State, finishedIDs: Set<String>) {
        if (finishedIDs.isEmpty()) return
        val names = detail.familySessions.filter { it.id in finishedIDs }.map { it.title }
        subagentsFinished(names, names.size)
    }

    companion object Key : DependencyKey<LocalSessionAlertsClient> {
        override val liveValue: LocalSessionAlertsClient by lazy {
            val context = dependency(AppContext).applicationContext
            LocalSessionAlertsClient(
                subagentsFinished = { titles, count ->
                    LocalSessionNotifications.subagent(
                        context = context,
                        sessionID = "",
                        title = titles.firstOrNull().orEmpty(),
                        serverKey = null,
                        count = count,
                    )
                },
            )
        }
    }
}
