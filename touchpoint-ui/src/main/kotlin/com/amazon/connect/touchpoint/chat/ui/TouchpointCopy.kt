package com.amazon.connect.touchpoint.chat.ui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.util.IllegalFormatException
import java.util.Locale

/**
 * The host's words for the SDK's: web's `copy` (a `Partial<Copy>`), with web's names and nesting.
 * Every part is optional, down to each field of a group: a `null` keeps the SDK's words, in
 * [TouchpointChatOptions.languageCode]'s language. The host owns the translation of what it sets.
 *
 * Web's names that Android shows nothing for are left out, so a field here always changes something:
 * `escalationAttemptNotice`, `escalationButtonLabel`, `cobrowse`, `toolApproval`,
 * `authentication.status.prompt`, `guide.defaultSubtitle` and `guide.placeholder`. Strings web's
 * `copy` has no name for are set with [TouchpointChatOptions.copyOverrides].
 *
 * Where Android's words differ from web's for the same moment, the field still names that moment:
 * [escalationNotice] is the notice when an agent joins ("Agent has joined"), and
 * [Announcements.thinking] the status while the assistant answers ("Thinking...").
 *
 * @param endConversationConfirm The card before ending the conversation.
 * @param escalationNotice The notice when a human agent joins.
 * @param restartConversationButtonLabel Restart, in the header and the settings.
 * @param startNewConversationButtonLabel The button after the conversation has ended.
 * @param downloadTranscriptButtonLabel Settings: download transcript.
 * @param endConversationButtonLabel Settings: end conversation.
 * @param sendMessageButtonLabel The composer's send button.
 * @param authentication The sign-in card.
 * @param participants The names in participant info and the transcript.
 * @param messageStatus A message's delivery state.
 * @param guide A guide card and its panel.
 * @param announcements What a screen reader hears, and the assistant's working status.
 */
@Immutable
public class TouchpointChatCopy(
    public val endConversationConfirm: EndConversationConfirm = EndConversationConfirm(),
    public val escalationNotice: String? = null,
    public val restartConversationButtonLabel: String? = null,
    public val startNewConversationButtonLabel: String? = null,
    public val downloadTranscriptButtonLabel: String? = null,
    public val endConversationButtonLabel: String? = null,
    public val sendMessageButtonLabel: String? = null,
    public val authentication: Authentication = Authentication(),
    public val participants: Participants = Participants(),
    public val messageStatus: MessageStatus = MessageStatus(),
    public val guide: Guide = Guide(),
    public val announcements: Announcements = Announcements(),
) {
    /** Web's `copy.endConversationConfirm`. */
    @Immutable
    public class EndConversationConfirm(
        public val title: String? = null,
        public val body: String? = null,
        public val confirm: String? = null,
        public val cancel: String? = null,
    ) {
        private val tokens: List<String?> get() = listOf(title, body, confirm, cancel)

        override fun equals(other: Any?): Boolean = other is EndConversationConfirm && other.tokens == tokens

        override fun hashCode(): Int = tokens.hashCode()
    }

    /** Web's `copy.authentication`. */
    @Immutable
    public class Authentication(
        public val heading: String? = null,
        public val authenticate: String? = null,
        public val continueWithoutSigningIn: String? = null,
        public val lockedInputHint: String? = null,
        public val status: Status = Status(),
    ) {
        /** Web's `copy.authentication.status`, in Kotlin's case: `in_progress` is [inProgress]. */
        @Immutable
        public class Status(
            public val inProgress: String? = null,
            public val success: String? = null,
            public val failed: String? = null,
            public val expired: String? = null,
            public val cancelled: String? = null,
        ) {
            private val tokens: List<String?> get() = listOf(inProgress, success, failed, expired, cancelled)

            override fun equals(other: Any?): Boolean = other is Status && other.tokens == tokens

            override fun hashCode(): Int = tokens.hashCode()
        }

        private val tokens: List<Any?> get() = listOf(heading, authenticate, continueWithoutSigningIn, lockedInputHint, status)

        override fun equals(other: Any?): Boolean = other is Authentication && other.tokens == tokens

        override fun hashCode(): Int = tokens.hashCode()
    }

    /**
     * Web's `copy.participants`. [TouchpointChatOptions.assistantName] and an agent's own name still
     * win over [bot] and [agent], as on web.
     */
    @Immutable
    public class Participants(
        public val you: String? = null,
        public val bot: String? = null,
        public val agent: String? = null,
    ) {
        private val tokens: List<String?> get() = listOf(you, bot, agent)

        override fun equals(other: Any?): Boolean = other is Participants && other.tokens == tokens

        override fun hashCode(): Int = tokens.hashCode()
    }

    /** Web's `copy.messageStatus`. */
    @Immutable
    public class MessageStatus(
        public val sending: String? = null,
        public val sent: String? = null,
        public val delivered: String? = null,
        public val read: String? = null,
        public val failed: String? = null,
    ) {
        private val tokens: List<String?> get() = listOf(sending, sent, delivered, read, failed)

        override fun equals(other: Any?): Boolean = other is MessageStatus && other.tokens == tokens

        override fun hashCode(): Int = tokens.hashCode()
    }

    /** Web's `copy.guide`. */
    @Immutable
    public class Guide(
        public val label: String? = null,
        public val defaultTitle: String? = null,
        public val loading: String? = null,
        public val error: String? = null,
        public val close: String? = null,
        public val status: Status = Status(),
    ) {
        /** Web's `copy.guide.status`. */
        @Immutable
        public class Status(
            public val notStarted: String? = null,
            public val inProgress: String? = null,
            public val complete: String? = null,
        ) {
            private val tokens: List<String?> get() = listOf(notStarted, inProgress, complete)

            override fun equals(other: Any?): Boolean = other is Status && other.tokens == tokens

            override fun hashCode(): Int = tokens.hashCode()
        }

        private val tokens: List<Any?> get() = listOf(label, defaultTitle, loading, error, close, status)

        override fun equals(other: Any?): Boolean = other is Guide && other.tokens == tokens

        override fun hashCode(): Int = tokens.hashCode()
    }

    /**
     * Web's `copy.announcements`. [choice] and [choices] take web's `{count}`, as
     * `"{count} options to choose from"`; [choice] is for one, [choices] for any other count.
     */
    @Immutable
    public class Announcements(
        public val thinking: String? = null,
        public val received: String? = null,
        public val choice: String? = null,
        public val choices: String? = null,
    ) {
        private val tokens: List<String?> get() = listOf(thinking, received, choice, choices)

        override fun equals(other: Any?): Boolean = other is Announcements && other.tokens == tokens

        override fun hashCode(): Int = tokens.hashCode()
    }

    /** Each string resource a field sets, by resource name. */
    internal val byResourceName: Map<String, String> by lazy {
        buildMap {
            fun set(value: String?, vararg names: String) {
                if (value != null) names.forEach { put(it, value) }
            }
            set(endConversationConfirm.title, "touchpoint_confirm_end_title")
            set(endConversationConfirm.body, "touchpoint_confirm_end_body")
            set(endConversationConfirm.confirm, "touchpoint_confirm_end")
            set(endConversationConfirm.cancel, "touchpoint_confirm_cancel")
            set(escalationNotice, "touchpoint_notice_agent_joined")
            set(restartConversationButtonLabel, "touchpoint_header_restart", "touchpoint_menu_restart")
            set(startNewConversationButtonLabel, "touchpoint_action_start_new")
            set(downloadTranscriptButtonLabel, "touchpoint_menu_download")
            set(endConversationButtonLabel, "touchpoint_menu_end")
            set(sendMessageButtonLabel, "touchpoint_composer_send")
            set(authentication.heading, "touchpoint_authentication_heading")
            set(authentication.authenticate, "touchpoint_authentication_authenticate")
            set(authentication.continueWithoutSigningIn, "touchpoint_authentication_skip")
            set(authentication.lockedInputHint, "touchpoint_authentication_locked_hint")
            set(authentication.status.inProgress, "touchpoint_authentication_in_progress")
            set(authentication.status.success, "touchpoint_authentication_success")
            set(authentication.status.failed, "touchpoint_authentication_failed")
            set(authentication.status.expired, "touchpoint_authentication_expired")
            set(authentication.status.cancelled, "touchpoint_authentication_cancelled")
            set(participants.you, "touchpoint_transcript_name_you", "touchpoint_sender_you")
            set(participants.bot, "touchpoint_transcript_name_ai")
            set(participants.agent, "touchpoint_transcript_name_agent")
            set(messageStatus.sending, "touchpoint_delivery_sending")
            set(messageStatus.sent, "touchpoint_delivery_sent")
            set(messageStatus.delivered, "touchpoint_delivery_delivered")
            set(messageStatus.read, "touchpoint_delivery_read")
            set(messageStatus.failed, "touchpoint_delivery_failed")
            set(guide.label, "touchpoint_guide_label")
            set(guide.defaultTitle, "touchpoint_guide_default_title")
            set(guide.loading, "touchpoint_guide_loading")
            set(guide.error, "touchpoint_guide_error")
            set(guide.close, "touchpoint_guide_close")
            set(guide.status.notStarted, "touchpoint_guide_not_started")
            set(guide.status.inProgress, "touchpoint_guide_in_progress")
            set(guide.status.complete, "touchpoint_guide_complete")
            set(announcements.thinking, "touchpoint_status_thinking")
            set(announcements.received, "touchpoint_announcement_received")
        }
    }

    /** The plural a field sets, by resource name: its words for one, and for any other count. */
    internal val pluralsByResourceName: Map<String, Pair<String?, String?>> by lazy {
        if (announcements.choice == null && announcements.choices == null) {
            emptyMap()
        } else {
            mapOf("touchpoint_announcement_choices" to (announcements.choice to announcements.choices))
        }
    }

    private val tokens: List<Any?>
        get() =
            listOf(
                endConversationConfirm, escalationNotice, restartConversationButtonLabel, startNewConversationButtonLabel,
                downloadTranscriptButtonLabel, endConversationButtonLabel, sendMessageButtonLabel, authentication,
                participants, messageStatus, guide, announcements,
            )

    override fun equals(other: Any?): Boolean = other is TouchpointChatCopy && other.tokens == tokens

    override fun hashCode(): Int = tokens.hashCode()
}

/**
 * Resolves the SDK's words for one set of options: [TouchpointChatOptions.copy], then
 * [TouchpointChatOptions.copyOverrides], then the string resources in
 * [TouchpointChatOptions.languageCode]'s language (the device's when it is `null`).
 */
@InternalTouchpointUi
public class TouchpointWords internal constructor(
    private val resources: Resources,
    private val copy: TouchpointChatCopy,
    private val overrides: Map<String, String>,
) {
    /** The string [id], formatted with [formatArgs] as [Resources.getString] would. */
    public fun string(@StringRes id: Int, vararg formatArgs: Any): String {
        val name = runCatching { resources.getResourceEntryName(id) }.getOrNull()
        val host = name?.let { copy.byResourceName[it] ?: overrides[it] }
        return when {
            host == null -> if (formatArgs.isEmpty()) resources.getString(id) else resources.getString(id, *formatArgs)
            formatArgs.isEmpty() -> host
            else -> format(host, formatArgs)
        }
    }

    /**
     * The plural [id] for [count], formatted with [formatArgs] (or with [count] when there are none),
     * as [Resources.getQuantityString] would. A host's words take web's `{count}` too.
     */
    public fun plural(@PluralsRes id: Int, count: Int, vararg formatArgs: Any): String {
        val args: Array<out Any> = if (formatArgs.isEmpty()) arrayOf(count) else formatArgs
        val name = runCatching { resources.getResourceEntryName(id) }.getOrNull()
        val typed = name?.let { copy.pluralsByResourceName[it] }?.let { (one, other) -> if (count == 1) one else other }
        val host = typed ?: name?.let { overrides[it] }
        return if (host == null) {
            resources.getQuantityString(id, count, *args)
        } else {
            format(host.replace("{count}", count.toString()), args)
        }
    }

    private fun format(words: String, args: Array<out Any>): String =
        try {
            String.format(resources.configuration.locales[0], words, *args)
        } catch (e: IllegalFormatException) {
            // The host's words aren't a format ("100% secure"): shown as written.
            words
        }

    internal companion object {
        /** [context]'s resources in [languageCode]'s language, or as they are for `null` or blank. */
        fun resources(context: Context, languageCode: String?): Resources {
            val tag = languageCode?.trim()?.replace('_', '-')?.takeIf { it.isNotEmpty() } ?: return context.resources
            val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            return context.createConfigurationContext(config).resources
        }
    }
}

/** The words for the options in [LocalChatOptions]. */
@InternalTouchpointUi
@Composable
public fun rememberTouchpointWords(): TouchpointWords {
    val options = LocalChatOptions.current
    val context = LocalContext.current
    // The device's language can change while the chat is open; the host's doesn't need this.
    val configuration = LocalConfiguration.current
    return remember(context, configuration, options.languageCode, options.copy, options.copyOverrides) {
        TouchpointWords(TouchpointWords.resources(context, options.languageCode), options.copy, options.copyOverrides)
    }
}

/** `stringResource`, through the host's words and language ([TouchpointWords.string]). */
@InternalTouchpointUi
@Composable
public fun touchpointString(@StringRes id: Int, vararg formatArgs: Any): String = rememberTouchpointWords().string(id, *formatArgs)

/** `pluralStringResource`, through the host's words and language ([TouchpointWords.plural]). */
@InternalTouchpointUi
@Composable
public fun touchpointPluralString(@PluralsRes id: Int, count: Int, vararg formatArgs: Any): String =
    rememberTouchpointWords().plural(id, count, *formatArgs)
