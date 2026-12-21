package dev.namnv.rexc.presentation.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import uniffi.rexc_ffi.ChatItem as FfiChatItem

class ChatPromptTest {
  private fun option(
    id: String,
    label: String,
    danger: Boolean = false,
    custom: Boolean = false,
    checked: Boolean = false,
  ) = PanePromptOptionView(id, label, danger, custom, checked = checked)

  private fun question(
    header: String? = "Editor",
    index: Int? = 1,
    total: Int? = 2,
    title: String = "Which editor do you prefer?",
    options: List<PanePromptOptionView> = listOf(
      option("1", "Vim"),
      option("2", "Emacs"),
      option("4", "Type something else", custom = true),
    ),
    allowsCustom: Boolean = true,
    headers: List<String> = listOf("Editor", "Timezone"),
    answered: List<Boolean> = listOf(false, false),
  ) = PanePromptView(
    kind = "Question",
    title = title,
    options = options,
    hint = null,
    header = header,
    index = index,
    total = total,
    allowsCustom = allowsCustom,
    headers = headers,
    answered = answered,
  )

  private fun review() = PanePromptView(
    kind = "Question",
    title = "Editor: Vim · Timezone: Suzhou",
    options = listOf(option("1", "Submit answers"), option("2", "Cancel", danger = true)),
    hint = null,
    total = 2,
    isSubmit = true,
  )

  @Test
  fun theSwitcherIsDrawnOnlyForADialogWithSeveralQuestions() {
    assertEquals(true, question().showsTabs)
    assertEquals(false, question(headers = listOf("Editor"), answered = listOf(true)).showsTabs)
    assertEquals(false, question(headers = emptyList(), answered = emptyList()).showsTabs)
    // The review step never shows it: it is the commit, not a question.
    assertEquals(false, review().showsTabs)
  }

  @Test
  fun theCurrentChipAndTheAnsweredMarksComeFromThePanesOwnNumbers() {
    val second = question(index = 2, answered = listOf(true, false))
    assertEquals(1, second.currentTab)
    assertEquals(true, second.isAnswered(0))
    assertEquals(false, second.isAnswered(1))
    // An index the tab row does not cover marks nothing, and an unanswered list marks nothing.
    assertNull(question(index = 3).currentTab)
    assertNull(question(index = null).currentTab)
    assertEquals(false, question(answered = emptyList()).isAnswered(0))
  }

  @Test
  fun progress_saysWhereTheDialogIsOnlyWhenItAsksSeveral() {
    assertEquals("1/2", question(index = 1, total = 2).progress)
    assertNull(question(index = null, total = null).progress)
    assertNull(question(index = 1, total = null).progress)
  }

  @Test
  fun listedOptions_drawTheCustomRowAsTheFieldBelowThem() {
    assertEquals(listOf("1", "2"), question().listedOptions.map { it.id })
    // The pane decides which row is the free-text one; a label that merely looks like it is not.
    val lookalike = question(
      options = listOf(option("1", "Vim"), option("2", "Other tools"), option("3", "Emacs")),
    )
    assertEquals(listOf("1", "2", "3"), lookalike.listedOptions.map { it.id })
    assertEquals(listOf("1", "2", "4"), question(allowsCustom = false).listedOptions.map { it.id })
  }

  @Test
  fun customOption_isTheRowThePaneMarked() {
    assertEquals("4", question().customOption?.id)
    val unmarked = question(options = listOf(option("1", "Vim"), option("2", "Emacs")))
    assertNull(unmarked.customOption)
    assertNull(question(allowsCustom = false).customOption)
  }

  @Test
  fun aReviewStepSubmitsFromItsFirstRowAndCancelsFromTheOther() {
    val step = review()
    assertEquals("1", step.submitOption?.id)
    assertEquals("2", step.cancelOption?.id)
    // A question is not a review step, and a review step has no free-text row of its own.
    assertNull(question().submitOption)
    assertNull(step.customOption)
  }

  @Test
  fun cleanOptionLabel_dropsTheCheckThePaneLeavesOnAChosenRow() {
    assertEquals("Spring", cleanOptionLabel("Spring ✔ Spring"))
    assertEquals("Yes", cleanOptionLabel("Yes ✔"))
    assertEquals("Yes", cleanOptionLabel("✔ Yes"))
    // Words that are not the label repeating stay, and a label without a mark is untouched.
    assertEquals("Vim modal editor", cleanOptionLabel("Vim ✔ modal editor"))
    assertEquals("Type something else", cleanOptionLabel("Type something else"))
  }

  @Test
  fun promptAnswerText_joinsTheTypedWordsAndEachPath() {
    assertEquals(
      "Red, 附件：/tmp/a.jpg, 附件：/tmp/b.jpg",
      promptAnswerText("Red", listOf("/tmp/a.jpg", "/tmp/b.jpg")),
    )
    assertEquals("附件：/tmp/a.jpg", promptAnswerText("  ", listOf("/tmp/a.jpg")))
    assertEquals("Red", promptAnswerText(" Red ", emptyList()))
    assertEquals("", promptAnswerText("", emptyList()))
  }

  @Test
  fun theSameQuestionKeepsItsIdentityAcrossPolls() {
    val first = question()
    assertEquals(first.signature(), question().signature())
  }

  @Test
  fun theNextQuestionAndTheReviewStepAreBothNewPrompts() {
    // Same title and same options; only the question's place in the run differs.
    val first = question(index = 1)
    val second = question(index = 2)
    assertEquals(first.options, second.options)
    assertEquals(false, first.signature() == second.signature())

    // Answering the last question lands on the review step, which is a different prompt again.
    val review = review()
    assertEquals(false, review.signature() == second.signature())
  }

  @Test
  fun aSignatureCarriesTheCommandAndTheTicksButNotTheCountdown() {
    val base = PanePromptView(
      kind = "Permission",
      title = "Do you want to proceed?",
      hint = null,
      options = listOf(option("1", "Yes"), option("2", "No", danger = true)),
      details = PanePromptDetailsView(
        title = "Bash command",
        summary = "Print the time",
        body = listOf("date"),
        notes = listOf("Auto-denied in 1:32"),
        deadline = "1:32",
      ),
    )
    // The deadline ticks every poll; it is not a new decision.
    val later = base.copy(
      details = base.details?.copy(notes = listOf("Auto-denied in 1:31"), deadline = "1:31"),
    )
    assertEquals(base.signature(), later.signature())
    // A different command under the same question is a different decision.
    val other = base.copy(details = base.details?.copy(body = listOf("rm -rf build")))
    assertEquals(false, base.signature() == other.signature())

    // Ticking a multi-select row changes the prompt's identity; the typing draft does not reset.
    val checks = PanePromptView(
      kind = "Question",
      title = "Which checks should run?",
      hint = null,
      options = listOf(
        option("1", "Type check", checked = false),
        option("2", "Lint", checked = false),
        option("3", "Type something else", custom = true, checked = false),
      ),
      allowsCustom = true,
      multiSelect = true,
    )
    val ticked = checks.copy(options = checks.options.map { if (it.id == "1") it.copy(checked = true) else it })
    assertEquals(false, checks.signature() == ticked.signature())
    assertEquals(checks.draftKey(), ticked.draftKey())
  }

  @Test
  fun theEngineItemCarriesItsToolUseId() {
    val ffi = FfiChatItem(
      id = "i1",
      kind = ChatKind.RESULT,
      text = "ok",
      tool = null,
      inputJson = null,
      isError = false,
      stderr = null,
      atMs = 0L,
      toolUseId = "toolu_1",
      images = emptyList(),
    )
    assertEquals("toolu_1", ffi.toUi().toolUseId)
    assertEquals(null, ffi.copy(toolUseId = null).toUi().toolUseId)
    assertEquals(
      listOf(ChatImage("image/png", "aGk=")),
      ffi.copy(images = listOf(uniffi.rexc_ffi.ChatImage("image/png", "aGk="))).toUi().images,
    )
  }
}
