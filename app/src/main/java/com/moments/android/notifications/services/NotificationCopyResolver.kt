package com.moments.android.notifications.services

import android.content.Context
import com.moments.android.MomentsApplication
import com.moments.android.R
import com.moments.android.views.messaging.core.MessageType
import com.moments.android.views.messaging.core.ChatTextMarkup
import com.moments.android.models.MomentsNotification
import com.moments.android.models.NotificationType
import com.moments.android.services.messaging.ChatNotificationThread

data class NotificationBannerCopy(
    val title: String,
    val body: String?,
    val preview: String? = null,
)

/** Port de NotificationCopyResolver.swift */
object NotificationCopyResolver {
    fun resolve(notification: MomentsNotification): NotificationBannerCopy {
        val ctx = MomentsApplication.instance ?: return NotificationBannerCopy(notification.senderUsername, notification.message)
        if (notification.senderId == "system_time_limit") {
            return NotificationBannerCopy(notification.senderUsername, notification.reaction)
        }
        if (notification.type == NotificationType.MEDIA_MODERATION) {
            return mediaModerationCopy(ctx, notification)
        }
        return when (notification.type) {
            NotificationType.MESSAGE -> messageCopy(ctx, notification)
            NotificationType.MESSAGE_REACTION -> messageReactionCopy(ctx, notification)
            NotificationType.CHAT_BUZZ -> NotificationBannerCopy(
                notification.senderUsername,
                ctx.getString(R.string.notification_chat_buzz_single),
            )
            NotificationType.GENTLE_REMINDER -> gentleReminderCopy(ctx, notification)
            NotificationType.YEAR_RECAP -> NotificationBannerCopy(
                ctx.getString(R.string.notification_year_recap_title),
                ctx.getString(R.string.notification_year_recap_body),
            )
            NotificationType.REACTION -> momentReactionCopy(ctx, notification)
            NotificationType.STORY_REACTION -> storyReactionCopy(ctx, notification)
            NotificationType.COMMENT -> commentCopy(ctx, notification)
            NotificationType.NEW_FOLLOWER -> followerCopy(ctx, notification, accepted = false)
            NotificationType.REQUEST_ACCEPTED -> followerCopy(ctx, notification, accepted = true)
            NotificationType.FOLLOW_REQUEST -> followRequestCopy(ctx, notification)
            NotificationType.MENTION -> mentionCopy(ctx, notification)
            NotificationType.PHOTO_TAG -> photoTagCopy(ctx, notification)
            NotificationType.STORY_CHAIN_CONTINUED -> storyChainCopy(ctx, notification)
            NotificationType.MUTUAL_CONNECTION -> mutualConnectionCopy(ctx, notification)
            NotificationType.DATA_EXPORT_READY -> NotificationBannerCopy(
                ctx.getString(R.string.notification_gentle_reminder_title),
                ctx.getString(R.string.notifications_message_data_export_ready),
            )
            NotificationType.ECHO_SUGGESTION -> echoCopy(ctx, notification)
            else -> NotificationBannerCopy(
                notification.senderUsername,
                notification.message ?: notification.reaction,
            )
        }
    }

    private fun messageCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        val unreadCount = notification.reactionCount ?: 0
        val isGroup = ChatNotificationThread.isGroupConversationId(notification.conversationId)
        if (isGroup) {
            val title = notification.groupName?.takeIf { it.isNotBlank() } ?: ctx.getString(R.string.notification_group_untitled)
            sanitizedPreviewLine(notification.reaction, notification.messageType)?.let {
                return NotificationBannerCopy(title, "${notification.senderUsername}: $it")
            }
            val body = if (unreadCount > 1) ctx.getString(R.string.notification_chat_summary_multiple, unreadCount.toString())
                else ctx.getString(R.string.groups_notification, notification.senderUsername)
            return NotificationBannerCopy(title, body)
        }
        sanitizedPreviewLine(notification.reaction, notification.messageType)?.let {
            return NotificationBannerCopy(notification.senderUsername, it)
        }
        if (unreadCount > 1) {
            return NotificationBannerCopy(notification.senderUsername, ctx.getString(R.string.notification_message_multiple, unreadCount.toString()))
        }
        return NotificationBannerCopy(
            notification.senderUsername,
            ctx.getString(messageLocKey(notification.messageType)),
        )
    }

    private fun messageLocKey(messageType: String?): Int = when (messageType) {
        "text" -> R.string.notification_message_single_text
        "image" -> R.string.notification_message_single_photo
        "video" -> R.string.notification_message_single_video
        "audio" -> R.string.notification_message_single_audio
        "viewOnceImage" -> R.string.notification_message_view_once_photo
        "viewOnceVideo" -> R.string.notification_message_view_once_video
        "ephemeral" -> R.string.notification_message_single_view_once
        "moment", "sharedMoment" -> R.string.notification_message_single_moment
        "storyMention" -> R.string.notification_message_single_story_mention
        else -> R.string.notification_message_single_default
    }

    private fun sanitizedPreviewLine(preview: String?, messageType: String?): String? {
        if (preview.isNullOrBlank()) return null
        // ≡ MessageType(rawValue:)?.isViewOnce — only when raw matches a known type
        messageType?.let { raw ->
            val type = MessageType.entries.firstOrNull { it.raw == raw }
            if (type?.isViewOnce == true) return null
        }
        if (neutralPreviewPrefixes.any { preview.startsWith(it) }) return null
        // ≡ preview == MessageType.text.conversationPreview
        val textPreview = MomentsApplication.instance?.getString(R.string.chat_preview_text) ?: "New message"
        if (preview == textPreview) return null
        if (looksLikeEncryptedPayload(preview)) return null
        return ChatTextMarkup.plainText(preview, hidesSpoilers = true)
    }

    private fun messageReactionCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        val emoji = notification.reaction ?: "❤️"
        val emojiList = notification.message ?: emoji
        val isPlural = notification.isReactionPlural == true || (notification.reactionCount ?: 0) > 1
        val quotedPreview = notification.title
            ?.let { ChatTextMarkup.plainText(it, hidesSpoilers = true) }
            ?.trim()
            .orEmpty()
        val body = when {
            isPlural -> ctx.getString(R.string.notification_chat_reaction_multiple, emojiList)
            quotedPreview.isNotEmpty() -> ctx.getString(R.string.notification_chat_reaction_single_quoted, emoji, quotedPreview)
            else -> ctx.getString(R.string.notification_chat_reaction_single, emoji)
        }
        return NotificationBannerCopy(notification.senderUsername, body)
    }

    private fun gentleReminderCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        val variant = notification.reminderVariant ?: "neutral_day"
        val bodyRes = when (variant) {
            "neutral_available" -> R.string.notification_gentle_reminder_body_neutral_available
            "editorial_beautiful" -> R.string.notification_gentle_reminder_body_editorial_beautiful
            "editorial_yours" -> R.string.notification_gentle_reminder_body_editorial_yours
            "inactive_anymoment" -> R.string.notification_gentle_reminder_body_inactive_anymoment
            else -> R.string.notification_gentle_reminder_body_neutral_day
        }
        return NotificationBannerCopy(ctx.getString(R.string.notification_gentle_reminder_title), ctx.getString(bodyRes))
    }

    /**
     * ≡ APNs `title-loc-key` / `loc-key` de `handleModerationPush` (Functions).
     * Si el doc/push ya trae title/message, se respetan (como iOS CopyResolver).
     */
    private fun mediaModerationCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        val existingTitle = notification.title?.trim()?.takeIf { it.isNotEmpty() }
        val existingBody = notification.message?.trim()?.takeIf { it.isNotEmpty() }
            ?: notification.reaction?.trim()?.takeIf { it.isNotEmpty() && it !in setOf("partial", "full") }
        if (existingTitle != null || existingBody != null) {
            return NotificationBannerCopy(
                existingTitle ?: notification.senderUsername,
                existingBody,
            )
        }

        val moderationType = notification.reaction ?: "partial"
        val scope = notification.moderationScope ?: "post"
        val count = notification.reactionCount ?: 0

        val titleRes: Int
        val body: String
        when (scope) {
            "storySticker" -> {
                titleRes = R.string.notification_moderation_story_sticker_partial_title
                body = if (count == 1) {
                    ctx.getString(R.string.notification_moderation_story_sticker_partial_body_one)
                } else {
                    ctx.getString(R.string.notification_moderation_story_sticker_partial_body_other, count)
                }
            }
            "postHiddenLayer" -> {
                titleRes = R.string.notification_moderation_post_hidden_layer_partial_title
                body = if (count == 1) {
                    ctx.getString(R.string.notification_moderation_post_hidden_layer_partial_body_one)
                } else {
                    ctx.getString(R.string.notification_moderation_post_hidden_layer_partial_body_other, count)
                }
            }
            "story" -> {
                if (moderationType == "full") {
                    titleRes = R.string.notification_moderation_story_full_title
                    body = ctx.getString(R.string.notification_moderation_story_full_body)
                } else {
                    titleRes = R.string.notification_moderation_story_partial_title
                    body = ctx.getString(R.string.notification_moderation_story_partial_body, count.toString())
                }
            }
            else -> {
                if (moderationType == "full") {
                    titleRes = R.string.notification_moderation_full_title
                    body = ctx.getString(R.string.notification_moderation_full_body)
                } else {
                    titleRes = R.string.notification_moderation_partial_title
                    body = ctx.getString(R.string.notification_moderation_partial_body, count.toString())
                }
            }
        }
        return NotificationBannerCopy(ctx.getString(titleRes), body)
    }

    private fun momentReactionCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        val emoji = reactionDisplayEmoji(notification.reaction)
        val count = notification.reactionCount ?: 1
        return if (count > 1) {
            NotificationBannerCopy(
                notification.senderUsername,
                ctx.getString(R.string.notification_moment_reaction_multiple_title, notification.senderUsername, (count - 1).toString()),
            )
        } else {
            NotificationBannerCopy(
                notification.senderUsername,
                ctx.getString(R.string.notification_moment_reaction_single_title, notification.senderUsername, emoji),
            )
        }
    }

    private fun storyReactionCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        val emoji = reactionDisplayEmoji(notification.reaction)
        val count = notification.reactionCount ?: 1
        return if (count > 1) {
            NotificationBannerCopy(
                notification.senderUsername,
                ctx.getString(R.string.notification_story_reaction_multiple_title, notification.senderUsername, (count - 1).toString()),
            )
        } else {
            NotificationBannerCopy(
                notification.senderUsername,
                ctx.getString(R.string.notification_story_reaction_single_title, notification.senderUsername, emoji),
            )
        }
    }

    private fun commentCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        if (notification.mentionContext == "reply") {
            val quoted = notification.reaction?.trim()?.takeIf { it.isNotEmpty() }
            val title = ctx.getString(R.string.notification_reply_title, notification.senderUsername)
            val body = quoted?.let { "\"$it\"" } ?: ctx.getString(R.string.notification_comment_single_title, notification.senderUsername)
            return NotificationBannerCopy(title, body)
        }
        val count = notification.reactionCount ?: 1
        if (count > 1) {
            return NotificationBannerCopy(
                notification.senderUsername,
                ctx.getString(R.string.notification_comment_multiple_title, notification.senderUsername, (count - 1).toString()),
            )
        }
        notification.reaction?.trim()?.takeIf { it.isNotEmpty() }?.let {
            val quoted = if (it.startsWith("\"")) it else "\"$it\""
            return NotificationBannerCopy(
                ctx.getString(R.string.notification_comment_single_title, notification.senderUsername),
                quoted,
            )
        }
        return NotificationBannerCopy(
            notification.senderUsername,
            ctx.getString(R.string.notification_comment_single_title, notification.senderUsername),
        )
    }

    private fun followerCopy(ctx: Context, notification: MomentsNotification, accepted: Boolean): NotificationBannerCopy {
        val count = notification.reactionCount ?: 1
        if (count > 1) {
            return NotificationBannerCopy(
                ctx.getString(R.string.notification_follower_multiple_title, notification.senderUsername, (count - 1).toString()),
                ctx.getString(R.string.notification_follower_multiple_body, count.toString()),
            )
        }
        return if (accepted) {
            NotificationBannerCopy(
                ctx.getString(R.string.notification_follower_accepted_request_single_title, notification.senderUsername),
                ctx.getString(R.string.notification_follower_accepted_request_single_body),
            )
        } else {
            NotificationBannerCopy(
                ctx.getString(R.string.notification_follower_single_title, notification.senderUsername),
                ctx.getString(R.string.notification_follower_single_body),
            )
        }
    }

    private fun followRequestCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        val count = notification.reactionCount ?: 1
        return if (count > 1) {
            NotificationBannerCopy(
                ctx.getString(R.string.notification_follow_request_multiple_title, notification.senderUsername, (count - 1).toString()),
                ctx.getString(R.string.notification_follow_request_multiple_body, count.toString()),
            )
        } else {
            NotificationBannerCopy(
                ctx.getString(R.string.notification_follow_request_single_title, notification.senderUsername),
                ctx.getString(R.string.notification_follow_request_single_body),
            )
        }
    }

    private fun mentionCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        val contentType = when (notification.mentionContext ?: if (notification.storyId != null) "story" else "moment") {
            "story" -> ctx.getString(R.string.notification_mention_content_type_story)
            else -> ctx.getString(R.string.notification_mention_content_type_moment)
        }
        return NotificationBannerCopy(
            ctx.getString(R.string.notification_mention_title, notification.senderUsername, contentType),
            ctx.getString(R.string.notification_mention_body),
        )
    }

    private fun photoTagCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        val title = notification.reaction?.trim().orEmpty()
        return if (title.isNotEmpty()) {
            NotificationBannerCopy(
                ctx.getString(R.string.notification_photo_tag_with_title_title, notification.senderUsername, title),
                ctx.getString(R.string.notification_photo_tag_body),
            )
        } else {
            NotificationBannerCopy(
                ctx.getString(R.string.notification_photo_tag_title, notification.senderUsername),
                ctx.getString(R.string.notification_photo_tag_body),
            )
        }
    }

    private fun storyChainCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        val chainTitle = notification.chainTitle ?: ctx.getString(R.string.story_chains_chain)
        val totalParts = notification.totalParts?.toString() ?: "?"
        return if (notification.chainRole == "creator") {
            NotificationBannerCopy(
                ctx.getString(R.string.notification_story_chain_creator_title, notification.senderUsername),
                ctx.getString(R.string.notification_story_chain_creator_body, chainTitle, totalParts),
            )
        } else {
            NotificationBannerCopy(
                ctx.getString(R.string.notification_story_chain_participant_title, chainTitle),
                ctx.getString(R.string.notification_story_chain_participant_body, notification.senderUsername, totalParts),
            )
        }
    }

    private fun mutualConnectionCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        val count = notification.reactionCount ?: 1
        // Título = frase de inbox; subtitle = body de push (`Toca para ver…`).
        return if (count > 1) {
            NotificationBannerCopy(
                ctx.getString(
                    R.string.notifications_message_mutual_multiple,
                    notification.senderUsername,
                    count - 1,
                ),
                ctx.getString(R.string.notification_mutual_connection_multiple_body),
            )
        } else {
            NotificationBannerCopy(
                ctx.getString(R.string.notifications_message_mutual_single, notification.senderUsername),
                ctx.getString(R.string.notification_mutual_connection_body),
            )
        }
    }

    private fun echoCopy(ctx: Context, notification: MomentsNotification): NotificationBannerCopy {
        return if (notification.isHost == true) {
            NotificationBannerCopy(
                ctx.getString(R.string.notification_echo_host_title),
                ctx.getString(R.string.notification_echo_host_body),
            )
        } else {
            NotificationBannerCopy(
                ctx.getString(R.string.notification_echo_title),
                ctx.getString(R.string.notification_echo_body, notification.senderUsername),
            )
        }
    }

    private fun reactionDisplayEmoji(raw: String?): String {
        if (raw == null) return "✨"
        com.moments.android.views.feed.reactions.ReactionType.fromRaw(raw)?.let { return it.icon }
        return raw
    }

    private val neutralPreviewPrefixes = listOf("💬", "📷", "🎥", "🎵", "🎞", "😊", "📍", "📎", "📸", "⏱")

    private fun looksLikeEncryptedPayload(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length < 24) return false
        return trimmed.all { it.isLetterOrDigit() || it in "+/=_-" }
    }
}
