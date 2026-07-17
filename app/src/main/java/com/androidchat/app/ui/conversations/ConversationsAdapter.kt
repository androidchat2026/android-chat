package com.androidchat.app.ui.conversations

import android.graphics.BitmapFactory
import android.util.Base64
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.androidchat.app.data.local.entities.ConversationEntity
import com.androidchat.app.databinding.ItemConversationBinding
import com.androidchat.app.utils.toFormattedTime
import com.bumptech.glide.Glide
import com.google.firebase.firestore.FirebaseFirestore

private val avatarCache = mutableMapOf<String, android.graphics.Bitmap>()

class ConversationsAdapter(
    private val onClick: (ConversationEntity) -> Unit,
    private val onDelete: (ConversationEntity) -> Unit = {},
    private val onClear: (ConversationEntity) -> Unit = {},
    private val onPin: (ConversationEntity, Boolean) -> Unit = { _, _ -> },
    private val onMute: (ConversationEntity, Boolean) -> Unit = { _, _ -> }
) : ListAdapter<ConversationEntity, ConversationsAdapter.VH>(DIFF) {

    inner class VH(private val b: ItemConversationBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: ConversationEntity) {
            // Pin / mute markers, so the state is visible without opening the menu
            val marks = buildString {
                if (item.isPinned) append("📌 ")
                if (item.isMuted) append("🔕 ")
            }
            b.tvName.text = marks + item.participantName
            b.tvLastMessage.text = item.lastMessageText ?: ""
            b.tvTime.text = if (item.lastMessageTimestamp > 0) item.lastMessageTimestamp.toFormattedTime() else ""
            b.tvUnread.text = item.unreadCount.toString()
            b.tvUnread.visibility = if (item.unreadCount > 0) android.view.View.VISIBLE else android.view.View.GONE

            // Load avatar from Firestore; tag prevents stale callbacks on recycled views
            if (!item.isGroup) {
                b.ivAvatar.setImageResource(android.R.drawable.ic_menu_myplaces)
                b.ivAvatar.tag = item.participantId
                val cachedAvatar = avatarCache[item.participantId]
                if (cachedAvatar != null) {
                    b.ivAvatar.setImageBitmap(cachedAvatar)
                } else {
                    FirebaseFirestore.getInstance()
                        .collection("users").document(item.participantId)
                        .get()
                        .addOnSuccessListener { doc ->
                            if (b.ivAvatar.tag != item.participantId) return@addOnSuccessListener
                            val base64 = doc.getString("avatarBase64") ?: return@addOnSuccessListener
                            try {
                                val bytes = Base64.decode(base64, Base64.NO_WRAP)
                                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                avatarCache[item.participantId] = bmp
                                b.ivAvatar.setImageBitmap(bmp)
                            } catch (_: Exception) {}
                        }
                }
            } else {
                b.ivAvatar.setImageResource(android.R.drawable.ic_menu_share)
            }

            b.root.setOnClickListener { onClick(item) }

            b.root.setOnLongClickListener {
                val pinLabel  = if (item.isPinned) "Unpin Chat" else "Pin Chat"
                val muteLabel = if (item.isMuted) "Unmute Notifications" else "Mute Notifications"
                AlertDialog.Builder(b.root.context)
                    .setTitle(item.participantName)
                    .setItems(arrayOf(pinLabel, muteLabel, "Clear Messages", "Delete Chat")) { _, which ->
                        when (which) {
                            0 -> onPin(item, !item.isPinned)
                            1 -> onMute(item, !item.isMuted)
                            2 -> AlertDialog.Builder(b.root.context)
                                .setMessage("Clear all messages in this chat?")
                                .setPositiveButton("Clear") { _, _ -> onClear(item) }
                                .setNegativeButton("Cancel", null).show()
                            3 -> AlertDialog.Builder(b.root.context)
                                .setMessage("Delete this chat? This cannot be undone.")
                                .setPositiveButton("Delete") { _, _ -> onDelete(item) }
                                .setNegativeButton("Cancel", null).show()
                        }
                    }.show()
                true
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemConversationBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<ConversationEntity>() {
            override fun areItemsTheSame(a: ConversationEntity, b: ConversationEntity) = a.id == b.id
            override fun areContentsTheSame(a: ConversationEntity, b: ConversationEntity) = a == b
        }
    }
}
