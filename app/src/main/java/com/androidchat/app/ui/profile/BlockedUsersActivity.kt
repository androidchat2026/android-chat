package com.androidchat.app.ui.profile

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
import com.androidchat.app.databinding.ActivityBlockedUsersBinding
import com.androidchat.app.databinding.ItemPersonBinding
import com.androidchat.app.utils.toast
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.launch

class BlockedUsersActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBlockedUsersBinding
    private val firebase = FirebaseRepository()
    private var blockedUsers: List<Map<String, Any>> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBlockedUsersBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        binding.rvBlocked.layoutManager = LinearLayoutManager(this)
        loadBlockedUsers()
    }

    private fun loadBlockedUsers() {
        lifecycleScope.launch {
            try {
                val myUid = FirebaseAuth.getInstance().currentUser?.uid ?: return@launch
                blockedUsers = firebase.getBlockedUsers(myUid)
                if (blockedUsers.isEmpty()) {
                    binding.tvEmpty.visibility = View.VISIBLE
                    binding.rvBlocked.visibility = View.GONE
                } else {
                    binding.tvEmpty.visibility = View.GONE
                    binding.rvBlocked.visibility = View.VISIBLE
                    binding.rvBlocked.adapter = BlockedAdapter(blockedUsers)
                }
            } catch (e: Exception) {
                toast("Failed to load blocked users")
            }
        }
    }

    private fun unblock(uid: String, name: String) {
        AlertDialog.Builder(this)
            .setTitle("Unblock $name?")
            .setMessage("They will be able to send you messages again.")
            .setPositiveButton("Unblock") { _, _ ->
                lifecycleScope.launch {
                    try {
                        val myUid = FirebaseAuth.getInstance().currentUser?.uid ?: return@launch
                        firebase.unblockUser(myUid, uid)
                        toast("$name unblocked")
                        loadBlockedUsers()
                    } catch (e: Exception) {
                        toast("Failed to unblock")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    inner class BlockedAdapter(private val users: List<Map<String, Any>>) :
        RecyclerView.Adapter<BlockedAdapter.VH>() {

        inner class VH(val b: ItemPersonBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemPersonBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = users.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val user = users[position]
            val uid = user["uid"] as? String ?: ""
            val name = user["displayName"] as? String ?: "Unknown"
            holder.b.tvName.text = name
            holder.b.tvUsername.text = "@${user["username"] as? String ?: ""}"
            holder.b.btnChat.text = "Unblock"
            holder.b.btnChat.setOnClickListener { unblock(uid, name) }
        }
    }
}
