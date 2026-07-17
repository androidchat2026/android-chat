package com.androidchat.app.ui.chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.RecyclerView
import com.androidchat.app.R
import com.androidchat.app.data.remote.FirebaseRepository
import com.androidchat.app.databinding.ActivityChatBinding
import com.androidchat.app.databinding.ItemPersonBinding
import com.androidchat.app.ui.group.GroupInfoActivity
import com.androidchat.app.utils.ActiveChat
import com.androidchat.app.utils.Constants
import com.androidchat.app.utils.toast
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

class ChatActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CONVERSATION_ID  = "conversation_id"
        const val EXTRA_PARTICIPANT_ID   = "participant_id"
        const val EXTRA_PARTICIPANT_NAME = "participant_name"
        const val EXTRA_IS_GROUP         = "is_group"
        const val EXTRA_GROUP_ID         = "group_id"
        const val EXTRA_MY_NAME          = "my_name"
        const val EXTRA_IS_LEFT_GROUP    = "is_left_group"
    }

    private lateinit var binding: ActivityChatBinding
    private val vm: ChatViewModel by viewModels()
    private val firebase = FirebaseRepository()

    private lateinit var conversationId: String
    private lateinit var participantId: String
    private lateinit var participantName: String
    private var isGroup = false
    private var groupId: String? = null
    private var myName: String = ""
    private var isAdmin = false
    private var isLeftGroup = false
    private var optionsMenu: Menu? = null
    /** Message currently being replied to, or null. */
    private var replyingTo: com.androidchat.app.data.local.entities.MessageEntity? = null
    /** Display name for the quoted message's author, resolved when the reply starts. */
    private var replyingToName: String? = null

    // ── Voice recording ──────────────────────────────────────────────────
    private var recorder: MediaRecorder? = null
    private var voiceFile: File? = null
    private var recordingStartMs = 0L
    private var isRecordingLocked = false
    private var touchStartY = 0f
    private val LOCK_THRESHOLD_DP = 120f
    private val MAX_RECORDING_MS = 50_000L
    private var player: ExoPlayer? = null

    // ── Permission launchers ─────────────────────────────────────────────
    private val audioPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) toast("Microphone permission required for voice notes")
        }

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val imagePickerLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            uri?.let { handlePickedImage(it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            // Lift the whole screen above the keyboard when it's open, otherwise above
            // the navigation bar. Without this the IME covers the message input, because
            // edge-to-edge mode disables the system's automatic adjustResize behavior.
            v.setPadding(0, 0, 0, maxOf(bars.bottom, ime.bottom))
            insets
        }

        conversationId  = intent.getStringExtra(EXTRA_CONVERSATION_ID) ?: return
        participantId   = intent.getStringExtra(EXTRA_PARTICIPANT_ID)  ?: return
        participantName = intent.getStringExtra(EXTRA_PARTICIPANT_NAME) ?: ""
        isGroup         = intent.getBooleanExtra(EXTRA_IS_GROUP, false)
        groupId         = intent.getStringExtra(EXTRA_GROUP_ID)
        myName          = intent.getStringExtra(EXTRA_MY_NAME) ?: ""
        isLeftGroup     = intent.getBooleanExtra(EXTRA_IS_LEFT_GROUP, false)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.apply {
            title = participantName
            setDisplayHomeAsUpEnabled(true)
        }

        // If user already left this group, show read-only banner and bail out
        if (isGroup && isLeftGroup) {
            showLeftGroupBanner()
            return
        }

        // If group, verify still a member (guards against crash from revoked access)
        if (isGroup && groupId != null) {
            lifecycleScope.launch {
                val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return@launch
                try {
                    val stillMember = firebase.isUserMember(groupId!!, uid)
                    if (!stillMember) {
                        showLeftGroupBanner()
                        return@launch
                    }
                    isAdmin = firebase.isGroupAdmin(groupId!!, uid)
                    optionsMenu?.findItem(R.id.action_delete_group)?.isVisible = isAdmin
                } catch (_: Exception) {
                    // PERMISSION_DENIED means user is no longer a member of this group
                    showLeftGroupBanner()
                }
            }
        }

        // For DMs, check block status
        if (!isGroup) {
            lifecycleScope.launch {
                val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return@launch
                try {
                    if (firebase.isBlocked(uid, participantId)) {
                        showBlockedBanner()
                        return@launch
                    }
                } catch (_: Exception) {
                    // Permission denied or network error — proceed without block check
                }
            }
        }

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        loadBannerAd()
        applyWallpaper()

        val adapter = ChatAdapter(
            isGroup = isGroup,
            onPlayVoice = { path -> playVoiceNote(path) },
            onImageClick = { msg -> showFullImage(msg) },
            onLongPress = { msg -> showMessageActions(msg) }
        )
        binding.recyclerView.adapter = adapter
        setupSwipeToReply(adapter)
        setupJumpToBottom()
        binding.btnCancelReply.setOnClickListener { clearReply() }

        val myUid = FirebaseAuth.getInstance().currentUser?.uid ?: ""
        vm.getMessages(conversationId).observe(this) { messages ->
            val withDates = withDateSeparators(messages)
            adapter.submitList(withDates)
            if (withDates.isNotEmpty())
                binding.recyclerView.scrollToPosition(withDates.size - 1)
            // Mark newly arrived incoming messages as read (sends read receipts). Guarded so it
            // only runs when there's actually an unread incoming message, avoiding a re-emit loop.
            // Checked against the real messages, never the synthetic date rows.
            if (messages.any { it.senderId != myUid && !it.isRead })
                vm.markRead(conversationId)
        }
        vm.markRead(conversationId)

        binding.btnSend.setOnClickListener {
            val text = binding.etMessage.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            val reply = replyingTo
            val replyName = replyingToName
            if (isGroup) vm.sendGroupText(conversationId, groupId!!, text, myName, reply, replyName)
            else vm.sendText(conversationId, participantId, text, reply, replyName)
            binding.etMessage.setText("")
            clearReply()
        }

        binding.btnAttach.setOnClickListener { imagePickerLauncher.launch("image/*") }
        setupVoiceRecording()
        binding.btnCancelRecording.setOnClickListener { discardRecording() }
        binding.btnSendLockedRecording.setOnClickListener { finishAndSendRecording() }

        vm.error.observe(this) { err -> err?.let { toast(it) } }
    }

    // ── Jump to bottom ───────────────────────────────────────────────────

    /** Shows a small FAB once the user scrolls away from the newest message. */
    private fun setupJumpToBottom() {
        binding.fabJumpToBottom.setOnClickListener {
            binding.recyclerView.adapter?.itemCount?.let { count ->
                if (count > 0) binding.recyclerView.smoothScrollToPosition(count - 1)
            }
            binding.fabJumpToBottom.visibility = View.GONE
        }
        binding.recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                // canScrollVertically(1) is false only when already at the bottom.
                binding.fabJumpToBottom.visibility =
                    if (rv.canScrollVertically(1)) View.VISIBLE else View.GONE
            }
        })
    }

    // ── Date separators ──────────────────────────────────────────────────

    /**
     * Inserts a "Today" / "Yesterday" / "12 July 2026" row whenever the day changes.
     *
     * The separators are synthetic SYSTEM rows built for display only — they are never
     * written to the database, and they reuse the SYSTEM renderer (a centred grey pill),
     * which is exactly what a date separator should look like. They are marked isRead so
     * they can't be mistaken for unread incoming mail by the read-receipt check.
     */
    private fun withDateSeparators(
        messages: List<com.androidchat.app.data.local.entities.MessageEntity>
    ): List<com.androidchat.app.data.local.entities.MessageEntity> {
        if (messages.isEmpty()) return messages
        val out = ArrayList<com.androidchat.app.data.local.entities.MessageEntity>(messages.size + 4)
        var lastDay: String? = null
        for (m in messages) {
            val day = dayKey(m.timestamp)
            if (day != lastDay) {
                out += com.androidchat.app.data.local.entities.MessageEntity(
                    id = "date_${conversationId}_$day",
                    conversationId = conversationId,
                    senderId = "",
                    recipientId = "",
                    type = com.androidchat.app.data.local.entities.MessageType.SYSTEM,
                    text = dayLabel(m.timestamp),
                    timestamp = m.timestamp,
                    isRead = true
                )
                lastDay = day
            }
            out += m
        }
        return out
    }

    private fun dayKey(ts: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
            .format(java.util.Date(ts))

    private fun dayLabel(ts: Long): String {
        val today = dayKey(System.currentTimeMillis())
        val yesterday = dayKey(System.currentTimeMillis() - 24 * 60 * 60 * 1000L)
        return when (dayKey(ts)) {
            today -> "Today"
            yesterday -> "Yesterday"
            else -> java.text.SimpleDateFormat("d MMMM yyyy", java.util.Locale.getDefault())
                .format(java.util.Date(ts))
        }
    }

    // ── Reply ────────────────────────────────────────────────────────────

    /**
     * Swipe a bubble to the right to reply to it, like WhatsApp/Telegram.
     * The row springs back — nothing is ever actually dismissed.
     */
    private fun setupSwipeToReply(adapter: ChatAdapter) {
        val callback = object : androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(
            0, androidx.recyclerview.widget.ItemTouchHelper.RIGHT
        ) {
            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ) = false

            override fun getSwipeThreshold(viewHolder: RecyclerView.ViewHolder) = 0.35f

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val msg = adapter.messageAt(viewHolder.bindingAdapterPosition)
                // Snap the row back — this is a gesture, not a dismissal.
                adapter.notifyItemChanged(viewHolder.bindingAdapterPosition)
                // System notices aren't repliable.
                if (msg != null && msg.type != com.androidchat.app.data.local.entities.MessageType.SYSTEM) {
                    startReply(msg)
                }
            }
        }
        androidx.recyclerview.widget.ItemTouchHelper(callback).attachToRecyclerView(binding.recyclerView)
    }

    private fun startReply(msg: com.androidchat.app.data.local.entities.MessageEntity) {
        replyingTo = msg
        val me = FirebaseAuth.getInstance().currentUser?.uid
        // Resolve the author's name here: DM messages carry no senderName, so fall back
        // to the chat partner's name (or my own name for my own messages).
        replyingToName = when {
            msg.senderId == me -> myName.ifBlank { "You" }
            else -> msg.senderName ?: participantName
        }
        binding.tvReplyToSender.text = if (msg.senderId == me) "You" else replyingToName
        binding.tvReplyToText.text = when (msg.type) {
            com.androidchat.app.data.local.entities.MessageType.VOICE -> "🎤 Voice note"
            com.androidchat.app.data.local.entities.MessageType.IMAGE -> "📷 Photo"
            else -> msg.text ?: ""
        }
        binding.layoutReplyPreview.visibility = View.VISIBLE
        binding.etMessage.requestFocus()
    }

    private fun clearReply() {
        replyingTo = null
        replyingToName = null
        binding.layoutReplyPreview.visibility = View.GONE
    }

    /** Long-press a message: reply, copy, forward to another chat, or delete locally. */
    private fun showMessageActions(msg: com.androidchat.app.data.local.entities.MessageEntity) {
        if (msg.type == com.androidchat.app.data.local.entities.MessageType.SYSTEM) return
        val options = arrayOf("Reply", "Copy", "Forward", "Delete for me")
        AlertDialog.Builder(this)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> startReply(msg)
                    1 -> {
                        val clip = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clip.setPrimaryClip(
                            android.content.ClipData.newPlainText("message", msg.text ?: "")
                        )
                        toast("Copied")
                    }
                    2 -> showForwardPicker(msg)
                    3 -> vm.deleteMessageLocally(msg)
                }
            }
            .show()
    }

    /**
     * Forwards a message by re-sending its content to another chat. Text and photos are
     * supported; voice notes are not, because the audio file is local to this device and
     * re-uploading it would need the original recording path to still exist.
     */
    private fun showForwardPicker(msg: com.androidchat.app.data.local.entities.MessageEntity) {
        if (msg.type == com.androidchat.app.data.local.entities.MessageType.VOICE) {
            toast("Voice notes can't be forwarded"); return
        }
        lifecycleScope.launch {
            val targets = vm.getForwardTargets(conversationId)
            if (targets.isEmpty()) { toast("No other chats to forward to"); return@launch }
            val names = targets.map { it.participantName }.toTypedArray()
            AlertDialog.Builder(this@ChatActivity)
                .setTitle("Forward to")
                .setItems(names) { _, which ->
                    vm.forwardMessage(msg, targets[which], myName)
                    toast("Forwarded to ${targets[which].participantName}")
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    // ── Menu ─────────────────────────────────────────────────────────────

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (isGroup) {
            menuInflater.inflate(R.menu.menu_group_chat, menu)
            optionsMenu = menu
            // Show Delete Group only for admin (may already be loaded)
            menu.findItem(R.id.action_delete_group)?.isVisible = isAdmin
        } else {
            menuInflater.inflate(R.menu.menu_dm_chat, menu)
        }
        // Reflect the persisted speed rather than the hardcoded "1x" label
        menu.findItem(R.id.action_voice_speed)?.title = "Voice speed: ${formatSpeed(voiceSpeed())}"
        return true
    }

    private fun formatSpeed(speed: Float) = if (speed == 1f) "1x" else if (speed == 1.5f) "1.5x" else "2x"

    /**
     * Chat wallpaper — a solid colour stored per conversation in SharedPreferences.
     * Entirely local: no upload, no Firestore, no storage cost.
     */
    private fun showWallpaperPicker() {
        val names = arrayOf("Default", "Soft Teal", "Warm Sand", "Cool Grey", "Deep Navy", "Black")
        val colors = arrayOf(null, "#D9EFEA", "#F5EBDC", "#E8EAED", "#1F2A38", "#000000")
        AlertDialog.Builder(this)
            .setTitle("Chat Wallpaper")
            .setItems(names) { _, which ->
                val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
                val key = "wallpaper_$conversationId"
                if (colors[which] == null) prefs.edit().remove(key).apply()
                else prefs.edit().putString(key, colors[which]).apply()
                applyWallpaper()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyWallpaper() {
        if (!::conversationId.isInitialized) return
        val hex = getSharedPreferences("app_prefs", MODE_PRIVATE)
            .getString("wallpaper_$conversationId", null)
        val color = if (hex != null) android.graphics.Color.parseColor(hex)
                    else ContextCompat.getColor(this, R.color.background)
        binding.recyclerView.setBackgroundColor(color)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {

            // ── Shared ───────────────────────────────────────────────────
            R.id.action_search_chat -> {
                startActivity(Intent(this, com.androidchat.app.ui.search.SearchActivity::class.java).apply {
                    putExtra(com.androidchat.app.ui.search.SearchActivity.EXTRA_CONVERSATION_ID, conversationId)
                })
                true
            }
            R.id.action_voice_speed -> {
                val speed = cycleVoiceSpeed()
                item.title = "Voice speed: ${formatSpeed(speed)}"
                toast("Voice notes will play at ${formatSpeed(speed)}")
                true
            }
            R.id.action_wallpaper -> { showWallpaperPicker(); true }

            // ── DM menu ──────────────────────────────────────────────────
            R.id.action_add_to_group -> { showAddToGroupDialog(); true }
            R.id.action_clear_chat   -> confirmClearChat()
            R.id.action_delete_chat  -> confirmDeleteChat()
            R.id.action_block_user   -> confirmBlockUser()
            R.id.action_report_user  -> showReportDialog()

            // ── Group menu ───────────────────────────────────────────────
            R.id.action_group_info -> {
                startActivity(Intent(this, GroupInfoActivity::class.java).apply {
                    putExtra(GroupInfoActivity.EXTRA_GROUP_ID, groupId)
                    putExtra(GroupInfoActivity.EXTRA_GROUP_NAME, participantName)
                })
                true
            }
            R.id.action_add_member      -> { showAddMemberDialog(); true }
            R.id.action_clear_group_chat -> confirmClearChat()
            R.id.action_leave_group     -> confirmLeaveGroup()
            R.id.action_delete_group    -> confirmDeleteGroup()

            else -> super.onOptionsItemSelected(item)
        }
    }

    // ── DM actions ───────────────────────────────────────────────────────

    private fun confirmClearChat(): Boolean {
        AlertDialog.Builder(this)
            .setTitle("Clear Chat")
            .setMessage("Clear all messages in this chat?")
            .setPositiveButton("Clear") { _, _ ->
                vm.clearConversation(conversationId)
                toast("Chat cleared")
            }
            .setNegativeButton("Cancel", null)
            .show()
        return true
    }

    private fun confirmDeleteChat(): Boolean {
        AlertDialog.Builder(this)
            .setTitle("Delete Chat")
            .setMessage("Delete this chat? Your messages will be removed locally.")
            .setPositiveButton("Delete") { _, _ ->
                vm.deleteConversation(conversationId)
                finish()
            }
            .setNegativeButton("Cancel", null)
            .show()
        return true
    }

    private fun confirmBlockUser(): Boolean {
        AlertDialog.Builder(this)
            .setTitle("Block User")
            .setMessage("Block $participantName? You won't receive messages from them.")
            .setPositiveButton("Block") { _, _ ->
                lifecycleScope.launch {
                    try {
                        val myUid = FirebaseAuth.getInstance().currentUser?.uid ?: return@launch
                        firebase.blockUser(myUid, participantId)
                        toast("$participantName has been blocked")
                        // Immediately switch the chat to read-only so no further messages can be sent.
                        showBlockedBanner()
                    } catch (e: Exception) {
                        toast("Failed to block user")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
        return true
    }

    private fun showReportDialog(): Boolean {
        val reasons = arrayOf("Spam", "Harassment", "Inappropriate content", "Fake account", "Other")
        AlertDialog.Builder(this)
            .setTitle("Report $participantName")
            .setItems(reasons) { _, which ->
                lifecycleScope.launch {
                    try {
                        val myUid = FirebaseAuth.getInstance().currentUser?.uid ?: return@launch
                        firebase.reportUser(myUid, participantId, reasons[which])
                        toast("Report submitted. Thank you.")
                    } catch (e: Exception) {
                        toast("Failed to submit report")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
        return true
    }

    /** Show groups the current user admins — add the DM contact to the selected group */
    private fun showAddToGroupDialog() {
        lifecycleScope.launch {
            try {
                val myUid = FirebaseAuth.getInstance().currentUser?.uid ?: return@launch
                val allGroupIds = firebase.getUserGroups(myUid)
                if (allGroupIds.isEmpty()) { toast("You have no groups"); return@launch }

                // Only groups where current user is admin
                val adminGroups = allGroupIds.mapNotNull { gid ->
                    if (firebase.isGroupAdmin(gid, myUid)) firebase.getGroup(gid) else null
                }
                if (adminGroups.isEmpty()) { toast("You are not admin of any group"); return@launch }

                val names = adminGroups.map { it["name"] as? String ?: "Group" }.toTypedArray()
                AlertDialog.Builder(this@ChatActivity)
                    .setTitle("Add $participantName to group")
                    .setItems(names) { _, which ->
                        val group = adminGroups[which]
                        val gid = group["id"] as? String ?: return@setItems
                        val gName = group["name"] as? String ?: ""
                        lifecycleScope.launch {
                            try {
                                firebase.addMemberToGroup(gid, gName, participantId, myName)
                                toast("Invitation sent to $participantName")
                            } catch (e: Exception) {
                                toast("Failed to send invitation")
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } catch (e: Exception) {
                toast("Failed to load groups")
            }
        }
    }

    // ── Group actions ────────────────────────────────────────────────────

    private fun showAddMemberDialog() {
        lifecycleScope.launch {
            try {
                val allUsers = firebase.getAllUsers()
                if (allUsers.isEmpty()) { toast("No users found"); return@launch }

                val names = allUsers.map {
                    (it["displayName"] as? String ?: "?") + " (@${it["username"] as? String ?: ""})"
                }.toTypedArray()

                AlertDialog.Builder(this@ChatActivity)
                    .setTitle("Add Member")
                    .setItems(names) { _, which ->
                        val user = allUsers[which]
                        val targetUid = user["uid"] as? String ?: return@setItems
                        val targetName = user["displayName"] as? String ?: "User"
                        lifecycleScope.launch {
                            try {
                                firebase.addMemberToGroup(groupId!!, participantName, targetUid, myName)
                                toast("Invitation sent to $targetName")
                            } catch (e: Exception) {
                                toast("Failed: ${e.message}")
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } catch (e: Exception) {
                toast("Failed to load users")
            }
        }
    }

    private fun confirmLeaveGroup(): Boolean {
        AlertDialog.Builder(this)
            .setTitle("Leave Group")
            .setMessage("Leave \"$participantName\"? You can still delete your chat history afterwards.")
            .setPositiveButton("Leave") { _, _ ->
                lifecycleScope.launch {
                    try {
                        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return@launch
                        firebase.leaveGroup(uid, groupId!!)
                        vm.markGroupLeft(groupId!!)
                        toast("You left the group")
                        finish()
                    } catch (e: Exception) {
                        toast("Failed to leave group")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
        return true
    }

    private fun showLeftGroupBanner() {
        binding.layoutNormalInput.visibility = View.GONE
        binding.layoutRecordingBar.visibility = View.GONE
        binding.layoutLockedRecording.visibility = View.GONE

        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.parseColor("#9B0C1E"))
            setPadding(24, 16, 24, 16)
        }
        val label = android.widget.TextView(this).apply {
            text = "You have left this group."
            setTextColor(android.graphics.Color.WHITE)
            textSize = 13f
            gravity = android.view.Gravity.CENTER
        }
        val btnDelete = android.widget.Button(this).apply {
            text = "Delete Group Chat"
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(android.graphics.Color.parseColor("#CE1126"))
            setPadding(24, 8, 24, 8)
            setOnClickListener {
                AlertDialog.Builder(this@ChatActivity)
                    .setTitle("Delete Group Chat")
                    .setMessage("Remove this group from your chats list?")
                    .setPositiveButton("Delete") { _, _ ->
                        vm.deleteConversation(conversationId)
                        finish()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        container.addView(label)
        container.addView(btnDelete, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 12 })

        (binding.root as? android.view.ViewGroup)?.addView(
            container,
            android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun showBlockedBanner() {
        binding.layoutNormalInput.visibility = View.GONE
        val banner = android.widget.TextView(this).apply {
            text = "You cannot send messages to this user."
            setTextColor(android.graphics.Color.WHITE)
            textSize = 13f
            setPadding(24, 16, 24, 16)
            setBackgroundColor(android.graphics.Color.parseColor("#9B0C1E"))
            gravity = android.view.Gravity.CENTER
        }
        (binding.root as? android.view.ViewGroup)?.addView(
            banner,
            android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun confirmDeleteGroup(): Boolean {
        AlertDialog.Builder(this)
            .setTitle("Delete Group")
            .setMessage("Permanently delete \"$participantName\" for all members?")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    try {
                        firebase.deleteGroup(groupId!!)
                        vm.deleteConversation(conversationId)
                        toast("Group deleted")
                        finish()
                    } catch (e: Exception) {
                        toast("Failed to delete group")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
        return true
    }

    // ── Voice lock ───────────────────────────────────────────────────────

    private fun setupVoiceRecording() {
        binding.btnVoice.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    touchStartY = event.rawY
                    isRecordingLocked = false
                    startRecording()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isRecordingLocked) {
                        val deltaDp = (touchStartY - event.rawY) / resources.displayMetrics.density
                        if (deltaDp >= LOCK_THRESHOLD_DP) {
                            isRecordingLocked = true
                            lockRecording()
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!isRecordingLocked) finishAndSendRecording()
                }
            }
            true
        }
    }

    private fun startRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO); return
        }
        val dir = File(filesDir, "voice_notes").apply { mkdirs() }
        voiceFile = File(dir, "recording_${System.currentTimeMillis()}.m4a")
        // prepare()/start() can throw if the mic is busy (a call, another recorder) or the
        // codec is unavailable on the device — guard so it shows a toast instead of crashing.
        try {
            @Suppress("DEPRECATION")
            recorder = MediaRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(44100)
                setAudioEncodingBitRate(96000)
                setOutputFile(voiceFile!!.absolutePath)
                prepare()
                start()
            }
        } catch (e: Exception) {
            try { recorder?.release() } catch (_: Exception) {}
            recorder = null
            voiceFile?.delete()
            restoreNormalInput()
            toast("Couldn't start recording — is the microphone in use?")
            return
        }
        recordingStartMs = SystemClock.elapsedRealtime()
        binding.layoutNormalInput.visibility = View.GONE
        binding.layoutRecordingBar.visibility = View.VISIBLE
        binding.layoutLockedRecording.visibility = View.GONE
        binding.chronometerRecording.base = SystemClock.elapsedRealtime()
        binding.chronometerRecording.start()
        binding.btnVoice.postDelayed({ if (!isRecordingLocked) finishAndSendRecording() }, MAX_RECORDING_MS)
    }

    private fun lockRecording() {
        binding.layoutRecordingBar.visibility = View.GONE
        binding.layoutLockedRecording.visibility = View.VISIBLE
        binding.chronometerLocked.base = recordingStartMs
        binding.chronometerLocked.start()
    }

    private fun finishAndSendRecording() {
        val durationMs = SystemClock.elapsedRealtime() - recordingStartMs
        stopRecorder(); restoreNormalInput()
        val file = voiceFile ?: return
        if (durationMs < 500) { file.delete(); return }
        if (isGroup) vm.sendGroupVoice(conversationId, groupId!!, file, durationMs, myName)
        else vm.sendVoice(conversationId, participantId, file, durationMs)
        isRecordingLocked = false
    }

    private fun discardRecording() {
        stopRecorder(); voiceFile?.delete(); restoreNormalInput(); isRecordingLocked = false
    }

    private fun stopRecorder() {
        binding.chronometerRecording.stop(); binding.chronometerLocked.stop()
        try { recorder?.apply { stop(); release() } } catch (_: Exception) { voiceFile?.delete() }
        finally { recorder = null }
    }

    private fun restoreNormalInput() {
        binding.layoutNormalInput.visibility = View.VISIBLE
        binding.layoutRecordingBar.visibility = View.GONE
        binding.layoutLockedRecording.visibility = View.GONE
    }

    // ── Image ────────────────────────────────────────────────────────────

    private fun handlePickedImage(uri: Uri) {
        try {
            val stream: InputStream = contentResolver.openInputStream(uri) ?: return
            val original = BitmapFactory.decodeStream(stream); stream.close()
            val scaled = scaleBitmap(original, 720)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            if (out.size() > 700_000) { toast("Image too large. Pick a smaller photo."); return }
            val base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            if (isGroup) vm.sendGroupImage(conversationId, groupId!!, base64, myName)
            else vm.sendImage(conversationId, participantId, base64)
        } catch (_: Exception) { toast("Failed to send image") }
    }

    private fun scaleBitmap(bitmap: Bitmap, maxWidth: Int): Bitmap {
        if (bitmap.width <= maxWidth) return bitmap
        val ratio = maxWidth.toFloat() / bitmap.width
        return Bitmap.createScaledBitmap(bitmap, maxWidth, (bitmap.height * ratio).toInt(), true)
    }

    /** Opens a tapped photo full-screen on a black backdrop, with pinch-to-zoom. Tap to close. */
    private fun showFullImage(msg: com.androidchat.app.data.local.entities.MessageEntity) {
        val imageView = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Photos live on disk; legacy ones may still only exist as base64 in the DB.
        val path = msg.imagePath
        val legacy = msg.imageBase64
        when {
            !path.isNullOrEmpty() ->
                com.bumptech.glide.Glide.with(this).load(File(path)).into(imageView)
            !legacy.isNullOrEmpty() ->
                com.bumptech.glide.Glide.with(this)
                    .load(Base64.decode(legacy, Base64.NO_WRAP)).into(imageView)
            else -> { toast("Couldn't open image"); return }
        }

        val dialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)

        // Pinch-to-zoom (1x–5x) and drag while zoomed; a single tap closes the viewer.
        var scale = 1f
        var transX = 0f
        var transY = 0f
        val scaleDetector = android.view.ScaleGestureDetector(this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                    scale = (scale * d.scaleFactor).coerceIn(1f, 5f)
                    imageView.scaleX = scale
                    imageView.scaleY = scale
                    if (scale == 1f) { transX = 0f; transY = 0f
                        imageView.translationX = 0f; imageView.translationY = 0f }
                    return true
                }
            })
        val tapDetector = android.view.GestureDetector(this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean { dialog.dismiss(); return true }
            })
        var lastX = 0f
        var lastY = 0f
        imageView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            tapDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lastX = event.rawX; lastY = event.rawY }
                MotionEvent.ACTION_MOVE -> if (scale > 1f) {
                    transX += event.rawX - lastX; transY += event.rawY - lastY
                    imageView.translationX = transX; imageView.translationY = transY
                    lastX = event.rawX; lastY = event.rawY
                }
            }
            true
        }

        val container = android.widget.FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            isClickable = true
            setOnClickListener { dialog.dismiss() }
            addView(imageView)
        }

        dialog.setContentView(container)
        dialog.show()
    }

    // ── Voice playback ───────────────────────────────────────────────────

    /** Cycles 1x → 1.5x → 2x. Persisted so it survives leaving the chat. */
    private fun cycleVoiceSpeed(): Float {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        val next = when (prefs.getFloat("voice_speed", 1f)) {
            1f -> 1.5f
            1.5f -> 2f
            else -> 1f
        }
        prefs.edit().putFloat("voice_speed", next).apply()
        player?.setPlaybackSpeed(next)
        return next
    }

    private fun voiceSpeed(): Float =
        getSharedPreferences("app_prefs", MODE_PRIVATE).getFloat("voice_speed", 1f)

    private fun playVoiceNote(path: String) {
        player?.release()
        player = ExoPlayer.Builder(this).build().apply {
            setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(File(path))))
            setPlaybackSpeed(voiceSpeed())
            prepare(); play()
        }
    }

    // ── Ads ──────────────────────────────────────────────────────────────

    private fun loadBannerAd() {
        val adView = AdView(this).apply {
            adUnitId = Constants.ADMOB_BANNER_CHAT
            setAdSize(AdSize.BANNER)
        }
        binding.adContainer.addView(adView)
        adView.loadAd(AdRequest.Builder().build())
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    override fun onResume() {
        super.onResume()
        // Suppress notifications for the conversation the user is looking at.
        // conversationId is lateinit and onCreate can bail out before setting it.
        if (::conversationId.isInitialized) {
            ActiveChat.conversationId = conversationId
            restoreDraft()
        }
    }

    override fun onPause() {
        if (::conversationId.isInitialized) {
            if (ActiveChat.conversationId == conversationId) ActiveChat.conversationId = null
            saveDraft()
        }
        super.onPause()
    }

    /** Unsent text is kept per chat so leaving mid-message doesn't lose it. Local only. */
    private fun saveDraft() {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        val text = binding.etMessage.text.toString()
        if (text.isBlank()) prefs.edit().remove("draft_$conversationId").apply()
        else prefs.edit().putString("draft_$conversationId", text).apply()
    }

    private fun restoreDraft() {
        if (binding.etMessage.text.isNullOrEmpty()) {
            getSharedPreferences("app_prefs", MODE_PRIVATE)
                .getString("draft_$conversationId", null)
                ?.let { binding.etMessage.setText(it); binding.etMessage.setSelection(it.length) }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        recorder?.release()
        player?.release()
    }
}
