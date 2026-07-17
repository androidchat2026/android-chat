package com.androidchat.app.ui.chat

import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.androidchat.app.R
import com.androidchat.app.data.local.entities.MessageEntity
import com.androidchat.app.data.local.entities.MessageStatus
import com.androidchat.app.data.local.entities.MessageType
import com.androidchat.app.databinding.ItemMessageImageReceivedBinding
import com.androidchat.app.databinding.ItemMessageImageSentBinding
import com.androidchat.app.databinding.ItemMessageReceivedBinding
import com.androidchat.app.databinding.ItemMessageSentBinding
import com.androidchat.app.databinding.ItemMessageSystemBinding
import com.androidchat.app.databinding.ItemVoiceReceivedBinding
import com.androidchat.app.databinding.ItemVoiceSentBinding
import com.androidchat.app.utils.toFormattedTime
import com.androidchat.app.utils.toVoiceDuration
import com.bumptech.glide.Glide
import com.google.firebase.auth.FirebaseAuth

class ChatAdapter(
    private val isGroup: Boolean,
    private val onPlayVoice: (path: String) -> Unit,
    private val onImageClick: (msg: MessageEntity) -> Unit = {},
    private val onLongPress: (msg: MessageEntity) -> Unit = {}
) : ListAdapter<MessageEntity, RecyclerView.ViewHolder>(DIFF) {

    /** Exposed so ChatActivity's swipe handler can resolve a position to a message. */
    fun messageAt(position: Int): MessageEntity? =
        if (position in 0 until itemCount) getItem(position) else null

    private val myUid = FirebaseAuth.getInstance().currentUser?.uid ?: ""

    companion object {
        private const val VIEW_TEXT_SENT      = 0
        private const val VIEW_TEXT_RECEIVED  = 1
        private const val VIEW_VOICE_SENT     = 2
        private const val VIEW_VOICE_RECEIVED = 3
        private const val VIEW_IMAGE_SENT     = 4
        private const val VIEW_IMAGE_RECEIVED = 5
        private const val VIEW_SYSTEM         = 6

        private val DIFF = object : DiffUtil.ItemCallback<MessageEntity>() {
            override fun areItemsTheSame(a: MessageEntity, b: MessageEntity) = a.id == b.id
            override fun areContentsTheSame(a: MessageEntity, b: MessageEntity) = a == b
        }
    }

    override fun getItemViewType(position: Int): Int {
        val msg = getItem(position)
        val isMine = msg.senderId == myUid
        return when {
            msg.type == MessageType.SYSTEM           -> VIEW_SYSTEM
            msg.type == MessageType.TEXT  && isMine  -> VIEW_TEXT_SENT
            msg.type == MessageType.TEXT             -> VIEW_TEXT_RECEIVED
            msg.type == MessageType.VOICE && isMine  -> VIEW_VOICE_SENT
            msg.type == MessageType.VOICE            -> VIEW_VOICE_RECEIVED
            msg.type == MessageType.IMAGE && isMine  -> VIEW_IMAGE_SENT
            else                                     -> VIEW_IMAGE_RECEIVED
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TEXT_SENT      -> TextSentVH(ItemMessageSentBinding.inflate(inflater, parent, false))
            VIEW_TEXT_RECEIVED  -> TextReceivedVH(ItemMessageReceivedBinding.inflate(inflater, parent, false))
            VIEW_VOICE_SENT     -> VoiceSentVH(ItemVoiceSentBinding.inflate(inflater, parent, false))
            VIEW_VOICE_RECEIVED -> VoiceReceivedVH(ItemVoiceReceivedBinding.inflate(inflater, parent, false))
            VIEW_IMAGE_SENT     -> ImageSentVH(ItemMessageImageSentBinding.inflate(inflater, parent, false))
            VIEW_SYSTEM         -> SystemVH(ItemMessageSystemBinding.inflate(inflater, parent, false))
            else                -> ImageReceivedVH(ItemMessageImageReceivedBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val msg = getItem(position)
        when (holder) {
            is TextSentVH      -> holder.bind(msg)
            is TextReceivedVH  -> holder.bind(msg)
            is VoiceSentVH     -> holder.bind(msg)
            is VoiceReceivedVH -> holder.bind(msg)
            is ImageSentVH     -> holder.bind(msg)
            is ImageReceivedVH -> holder.bind(msg)
            is SystemVH        -> holder.bind(msg)
        }
    }

    inner class SystemVH(private val b: ItemMessageSystemBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(msg: MessageEntity) {
            b.tvSystem.text = msg.text
        }
    }

    inner class TextSentVH(private val b: ItemMessageSentBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(msg: MessageEntity) {
            b.tvMessage.text = msg.text
            b.tvTime.text = msg.timestamp.toFormattedTime()
            renderStatus(b.ivStatus, msg.status)
            renderQuote(b.quoteBlock.root, b.quoteBlock.tvQuoteSender, b.quoteBlock.tvQuoteText, msg)
            b.root.setOnLongClickListener { onLongPress(msg); true }
        }
    }

    inner class TextReceivedVH(private val b: ItemMessageReceivedBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(msg: MessageEntity) {
            b.tvMessage.text = msg.text
            b.tvTime.text = msg.timestamp.toFormattedTime()
            renderQuote(b.quoteBlock.root, b.quoteBlock.tvQuoteSender, b.quoteBlock.tvQuoteText, msg)
            b.root.setOnLongClickListener { onLongPress(msg); true }
            if (isGroup && msg.senderName != null) {
                b.tvSenderName.text = msg.senderName
                b.tvSenderName.visibility = View.VISIBLE
            } else {
                b.tvSenderName.visibility = View.GONE
            }
        }
    }

    /** Shows the quoted message above a reply's own text, or hides the block entirely. */
    private fun renderQuote(
        container: View,
        sender: android.widget.TextView,
        text: android.widget.TextView,
        msg: MessageEntity
    ) {
        if (msg.replyToId == null) { container.visibility = View.GONE; return }
        container.visibility = View.VISIBLE
        sender.text = msg.replyToSender ?: "Reply"
        text.text = msg.replyToText ?: ""
    }

    inner class VoiceSentVH(private val b: ItemVoiceSentBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(msg: MessageEntity) {
            b.tvDuration.text = msg.voiceDurationMs.toVoiceDuration()
            b.tvTime.text = msg.timestamp.toFormattedTime()
            b.btnPlay.setOnClickListener { msg.voiceNotePath?.let { onPlayVoice(it) } }
            renderStatus(b.ivStatus, msg.status)
        }
    }

    inner class VoiceReceivedVH(private val b: ItemVoiceReceivedBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(msg: MessageEntity) {
            b.tvDuration.text = msg.voiceDurationMs.toVoiceDuration()
            b.tvTime.text = msg.timestamp.toFormattedTime()
            b.btnPlay.setOnClickListener { msg.voiceNotePath?.let { onPlayVoice(it) } }
            if (isGroup && msg.senderName != null) {
                b.tvSenderName.text = msg.senderName
                b.tvSenderName.visibility = View.VISIBLE
            } else {
                b.tvSenderName.visibility = View.GONE
            }
        }
    }

    inner class ImageSentVH(private val b: ItemMessageImageSentBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(msg: MessageEntity) {
            b.tvTime.text = msg.timestamp.toFormattedTime()
            loadMessageImage(msg, b.ivImage)
            renderStatus(b.ivStatus, msg.status)
            b.ivImage.setOnClickListener { onImageClick(msg) }
        }
    }

    inner class ImageReceivedVH(private val b: ItemMessageImageReceivedBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(msg: MessageEntity) {
            b.tvTime.text = msg.timestamp.toFormattedTime()
            loadMessageImage(msg, b.ivImage)
            b.ivImage.setOnClickListener { onImageClick(msg) }
            if (isGroup && msg.senderName != null) {
                b.tvSenderName.text = msg.senderName
                b.tvSenderName.visibility = View.VISIBLE
            } else {
                b.tvSenderName.visibility = View.GONE
            }
        }
    }

    /**
     * Sets the delivery-status tick on a sent message:
     *  · single gray tick  = sent (reached the server, not yet delivered)
     *  · double gray ticks = delivered to the recipient's device
     *  · double blue ticks = read by the recipient
     * Ticks are hidden in group chats, where per-recipient receipts don't apply.
     */
    private fun renderStatus(iv: ImageView, status: MessageStatus) {
        if (isGroup) { iv.visibility = View.GONE; return }
        iv.visibility = View.VISIBLE
        val (iconRes, colorRes) = when (status) {
            MessageStatus.SENDING, MessageStatus.SENT -> R.drawable.ic_check_single to R.color.tick_gray
            MessageStatus.DELIVERED                   -> R.drawable.ic_check_double to R.color.tick_gray
            MessageStatus.READ                        -> R.drawable.ic_check_double to R.color.tick_blue
        }
        iv.setImageResource(iconRes)
        iv.setColorFilter(ContextCompat.getColor(iv.context, colorRes))
    }

    /**
     * Loads a photo into a bubble via Glide — off the UI thread, downsampled to the view
     * size, and memory/disk cached. Falls back to the legacy base64 column for photos
     * received before images moved to file storage.
     */
    private fun loadMessageImage(msg: MessageEntity, imageView: ImageView) {
        val path = msg.imagePath
        if (!path.isNullOrEmpty()) {
            Glide.with(imageView).load(java.io.File(path)).centerCrop().into(imageView)
            return
        }
        val base64 = msg.imageBase64
        if (base64.isNullOrEmpty()) { imageView.setImageDrawable(null); return }
        try {
            Glide.with(imageView).load(Base64.decode(base64, Base64.NO_WRAP)).centerCrop().into(imageView)
        } catch (_: Exception) {
            imageView.setImageDrawable(null)
        }
    }
}
