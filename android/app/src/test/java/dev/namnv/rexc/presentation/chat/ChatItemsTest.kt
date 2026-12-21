package dev.namnv.rexc.presentation.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import uniffi.rexc_ffi.ProgramState

class ChatItemsTest {
  private fun item(id: String, kind: String, text: String = "") = ChatItem(id = id, kind = kind, text = text)

  private fun tool(id: String, name: String, toolUseId: String? = null, input: String? = null) =
    ChatItem(id = id, kind = ChatKind.TOOL, tool = name, toolUseId = toolUseId, inputJson = input)

  private fun result(id: String, text: String, toolUseId: String? = null, error: Boolean = false) =
    ChatItem(id = id, kind = ChatKind.RESULT, text = text, toolUseId = toolUseId, isError = error)

  @Test
  fun aTaskNoticeSettlesItsCardAndDrawsNoRowOfItsOwn() {
    // The grouper must see the notice: it carries the background task's end, which is what
    // flips the agent card from running to done. It never becomes a row itself.
    val items = listOf(
      item("u1", ChatKind.USER, "go"),
      tool("t1", "Agent", toolUseId = "tu_agent", input = """{"description":"查库"}"""),
      item("n1", "notice", "report").copy(toolUseId = "tu_agent"),
      item("a1", ChatKind.ASSISTANT, "done"),
      ChatItem("pic", ChatKind.USER, images = listOf(ChatImage("image/png", "aGk="))),
    )
    val rows = timelineRows(items)
    assertEquals(listOf("u1", "t1", "a1", "pic"), rows.map { it.key })
    val agent = rows[1] as TimelineRow.Subagent
    assertEquals(DelegationState.DONE, delegationState(agent.call, agent.notice))
  }

  @Test
  fun aLiveRunKeepsOneRunKeyWhileTheWindowTrimsItsHead() {
    // A run that starts the list is the head of a sliding window: every new call drops the
    // oldest one, so its first call changes. Its open state must not reset on each call, so
    // the run key names it for being the head instead of for that first call.
    val first = timelineRows(listOf(tool("t1", "Read"), tool("t2", "Read"))).single() as TimelineRow.Tools
    val slid = timelineRows(listOf(tool("t2", "Read"), tool("t3", "Read"))).single() as TimelineRow.Tools
    assertEquals(HEAD_RUN_KEY, first.runKey)
    assertEquals(HEAD_RUN_KEY, slid.runKey)
    // A run after anything else is named by its first call, which the window does not trim.
    val mid = timelineRows(
      listOf(item("u1", ChatKind.USER, "go"), tool("t1", "Read"), tool("t2", "Read")),
    ).last() as TimelineRow.Tools
    assertEquals("tools:t1", mid.runKey)
  }

  @Test
  fun aRunOfToolsFoldsIntoOneSummaryAndEndsAtProse() {
    val items = listOf(
      item("u1", ChatKind.USER, "go"),
      item("th", ChatKind.THINKING, "let me think"),
      tool("t1", "Bash", toolUseId = "tu_bash", input = """{"command":"ls -la"}"""),
      result("r1", "total 0", toolUseId = "tu_bash"),
      // The thought above led only to the command, so it goes with it; this one leads the run.
      item("th2", ChatKind.THINKING, "which files"),
      tool("t2", "Read", toolUseId = "tu_read", input = """{"file_path":"/tmp/a.kt"}"""),
      result("r2", "a file", toolUseId = "tu_read"),
      tool("t3", "Write", toolUseId = "tu_w", input = """{"file_path":"/tmp/b.kt"}"""),
      result("r3", "boom", toolUseId = "tu_w", error = true),
      item("a1", ChatKind.ASSISTANT, "done"),
    )
    val rows = timelineRows(items)
    // The command stands on its own line (with its output a tap away), and the run folds the
    // rest: this is the transcript read the way the terminal shows it.
    assertEquals(listOf("u1", "t1", "tools:t3", "a1"), rows.map { it.key })
    val command = rows[1] as TimelineRow.Command
    assertEquals(ToolKind.COMMAND, command.call.kind)
    assertEquals(ToolLine("Run", "ls -la"), toolCallLine(command.call))
    val run = rows[2] as TimelineRow.Tools
    assertEquals(1, run.thoughts)
    assertEquals(listOf("t2", "t3"), run.calls.map { it.key })
    assertTrue(run.calls[1].failed)
    assertEquals(ToolLine("Read", "/tmp/a.kt"), toolCallLine(run.calls[0]))
    val summary = toolRunSummary(run.calls, run.thoughts)
    assertTrue(summary.contains("read 1 file"), summary)
    assertTrue(summary.contains("edited 1 file"), summary)
    assertTrue(summary.contains("1 failed"), summary)
    assertTrue(summary.startsWith("Thought"), summary)
  }

  @Test
  fun aNoticeSettlesTheSubagentCardAndNotesBreakTheRun() {
    val items = listOf(
      tool("t1", "Bash", toolUseId = "tu_bash", input = """{"command":"ls"}"""),
      result("r1", "ok", toolUseId = "tu_bash"),
      item("n1", "note", "Set effort level to medium"),
      tool(
        "t2",
        "Agent",
        toolUseId = "tu_agent",
        input = """{"description":"查库","subagent_type":"Explore","model":"haiku"}""",
      ),
      result("r2", "Async agent launched successfully", toolUseId = "tu_agent"),
      item("n2", "notice", "报告正文").copy(toolUseId = "tu_agent"),
      item("s1", "shell", "ls"),
      ChatItem("s2", "shellout", text = "a", stderr = "warn"),
    )
    val rows = timelineRows(items)
    assertEquals(listOf("t1", "n1", "t2", "s1"), rows.map { it.key })
    val agent = rows[2] as TimelineRow.Subagent
    assertEquals(DelegationState.DONE, delegationState(agent.call, agent.notice))
    val shell = rows[3] as TimelineRow.Shell
    assertEquals("ls", shell.command?.text)
    assertEquals("warn", shell.output?.stderr)
    // Without its notification a launched background agent is still running.
    assertEquals(DelegationState.RUNNING, delegationState(agent.call, null))
  }

  @Test
  fun aUserMessageLeavesItsAttachmentPathsOutOfTheWords() {
    assertEquals(
      UserMessageParts("看看这张图", listOf("/tmp/a.jpg")),
      userMessageParts("看看这张图\n附件：/tmp/a.jpg"),
    )
    // A typed prompt answer joins several paths with commas on one attachment line.
    assertEquals(
      UserMessageParts("", listOf("/tmp/a.jpg", "/tmp/b.jpg")),
      userMessageParts("附件：/tmp/a.jpg, 附件：/tmp/b.jpg"),
    )
    // A path inside a sentence is words, not an attachment.
    assertEquals("keep 附件：in the middle", userMessageParts("keep 附件：in the middle").text)
  }

  @Test
  fun aSentMessageIsFoundInTheTurnEvenWhenADraftWasStillOnTheInputLine() {
    assertTrue(turnCarries("Run sleep 10", "Run sleep 10"))
    // An interrupted turn restores the pane's draft; the next send submits both texts at once.
    assertTrue(turnCarries("Run sleep 10 then reply OKUse the Task tool now", "Use the Task tool now"))
    assertEquals(false, turnCarries("Run sleep 10", "Use the Task tool now"))
    // An empty echo would otherwise match any turn.
    assertEquals(false, turnCarries("anything", "  "))
  }

  private fun call(id: String, name: String, input: String) =
    ToolCall(key = id, id = id, name = name, kind = toolKind(name), inputJson = input, result = null, failed = false)

  @Test
  fun anEditShowsItsChangeAsADiffAroundTheSharedLines() {
    val edit = call(
      "t1",
      "Edit",
      input = """{"file_path":"/tmp/a.kt","old_string":"a\nb\nc\nd","new_string":"a\nb\nX\nd"}""",
    )
    assertEquals(
      listOf(DiffLine(' ', "a"), DiffLine(' ', "b"), DiffLine('-', "c"), DiffLine('+', "X"), DiffLine(' ', "d")),
      editDiff(edit),
    )
    // A write is all new lines; a multi-edit is each pair in turn. A closing newline does not
    // add a phantom empty line.
    val write = call("t2", "Write", input = """{"file_path":"/tmp/b.kt","content":"one\ntwo\n"}""")
    assertEquals(listOf(DiffLine('+', "one"), DiffLine('+', "two")), editDiff(write))
    val edits = """{"file_path":"/tmp/c.kt","edits":[{"old_string":"a","new_string":"b"},""" +
      """{"old_string":"c","new_string":"d"}]}"""
    val multi = call("t3", "MultiEdit", input = edits)
    assertEquals(
      listOf(DiffLine('-', "a"), DiffLine('+', "b"), DiffLine('-', "c"), DiffLine('+', "d")),
      editDiff(multi),
    )
    // Calls that change nothing readable carry no diff.
    assertEquals(null, editDiff(call("t4", "Bash", input = """{"command":"ls"}""")))
    assertEquals(null, editDiff(call("t5", "ApplyPatch", input = """{"patch":"*** Begin Patch"}""")))
  }

  @Test
  fun anEditIsNumberedTheWayTheDesktopDrawsIt() {
    // The host stamps each hunk with the file line it starts at.
    val edit = call(
      "n1",
      "Edit",
      input = """{"file_path":"/work/a.kt","startLine":1578,"old_string":"a\nb\nc\nd","new_string":"a\nb\nX\nd"}""",
    )
    assertEquals(
      listOf(
        DiffLine(' ', "a", 1578),
        DiffLine(' ', "b", 1579),
        DiffLine('-', "c", 1580),
        DiffLine('+', "X", 1580),
        DiffLine(' ', "d", 1581),
      ),
      editDiff(edit),
    )
    // The title and its path read like the desktop's own block, relative to the conversation.
    assertEquals(ToolLine("Update", "a.kt"), toolCallLine(edit, "/work"))
    // A path outside the conversation keeps its own name; without a cwd nothing is relative.
    val outside = call(
      "n3",
      "Edit",
      input = """{"file_path":"/other/a.kt","old_string":"a","new_string":"b"}""",
    )
    assertEquals(ToolLine("Update", "/other/a.kt"), toolCallLine(outside, "/work"))
    assertEquals(ToolLine("Update", "/other/a.kt"), toolCallLine(outside, ""))
    val write = call("n2", "Write", input = """{"file_path":"/work/b.kt","startLine":1,"content":"one\ntwo\n"}""")
    assertEquals(ToolLine("Write", "b.kt"), toolCallLine(write, "/work"))
    assertEquals(listOf(DiffLine('+', "one", 1), DiffLine('+', "two", 2)), editDiff(write))
  }

  @Test
  fun aTurnEndMarkSettlesTheWorkingState() {
    // The host's program status can keep saying "working" after the turn ended (finished
    // background tasks leave records open), so the transcript's own end mark decides.
    assertEquals(null, transcriptWorking(listOf(item("u1", ChatKind.USER, "go"), item("a1", ChatKind.ASSISTANT, "hi"))))
    val done = listOf(
      item("u1", ChatKind.USER, "go"),
      tool("t1", "Bash", toolUseId = "tu"),
      result("r1", "ok", toolUseId = "tu"),
      item("a1", ChatKind.ASSISTANT, "hi"),
      item("e1", "turn_end", ""),
    )
    assertEquals(false, transcriptWorking(done))
    // A notice or shell output after the end mark is not new work.
    assertEquals(false, transcriptWorking(done + item("n1", "notice", "background task")))
    // A new message after the end mark opens the next turn.
    assertEquals(true, transcriptWorking(done + item("u2", ChatKind.USER, "again")))
    // No end mark at all means the transcript cannot tell: the caller falls back to the host.
    assertEquals(null, transcriptWorking(listOf(item("u1", ChatKind.USER, "go"))))
    // A status settles over the host's: blocked stays needs-you, the transcript's word wins otherwise.
    val working = PaneStatus("claude", ProgramState.WORKING)
    assertEquals(ProgramState.BLOCKED, settleStatus(PaneStatus("claude", ProgramState.BLOCKED), true)?.state)
    assertEquals(ProgramState.DONE, settleStatus(working, false)?.state)
    assertEquals(ProgramState.WORKING, settleStatus(PaneStatus("claude", ProgramState.DONE), true)?.state)
    assertEquals(ProgramState.DONE, settleStatus(PaneStatus("claude", ProgramState.DONE), false)?.state)
    assertEquals(ProgramState.WORKING, settleStatus(null, true)?.state)
  }

  @Test
  fun aPaneWaitingOnAnAnswerIsNotWorking() {
    // A question's turn stays open until it is answered, so the transcript still says working;
    // the pane's own status says it waits on the person, and that is what the page must show.
    assertFalse(chatWorking(fromTranscript = true, status = ProgramState.BLOCKED, sent = false))
    assertFalse(chatWorking(fromTranscript = null, status = ProgramState.BLOCKED, sent = true))
    // Without a block, the transcript's word still wins over a stale host status.
    assertTrue(chatWorking(fromTranscript = true, status = ProgramState.DONE, sent = false))
    assertFalse(chatWorking(fromTranscript = false, status = ProgramState.WORKING, sent = false))
    // A transcript with no end mark falls back to the host.
    assertTrue(chatWorking(fromTranscript = null, status = ProgramState.WORKING, sent = false))
    assertFalse(chatWorking(fromTranscript = null, status = ProgramState.DONE, sent = false))
  }

  @Test
  fun aPictureReturnedByAToolStaysOnItsCall() {
    // Claude Code 2.1.351 draws an image a tool returned (a Read of a picture) inline. The
    // transcript puts it on the result item; the call it answers must carry it to the row.
    val picture = ChatImage("image/png", "aGk=")
    val items = listOf(
      tool("t1", "Read", toolUseId = "tu_read", input = """{"file_path":"/work/shot.png"}"""),
      ChatItem(id = "r1", kind = ChatKind.RESULT, text = "", toolUseId = "tu_read", images = listOf(picture)),
      tool("t2", "Read", toolUseId = "tu_text", input = """{"file_path":"/work/a.kt"}"""),
      result("r2", "a file", toolUseId = "tu_text"),
    )
    val run = timelineRows(items).single() as TimelineRow.Tools
    assertEquals(listOf(picture), run.calls[0].images)
    assertTrue(run.calls[1].images.isEmpty())
  }

  @Test
  fun anAnsweredQuestionIsACardWithItsChosenAnswer() {
    val questions = """{"questions":[{"header":"T","question":"选哪个？","multiSelect":false,""" +
      """"options":[{"label":"甲","description":"a"},{"label":"乙","description":"b"}]}]}"""
    val answer = """Your questions have been answered: "选哪个？"="甲". You can now continue with these answers in mind."""
    val items = listOf(
      tool("t0", "Bash", toolUseId = "tu_bash", input = """{"command":"ls"}"""),
      result("r0", "ok", toolUseId = "tu_bash"),
      tool("q1", "AskUserQuestion", toolUseId = "tu_q", input = questions),
      result("r1", answer, toolUseId = "tu_q"),
      item("a1", ChatKind.ASSISTANT, "done"),
    )
    // The question stands on its own: it breaks the tool run and draws a card, not a summary word.
    val rows = timelineRows(items)
    assertEquals(listOf("t0", "q1", "a1"), rows.map { it.key })
    val question = rows[1] as TimelineRow.Question
    assertEquals(listOf(AskedQuestion("选哪个？", "甲")), askedQuestions(question.call))
    // Before the answer lands (or when it never did) the question still shows, unanswered.
    assertEquals(listOf(AskedQuestion("选哪个？", null)), askedQuestions(question.call.copy(result = null)))
    // Several parts pair by position; escaped quotes inside a question survive.
    assertEquals(
      listOf("A \"x\"" to "1", "Q2" to "b"),
      answerPairs("""The user answered: "A \"x\""="1", "Q2"="b". Read the answers."""),
    )
  }
}
