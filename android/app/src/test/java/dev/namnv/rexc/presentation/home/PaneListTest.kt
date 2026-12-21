package dev.namnv.rexc.presentation.home

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import uniffi.rexc_ffi.HostStatus
import uniffi.rexc_ffi.PaneInfo
import uniffi.rexc_ffi.ProgramState

class PaneListTest {
  private fun pane(
    session: String = "s1",
    sessionLabel: String = "work",
    window: String = "w1",
    windowLabel: String = "Window 1",
    block: String = "b1",
    label: String = "claude",
    app: String? = "claude-code",
    state: ProgramState? = ProgramState.IDLE,
    cwd: String? = "/Users/me/src",
  ) = PaneUi(
    hostId = "h",
    sessionId = session,
    sessionLabel = sessionLabel,
    windowId = window,
    windowLabel = windowLabel,
    blockId = block,
    label = label,
    app = app,
    state = state,
    cwd = cwd,
  )

  private fun sessionUi(id: String = "s1", collapsed: Boolean = false, vararg tabs: TabUi) = SessionUi(
    id = id,
    label = id,
    tabCount = tabs.size,
    tabs = tabs.toList().toImmutableList(),
    state = null,
    collapsed = collapsed,
  )

  private fun tabUi(id: String = "w1", collapsed: Boolean = false, vararg panes: PaneUi) = TabUi(
    id = id,
    label = id,
    panes = panes.toList().toImmutableList(),
    collapsed = collapsed,
  )

  private fun hostUi(vararg sessions: SessionUi) = HostUi(
    id = "h",
    name = "mac",
    address = "mac.ts.net",
    status = HostStatus.CONNECTED,
    error = null,
    sessions = sessions.toList().toImmutableList(),
  )

  private fun inbox(block: String = "b1") = InboxUi(
    hostId = "h",
    sessionId = "s1",
    sessionLabel = "work",
    windowId = "w1",
    windowLabel = "Window 1",
    blockId = block,
    app = "claude-code",
    state = ProgramState.BLOCKED,
    kind = "permission",
    title = null,
    message = null,
    where = "mac › work › Window 1",
  )

  @Test
  fun paneInfo_mapsTheProtocolsStateNamesAndThePanesOwnWords() {
    val info = PaneInfo(
      hostId = "h",
      sessionId = "s",
      sessionLabel = "work",
      windowId = "w",
      windowLabel = "Window 1",
      blockId = "b",
      blockLabel = "claude",
      app = "claude-code",
      state = "blocked",
      cwd = "/src",
      title = "Fix the login bug",
      detail = "running the tests",
      updatedAtMs = 1_766_000_000_000,
    )
    val ui = info.toUi()
    assertEquals(ProgramState.BLOCKED, ui.state)
    assertEquals("claude-code", ui.app)
    assertEquals("/src", ui.cwd)
    assertEquals("Fix the login bug", ui.title)
    assertEquals("running the tests", ui.detail)
    assertEquals(1_766_000_000_000, ui.updatedAtMs)
    assertEquals("Fix the login bug", ui.name)

    // Without a title of its own the pane is named by its label, and the other two stay unknown.
    val plain =
      PaneInfo("h", "s", "work", "w", "Window 1", "b", "claude", "claude-code", "idle", null, null, null, null)
    assertEquals("claude", plain.toUi().title)
    assertNull(plain.toUi().detail)
    assertNull(plain.toUi().updatedAtMs)
    assertNull(plain.copy(state = null).toUi().state)
    assertEquals(ProgramState.IDLE, plain.copy(app = "zsh", state = "idle").toUi().state)
  }

  @Test
  fun panes_groupIntoSessionThenTabThenPane() {
    val panes = listOf(
      pane(session = "s1", window = "w1", block = "b1"),
      pane(session = "s1", window = "w1", block = "b2"),
      pane(session = "s1", window = "w2", block = "b3"),
      pane(session = "s2", window = "w3", block = "b4"),
    )
    val sessions = panes.toSessions(emptySet(), emptySet())
    assertEquals(listOf("s1", "s2"), sessions.map { it.id })
    assertEquals(listOf("w1", "w2"), sessions[0].tabs.map { it.id })
    assertEquals(listOf("b1", "b2"), sessions[0].tabs[0].panes.map { it.blockId })
    assertEquals(listOf("b3"), sessions[0].tabs[1].panes.map { it.blockId })
    assertEquals(2, sessions[0].tabCount)
    assertEquals(listOf("b4"), sessions[1].tabs.single().panes.map { it.blockId })
  }

  @Test
  fun panes_keepTheHostsOrderAndFallBackToPlainLabels() {
    val panes = listOf(
      pane(session = "s9", sessionLabel = "second", window = "w2", windowLabel = "", block = "b2"),
      pane(session = "s1", sessionLabel = "", window = "w1", windowLabel = "", block = "b1"),
    )
    val sessions = panes.toSessions(emptySet(), emptySet())
    assertEquals(listOf("s9", "s1"), sessions.map { it.id })
    assertEquals("second", sessions[0].label)
    assertEquals("Session", sessions[1].label)
    assertEquals("Tab", sessions[0].tabs.single().label)
  }

  @Test
  fun panes_startWithSessionsOpenAndTabsFolded() {
    val panes = listOf(pane(session = "s1", window = "w1", block = "b1"))
    val session = panes.toSessions(emptySet(), emptySet()).single()
    assertEquals(false, session.collapsed)
    assertEquals(true, session.tabs.single().collapsed)
  }

  @Test
  fun panes_openTheTabsThePersonOpenedAndFoldTheSessionsTheyClosed() {
    val panes = listOf(pane(session = "s1", window = "w1", block = "b1"))
    val sessions = panes.toSessions(setOf(sessionKey("h", "s1")), setOf(tabKey("h", "s1", "w1")))
    assertEquals(true, sessions.single().collapsed)
    assertEquals(false, sessions.single().tabs.single().collapsed)
  }

  @Test
  fun panes_carryTheMostUrgentStateAndTheFirstApp() {
    val panes = listOf(
      pane(block = "b1", app = "zsh", state = ProgramState.IDLE),
      pane(block = "b2", app = "claude-code", state = ProgramState.BLOCKED),
    )
    val session = panes.toSessions(emptySet(), emptySet()).single()
    assertEquals(ProgramState.BLOCKED, session.state)
    assertEquals("zsh", session.app)
  }

  @Test
  fun hostRows_listSessionsTabsAndPanesInOrder() {
    val host = hostUi(
      sessionUi("s1", false, tabUi("w1", false, pane(block = "b1"), pane(block = "b2")), tabUi("w2", false)),
      sessionUi("s2"),
    )
    val rows = hostRows(host)
    assertEquals(listOf("s:s1", "t:w1", "p:b1", "p:b2", "t:w2", "s:s2"), rows.map { it.describe() })
  }

  @Test
  fun hostRows_keepAFoldedGroupsHeaderAndDropWhatIsUnderIt() {
    val host = hostUi(sessionUi("s1", true, tabUi("w1", false, pane(block = "b1"))))
    assertEquals(listOf("s:s1"), hostRows(host).map { it.describe() })
    val openSession = hostUi(sessionUi("s1", false, tabUi("w1", true, pane(block = "b1"))))
    assertEquals(listOf("s:s1", "t:w1"), hostRows(openSession).map { it.describe() })
  }

  @Test
  fun hostRows_showSessionAndTabHeadersButNoPanesWhileTheTabsAreFolded() {
    val panes = listOf(
      pane(session = "s1", window = "w1", block = "b1", state = ProgramState.WORKING),
      pane(session = "s2", window = "w2", block = "b2"),
    )
    val host = HostUi(
      id = "h",
      name = "mac",
      address = "",
      status = HostStatus.CONNECTED,
      error = null,
      sessions = panes.toSessions(emptySet(), emptySet()).toImmutableList(),
    )
    // A folded tab keeps its own header — that is what a person taps to open it — and drops the rows under it.
    assertEquals(listOf("s:s1", "t:w1", "s:s2", "t:w2"), hostRows(host).map { it.describe() })
  }

  @Test
  fun hostRows_showNothingForAFoldedCardAndTheEmptyRowForAHostWithNoSessions() {
    assertEquals(emptyList(), hostRows(hostUi().copy(collapsed = true)))
    assertEquals(listOf("empty"), hostRows(hostUi()).map { it.describe() })
  }

  @Test
  fun rowKeys_roundTripToTheirHost() {
    val host = hostUi(sessionUi("s1", false, tabUi("w1", false, pane(block = "b1"))))
    val rows = hostRows(host)
    assertEquals(rows.size, rows.map { it.key("h") }.toSet().size)
    assertEquals(List(rows.size) { "h" }, rows.map { hostOfKey(it.key("h")) })
    assertEquals("h", hostOfKey("h"))
    assertNull(hostOfKey(42))
  }

  @Test
  fun shortPath_keepsTheEndOfALongPathAndLeavesAShortOneAlone() {
    assertEquals("/src", shortPath("/src"))
    assertEquals(null, shortPath(null))
    assertEquals(null, shortPath("   "))
    val long = "/Users/someone/projects/company/service/module/submodule"
    val short = shortPath(long, max = 30)
    assertEquals(true, short!!.startsWith("…/"))
    assertEquals(true, short.endsWith("submodule"))
    assertEquals(true, short.length <= 30)
  }

  @Test
  fun aPaneKnowsWhereItOpens() {
    val agent = pane(block = "b1", app = "claude-code")
    assertEquals(true, agent.agent)
    assertEquals("b1", agent.paneChat.blockId)
    assertEquals("b1", agent.terminal.blockId)
    assertEquals(false, pane(block = "b2", app = "zsh").agent)
    assertEquals(false, pane(block = "b3", app = null).agent)
    assertEquals(true, pane(block = "b4", app = "claude").agent)
    assertEquals(false, pane(block = "b5", app = "codex").agent)
  }

  @Test
  fun emptySessionsKeepTheirTabCountWithoutTabs() {
    val host = HostUi(
      id = "h",
      name = "mac",
      address = "",
      status = HostStatus.CONNECTED,
      error = null,
      sessions = persistentListOf(sessionUi("s1")),
    )
    assertEquals(listOf("s:s1"), hostRows(host).map { it.describe() })
  }

  @Test
  fun leadKeys_listsOnlyTheSectionsThatApplyAndWorkingSitsUnderNeedsYou() {
    assertEquals(listOf(KEY_EMPTY), leadKeys(HomeUiState()))
    val full = HomeUiState(
      hosts = listOf(hostUi()).toImmutableList(),
      inbox = listOf(inbox()).toImmutableList(),
      working = listOf(pane()).toImmutableList(),
      batteryHint = true,
    )
    assertEquals(listOf(KEY_BATTERY, KEY_NEEDS_YOU, KEY_WORKING), leadKeys(full))
  }

  @Test
  fun homeKeys_areTheHeaderTheSwitchThenEachHostsRows() {
    val host = hostUi(sessionUi("s1", false, tabUi("w1", false, pane(block = "b1"), pane(block = "b2"))))
    val state = HomeUiState(hosts = listOf(host).toImmutableList())
    val rows = hostRows(host).map { it.key("h") }
    val keys = homeKeys(state, listOf(host))
    assertEquals(listOf(KEY_HEADER, KEY_SWITCH) + "h" + rows, keys)
    assertEquals(keys.size, keys.toSet().size)
  }

  @Test
  fun inboxItemRebuildsItsPaneWithTheLabelsTheTopBarNeeds() {
    val rebuilt = inbox().toPane()
    assertEquals(true, rebuilt.agent)
    assertEquals("h/s1/b1", rebuilt.hostId + "/" + rebuilt.sessionId + "/" + rebuilt.blockId)
    assertEquals("work", rebuilt.paneChat.sessionLabel)
    assertEquals("Window 1", rebuilt.paneChat.windowLabel)

    val listed = pane(block = "b9", label = "fix login", session = "work", sessionLabel = "work")
    assertEquals("fix login", listed.paneChat.blockLabel)
  }

  @Test
  fun agentGroups_orderBlockedThenWorkingThenDoneAndSkipEmptyGroups() {
    val panes = listOf(
      pane(block = "b1", state = ProgramState.IDLE),
      pane(block = "b2", state = ProgramState.WORKING),
      pane(block = "b3", state = ProgramState.BLOCKED),
      pane(block = "b4", state = ProgramState.ERROR),
    )
    val groups = agentGroups(panes)
    assertEquals(listOf(AgentGroup.BLOCKED, AgentGroup.WORKING, AgentGroup.DONE), groups.map { it.group })
    assertEquals(listOf("b3"), groups[0].panes.map { it.blockId })
    assertEquals(listOf("b2"), groups[1].panes.map { it.blockId })
    assertEquals(listOf("b1", "b4"), groups[2].panes.map { it.blockId })
    assertEquals(listOf(AgentGroup.WORKING), agentGroups(listOf(panes[1])).map { it.group })
  }

  @Test
  fun agentGroups_keepWhatJustFinishedApartFromTheLongDoneList() {
    val now = 1_000_000_000L
    val just = pane(block = "just", state = ProgramState.DONE).copy(updatedAtMs = now - 60_000)
    val idle = pane(block = "idle", state = ProgramState.IDLE).copy(updatedAtMs = now - 5 * 60_000)
    val old = pane(block = "old", state = ProgramState.DONE).copy(updatedAtMs = now - 2 * 3_600_000)
    val noTime = pane(block = "none", state = ProgramState.DONE)
    val groups = agentGroups(listOf(just, idle, old, noTime), nowMs = now)
    assertEquals(listOf(AgentGroup.RECENT, AgentGroup.DONE), groups.map { it.group })
    assertEquals(listOf("just", "idle"), groups[0].panes.map { it.blockId })
    assertEquals(listOf("old", "none"), groups[1].panes.map { it.blockId })
  }

  @Test
  fun agentGroups_leavePlainShellsOutOfDoneButKeepProgramsThatFailed() {
    val shell = pane(block = "sh1", app = "zsh", state = ProgramState.IDLE)
    val neverNamed = pane(block = "sh2", app = null, state = ProgramState.DONE)
    val claude = pane(block = "b1", app = "claude-code", state = ProgramState.DONE)
    val unknownProgram = pane(block = "vim", app = "vim", state = ProgramState.DONE)
    val groups = agentGroups(listOf(shell, neverNamed, claude, unknownProgram))
    assertEquals(listOf("b1", "vim"), groups.single().panes.map { it.blockId })
    assertEquals(AgentGroup.DONE, groups.single().group)
  }

  @Test
  fun agentGroups_putThePaneThatMovedLastFirstAndUnknownTimesLast() {
    val panes = listOf(
      pane(block = "old", state = ProgramState.WORKING).copy(updatedAtMs = 1_000),
      pane(block = "never", state = ProgramState.WORKING),
      pane(block = "new", state = ProgramState.WORKING).copy(updatedAtMs = 9_000),
    )
    assertEquals(listOf("new", "old", "never"), agentGroups(panes).single().panes.map { it.blockId })
  }

  @Test
  fun filterAgentGroups_keepsThePanesThatMatchAndDropsGroupsLeftEmpty() {
    val groups = agentGroups(
      listOf(
        pane(block = "b1", state = ProgramState.WORKING).copy(title = "Fix the login bug"),
        pane(block = "b2", sessionLabel = "research", state = ProgramState.DONE).copy(title = "Rename config"),
      ),
    )
    assertEquals(listOf("b1"), filterAgentGroups(groups, "login").single().panes.map { it.blockId })
    assertEquals(listOf("b2"), filterAgentGroups(groups, "RESEARCH").single().panes.map { it.blockId })
    assertEquals(0, filterAgentGroups(groups, "nothing here").size)
    assertEquals(2, filterAgentGroups(groups, " ").size)
  }

  @Test
  fun agoLabel_readsNowMinutesHoursAndDays() {
    val now = 1_000_000_000L
    assertEquals("now", agoLabel(now, now))
    assertEquals("now", agoLabel(now + 5_000, now))
    assertEquals("2m", agoLabel(now - 2 * 60_000, now))
    assertEquals("20h", agoLabel(now - 20 * 3_600_000, now))
    assertEquals("2d", agoLabel(now - 2 * 86_400_000, now))
  }

  private fun HostRow.describe(): String = when (this) {
    HostRow.Empty -> "empty"
    is HostRow.Session -> "s:${session.id}"
    is HostRow.Tab -> "t:${tab.id}"
    is HostRow.Pane -> "p:${pane.blockId}"
  }
}
