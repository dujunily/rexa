package dev.namnv.rexc.presentation.home

import kotlin.test.Test
import kotlin.test.assertEquals

class WorkDirTest {
  @Test
  fun a_windows_server_state_dir_steps_up_one_level() {
    // The server's own folder is where a phone-created session starts; its files do not belong
    // among the server's state.
    assertEquals(
      "C:\\Users\\dujun\\AppData\\Roaming",
      workDir("C:\\Users\\dujun\\AppData\\Roaming\\rex"),
    )
    assertEquals(
      "C:\\Users\\dujun\\AppData\\Roaming",
      workDir("C:\\Users\\dujun\\AppData\\Roaming\\rex\\"),
    )
  }

  @Test
  fun a_mac_server_state_dir_steps_up_one_level() {
    assertEquals(
      "/Users/jundu/Library/Application Support",
      workDir("/Users/jundu/Library/Application Support/rex"),
    )
  }

  @Test
  fun a_person_s_own_directory_is_left_alone() {
    assertEquals("C:\\Users\\dujun", workDir("C:\\Users\\dujun"))
    assertEquals("D:\\develop\\workspace", workDir("D:\\develop\\workspace"))
    assertEquals("/Users/jundu/JunDu/develop/code", workDir("/Users/jundu/JunDu/develop/code"))
    // A folder named rex that is not the server's: someone's own project.
    assertEquals("/Users/jundu/develop/rex", workDir("/Users/jundu/develop/rex"))
    assertEquals("", workDir(""))
  }
}
