@file:OptIn(InternalTouchpointUi::class)

package com.amazon.connect.touchpoint.chat.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.amazon.connect.touchpoint.ui.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Web's `copy` and `languageCode`: the host's words, then the language's, then English. */
@RunWith(AndroidJUnit4::class)
class CopyTest {
    @get:Rule val rule = createComposeRule()

    // One composition per test (the rule allows one setContent): each call swaps the options in it.
    private val current = mutableStateOf(TouchpointChatOptions.Default)
    private var latest: TouchpointWords? = null
    private var composed = false

    private fun words(options: TouchpointChatOptions): TouchpointWords {
        if (!composed) {
            composed = true
            rule.setContent { CompositionLocalProvider(LocalChatOptions provides current.value) { latest = rememberTouchpointWords() } }
        }
        rule.runOnIdle { current.value = options }
        rule.waitForIdle()
        return latest!!
    }

    @Test
    fun languageCodeChoosesTheLanguageOverTheDevicesAndFallsBackToEnglish() {
        // The test device's language is whatever it is: each answer below is the code's, not the device's.
        assertEquals("Êtes-vous sûr?", words(TouchpointChatOptions(languageCode = "fr-CA")).string(R.string.touchpoint_confirm_end_title))
    }

    @Test
    fun franceFrenchIsNotCanadas() {
        assertEquals("Êtes-vous sûr ?", words(TouchpointChatOptions(languageCode = "fr_FR")).string(R.string.touchpoint_confirm_end_title))
    }

    @Test
    fun japanese() {
        assertEquals("メッセージを送信", words(TouchpointChatOptions(languageCode = "ja")).string(R.string.touchpoint_composer_send))
    }

    @Test
    fun aLanguageWithoutWordsIsEnglish() {
        assertEquals("Send message", words(TouchpointChatOptions(languageCode = "nl-NL")).string(R.string.touchpoint_composer_send))
    }

    @Test
    fun aPartialGroupKeepsTheLanguagesWordsForTheRest() {
        val w =
            words(
                TouchpointChatOptions(
                    languageCode = "ja",
                    copy = TouchpointChatCopy(endConversationConfirm = TouchpointChatCopy.EndConversationConfirm(title = "本当に終了しますか？")),
                ),
            )
        assertEquals("本当に終了しますか？", w.string(R.string.touchpoint_confirm_end_title))
        assertEquals("現在の会話を終了しようとしています。この操作は取り消せません。", w.string(R.string.touchpoint_confirm_end_body))
    }

    @Test
    fun webNamesReachEveryStringTheyName() {
        val w =
            words(
                TouchpointChatOptions(
                    copy =
                        TouchpointChatCopy(
                            restartConversationButtonLabel = "Start over",
                            escalationNotice = "You're now talking to a person",
                            participants = TouchpointChatCopy.Participants(you = "Me"),
                            messageStatus = TouchpointChatCopy.MessageStatus(read = "Seen"),
                            authentication = TouchpointChatCopy.Authentication(status = TouchpointChatCopy.Authentication.Status(inProgress = "Signing in")),
                            guide = TouchpointChatCopy.Guide(status = TouchpointChatCopy.Guide.Status(complete = "Done")),
                        ),
                ),
            )
        assertEquals("Start over", w.string(R.string.touchpoint_header_restart))
        assertEquals("Start over", w.string(R.string.touchpoint_menu_restart))
        assertEquals("You're now talking to a person", w.string(R.string.touchpoint_notice_agent_joined))
        assertEquals("Me", w.string(R.string.touchpoint_transcript_name_you))
        assertEquals("Me", w.string(R.string.touchpoint_sender_you))
        assertEquals("Seen", w.string(R.string.touchpoint_delivery_read))
        assertEquals("Signing in", w.string(R.string.touchpoint_authentication_in_progress))
        assertEquals("Done", w.string(R.string.touchpoint_guide_complete))
        // Untouched: the SDK's.
        assertEquals("Sent", w.string(R.string.touchpoint_delivery_sent))
    }

    @Test
    fun overridesReachAnyStringAndCopyWinsWhereBothSetOne() {
        val w =
            words(
                TouchpointChatOptions(
                    copy = TouchpointChatCopy(sendMessageButtonLabel = "Send it"),
                    copyOverrides =
                        mapOf(
                            "touchpoint_call_ended" to "Thanks for calling",
                            "touchpoint_composer_send" to "Ignored",
                            "touchpoint_call_route" to "Listening on %1\$s",
                            "touchpoint_attach_too_big" to "Up to 100% of 8 MB",
                        ),
                ),
            )
        assertEquals("Thanks for calling", w.string(R.string.touchpoint_call_ended))
        assertEquals("Send it", w.string(R.string.touchpoint_composer_send))
        assertEquals("Listening on Bluetooth", w.string(R.string.touchpoint_call_route, "Bluetooth"))
        // Not a format: shown as written.
        assertEquals("Up to 100% of 8 MB", w.string(R.string.touchpoint_attach_too_big))
    }

    @Test
    fun choicesTakeWebsCount() {
        val typed =
            words(TouchpointChatOptions(copy = TouchpointChatCopy(announcements = TouchpointChatCopy.Announcements(choice = "{count} choice", choices = "{count} choices"))))
        assertEquals("1 choice", typed.plural(R.plurals.touchpoint_announcement_choices, 1))
        assertEquals("3 choices", typed.plural(R.plurals.touchpoint_announcement_choices, 3))
        val keyed = words(TouchpointChatOptions(copyOverrides = mapOf("touchpoint_announcement_choices" to "{count} to pick from")))
        assertEquals("2 to pick from", keyed.plural(R.plurals.touchpoint_announcement_choices, 2))
        assertEquals("2 options to choose from", words(TouchpointChatOptions(languageCode = "en")).plural(R.plurals.touchpoint_announcement_choices, 2))
    }

    @Test
    fun theUiShowsTheHostsWords() {
        rule.setContent {
            CompositionLocalProvider(LocalChatOptions provides TouchpointChatOptions(languageCode = "ja", copyOverrides = mapOf("touchpoint_header_title" to "Ava"))) {
                BasicText(touchpointString(R.string.touchpoint_header_title))
                BasicText(touchpointString(R.string.touchpoint_composer_send))
            }
        }
        rule.onNodeWithText("Ava").assertExists()
        rule.onNodeWithText("メッセージを送信").assertExists()
    }
}
