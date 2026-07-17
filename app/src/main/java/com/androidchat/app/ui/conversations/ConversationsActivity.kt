package com.androidchat.app.ui.conversations

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.androidchat.app.service.MessageListenerService
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.androidchat.app.R
import com.androidchat.app.data.local.entities.ConversationEntity
import com.androidchat.app.data.remote.FirebaseRepository
import com.androidchat.app.databinding.ActivityConversationsBinding
import com.androidchat.app.databinding.ItemPersonBinding
import com.androidchat.app.ui.auth.LoginActivity
import com.androidchat.app.ui.chat.ChatActivity
import com.androidchat.app.ui.group.CreateGroupActivity
import com.androidchat.app.ui.group.GroupInfoActivity
import com.androidchat.app.ui.profile.ProfileActivity
import com.androidchat.app.ui.support.SupportActivity
import com.androidchat.app.utils.Constants
import com.androidchat.app.utils.toast
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import androidx.appcompat.app.AppCompatDelegate
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

class ConversationsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityConversationsBinding
    private val vm: ConversationsViewModel by viewModels()
    private val firebase = FirebaseRepository()
    private var myDisplayName: String = ""

    // People tab data
    private var allUsers: List<Map<String, Any>> = emptyList()
    private var pendingInvitations: List<Map<String, Any>> = emptyList()
    private lateinit var peopleAdapter: PeopleAdapter
    private var invitationListener: com.google.firebase.firestore.ListenerRegistration? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityConversationsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.bottomNav.setPadding(0, 0, 0, bars.bottom)
            insets
        }

        // Ask for ad consent before loading ads (required by AdMob for EU/UK users;
        // a no-op elsewhere). Ads still load either way — consent only controls
        // whether they're personalised.
        com.androidchat.app.utils.AdConsentManager.ensureConsent(this)

        loadBannerAd()
        requestBatteryOptimizationExemption()
        startMessageListenerService()
        showFirstRunNoticeIfNeeded()

        // Fetch my name + register this device for push notifications
        lifecycleScope.launch {
            val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return@launch
            myDisplayName = firebase.getUserProfile(uid)?.get("displayName") as? String ?: ""
            // Store the FCM token privately so the push relay can reach this device.
            runCatching {
                val token = com.google.firebase.messaging.FirebaseMessaging.getInstance()
                    .token.await()
                firebase.saveFcmToken(uid, token)
            }
        }

        // Chats tab (DMs only)
        val adapter = ConversationsAdapter(
            onClick = { conv -> openConversation(conv) },
            onDelete = { conv -> vm.deleteConversation(conv.id) },
            onClear  = { conv -> vm.clearConversation(conv.id) },
            onPin    = { conv, pin  -> vm.setPinned(conv.id, pin); toast(if (pin) "Pinned" else "Unpinned") },
            onMute   = { conv, mute -> vm.setMuted(conv.id, mute); toast(if (mute) "Muted" else "Unmuted") }
        )
        binding.recyclerView.adapter = adapter
        vm.dmConversations.observe(this) { list ->
            adapter.submitList(list)
            binding.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }

        // Groups tab
        val groupsAdapter = ConversationsAdapter(
            onClick = { conv -> openConversation(conv) },
            onDelete = { conv -> vm.deleteConversation(conv.id) },
            onClear  = { conv -> vm.clearConversation(conv.id) },
            onPin    = { conv, pin  -> vm.setPinned(conv.id, pin); toast(if (pin) "Pinned" else "Unpinned") },
            onMute   = { conv, mute -> vm.setMuted(conv.id, mute); toast(if (mute) "Muted" else "Unmuted") }
        )
        binding.rvGroups.adapter = groupsAdapter
        vm.groupConversations.observe(this) { list ->
            groupsAdapter.submitList(list)
            binding.tvGroupsEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }

        // People tab
        peopleAdapter = PeopleAdapter(emptyList()) { user -> startChatWithUser(user) }
        binding.rvPeople.adapter = peopleAdapter
        binding.etPeopleSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterPeople(s.toString())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        // Invitations banner
        listenForInvitations()

        binding.btnViewInvitations.setOnClickListener { showInvitationsDialog() }

        // Bottom navigation
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_chats -> {
                    binding.layoutChats.visibility = View.VISIBLE
                    binding.layoutGroups.visibility = View.GONE
                    binding.layoutPeople.visibility = View.GONE
                    binding.fab.visibility = View.VISIBLE
                    binding.fab.setOnClickListener { showNewChatOptions() }
                    true
                }
                R.id.nav_groups -> {
                    binding.layoutChats.visibility = View.GONE
                    binding.layoutGroups.visibility = View.VISIBLE
                    binding.layoutPeople.visibility = View.GONE
                    binding.fab.visibility = View.VISIBLE
                    binding.fab.setOnClickListener {
                        startActivity(Intent(this, CreateGroupActivity::class.java).apply {
                            putExtra("my_name", myDisplayName)
                        })
                    }
                    true
                }
                R.id.nav_people -> {
                    binding.layoutChats.visibility = View.GONE
                    binding.layoutGroups.visibility = View.GONE
                    binding.layoutPeople.visibility = View.VISIBLE
                    binding.fab.visibility = View.GONE
                    loadPeople()
                    true
                }
                else -> false
            }
        }
        binding.fab.setOnClickListener { showNewChatOptions() }
        binding.bottomNav.selectedItemId = R.id.nav_chats
    }

    /**
     * One-time notice about the app's privacy-first storage model, so "my history
     * disappeared on my new phone" is expected behaviour instead of a bad review.
     */
    private fun showFirstRunNoticeIfNeeded() {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("storage_notice_shown", false)) return
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.storage_notice_title))
            .setMessage(getString(R.string.storage_notice_body))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                prefs.edit().putBoolean("storage_notice_shown", true).apply()
            }
            .setCancelable(false)
            .show()
    }

    private fun loadPeople() {
        lifecycleScope.launch {
            try {
                allUsers = firebase.getAllUsers()
                filterPeople(binding.etPeopleSearch.text.toString())
            } catch (e: Exception) {
                toast("Failed to load users")
            }
        }
    }

    private fun filterPeople(query: String) {
        val filtered = if (query.isBlank()) allUsers
        else allUsers.filter { user ->
            val name = (user["displayName"] as? String ?: "").lowercase()
            val username = (user["username"] as? String ?: "").lowercase()
            name.contains(query.lowercase()) || username.contains(query.lowercase())
        }
        peopleAdapter.updateList(filtered)
        binding.tvPeopleEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun startChatWithUser(user: Map<String, Any>) {
        val uid  = user["uid"] as? String ?: return
        val name = user["displayName"] as? String ?: "Unknown"
        vm.startNewConversation(uid, name) { convId, partId, partName ->
            startActivity(Intent(this, ChatActivity::class.java).apply {
                putExtra(ChatActivity.EXTRA_CONVERSATION_ID, convId)
                putExtra(ChatActivity.EXTRA_PARTICIPANT_ID, partId)
                putExtra(ChatActivity.EXTRA_PARTICIPANT_NAME, partName)
                putExtra(ChatActivity.EXTRA_IS_GROUP, false)
                putExtra(ChatActivity.EXTRA_MY_NAME, myDisplayName)
            })
        }
    }

    private fun listenForInvitations() {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        invitationListener = firebase.listenForInvitations(uid) { invite ->
            runOnUiThread {
                if (pendingInvitations.none { it["groupId"] == invite["groupId"] }) {
                    pendingInvitations = pendingInvitations + invite
                    updateInvitationBanner()
                }
            }
        }
    }

    override fun onDestroy() {
        invitationListener?.remove()
        invitationListener = null
        super.onDestroy()
    }

    private fun updateInvitationBanner() {
        if (pendingInvitations.isEmpty()) {
            binding.layoutInvitations.visibility = View.GONE
        } else {
            binding.layoutInvitations.visibility = View.VISIBLE
            val count = pendingInvitations.size
            binding.tvInvitationCount.text = "You have $count group invitation${if (count > 1) "s" else ""}"
        }
    }

    private fun showInvitationsDialog() {
        if (pendingInvitations.isEmpty()) return
        val myUid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        val invite = pendingInvitations.first()
        val groupName = invite["groupName"] as? String ?: "Unknown"
        val inviterName = invite["invitedByName"] as? String ?: "Someone"
        val groupId = invite["groupId"] as? String ?: return

        AlertDialog.Builder(this)
            .setTitle("Group Invitation")
            .setMessage("$inviterName invited you to join \"$groupName\"")
            .setPositiveButton("Accept") { _, _ ->
                lifecycleScope.launch {
                    try {
                        firebase.acceptInvitation(myUid, groupId)
                        pendingInvitations = pendingInvitations.filter { it["groupId"] != groupId }
                        updateInvitationBanner()
                        vm.createGroupConversation(groupId, groupName) { conv ->
                            toast("Joined \"$groupName\"")
                            startActivity(Intent(this@ConversationsActivity, ChatActivity::class.java).apply {
                                putExtra(ChatActivity.EXTRA_CONVERSATION_ID, conv.id)
                                putExtra(ChatActivity.EXTRA_PARTICIPANT_ID, groupId)
                                putExtra(ChatActivity.EXTRA_PARTICIPANT_NAME, groupName)
                                putExtra(ChatActivity.EXTRA_IS_GROUP, true)
                                putExtra(ChatActivity.EXTRA_GROUP_ID, groupId)
                                putExtra(ChatActivity.EXTRA_MY_NAME, myDisplayName)
                            })
                        }
                    } catch (e: Exception) { toast(e.message ?: "Failed to accept") }
                }
            }
            .setNegativeButton("Decline") { _, _ ->
                lifecycleScope.launch {
                    try {
                        firebase.declineInvitation(myUid, groupId)
                        pendingInvitations = pendingInvitations.filter { it["groupId"] != groupId }
                        updateInvitationBanner()
                        toast("Invitation declined")
                    } catch (e: Exception) { toast(e.message ?: "Failed to decline") }
                }
            }
            .show()
    }

    private fun openConversation(conv: ConversationEntity) {
        startActivity(Intent(this, ChatActivity::class.java).apply {
            putExtra(ChatActivity.EXTRA_CONVERSATION_ID, conv.id)
            putExtra(ChatActivity.EXTRA_PARTICIPANT_ID, if (conv.isGroup) conv.groupId ?: conv.participantId else conv.participantId)
            putExtra(ChatActivity.EXTRA_PARTICIPANT_NAME, conv.participantName)
            putExtra(ChatActivity.EXTRA_IS_GROUP, conv.isGroup)
            putExtra(ChatActivity.EXTRA_GROUP_ID, conv.groupId)
            putExtra(ChatActivity.EXTRA_MY_NAME, myDisplayName)
            putExtra(ChatActivity.EXTRA_IS_LEFT_GROUP, conv.isLeftGroup)
        })
    }

    private fun showNewChatOptions() {
        AlertDialog.Builder(this)
            .setTitle("Start a conversation")
            .setItems(arrayOf("New Private Chat", "New Group")) { _, which ->
                when (which) {
                    0 -> showNewChatDialog()
                    1 -> startActivity(Intent(this, CreateGroupActivity::class.java).apply {
                        putExtra("my_name", myDisplayName)
                    })
                }
            }.show()
    }

    private fun showNewChatDialog() {
        NewConversationDialog { uid, name, _ ->
            vm.startNewConversation(uid, name) { convId, partId, partName ->
                startActivity(Intent(this, ChatActivity::class.java).apply {
                    putExtra(ChatActivity.EXTRA_CONVERSATION_ID, convId)
                    putExtra(ChatActivity.EXTRA_PARTICIPANT_ID, partId)
                    putExtra(ChatActivity.EXTRA_PARTICIPANT_NAME, partName)
                    putExtra(ChatActivity.EXTRA_IS_GROUP, false)
                    putExtra(ChatActivity.EXTRA_MY_NAME, myDisplayName)
                })
            }
        }.show(supportFragmentManager, NewConversationDialog.TAG)
    }

    private fun startMessageListenerService() {
        val intent = Intent(this, MessageListenerService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // Only ask once — re-prompting on every launch is hostile and a Play policy risk
            val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
            if (prefs.getBoolean("battery_exemption_asked", false)) return
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    })
                    prefs.edit().putBoolean("battery_exemption_asked", true).apply()
                } catch (_: Exception) {}
            }
        }
    }

    private fun loadBannerAd() {
        val adView = AdView(this).apply {
            adUnitId = Constants.ADMOB_BANNER_CONVERSATIONS
            setAdSize(AdSize.BANNER)
        }
        binding.adContainer.addView(adView)
        adView.loadAd(AdRequest.Builder().build())
    }

    // NOTE: the app-open interstitial was removed — showing an interstitial at app
    // launch violates AdMob policy and risks account suspension. Banner ads remain.

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_conversations, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_search -> {
                startActivity(Intent(this, com.androidchat.app.ui.search.SearchActivity::class.java)); true
            }
            R.id.action_profile -> { startActivity(Intent(this, ProfileActivity::class.java)); true }
            R.id.action_blocked_users -> { startActivity(Intent(this, com.androidchat.app.ui.profile.BlockedUsersActivity::class.java)); true }
            R.id.action_support -> { startActivity(Intent(this, SupportActivity::class.java)); true }
            R.id.action_dark_theme -> {
                val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
                val isDark = prefs.getBoolean("dark_mode", false)
                val newMode = if (isDark) {
                    AppCompatDelegate.MODE_NIGHT_NO
                } else {
                    AppCompatDelegate.MODE_NIGHT_YES
                }
                prefs.edit().putBoolean("dark_mode", !isDark).apply()
                AppCompatDelegate.setDefaultNightMode(newMode)
                true
            }
            R.id.action_logout  -> {
                FirebaseAuth.getInstance().signOut()
                startActivity(Intent(this, LoginActivity::class.java))
                finishAffinity(); true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // ── People Adapter ────────────────────────────────────────────────────────

    inner class PeopleAdapter(
        private var users: List<Map<String, Any>>,
        private val onChat: (Map<String, Any>) -> Unit
    ) : RecyclerView.Adapter<PeopleAdapter.VH>() {

        inner class VH(val b: ItemPersonBinding) : RecyclerView.ViewHolder(b.root)

        fun updateList(list: List<Map<String, Any>>) { users = list; notifyDataSetChanged() }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemPersonBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = users.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val user = users[position]
            holder.b.tvName.text = user["displayName"] as? String ?: "Unknown"
            holder.b.tvUsername.text = "@${user["username"] as? String ?: ""}"
            holder.b.btnChat.setOnClickListener { onChat(user) }
        }
    }
}
