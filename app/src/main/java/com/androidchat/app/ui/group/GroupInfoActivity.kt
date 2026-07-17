package com.androidchat.app.ui.group

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.androidchat.app.data.remote.FirebaseRepository
import com.androidchat.app.databinding.ActivityGroupInfoBinding
import com.androidchat.app.databinding.ItemMemberBinding
import com.androidchat.app.utils.toast
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.launch

class GroupInfoActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_GROUP_ID   = "group_id"
        const val EXTRA_GROUP_NAME = "group_name"
    }

    private lateinit var binding: ActivityGroupInfoBinding
    private val firebase = FirebaseRepository()
    private var groupId = ""
    private var adminUid = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGroupInfoBinding.inflate(layoutInflater)
        setContentView(binding.root)

        groupId = intent.getStringExtra(EXTRA_GROUP_ID) ?: return
        val groupName = intent.getStringExtra(EXTRA_GROUP_NAME) ?: ""

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        binding.tvGroupName.text = groupName
        binding.rvMembers.layoutManager = LinearLayoutManager(this)

        loadGroupInfo()

        binding.btnLeaveGroup.setOnClickListener { confirmLeave() }
        binding.btnDeleteGroup.setOnClickListener { confirmDelete() }
    }

    private fun loadGroupInfo() {
        lifecycleScope.launch {
            try {
                val groupData = firebase.getGroup(groupId) ?: return@launch
                adminUid = groupData["createdBy"] as? String ?: ""
                val myUid = FirebaseAuth.getInstance().currentUser?.uid ?: ""

                // Show delete button only for admin
                if (myUid == adminUid) {
                    binding.btnDeleteGroup.visibility = View.VISIBLE
                }

                // Load admin name
                val adminName = firebase.getUserProfile(adminUid)?.get("displayName") as? String ?: "Unknown"
                binding.tvAdminLabel.text = "Admin: $adminName"

                val members = firebase.getGroupMembers(groupId)
                binding.rvMembers.adapter = MembersAdapter(members, adminUid)
            } catch (e: Exception) {
                toast(e.message ?: "Failed to load group info")
            }
        }
    }

    private fun confirmLeave() {
        AlertDialog.Builder(this)
            .setTitle("Leave Group")
            .setMessage("Are you sure you want to leave this group?")
            .setPositiveButton("Leave") { _, _ -> leaveGroup() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete() {
        AlertDialog.Builder(this)
            .setTitle("Delete Group")
            .setMessage("This will permanently delete the group for all members. Continue?")
            .setPositiveButton("Delete") { _, _ -> deleteGroup() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun leaveGroup() {
        lifecycleScope.launch {
            try {
                val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return@launch
                firebase.leaveGroup(uid, groupId)
                toast("You left the group")
                finish()
            } catch (e: Exception) {
                toast(e.message ?: "Failed to leave group")
            }
        }
    }

    private fun deleteGroup() {
        lifecycleScope.launch {
            try {
                firebase.deleteGroup(groupId)
                toast("Group deleted")
                // Return to conversations — finish both GroupInfo and ChatActivity
                setResult(RESULT_OK)
                finish()
            } catch (e: Exception) {
                toast(e.message ?: "Failed to delete group")
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    // ── Members Adapter ───────────────────────────────────────────────────────

    inner class MembersAdapter(
        private val members: List<Map<String, Any>>,
        private val adminUid: String
    ) : RecyclerView.Adapter<MembersAdapter.VH>() {

        inner class VH(val b: ItemMemberBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemMemberBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = members.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val m = members[position]
            val uid = m["uid"] as? String ?: ""
            holder.b.tvName.text = m["displayName"] as? String ?: "Unknown"
            holder.b.tvUsername.text = "@${m["username"] as? String ?: ""}"
            if (uid == adminUid) {
                holder.b.tvRole.text = "Admin"
                holder.b.tvRole.visibility = View.VISIBLE
            } else {
                holder.b.tvRole.visibility = View.GONE
            }
        }
    }
}
