package com.androidchat.app.ui.group

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.androidchat.app.data.remote.FirebaseRepository
import com.androidchat.app.data.repository.ChatRepository
import com.androidchat.app.databinding.ActivityCreateGroupBinding
import com.androidchat.app.ui.chat.ChatActivity
import com.androidchat.app.utils.toast
import com.google.android.material.chip.Chip
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.launch
import java.util.UUID

class CreateGroupActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCreateGroupBinding
    private val firebase = FirebaseRepository()
    private val repo by lazy { ChatRepository(this) }

    // uid → displayName
    private val members = mutableMapOf<String, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCreateGroupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        binding.btnAddMember.setOnClickListener { showMemberPicker() }
        binding.btnCreateGroup.setOnClickListener { createGroup() }
    }

    /**
     * Shows a searchable list of all registered users (optionally pre-filtered by the text
     * typed in the search box). Picking a user adds them as a member chip. This replaces the
     * old exact email/@username lookup, which failed whenever the text wasn't an exact match.
     */
    private fun showMemberPicker() {
        setLoading(true)
        lifecycleScope.launch {
            try {
                val myUid = FirebaseAuth.getInstance().currentUser?.uid
                val query = binding.etMemberSearch.text.toString().trim().lowercase()

                val candidates = firebase.getAllUsers()
                    .filter { (it["uid"] as? String) != myUid }
                    .filter { !members.containsKey(it["uid"] as? String) }
                    .filter { user ->
                        if (query.isEmpty()) return@filter true
                        val name = (user["displayName"] as? String ?: "").lowercase()
                        val username = (user["username"] as? String ?: "").lowercase()
                        name.contains(query) || username.contains(query)
                    }
                setLoading(false)

                if (candidates.isEmpty()) { toast("No users found to add"); return@launch }

                val labels = candidates.map {
                    (it["displayName"] as? String ?: "?") + " (@${it["username"] as? String ?: ""})"
                }.toTypedArray()

                androidx.appcompat.app.AlertDialog.Builder(this@CreateGroupActivity)
                    .setTitle("Add Member")
                    .setItems(labels) { _, which ->
                        val user = candidates[which]
                        val uid  = user["uid"] as? String ?: return@setItems
                        val name = user["displayName"] as? String ?: "User"
                        members[uid] = name
                        binding.etMemberSearch.setText("")
                        addChip(uid, name)
                        updateMemberCount()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } catch (e: Exception) {
                setLoading(false)
                toast(e.message ?: "Failed to load users")
            }
        }
    }

    private fun addChip(uid: String, name: String) {
        val chip = Chip(this).apply {
            text = name
            isCloseIconVisible = true
            setOnCloseIconClickListener {
                members.remove(uid)
                binding.chipGroupMembers.removeView(this)
                updateMemberCount()
            }
        }
        binding.chipGroupMembers.addView(chip)
    }

    private fun updateMemberCount() {
        binding.tvMemberCount.text = "${members.size} member${if (members.size == 1) "" else "s"} added"
    }

    private fun createGroup() {
        val groupName = binding.etGroupName.text.toString().trim()
        if (groupName.isEmpty()) { toast("Enter a group name"); return }
        if (members.isEmpty()) { toast("Add at least one member"); return }

        val myUid  = FirebaseAuth.getInstance().currentUser?.uid ?: return
        val myData = intent.getStringExtra("my_name") ?: ""

        setLoading(true)
        lifecycleScope.launch {
            try {
                // Include self in the group
                val myName = myData.ifEmpty {
                    firebase.getUserProfile(myUid)?.get("displayName") as? String ?: ""
                }
                val allMembers = mutableMapOf<String, String>()
                allMembers[myUid] = myName
                allMembers.putAll(members)

                val groupId = UUID.randomUUID().toString()
                // Only the creator starts as a member; invitees join when they accept.
                firebase.createGroup(groupId, groupName, listOf(myUid), allMembers)

                // Send invitations to all members except self
                firebase.sendGroupInvitations(groupId, groupName, allMembers.keys.toList(), myName)

                // Create local conversation entry (creator joins immediately, others via invitation)
                val conv = repo.getOrCreateGroupConversation(groupId, groupName)

                setLoading(false)
                // Open group chat
                val intent = Intent(this@CreateGroupActivity, ChatActivity::class.java).apply {
                    putExtra(ChatActivity.EXTRA_CONVERSATION_ID, conv.id)
                    putExtra(ChatActivity.EXTRA_PARTICIPANT_ID, groupId)
                    putExtra(ChatActivity.EXTRA_PARTICIPANT_NAME, groupName)
                    putExtra(ChatActivity.EXTRA_IS_GROUP, true)
                    putExtra(ChatActivity.EXTRA_GROUP_ID, groupId)
                    putExtra(ChatActivity.EXTRA_MY_NAME, myName)
                }
                startActivity(intent)
                finish()
            } catch (e: Exception) {
                setLoading(false)
                toast(e.message ?: "Failed to create group")
            }
        }
    }

    private fun setLoading(loading: Boolean) {
        binding.progressBar.visibility = if (loading) View.VISIBLE else View.GONE
        binding.btnCreateGroup.isEnabled = !loading
        binding.btnAddMember.isEnabled = !loading
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }
}
