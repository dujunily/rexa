package dev.namnv.rexc.presentation.home

import androidx.compose.runtime.Immutable
import dev.namnv.rexc.presentation.common.Agent
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import uniffi.rexc_ffi.ProgramState

/** The four groups the agents view sorts panes into, in the order they are shown. */
enum class AgentGroup {
  /** Waiting on an answer: a permission, a question, a sign-in. */
  BLOCKED,

  /** A turn is in flight. */
  WORKING,

  /** Finished a moment ago: kept apart from the long done list so a just-ended turn is found. */
  RECENT,

  /** Everything else: idle, done, failed, or no state at all. */
  DONE,
  ;

  /** The word over the group, and the line under it when it needs one. */
  val title: String
    get() = when (this) {
      BLOCKED -> "Blocked"
      WORKING -> "Working"
      RECENT -> "Just finished"
      DONE -> "Done"
    }

  /** What the group means, for the groups whose name does not say it. */
  val hint: String?
    get() = when (this) {
      BLOCKED -> "Waiting for an answer"
      RECENT -> "Finished in the last half hour"
      else -> null
    }
}

/** One group of the agents view: what its panes are doing, and those panes. */
@Immutable
data class AgentGroupUi(val group: AgentGroup, val panes: ImmutableList<PaneUi>)

/** How long a finished pane stays in "Just finished" before joining the long done list. */
private const val RECENT_FINISHED_MS = 30 * 60_000L

/**
 * Which group a pane belongs to by what it is doing. A pane that settled (finished, failed, or
 * went idle) within [RECENT_FINISHED_MS] of [nowMs] is [AgentGroup.RECENT]; anything older, or
 * with no time to say, is [AgentGroup.DONE].
 */
fun PaneUi.agentGroup(nowMs: Long = System.currentTimeMillis()): AgentGroup = when {
  state == ProgramState.BLOCKED -> AgentGroup.BLOCKED
  state == ProgramState.WORKING -> AgentGroup.WORKING
  updatedAtMs != null && nowMs - updatedAtMs in 0..RECENT_FINISHED_MS -> AgentGroup.RECENT
  else -> AgentGroup.DONE
}

/**
 * Every agent as the agents view lists it: grouped by what it is doing, and within a group the
 * one that moved last first. A pane running a shell is a terminal, not an agent — its `app` is
 * the shell's own name (`zsh`, `sh`), so it is left out of the done and just-finished groups
 * and stays in the panes view, where it belongs. A pane whose host gives no time sorts after
 * those that do; empty groups are not drawn as empty sections.
 */
fun agentGroups(panes: List<PaneUi>, nowMs: Long = System.currentTimeMillis()): ImmutableList<AgentGroupUi> =
  AgentGroup.entries.mapNotNull { group ->
    val members = panes.filter {
      it.agentGroup(nowMs) == group &&
        (group != AgentGroup.DONE && group != AgentGroup.RECENT || it.isAgent)
    }
      .sortedByDescending { it.updatedAtMs ?: Long.MIN_VALUE }
    if (members.isEmpty()) null else AgentGroupUi(group, members.toImmutableList())
  }.toImmutableList()

/** A pane with a program in it: an agent or any other named program, but never a bare shell. */
private val PaneUi.isAgent: Boolean get() = Agent.of(app) != Agent.SHELL

/** The agents view under a filter: only panes whose title, session or app matches, groups kept whole. */
fun filterAgentGroups(groups: ImmutableList<AgentGroupUi>, query: String): List<AgentGroupUi> {
  val wanted = query.trim()
  if (wanted.isEmpty()) return groups
  return groups.mapNotNull { group ->
    val panes = group.panes.filter { it.matches(wanted) }.toImmutableList()
    if (panes.isEmpty()) null else group.copy(panes = panes)
  }
}

/** Whether a pane answers to [query]: its title (or label), its session, the app running in it. */
private fun PaneUi.matches(query: String): Boolean = listOfNotNull(name, sessionLabel, app).any {
  it.contains(query, ignoreCase = true)
}

private const val MS_PER_MINUTE = 60_000L
private const val MINUTES_PER_HOUR = 60
private const val MINUTES_PER_DAY = 1_440

/** How long ago a pane moved, in the desktop's shorthand: now, 5m, 20h, 2d. */
fun agoLabel(atMs: Long, nowMs: Long): String {
  val minutes = (nowMs - atMs).coerceAtLeast(0) / MS_PER_MINUTE
  return when {
    minutes < 1 -> "now"
    minutes < MINUTES_PER_HOUR -> "${minutes}m"
    minutes < MINUTES_PER_DAY -> "${minutes / MINUTES_PER_HOUR}h"
    else -> "${minutes / MINUTES_PER_DAY}d"
  }
}
